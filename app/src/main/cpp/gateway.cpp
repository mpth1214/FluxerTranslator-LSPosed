#include "gateway.h"

#include <jni.h>
#include <android/log.h>

#include <algorithm>
#include <atomic>
#include <cctype>
#include <cstdio>
#include <cstring>
#include <dlfcn.h>
#include <link.h>
#include <map>
#include <mutex>
#include <set>
#include <sstream>
#include <vector>

extern JavaVM* g_jvm;
extern jclass g_bridge_class;
extern jmethodID g_translate_method;
extern jmethodID g_event_method;
extern std::atomic<bool> g_in_translation;

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "FluxerTransN", __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, "FluxerTransN", __VA_ARGS__)

// Set to 1 only when debugging on-device: dumps decrypted message plaintext
// into logcat. Must remain 0 in shipped builds to avoid leaking chat content.
#ifndef FLUXER_DIAG
#define FLUXER_DIAG 0
#endif

namespace fluxer {

/* ------------------------------------------------------------------ */
/* zstd one-shot codec, resolved lazily from the process's already     */
/* loaded libzstd.so. Fluxer gateway frames are standard zstd frames    */
/* (magic 28 b5 2f fd) wrapped in WS binary frames. We decompress the   */
/* plaintext JSON, translate d.content, then recompress a standard frame*/
/* that Dart's bundled decoder can read.                               */
/* ------------------------------------------------------------------ */
typedef unsigned long long (*zstd_frame_size_fn)(const void*, size_t);
typedef size_t (*zstd_decompress_fn)(void*, size_t, const void*, size_t);
typedef size_t (*zstd_compress_fn)(void*, size_t, const void*, size_t, int);
typedef size_t (*zstd_compress_bound_fn)(size_t);
typedef unsigned (*zstd_is_error_fn)(size_t);
typedef const char* (*zstd_error_name_fn)(size_t);
typedef size_t (*zstd_find_frame_size_fn)(const void*, size_t);

struct ZstdApi {
    zstd_frame_size_fn     frame_size;
    zstd_decompress_fn     decompress;
    zstd_compress_fn       compress;
    zstd_compress_bound_fn compress_bound;
    zstd_is_error_fn       is_error;
    zstd_error_name_fn     error_name;
    zstd_find_frame_size_fn find_frame_size;
    bool ready;
};

static ZstdApi s_zstd{};
static std::once_flag s_zstd_once;

// Locate an already-loaded library by scanning the process map. Our module
// .so lives outside the app's nativeLibraryDir, so a bare dlopen("libzstd.so")
// cannot resolve it -- but Fluxer has already mapped the real file, and
// dlopen on that absolute path returns the same handle with all its symbols.
struct ZstdPathCtx { char path[512]; bool found; };
static int find_zstd_cb(struct dl_phdr_info* info, size_t, void* data) {
    ZstdPathCtx* ctx = static_cast<ZstdPathCtx*>(data);
    if (info->dlpi_name != nullptr &&
        std::strstr(info->dlpi_name, "libzstd.so") != nullptr) {
        strncpy(ctx->path, info->dlpi_name, sizeof(ctx->path) - 1);
        ctx->path[sizeof(ctx->path) - 1] = '\0';
        ctx->found = true;
        return 1;
    }
    return 0;
}

static void load_zstd() {
    void* h = dlopen("libzstd.so", RTLD_NOW | RTLD_LOCAL);
    if (h == nullptr) {
        ZstdPathCtx ctx{};
        ctx.found = false;
        dl_iterate_phdr(find_zstd_cb, &ctx);
        if (ctx.found) {
            LOGI("zstd codec: resolved loaded path %s", ctx.path);
            h = dlopen(ctx.path, RTLD_NOW | RTLD_LOCAL);
        }
    }
    if (h == nullptr) {
        LOGW("zstd codec: dlopen failed: %s", dlerror());
        return;
    }
    s_zstd.frame_size      = reinterpret_cast<zstd_frame_size_fn>(dlsym(h, "ZSTD_getFrameContentSize"));
    s_zstd.decompress      = reinterpret_cast<zstd_decompress_fn>(dlsym(h, "ZSTD_decompress"));
    s_zstd.compress        = reinterpret_cast<zstd_compress_fn>(dlsym(h, "ZSTD_compress"));
    s_zstd.compress_bound  = reinterpret_cast<zstd_compress_bound_fn>(dlsym(h, "ZSTD_compressBound"));
    s_zstd.is_error        = reinterpret_cast<zstd_is_error_fn>(dlsym(h, "ZSTD_isError"));
    s_zstd.error_name      = reinterpret_cast<zstd_error_name_fn>(dlsym(h, "ZSTD_getErrorName"));
    s_zstd.find_frame_size = reinterpret_cast<zstd_find_frame_size_fn>(dlsym(h, "ZSTD_findFrameCompressedSize"));
    s_zstd.ready = s_zstd.decompress && s_zstd.compress &&
                   s_zstd.compress_bound && s_zstd.is_error && s_zstd.find_frame_size;
    LOGI("zstd codec ready=%d frame_size=%d decompress=%d compress=%d bound=%d find=%d",
         s_zstd.ready ? 1 : 0, !!s_zstd.frame_size, !!s_zstd.decompress,
         !!s_zstd.compress, !!s_zstd.compress_bound, !!s_zstd.find_frame_size);
}

static const ZstdApi& zstd() {
    std::call_once(s_zstd_once, load_zstd);
    return s_zstd;
}

/* ------------------------------------------------------------------ */
/* zlib codec for REST API responses. Fluxer REST returns HTTP chunked  */
/* bodies whose chunks are gzip streams (magic 1f 8b). We inflate the   */
/* JSON message array, translate every message's content, then rebuild  */
/* a valid gzip + chunked response in the same SSL_read buffer.         */
/* ------------------------------------------------------------------ */
struct ZStream {
    const void* next_in; unsigned int avail_in; unsigned long total_in;
    void* next_out; unsigned int avail_out; unsigned long total_out;
    char* msg; void* state;
    void* (*zalloc)(void*, unsigned int, unsigned int);
    void (*zfree)(void*, void*);
    void* opaque; int data_type; unsigned long adler; unsigned long reserved;
};
typedef int (*z_inflate_init2_fn)(ZStream*, int, const char*, int);
typedef int (*z_inflate_fn)(ZStream*, int);
typedef int (*z_inflate_end_fn)(ZStream*);
typedef int (*z_deflate_init2_fn)(ZStream*, int, int, int, int, int, const char*, int);
typedef int (*z_deflate_fn)(ZStream*, int);
typedef int (*z_deflate_end_fn)(ZStream*);
typedef unsigned long (*z_compress_bound_fn)(unsigned long);
typedef const char* (*z_version_fn)(void);

struct ZlibApi {
    z_inflate_init2_fn inflateInit2;
    z_inflate_fn       inflate;
    z_inflate_end_fn   inflateEnd;
    z_deflate_init2_fn deflateInit2;
    z_deflate_fn       deflate;
    z_deflate_end_fn   deflateEnd;
    z_compress_bound_fn compressBound;
    const char* version;
    ZlibApi() : inflateInit2(nullptr), inflate(nullptr), inflateEnd(nullptr),
                deflateInit2(nullptr), deflate(nullptr), deflateEnd(nullptr),
                compressBound(nullptr), version("1.2.13") {}
    bool ready() const { return inflateInit2 && inflate && inflateEnd &&
                                deflateInit2 && deflate && deflateEnd; }
};
static ZlibApi s_zlib{};
static std::once_flag s_zlib_once;

static void load_zlib() {
    void* h = dlopen("libz.so", RTLD_NOW | RTLD_LOCAL);
    if (h == nullptr) h = dlopen("/system/lib64/libz.so", RTLD_NOW | RTLD_LOCAL);
    if (h == nullptr) {
        LOGW("zlib codec: dlopen failed: %s", dlerror());
        return;
    }
    s_zlib.inflateInit2  = reinterpret_cast<z_inflate_init2_fn>(dlsym(h, "inflateInit2_"));
    s_zlib.inflate       = reinterpret_cast<z_inflate_fn>(dlsym(h, "inflate"));
    s_zlib.inflateEnd    = reinterpret_cast<z_inflate_end_fn>(dlsym(h, "inflateEnd"));
    s_zlib.deflateInit2  = reinterpret_cast<z_deflate_init2_fn>(dlsym(h, "deflateInit2_"));
    s_zlib.deflate       = reinterpret_cast<z_deflate_fn>(dlsym(h, "deflate"));
    s_zlib.deflateEnd    = reinterpret_cast<z_deflate_end_fn>(dlsym(h, "deflateEnd"));
    s_zlib.compressBound = reinterpret_cast<z_compress_bound_fn>(dlsym(h, "compressBound"));
    z_version_fn ver = reinterpret_cast<z_version_fn>(dlsym(h, "zlibVersion"));
    if (ver != nullptr && ver() != nullptr) s_zlib.version = ver();
    LOGI("zlib codec ready=%d version=%s", s_zlib.ready() ? 1 : 0, s_zlib.version);
}
static const ZlibApi& zlib() {
    std::call_once(s_zlib_once, load_zlib);
    return s_zlib;
}

static std::mutex g_mutex;
static std::set<std::string> g_gateways;
static std::map<std::string, std::string> g_self_id;          // current user id per conn

static long g_handshakes = 0;
static long g_frames_seen = 0;
static long g_frames_translated = 0;

static void event(int code, const std::string& message) {
    if (g_jvm == nullptr || g_bridge_class == nullptr || g_event_method == nullptr) return;
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    jstring jmsg = env->NewStringUTF(message.c_str());
    env->CallStaticVoidMethod(g_bridge_class, g_event_method, static_cast<jint>(code), jmsg);
    env->DeleteLocalRef(jmsg);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) g_jvm->DetachCurrentThread();
}

