#include <jni.h>
#include <android/log.h>
#include <shadowhook.h>

#include <atomic>
#include <cstdio>
#include <cstring>
#include <string>
#include <link.h>   // dl_iterate_phdr for locating libflutter.so at runtime
#include <pthread.h>
#include <unistd.h>

#include "gateway.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "FluxerTransN", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "FluxerTransN", __VA_ARGS__)

// Set to 1 to dump the first N decrypted read/write buffers (hex+ascii) to
// logcat. Useful for reverse-engineering a new Fluxer/Flutter build, but it
// logs plaintext chat payloads, so it is OFF by default in shipped builds.
#ifndef FLUXER_DIAG
#define FLUXER_DIAG 0
#endif

JavaVM* g_jvm = nullptr;
jclass g_bridge_class = nullptr;
jmethodID g_translate_method = nullptr;
jmethodID g_event_method = nullptr;

static void* s_read_stub = nullptr;
static void* s_write_stub = nullptr;
static void* s_read_ex_stub = nullptr;
static void* s_write_ex_stub = nullptr;
static void* s_read_orig = nullptr;
static void* s_write_orig = nullptr;
static void* s_read_ex_orig = nullptr;
static void* s_write_ex_orig = nullptr;
static void* s_peek_orig = nullptr;
static bool s_hooks_installed = false;

// Set while the JNI translation call is in flight. The translation HTTP client
// uses the same hooked SSL functions in this process; without this guard its
// own responses would be parsed as gateway frames and could recurse.
std::atomic<bool> g_in_translation{false};

static std::string ptr_key(void* p) {
    char buf[32];
    snprintf(buf, sizeof(buf), "%p", p);
    return std::string(buf);
}

/* ------------------------------------------------------------------ */
/* Locate libflutter.so's load bias at runtime.                        */
/* This Fluxer build ships a fully stripped libflutter.so, so SSL_read  */
/* is not in the dynamic symbol table. We identified its ELF vaddr by   */
/* static analysis (see README): 0x6f0ee4 = SSL_read, 0x6f172c =        */
/* SSL_peek, both called from Dart's SSLSocketFilter with (SSL*, buf,   */
/* num). We hook by absolute address = load_bias + vaddr.               */
/* ------------------------------------------------------------------ */
struct LibBaseCtx { const char* name; uintptr_t base; };
static int find_lib_base_cb(struct dl_phdr_info* info, size_t, void* data) {
    LibBaseCtx* ctx = static_cast<LibBaseCtx*>(data);
    if (info->dlpi_name != nullptr &&
        std::strstr(info->dlpi_name, ctx->name) != nullptr) {
        ctx->base = static_cast<uintptr_t>(info->dlpi_addr);
        return 1;  // stop iteration
    }
    return 0;
}
static uintptr_t lib_base(const char* name) {
    LibBaseCtx ctx{name, 0};
    dl_iterate_phdr(find_lib_base_cb, &ctx);
    return ctx.base;
}

// ELF virtual addresses of BoringSSL SSL_read/SSL_peek in the Flutter 3.14
// engine bundled by Fluxer (build 2026-12-03, hash 371f7720...). Verified by
// disassembling Dart's SSLSocketFilter::Read which passes (SSL*, buf, num).
static constexpr uintptr_t OFF_SSL_READ  = 0x6f0ee4;
static constexpr uintptr_t OFF_SSL_PEEK  = 0x6f172c;
// SSL_write candidate found by ERR_LIB_SSL signature scan (0x6f3f88):
// 3-arg (SSL*, buf, num) -> int, iovec/SSL3_BUFFER based, typical BoringSSL
// SSL_write. 0x6a91a8 turned out to be the BIO/TLS-record write (encrypted).
static constexpr uintptr_t OFF_SSL_WRITE = 0x6f3f88;
static constexpr uintptr_t OFF_SSL_WRITE_EX = 0x6a91a8;

static void* s_addr_read_stub = nullptr;
static void* s_addr_peek_stub = nullptr;
static void* s_addr_write_ex_stub = nullptr;
static void* s_write_ex_orig2 = nullptr;
static void* s_addr_write_stub = nullptr;
static void* s_write_orig2 = nullptr;