bool is_gateway_handshake(const void* buf, int len) {
    if (buf == nullptr || len <= 0) return false;
    std::string data(static_cast<const char*>(buf), static_cast<size_t>(len));
    // The Flutter gateway upgrade request contains the compressed= query and
    // the gateway path. Checking both avoids rewriting unrelated REST calls.
    bool has_upgrade = data.find("GET ") == 0 || data.find("GET /") != std::string::npos;
    bool has_gateway = data.find("gateway") != std::string::npos ||
                       data.find("/socket") != std::string::npos;
    bool has_compress = data.find("compress=zstd-stream") != std::string::npos;
    return has_upgrade && (has_gateway || has_compress);
}

bool strip_gateway_compression(const void* buf, int len, std::string& out) {
    if (buf == nullptr || len <= 0) return false;
    std::string data(static_cast<const char*>(buf), static_cast<size_t>(len));
    const std::string from = "compress=zstd-stream";
    const std::string to = "compress=off";
    size_t pos = data.find(from);
    if (pos == std::string::npos) {
        // Already uncompressed; just make sure we don't ask for a stream.
        pos = data.find("stream=1");
        if (pos == std::string::npos) return false;
        data.replace(pos, 8, "stream=0");
        out = data;
        return true;
    }
    data.replace(pos, from.size(), to);
    size_t sp = data.find("stream=1");
    if (sp != std::string::npos) data.replace(sp, 8, "stream=0");
    out = data;
    return true;
}

void mark_gateway(const std::string& conn_key) {
    bool is_new = false;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        is_new = g_gateways.insert(conn_key).second;
        if (is_new) g_handshakes++;
    }
    if (is_new) event(1, "gateway connection detected (content/SSL_write)");
}

bool is_gateway(const std::string& conn_key) {
    std::lock_guard<std::mutex> lk(g_mutex);
    return g_gateways.count(conn_key) != 0;
}

void drop_connection(const std::string& conn_key) {
    std::lock_guard<std::mutex> lk(g_mutex);
    g_gateways.erase(conn_key);
    g_self_id.erase(conn_key);
}

std::string status_string() {
    std::lock_guard<std::mutex> lk(g_mutex);
    std::ostringstream oss;
    oss << "gateways=" << g_handshakes
        << " frames=" << g_frames_seen
        << " translated=" << g_frames_translated;
    return oss.str();
}

/* ------------------------------------------------------------------ */
/* Minimal JSON string helpers.                                        */
/* ------------------------------------------------------------------ */

static bool find_json_string(const std::string& s, const std::string& key,
                             size_t from, size_t& value_start, size_t& value_end) {
    const std::string needle = "\"" + key + "\"";
    size_t pos = s.find(needle, from);
    if (pos == std::string::npos) return false;
    size_t colon = s.find(':', pos + needle.size());
    if (colon == std::string::npos) return false;
    size_t p = colon + 1;
    while (p < s.size() && std::isspace(static_cast<unsigned char>(s[p]))) ++p;
    if (p >= s.size() || s[p] != '"') return false;
    value_start = p;
    ++p;
    while (p < s.size()) {
        if (s[p] == '\\') { p += 2; continue; }
        if (s[p] == '"') { value_end = p + 1; return true; }
        ++p;
    }
    return false;
}

static std::string json_unescape(const std::string& raw) {
    std::string out;
    if (raw.size() < 2) return out;
    size_t i = 1;
    while (i + 1 < raw.size()) {
        char c = raw[i];
        if (c == '\\' && i + 1 < raw.size()) {
            char n = raw[i + 1];
            switch (n) {
                case 'n': out += '\n'; i += 2; break;
                case 'r': out += '\r'; i += 2; break;
                case 't': out += '\t'; i += 2; break;
                case 'b': out += '\b'; i += 2; break;
                case 'f': out += '\f'; i += 2; break;
                case '"': out += '"';  i += 2; break;
                case '\\': out += '\\'; i += 2; break;
                case '/': out += '/';  i += 2; break;
                default: out += n; i += 2; break;
            }
        } else {
            out += c;
            ++i;
        }
    }
    return out;
}

static std::string json_escape(const std::string& s) {
    std::string out = "\"";
    for (unsigned char c : s) {
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
        }
    }
    out += '"';
    return out;
}