typedef int (*ssl_read_fn)(void*, void*, int);
typedef int (*ssl_write_fn)(void*, const void*, int);
typedef int (*ssl_read_ex_fn)(void*, void*, size_t, size_t*);
typedef int (*ssl_write_ex_fn)(void*, const void*, size_t, size_t*);

static std::atomic<long> s_read_calls{0};

#if FLUXER_DIAG
static std::atomic<long> s_payload_logged{0};
static std::atomic<long> s_write3_logged{0};

// Compact hex + printable-ascii preview of the first N bytes, so we can tell
// whether an SSL_read chunk is plaintext JSON, a WS frame, or zstd bytes.
static void log_buf_preview(long call, const char* tag, const void* buf, int len) {
    const unsigned char* p = static_cast<const unsigned char*>(buf);
    const int CAP = 256;
    int n = len < CAP ? len : CAP;
    std::string hex, ascii;
    hex.reserve(n * 3);
    ascii.reserve(n);
    char tmp[4];
    for (int i = 0; i < n; ++i) {
        snprintf(tmp, sizeof(tmp), "%02x ", p[i]);
        hex += tmp;
        ascii += (p[i] >= 0x20 && p[i] < 0x7f) ? static_cast<char>(p[i]) : '.';
    }
    LOGW("BUFDUMP #%ld %s len=%d hex=[%s] ascii=[%s]", call, tag, len,
         hex.c_str(), ascii.c_str());
}

// Dump the body of an HTTP response (after the \r\n\r\n header terminator).
// Prints chunked bodies as raw bytes so we can see the JSON structure.
static void dump_http_body(long call, const char* tag, const void* buf, int len,
                           const char* encoding_hint) {
    const char* s = static_cast<const char*>(buf);
    if (len < 4 || s[0] != 'H' || s[1] != 'T' || s[2] != 'T' || s[3] != 'P') return;
    const char* sep = nullptr;
    for (int i = 0; i + 3 < len; ++i) {
        if (s[i] == '\r' && s[i+1] == '\n' && s[i+2] == '\r' && s[i+3] == '\n') {
            sep = s + i + 4;
            break;
        }
    }
    if (sep == nullptr) return;
    int header_len = static_cast<int>(sep - s);
    int body_len = len - header_len;
    // Print the header (first 500 bytes) to see Content-Encoding / request path.
    std::string hdr;
    int hcap = header_len < 500 ? header_len : 500;
    for (int i = 0; i < hcap; ++i) {
        unsigned char c = static_cast<unsigned char>(s[i]);
        hdr += (c >= 0x20 && c < 0x7f) ? static_cast<char>(c) : '.';
    }
    // Detect encoding from header.
    const char* enc = "identity";
    if (hdr.find("Content-Encoding: gzip") != std::string::npos ||
        hdr.find("content-encoding: gzip") != std::string::npos) enc = "gzip";
    else if (hdr.find("Content-Encoding: zstd") != std::string::npos ||
             hdr.find("content-encoding: zstd") != std::string::npos) enc = "zstd";
    else if (hdr.find("Content-Encoding: br") != std::string::npos) enc = "br";
    // Raw hex of the first 48 body bytes, to identify compression magic.
    std::string bodyhex;
    int hcap2 = body_len < 48 ? body_len : 48;
    char tmpb[4];
    for (int i = 0; i < hcap2; ++i) {
        snprintf(tmpb, sizeof(tmpb), "%02x", static_cast<unsigned char>(sep[i]));
        bodyhex += tmpb;
    }
    LOGW("HTTPBODY #%ld %s enc=%s bodylen=%d bodyhex=[%s] hdr=[%.400s]", call, tag,
         enc, body_len, bodyhex.c_str(), hdr.c_str());
}
#endif