static std::string call_translate(const std::string& text,
                                  const std::string& author_id,
                                  const std::string& self_id) {
    if (g_jvm == nullptr || g_bridge_class == nullptr || g_translate_method == nullptr) {
        return text;
    }
    JNIEnv* env = nullptr;
    bool attached = false;
    if (g_jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
        if (g_jvm->AttachCurrentThread(&env, nullptr) != JNI_OK) return text;
        attached = true;
    }
    std::string result = text;
    jstring jt = env->NewStringUTF(text.c_str());
    jstring ja = env->NewStringUTF(author_id.c_str());
    jstring js = env->NewStringUTF(self_id.c_str());
    g_in_translation.store(true);
    jobject out = env->CallStaticObjectMethod(g_bridge_class, g_translate_method, jt, ja, js);
    g_in_translation.store(false);
    if (out != nullptr) {
        const char* chars = env->GetStringUTFChars(static_cast<jstring>(out), nullptr);
        if (chars != nullptr) {
            result = chars;
            env->ReleaseStringUTFChars(static_cast<jstring>(out), chars);
        }
        env->DeleteLocalRef(out);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jt);
    env->DeleteLocalRef(ja);
    env->DeleteLocalRef(js);
    if (attached) g_jvm->DetachCurrentThread();
    return result;
}

/* ------------------------------------------------------------------ */
/* WebSocket frame handling.                                           */
/* ------------------------------------------------------------------ */

static std::string build_frame(uint8_t first, const std::string& payload) {
    std::string frame;
    frame.reserve(payload.size() + 10);
    frame.push_back(static_cast<char>(first));
    size_t n = payload.size();
    if (n < 126) {
        frame.push_back(static_cast<char>(n));
    } else if (n <= 0xFFFF) {
        frame.push_back(static_cast<char>(126));
        frame.push_back(static_cast<char>((n >> 8) & 0xFF));
        frame.push_back(static_cast<char>(n & 0xFF));
    } else {
        frame.push_back(static_cast<char>(127));
        for (int i = 7; i >= 0; --i) {
            frame.push_back(static_cast<char>((n >> (i * 8)) & 0xFF));
        }
    }
    frame.append(payload);
    return frame;
}

static std::string translate_payload(const std::string& payload, const std::string& conn_key);

static std::string translate_payload(const std::string& payload, const std::string& conn_key) {
    g_frames_seen++;

    // Capture our own user id from the READY dispatch so we can skip echoes.
    if (payload.find("\"READY\"") != std::string::npos) {
        size_t user_pos = payload.find("\"user\"");
        if (user_pos != std::string::npos) {
            size_t vs = 0, ve = 0;
            if (find_json_string(payload, "id", user_pos, vs, ve)) {
                std::lock_guard<std::mutex> lk(g_mutex);
                g_self_id[conn_key] = json_unescape(payload.substr(vs, ve - vs));
            }
        }
    }

    bool is_message = payload.find("\"MESSAGE_CREATE\"") != std::string::npos ||
                      payload.find("\"MESSAGE_UPDATE\"") != std::string::npos;
    if (!is_message) return payload;

    // Prefer the content field inside the dispatch data object ("d").
    size_t data_pos = payload.find("\"d\"");
    size_t vs = 0, ve = 0;
    if (!find_json_string(payload, "content", data_pos == std::string::npos ? 0 : data_pos,
                          vs, ve)) {
        return payload;
    }
    std::string content = json_unescape(payload.substr(vs, ve - vs));
    if (content.empty()) return payload;

    std::string author_id;
    size_t author_pos = payload.find("\"author\"");
    if (author_pos != std::string::npos) {
        size_t avs = 0, ave = 0;
        if (find_json_string(payload, "id", author_pos, avs, ave)) {
            author_id = json_unescape(payload.substr(avs, ave - avs));
        }
    }

    std::string self_id;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        auto it = g_self_id.find(conn_key);
        if (it != g_self_id.end()) self_id = it->second;
    }

    std::string translated = call_translate(content, author_id, self_id);
    if (translated == content || translated.empty()) return payload;

    std::string result = payload.substr(0, vs) + json_escape(translated) + payload.substr(ve);
    g_frames_translated++;
    // Privacy: never log message text in shipped builds. A compact, content-free
    // trace is enough to confirm the pipeline is alive; enable FLUXER_DIAG to
    // include the actual text when debugging on your own device.
#if FLUXER_DIAG
    LOGI("TRANSLATED #%ld author=%s: [%.80s] -> [%.80s]",
         g_frames_translated, author_id.c_str(),
         content.c_str(), translated.c_str());
#else
    LOGI("TRANSLATED #%ld in=%zuB out=%zuB",
         g_frames_translated, content.size(), translated.size());
#endif
    return result;
}

/* zstd frame magic, little-endian bytes of 0xFD2FB528. */
static bool is_zstd_frame(const uint8_t* p, size_t n) {
    return n >= 4 && p[0] == 0x28 && p[1] == 0xb5 && p[2] == 0x2f && p[3] == 0xfd;
}

/* Translate a single zstd-compressed WS binary payload.
 * `payload` is the raw (decompressed-by-nobody) bytes after the WS header.
 * Returns a new compressed payload only if the plaintext actually changed;
 * otherwise returns an empty string meaning "keep the original bytes".
 * On any failure it also returns empty (pass-through, never corrupt data). */
static std::string translate_zstd_payload(const uint8_t* payload, size_t len,
                                          const std::string& conn_key,
                                          bool& out_decoded_gateway) {
    out_decoded_gateway = false;
    const ZstdApi& z = zstd();
    if (!z.ready || payload == nullptr || len < 5) return std::string();
    if (!is_zstd_frame(payload, len)) return std::string();

    // How many bytes does ONE zstd frame occupy? A read chunk may contain
    // more than one frame; only touch the first and leave the rest intact.
    size_t frame_size = z.find_frame_size(payload, len);
#if FLUXER_DIAG
    static std::atomic<long> s_probe{0};
    if (s_probe.fetch_add(1) < 12) {
        LOGI("zstd probe len=%zu frame_size=%zu err=%u (%s) head=%.40s",
             len, frame_size, z.is_error(frame_size),
             z.error_name ? z.error_name(frame_size) : "?",
             reinterpret_cast<const char*>(payload));
    }
#endif
    if (z.is_error(frame_size) || frame_size == 0 || frame_size > len) {
        return std::string();  // incomplete frame: don't risk it
    }

    // Gateway frames usually omit the content-size field, so
    // ZSTD_getFrameContentSize returns UNKNOWN (0ULL-1). Fall back to a
    // generous buffer estimate; zstd decompress tells us the real size.
    const unsigned long long UNKNOWN = ~0ULL, CONTENT_ERROR = ~0ULL - 1ULL;
    unsigned long long raw = z.ready && z.frame_size ? z.frame_size(payload, frame_size) : UNKNOWN;
    bool known = (raw != UNKNOWN && raw != CONTENT_ERROR && raw > 0 && raw < (1u << 20));
    size_t buffer_size = known ? static_cast<size_t>(raw) : (frame_size * 32 + 65536);
    if (buffer_size > (1u << 20)) buffer_size = 1u << 20;

    std::string plain(buffer_size, '\0');
    size_t dec = z.decompress(&plain[0], plain.size(), payload, frame_size);
    if (z.is_error(dec) || dec == 0 || dec > plain.size()) {
        LOGW("zstd decompress failed (frame=%zu buf=%zu): %s",
             frame_size, buffer_size,
             z.error_name ? z.error_name(dec) : "?");
        return std::string();
    }
    plain.resize(dec);

#if FLUXER_DIAG
    static std::atomic<long> s_decoded{0};
    if (s_decoded.fetch_add(1) < 12) {
        LOGI("zstd frame decoded len=%zu head=%.160s", dec, plain.c_str());
    }
#endif

    // The first gateway frame after connect is the HELLO (op=10). Marking the
    // connection here lets subsequent frames be routed even if compressed.
    if (plain.find("\"op\"") != std::string::npos ||
        plain.find("\"READY\"") != std::string::npos ||
        plain.find("MESSAGE_CREATE") != std::string::npos) {
        out_decoded_gateway = true;
    }

    std::string translated = translate_payload(plain, conn_key);
    if (translated.empty() || translated == plain) return std::string();

    // Recompress into a fresh, self-contained zstd frame.
    size_t bound = z.compress_bound(translated.size());
    std::string comp(bound, '\0');
    size_t csz = z.compress(&comp[0], bound, translated.data(), translated.size(), 1);
    if (z.is_error(csz) || csz == 0 || csz > bound) {
        LOGW("zstd recompress failed: %s",
             z.error_name ? z.error_name(csz) : "?");
        return std::string();
    }
    comp.resize(csz);

    // Preserve any additional frames that followed in the same chunk.
    if (frame_size < len) {
        comp.append(reinterpret_cast<const char*>(payload + frame_size), len - frame_size);
    }
    LOGI("zstd frame retranslated: %zu -> %zu -> %zu bytes",
         frame_size, dec, comp.size());
    return comp;
}

size_t translate_decompressed(void* dst, size_t capacity, size_t used) {
    if (dst == nullptr || used == 0 || used > capacity) return used;
    std::string input(static_cast<const char*>(dst), used);
#if FLUXER_DIAG
    static std::atomic<long> s_all_dec{0};
    if (s_all_dec.fetch_add(1) < 24) {
        LOGI("zstd DECOMP #%ld len=%zu head=%.220s", s_all_dec.load(), used,
             input.substr(0, 220).c_str());
    }
#endif
    std::string translated = translate_payload(input, "zstd-stream");
    if (translated == input || translated.empty()) return used;
    if (translated.size() > capacity) {
        LOGW("translated decompressed frame %zu > buffer %zu, skipping",
             translated.size(), capacity);
        return used;
    }
    std::memcpy(dst, translated.data(), translated.size());
    return translated.size();
}