static int proxy_SSL_read(void* ssl, void* buf, int num) {
    SHADOWHOOK_STACK_SCOPE();
    long call = ++s_read_calls;
    (void)call;  // used only when FLUXER_DIAG is enabled
    int ret = SHADOWHOOK_CALL_PREV(proxy_SSL_read, ssl, buf, num);
    if (ret > 0 && !g_in_translation.load()) {
        std::string key = ptr_key(ssl);
#if FLUXER_DIAG
        if (s_payload_logged.load() < 200) {
            ++s_payload_logged;
            // For HTTP responses, dump the full header + body; skip the hex preview.
            if (ret >= 8 && static_cast<const char*>(buf)[0] == 'H') {
                dump_http_body(call, ("R:" + key).c_str(), buf, ret, "auto");
            } else {
                log_buf_preview(call, ("R:" + key).c_str(), buf, ret);
            }
        }
#endif
        if (fluxer::is_gateway(key) || fluxer::looks_like_gateway(buf, ret)) {
            fluxer::mark_gateway(key);  // idempotent; auto-register from content
            ret = fluxer::process_read_chunk(key, buf, ret, num);
        } else if (ret >= 64 && static_cast<const char*>(buf)[0] == 'H') {
            // REST API response (e.g. GET /channels/:id/messages): translate
            // the gzip+chunked JSON message array in place.
            ret = fluxer::process_rest_response(buf, ret, num);
        }
    }
    return ret;
}

static int proxy_SSL_write(void* ssl, const void* buf, int num) {
    SHADOWHOOK_STACK_SCOPE();
    std::string key = ptr_key(ssl);
    std::string patched;
    const void* out = buf;
    int out_len = num;

#if FLUXER_DIAG
    if (s_write3_logged.load() < 120) {
        long wc = ++s_write3_logged;
        log_buf_preview(wc, ("W3:" + key).c_str(), buf, num);
    }
#endif

    if (!g_in_translation.load() && fluxer::is_gateway_handshake(buf, num)) {
        if (fluxer::strip_gateway_compression(buf, num, patched)) {
            out = patched.data();
            out_len = static_cast<int>(patched.size());
            LOGI("gateway handshake: disabled zstd-stream compression");
        }
        fluxer::mark_gateway(key);
    }

    return SHADOWHOOK_CALL_PREV(proxy_SSL_write, ssl, out, out_len);
}

static int proxy_SSL_read_ex(void* ssl, void* buf, size_t num, size_t* readbytes) {
    SHADOWHOOK_STACK_SCOPE();
    int ok = SHADOWHOOK_CALL_PREV(proxy_SSL_read_ex, ssl, buf, num, readbytes);
    if (ok && !g_in_translation.load() && readbytes != nullptr && *readbytes > 0) {
        std::string key = ptr_key(ssl);
        if (fluxer::is_gateway(key)) {
            int consumed = fluxer::process_read_chunk(key, buf, static_cast<int>(*readbytes),
                                                      static_cast<int>(num));
            *readbytes = static_cast<size_t>(consumed);
        }
    }
    return ok;
}

static int proxy_SSL_write_ex(void* ssl, const void* buf, size_t num, size_t* written) {
    SHADOWHOOK_STACK_SCOPE();
    std::string key = ptr_key(ssl);
    std::string patched;
    const void* out = buf;
    size_t out_len = num;

    // Diagnostic: preview writes to identify the gateway handshake on the
    // stripped Flutter TLS path (which library/function actually carries it).
    if (!g_in_translation.load() &&
        fluxer::is_gateway_handshake(buf, static_cast<int>(num))) {
        if (fluxer::strip_gateway_compression(buf, static_cast<int>(num), patched)) {
            out = patched.data();
            out_len = patched.size();
        }
        fluxer::mark_gateway(key);
    }

    return SHADOWHOOK_CALL_PREV(proxy_SSL_write_ex, ssl, out, out_len, written);
}

/* Same as proxy_SSL_read but for SSL_peek. SSL_peek fills buf without
 * consuming pending_app_data; Fluxer's socket filter may call either. */
static int proxy_SSL_peek(void* ssl, void* buf, int num) {
    SHADOWHOOK_STACK_SCOPE();
    int ret = SHADOWHOOK_CALL_PREV(proxy_SSL_peek, ssl, buf, num);
    if (ret > 0 && !g_in_translation.load()) {
        std::string key = ptr_key(ssl);
        if (fluxer::is_gateway(key) || fluxer::looks_like_gateway(buf, ret)) {
            fluxer::mark_gateway(key);
            ret = fluxer::process_read_chunk(key, buf, ret, num);
        }
    }
    return ret;
}