bool looks_like_gateway(const void* buf, int len) {
    if (buf == nullptr || len <= 0) return false;
    // Skip bytes that look like a WS frame header to reach the JSON payload.
    size_t start = 0;
    const auto* d = static_cast<const uint8_t*>(buf);
    if (len >= 2) {
        uint8_t second = d[1];
        uint64_t plen = second & 0x7F;
        size_t hlen = 2;
        if (plen == 126) { if (len < 4) return false; hlen = 4; }
        else if (plen == 127) { if (len < 10) return false; hlen = 10; }
        if (second & 0x80) hlen += 4;  // masked client frame: not gateway inbound
        start = hlen;
    }
    if (start >= static_cast<size_t>(len)) return false;
    const uint8_t* payload = d + start;
    size_t payload_len = static_cast<size_t>(len) - start;

    // Compressed gateway frame: WS binary opcode 0x2 + zstd magic.
    // (first & 0x0F) == 0x2 means binary; ignore masked client frames.
    uint8_t opcode = d[0] & 0x0F;
    if (opcode == 0x2 && is_zstd_frame(payload, payload_len)) return true;

    std::string text(reinterpret_cast<const char*>(payload), payload_len);
    return text.find("MESSAGE_CREATE") != std::string::npos ||
           text.find("MESSAGE_UPDATE") != std::string::npos ||
           text.find("\"READY\"") != std::string::npos ||
           (text.find("\"op\"") != std::string::npos &&
            text.find("\"t\"") != std::string::npos &&
            text.find("\"d\"") != std::string::npos);
}

int process_read_chunk(const std::string& conn_key, void* buf, int len, int capacity) {
    if (len <= 0 || buf == nullptr) return len;
    (void)capacity;

    // Only translate frames that are COMPLETE inside this SSL_read chunk.
    // Carrying partial frames across reads would require withholding bytes
    // from Dart's WebSocket parser, which risks corrupting its stream. TLS
    // records normally deliver a gateway frame whole, so this is safe for
    // the vast majority of messages (documented limitation: very large
    // messages split across records are passed through untranslated).
    std::vector<uint8_t> data(static_cast<const uint8_t*>(buf),
                              static_cast<const uint8_t*>(buf) + len);

    std::string output;
    size_t pos = 0;
    bool changed = false;
    while (pos + 2 <= data.size()) {
        uint8_t first = data[pos];
        uint8_t second = data[pos + 1];
        uint64_t payload_len = second & 0x7F;
        size_t header_len = 2;
        bool masked = (second & 0x80) != 0;

        if (payload_len == 126) {
            if (pos + 4 > data.size()) break;
            payload_len = (static_cast<uint64_t>(data[pos + 2]) << 8) | data[pos + 3];
            header_len = 4;
        } else if (payload_len == 127) {
            if (pos + 10 > data.size()) break;
            payload_len = 0;
            for (int i = 0; i < 8; ++i) {
                payload_len = (payload_len << 8) | data[pos + 2 + static_cast<size_t>(i)];
            }
            header_len = 10;
        }
        if (masked) header_len += 4;  // client -> server frames: never translated
        if (header_len + payload_len > data.size() - pos) break;

        const uint8_t opcode = first & 0x0F;
        std::string frame;
        const char* frame_start = reinterpret_cast<const char*>(data.data()) + pos;
        size_t frame_bytes = header_len + static_cast<size_t>(payload_len);

        if (!masked && opcode == 0x1) {
            // Uncompressed text frame (rare on the gateway, but supported).
            std::string payload(reinterpret_cast<const char*>(data.data()) + header_len + pos,
                                static_cast<size_t>(payload_len));
            std::string translated = translate_payload(payload, conn_key);
            if (translated != payload) changed = true;
            frame = build_frame(first, translated);
        } else if (!masked && opcode == 0x2 && payload_len >= 5) {
            // zstd-compressed binary gateway frame (the normal case).
            const uint8_t* p = data.data() + header_len + pos;
            bool decoded_gateway = false;
            std::string new_payload = translate_zstd_payload(
                    p, static_cast<size_t>(payload_len), conn_key, decoded_gateway);
            if (decoded_gateway) mark_gateway(conn_key);
            if (!new_payload.empty()) {
                changed = true;
                frame = build_frame(first, new_payload);
            } else {
                frame.assign(frame_start, frame_bytes);
            }
        } else {
            // Masked (client->server) or control frame: never translate.
            frame.assign(frame_start, frame_bytes);
        }
        output += frame;
        pos += header_len + static_cast<size_t>(payload_len);
    }

    if (!changed) return len;  // no JSON touched: hand the original buffer back verbatim

    // Preserve any trailing bytes we could not parse (e.g. a partial frame).
    if (pos < data.size()) {
        output.append(reinterpret_cast<const char*>(data.data()) + pos, data.size() - pos);
    }

    size_t out_len = output.size();
    if (out_len > static_cast<size_t>(capacity)) {
        LOGW("translated chunk %zu > buffer %d, passing through", out_len, capacity);
        return len;
    }
    std::memcpy(buf, output.data(), out_len);
    return static_cast<int>(out_len);
}

/* ------------------------------------------------------------------ */
/* REST API history message translation.                               */
/* GET /channels/:id/messages returns an HTTP/1.1 200 response whose    */
/* body is chunked, each chunk being one or more gzip streams. We       */
/* inflate -> translate every message 'content' -> deflate -> rechunk.  */
/* ------------------------------------------------------------------ */

static bool gzip_inflate(const std::string& in, std::string& out) {
    const ZlibApi& z = zlib();
    if (!z.ready() || in.empty()) return false;
    ZStream strm{};
    if (z.inflateInit2(&strm, 15 + 32, z.version, sizeof(ZStream)) != 0) return false;
    strm.next_in = in.data();
    strm.avail_in = static_cast<unsigned int>(in.size());
    std::string buf(1 << 20, '\0');
    strm.next_out = &buf[0];
    strm.avail_out = static_cast<unsigned int>(buf.size());
    int rc = z.inflate(&strm, 4);  // Z_FINISH
    bool ok = (rc == 1);           // Z_STREAM_END
    size_t produced = strm.total_out;
    z.inflateEnd(&strm);
    if (ok && produced > 0 && produced <= buf.size()) {
        out.assign(buf.data(), produced);
        return true;
    }
    return false;
}

static bool gzip_deflate(const std::string& in, std::string& out) {
    const ZlibApi& z = zlib();
    if (!z.ready() || in.empty()) return false;
    ZStream strm{};
    // windowBits = 15+16 => gzip framing; Z_DEFAULT_COMPRESSION = -1
    if (z.deflateInit2(&strm, -1, 8, 15 + 16, 8, 0, z.version, sizeof(ZStream)) != 0) return false;
    unsigned long bound = z.compressBound ? z.compressBound(in.size()) : (in.size() * 2 + 256);
    std::string buf(static_cast<size_t>(bound) + 64, '\0');
    strm.next_in = in.data();
    strm.avail_in = static_cast<unsigned int>(in.size());
    strm.next_out = &buf[0];
    strm.avail_out = static_cast<unsigned int>(buf.size());
    int rc = z.deflate(&strm, 4);  // Z_FINISH
    bool ok = (rc == 1);           // Z_STREAM_END
    size_t produced = strm.total_out;
    z.deflateEnd(&strm);
    if (ok && produced > 0 && produced <= buf.size()) {
        out.assign(buf.data(), produced);
        return true;
    }
    return false;
}

// Concatenate all chunk data from an HTTP chunked body.
static std::string chunked_decode(const std::string& body) {
    std::string out;
    size_t pos = 0;
    while (pos < body.size()) {
        size_t eol = body.find("\r\n", pos);
        if (eol == std::string::npos) break;
        std::string size_line = body.substr(pos, eol - pos);
        // Strip any chunk extensions after ';'.
        size_t semi = size_line.find(';');
        if (semi != std::string::npos) size_line = size_line.substr(0, semi);
        size_t chunk_size = strtoul(size_line.c_str(), nullptr, 16);
        pos = eol + 2;
        if (chunk_size == 0) break;
        if (pos + chunk_size > body.size()) break;
        out.append(body, pos, chunk_size);
        pos += chunk_size + 2;  // skip trailing CRLF
    }
    return out;
}

static std::string chunked_encode(const std::string& data) {
    std::string out;
    char sz[32];
    snprintf(sz, sizeof(sz), "%zx\r\n", data.size());
    out += sz;
    out += data;
    out += "\r\n0\r\n\r\n";
    return out;
}