/* ------------------------------------------------------------------ */
/* zstd decompression hook.                                            */
/* Fluxer's gateway uses zstd-stream; libzstd.so is bundled and exports */
/* these symbols, so we can translate the decompressed plaintext JSON   */
/* before Dart sees it, without touching TLS at all.                    */
/* ------------------------------------------------------------------ */
struct ZstdOutBuffer { void* dst; size_t size; size_t pos; };
struct ZstdInBuffer { const void* src; size_t size; size_t pos; };

typedef size_t (*zstd_stream_fn)(void*, ZstdOutBuffer*, ZstdInBuffer*);
typedef size_t (*zstd_oneshot_fn)(void*, size_t, const void*, size_t);

static size_t proxy_ZSTD_decompressStream(void* zds, ZstdOutBuffer* out, ZstdInBuffer* in) {
    SHADOWHOOK_STACK_SCOPE();
    size_t before = (out != nullptr) ? out->pos : 0;
    size_t ret = SHADOWHOOK_CALL_PREV(proxy_ZSTD_decompressStream, zds, out, in);
    static volatile int s_calls = 0;
    int calls = ++s_calls;
    size_t after = (out != nullptr) ? out->pos : 0;
    // Streaming zstd returns ZSTD's "next input size" hint (often 3), NOT 0
    // once per frame boundary. Log the first calls only in diagnostic builds.
#if FLUXER_DIAG
    if (calls <= 24) {
        LOGI("zstd DS call=%d ret=%zu pos %zu->%zu inPos=%zu", calls, ret,
             before, after, in != nullptr ? in->pos : static_cast<size_t>(-1));
    }
#else
    (void)before;
#endif
    // We can translate the plaintext Dart is about to read directly in the
    // output buffer -- no recompression needed. Only act when this call
    // actually produced new bytes and we are not inside our own HTTP client.
    if (after > before && out != nullptr && out->dst != nullptr && !g_in_translation.load()) {
        size_t used = fluxer::translate_decompressed(out->dst, out->size, after);
        if (used > after && used <= out->size) out->pos = used;
    }
    return ret;
}

static size_t proxy_ZSTD_decompress(void* dst, size_t dst_capacity,
                                    const void* src, size_t src_size) {
    SHADOWHOOK_STACK_SCOPE();
    size_t ret = SHADOWHOOK_CALL_PREV(proxy_ZSTD_decompress, dst, dst_capacity, src, src_size);
    if (ret > 0 && ret < dst_capacity && dst != nullptr && !g_in_translation.load()) {
        return fluxer::translate_decompressed(dst, dst_capacity, ret);
    }
    return ret;
}

static void* s_zstd_stream_stub = nullptr;
static void* s_zstd_oneshot_stub = nullptr;

static void on_hooked(int error_number, const char* lib_name, const char* sym_name,
                      void* /*sym_addr*/, void* /*new_addr*/, void* /*orig_addr*/,
                      void* /*arg*/) {
    if (error_number == 0) {
        LOGI("hooked %s!%s", lib_name, sym_name);
    } else {
        LOGW("hook %s!%s failed: %d - %s", lib_name, sym_name,
             error_number, shadowhook_to_errmsg(error_number));
    }
}

static std::atomic<bool> s_addr_hooks_done{false};