// Translate every "content" string inside a JSON array of message objects,
// or inside a single message object. A message object has "channel_id" and
// "author" keys, which distinguishes it from other API objects.
static std::string translate_message_array(const std::string& json) {
    if (g_jvm == nullptr || g_translate_method == nullptr) return json;
    size_t first = json.find_first_not_of(" \t\r\n");
    if (first == std::string::npos) return json;
    bool is_array = (json[first] == '[');
    bool is_message = (json.find("\"channel_id\"") != std::string::npos &&
                       json.find("\"author\"") != std::string::npos &&
                       json.find("\"content\"") != std::string::npos);
    if (!is_array && !is_message) return json;

    std::string self_id;
    {
        std::lock_guard<std::mutex> lk(g_mutex);
        auto it = g_self_id.find("zstd-stream");
        if (it != g_self_id.end()) self_id = it->second;
    }

    std::string result;
    result.reserve(json.size() + 256);
    size_t search = 0;
    long translated = 0;
    while (true) {
        size_t vs = 0, ve = 0;
        if (!find_json_string(json, "content", search, vs, ve)) break;
        result.append(json, search, vs - search);
        std::string raw = json.substr(vs, ve - vs);
        std::string content = json_unescape(raw);
        std::string replaced = raw;
        if (!content.empty() && content.size() >= 2) {
            // Find the author id nearest before this content (within same object).
            std::string author_id;
            size_t ab = json.rfind("\"author\"", vs);
            size_t obj_start = json.rfind('{', vs);
            if (ab != std::string::npos && obj_start != std::string::npos && ab > obj_start) {
                size_t avs = 0, ave = 0;
                if (find_json_string(json, "id", ab, avs, ave) && avs < vs) {
                    author_id = json_unescape(json.substr(avs, ave - avs));
                }
            }
            std::string t = call_translate(content, author_id, self_id);
            if (!t.empty() && t != content) {
                replaced = json_escape(t);
                ++translated;
            }
        }
        result += replaced;
        search = ve;
    }
    result.append(json, search, json.size() - search);
    if (translated > 0) {
        g_frames_translated += translated;
        LOGI("REST history translated %ld messages (json %zu -> %zu bytes)",
             translated, json.size(), result.size());
    }
    return result;
}

// Process one complete HTTP response held in buf[0..len]. Returns the new
// byte count to hand back to SSL_read's caller (or the original on any no-op).
int process_rest_response(void* buf, int len, int capacity) {
    if (buf == nullptr || len < 64 || g_in_translation.load()) return len;
    const char* s = static_cast<const char*>(buf);
    // Must be an HTTP response.
    if (!(s[0] == 'H' && s[1] == 'T' && s[2] == 'T' && s[3] == 'P')) return len;
    if (std::strstr(s, " 200 ") == nullptr) return len;
#if FLUXER_DIAG
    LOGI("REST candidate len=%d", len);
#endif
    // Locate header/body separator.
    const char* sep = nullptr;
    for (int i = 0; i + 3 < len; ++i) {
        if (s[i] == '\r' && s[i+1] == '\n' && s[i+2] == '\r' && s[i+3] == '\n') {
            sep = s + i + 4;
            break;
        }
    }
    if (sep == nullptr) return len;
    size_t header_len = static_cast<size_t>(sep - s);
    std::string header(s, header_len);
    // JSON content type only.
    if (header.find("application/json") == std::string::npos &&
        header.find("application/json;") == std::string::npos) return len;
    std::string body(sep, static_cast<size_t>(len) - header_len);

    // Decode chunked, then inflate the concatenated gzip stream(s).
    std::string gz = chunked_decode(body);
    if (gz.size() < 2 || static_cast<unsigned char>(gz[0]) != 0x1f ||
        static_cast<unsigned char>(gz[1]) != 0x8b) {
#if FLUXER_DIAG
        static std::atomic<long> s_nogz{0};
        if (s_nogz.fetch_add(1) < 8)
            LOGI("REST not-gzip gzsize=%zu first2=%02x%02x", gz.size(),
                 gz.size() > 0 ? (unsigned char)gz[0] : 0, gz.size() > 1 ? (unsigned char)gz[1] : 0);
#endif
        return len;  // not gzip
    }
    std::string plain;
    if (!gzip_inflate(gz, plain)) {
#if FLUXER_DIAG
        LOGW("REST inflate failed gzsize=%zu", gz.size());
#endif
        return len;
    }
    // History messages arrive either as a JSON array, or as individual message
    // objects (each gzip chunk holds one message). Require message-like keys.
    bool looks_msg = !plain.empty() &&
        (plain[0] == '[' ||
         (plain.find("\"channel_id\"") != std::string::npos &&
          plain.find("\"author\"") != std::string::npos)) &&
        plain.find("\"content\"") != std::string::npos;
    if (!looks_msg) {
#if FLUXER_DIAG
        static std::atomic<long> s_noarr{0};
        if (s_noarr.fetch_add(1) < 8)
            LOGI("REST not-array plainlen=%zu head=%.80s", plain.size(), plain.c_str());
#endif
        return len;
    }

    std::string translated = translate_message_array(plain);
    if (translated == plain) return len;

    // Rebuild: gzip -> chunked -> header + body.
    std::string new_gz;
    if (!gzip_deflate(translated, new_gz)) return len;
    std::string new_body = chunked_encode(new_gz);
    std::string new_resp = header + new_body;
    if (new_resp.size() > static_cast<size_t>(capacity)) {
        LOGW("REST translated response %zu > buffer %d, passing through",
             new_resp.size(), capacity);
        return len;
    }
    std::memcpy(buf, new_resp.data(), new_resp.size());
    return static_cast<int>(new_resp.size());
}

}  // namespace fluxer