// Primary injection for the stripped Flutter 3.14 engine: BoringSSL
// SSL_read/SSL_peek are not in the dynamic symbol table, so we hook them by
// absolute address (load_bias + verified ELF vaddr). libflutter.so maps a few
// milliseconds after attachBaseContext, so this is retried in a background
// thread until it appears.
static void install_address_hooks() {
    if (s_addr_hooks_done.load()) return;
    uintptr_t flutter_base = lib_base("libflutter.so");
    if (flutter_base == 0) return;  // not mapped yet

    void* read_addr = reinterpret_cast<void*>(flutter_base + OFF_SSL_READ);
    void* peek_addr = reinterpret_cast<void*>(flutter_base + OFF_SSL_PEEK);
    s_addr_read_stub = shadowhook_hook_func_addr(
            read_addr, reinterpret_cast<void*>(proxy_SSL_read), &s_read_orig);
    LOGI("addr hook SSL_read@%p (base=%p): stub=%p err=%d (%s)", read_addr,
         reinterpret_cast<void*>(flutter_base), s_addr_read_stub,
         shadowhook_get_errno(), shadowhook_to_errmsg(shadowhook_get_errno()));
    s_addr_peek_stub = shadowhook_hook_func_addr(
            peek_addr, reinterpret_cast<void*>(proxy_SSL_peek), &s_peek_orig);
    LOGI("addr hook SSL_peek@%p: stub=%p err=%d (%s)", peek_addr,
         s_addr_peek_stub, shadowhook_get_errno(),
         shadowhook_to_errmsg(shadowhook_get_errno()));

    void* write_ex_addr = reinterpret_cast<void*>(flutter_base + OFF_SSL_WRITE_EX);
    s_addr_write_ex_stub = shadowhook_hook_func_addr(
            write_ex_addr, reinterpret_cast<void*>(proxy_SSL_write_ex), &s_write_ex_orig2);
    LOGI("addr hook SSL_write_ex@%p (0x%x): stub=%p err=%d (%s)", write_ex_addr,
         OFF_SSL_WRITE_EX, s_addr_write_ex_stub, shadowhook_get_errno(),
         shadowhook_to_errmsg(shadowhook_get_errno()));

    void* write_addr = reinterpret_cast<void*>(flutter_base + OFF_SSL_WRITE);
    s_addr_write_stub = shadowhook_hook_func_addr(
            write_addr, reinterpret_cast<void*>(proxy_SSL_write), &s_write_orig2);
    LOGI("addr hook SSL_write@%p (0x%x): stub=%p err=%d (%s)", write_addr,
         OFF_SSL_WRITE, s_addr_write_stub, shadowhook_get_errno(),
         shadowhook_to_errmsg(shadowhook_get_errno()));
    s_addr_hooks_done.store(true);
}

static void* addr_hook_retry_thread(void*) {
    // Wait up to ~10s for libflutter.so to be mapped and hooks installed.
    for (int i = 0; i < 100 && !s_addr_hooks_done.load(); ++i) {
        install_address_hooks();
        if (s_addr_hooks_done.load()) break;
        usleep(100000);  // 100 ms
    }
    return nullptr;
}

static void install_hooks() {
    if (s_hooks_installed) return;
    s_hooks_installed = true;

    int rc = shadowhook_init(SHADOWHOOK_MODE_SHARED, false);
    if (rc != 0) {
        LOGW("shadowhook_init failed: %d - %s", rc, shadowhook_to_errmsg(rc));
        return;
    }

    // libflutter.so maps shortly after this point; retry address hooks in the
    // background until it does.
    pthread_t tid;
    pthread_create(&tid, nullptr, addr_hook_retry_thread, nullptr);
    pthread_detach(tid);

    // Different Fluxer builds put TLS in different places:
    //  - older builds: SSL_* exported by libflutter.so
    //  - this build: libflutter.so is fully stripped, so SSL_* is not exported;
    //    try the system/Cronet BoringSSL copies as well.
    // Recursive calls from our own translation HTTP client are filtered by
    // g_in_translation in the proxies below.
    const char* libs[] = {
            "libflutter.so",
            "libssl.so",
            "stable_cronet_libssl.so",
            "libmainlinecronet.so",
    };
    // A pending stub is non-NULL but the hook is NOT installed yet. Therefore
    // we must try every candidate library instead of stopping at the first
    // non-NULL stub (libflutter.so is pending here and later fails because
    // this build has all SSL symbols stripped).
    for (const char* lib : libs) {
        void* st = shadowhook_hook_sym_name_callback(
                lib, "SSL_read", reinterpret_cast<void*>(proxy_SSL_read),
                &s_read_orig, on_hooked, nullptr);
        if (st != nullptr && s_read_stub == nullptr) s_read_stub = st;
        int err = shadowhook_get_errno();
        LOGI("try %s!SSL_read: stub=%p err=%d (%s)", lib, st, err,
             shadowhook_to_errmsg(err));

        st = shadowhook_hook_sym_name_callback(
                lib, "SSL_write", reinterpret_cast<void*>(proxy_SSL_write),
                &s_write_orig, on_hooked, nullptr);
        if (st != nullptr && s_write_stub == nullptr) s_write_stub = st;
        err = shadowhook_get_errno();
        LOGI("try %s!SSL_write: stub=%p err=%d (%s)", lib, st, err,
             shadowhook_to_errmsg(err));

        st = shadowhook_hook_sym_name_callback(
                lib, "SSL_read_ex", reinterpret_cast<void*>(proxy_SSL_read_ex),
                &s_read_ex_orig, on_hooked, nullptr);
        if (st != nullptr && s_read_ex_stub == nullptr) s_read_ex_stub = st;
        err = shadowhook_get_errno();
        LOGI("try %s!SSL_read_ex: stub=%p err=%d (%s)", lib, st, err,
             shadowhook_to_errmsg(err));

        st = shadowhook_hook_sym_name_callback(
                lib, "SSL_write_ex", reinterpret_cast<void*>(proxy_SSL_write_ex),
                &s_write_ex_orig, on_hooked, nullptr);
        if (st != nullptr && s_write_ex_stub == nullptr) s_write_ex_stub = st;
        err = shadowhook_get_errno();
        LOGI("try %s!SSL_write_ex: stub=%p err=%d (%s)", lib, st, err,
             shadowhook_to_errmsg(err));
    }

    // Primary injection point for this Fluxer build: translate plaintext
    // immediately after zstd decompression.
    s_zstd_stream_stub = shadowhook_hook_sym_name_callback(
            "libzstd.so", "ZSTD_decompressStream",
            reinterpret_cast<void*>(proxy_ZSTD_decompressStream),
            nullptr, on_hooked, nullptr);
    int zerr = shadowhook_get_errno();
    LOGI("try libzstd.so!ZSTD_decompressStream: stub=%p err=%d (%s)",
         s_zstd_stream_stub, zerr, shadowhook_to_errmsg(zerr));

    s_zstd_oneshot_stub = shadowhook_hook_sym_name_callback(
            "libzstd.so", "ZSTD_decompress",
            reinterpret_cast<void*>(proxy_ZSTD_decompress),
            nullptr, on_hooked, nullptr);
    zerr = shadowhook_get_errno();
    LOGI("try libzstd.so!ZSTD_decompress: stub=%p err=%d (%s)",
         s_zstd_oneshot_stub, zerr, shadowhook_to_errmsg(zerr));

    // Address hooks are installed asynchronously: libflutter.so is loaded by
    // Flutter after Application.attachBaseContext, so at nativeInit time it
    // may not be mapped yet. install_address_hooks() is retried by a thread.

    if (s_read_stub == nullptr && s_write_stub == nullptr &&
        s_read_ex_stub == nullptr && s_write_ex_stub == nullptr &&
        s_addr_read_stub == nullptr && s_addr_peek_stub == nullptr &&
        s_zstd_stream_stub == nullptr && s_zstd_oneshot_stub == nullptr) {
        LOGW("no SSL/zstd hook installed in any candidate library");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_fluxer_translator_NativeBridge_nativeInit(JNIEnv* env, jclass clazz, jstring module_path) {
    g_jvm = nullptr;
    env->GetJavaVM(&g_jvm);

    if (g_bridge_class == nullptr) {
        g_bridge_class = static_cast<jclass>(env->NewGlobalRef(clazz));
    }
    if (g_translate_method == nullptr) {
        g_translate_method = env->GetStaticMethodID(
                g_bridge_class, "translate",
                "(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;");
    }
    if (g_event_method == nullptr) {
        g_event_method = env->GetStaticMethodID(
                g_bridge_class, "onNativeEvent", "(ILjava/lang/String;)V");
    }

    install_hooks();

    std::string status = "hooks=" + std::string(s_read_stub ? "R" : "-") +
                         std::string(s_write_stub ? "W" : "-") +
                         std::string(s_read_ex_stub ? "r" : "-") +
                         std::string(s_write_ex_stub ? "w" : "-") +
                         " addr=" + std::string(s_addr_read_stub ? "R" : "-") +
                         std::string(s_addr_peek_stub ? "P" : "-") +
                         " " + fluxer::status_string();
    LOGI("nativeInit: %s", status.c_str());
    if (module_path != nullptr) {
        const char* path = env->GetStringUTFChars(module_path, nullptr);
        if (path != nullptr) {
            LOGI("module apk: %s", path);
            env->ReleaseStringUTFChars(module_path, path);
        }
    }
    return env->NewStringUTF(status.c_str());
}
