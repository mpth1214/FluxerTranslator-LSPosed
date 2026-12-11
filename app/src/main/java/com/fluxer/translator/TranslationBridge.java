package com.fluxer.translator;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/**
 * Called directly from native code (on the hooked process's I/O thread).
 *
 * Keep this method:
 *   1. exception-safe   - never crash the host app
 *   2. cached           - the same message is never translated twice
 *   3. time-bounded     - a slow network must not stall chat for long
 */
public final class TranslationBridge {

    private static final String TAG = "FluxerTrans";
    private static final int CONNECT_TIMEOUT_MS = 1200;
    private static final int READ_TIMEOUT_MS = 1800;
    private static final int MAX_CACHE = 400;

    private static final LinkedHashMap<String, String> CACHE =
            new LinkedHashMap<String, String>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, String> eldest) {
                    return size() > MAX_CACHE;
                }
            };

    // The zstd hook runs on Flutter's UI thread, where HttpURLConnection throws
    // NetworkOnMainThreadException. Run blocking network I/O on a dedicated
    // background thread and wait synchronously to preserve the native ABI.
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "FluxerTrans-IO");
            t.setDaemon(true);
            return t;
        }
    });

    // MyMemory's free tier rate-limits bursty traffic with HTTP 429. All
    // requests are serialized on IO, so a simple minimum interval here keeps
    // us under the limit without a rate-limit response in the first place.
    private static final long MIN_REQUEST_INTERVAL_MS = 250;
    private static long sLastRequestMs = 0L;
    // When the free translation quota is exhausted (HTTP 429) we stop making
    // requests for a while and silently return the original text, instead of
    // hammering the endpoint and flooding logcat. Re-probes once per cooldown.
    private static final long RATE_LIMIT_COOLDOWN_MS = 60_000;
    private static volatile long sCooldownUntilMs = 0L;

    /** Serialized on IO; spaces requests out to avoid MyMemory 429. */
    private static void throttle() {
        long wait = MIN_REQUEST_INTERVAL_MS - (System.currentTimeMillis() - sLastRequestMs);
        if (wait > 0) {
            try {
                Thread.sleep(wait);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        sLastRequestMs = System.currentTimeMillis();
    }

    private TranslationBridge() {}

    /**
     * @param text     plain text extracted from the gateway JSON
     * @param authorId snowflake of the message author (may be empty)
     * @param selfId   snowflake of the logged-in user (may be empty)
     * @return translated text, or the original text when translation is skipped/failed
     */
    public static String translate(String text, String authorId, String selfId) {
        if (text == null || text.isEmpty()) return text;
        try {
            if (!Config.enabled()) return text;
            if (text.length() < Config.minLen()) return text;

            if (!Config.translateOwn()
                    && authorId != null && !authorId.isEmpty()
                    && selfId != null && !selfId.isEmpty()
                    && authorId.equals(selfId)) {
                return text;
            }

            String lang = Config.targetLang();
            if (isAlreadyTargetLanguage(text, lang)) return text;

            String key = lang + "\u0000" + text;
            synchronized (CACHE) {
                String hit = CACHE.get(key);
                if (hit != null) return hit;
            }

            String result = requestOffMain(text, lang);
            if (result == null || result.isEmpty() || result.equals(text)) {
                return text;
            }

            if (Config.showOriginal()) {
                result = result + "\n〔原文〕" + text;
            }

            synchronized (CACHE) {
                CACHE.put(key, result);
            }
            return result;
        } catch (Throwable t) {
            Log.w(TAG, "translate failed: " + t);
            return text;
        }
    }

    private static boolean isAlreadyTargetLanguage(String s, String lang) {
        if (lang == null) return false;
        if (!lang.toLowerCase().startsWith("zh")) return false;
        int cjk = 0;
        int letters = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 0x4E00 && c <= 0x9FFF) cjk++;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) letters++;
        }
        // Mostly Chinese and almost no latin letters -> don't waste a request.
        return cjk >= 3 && cjk > letters * 2;
    }

    private static String request(String text, String lang) throws Exception {
        throttle();
        String engine = Config.engine();

        // Index-Translate (Bilibili's free, no-key AI translation API) is the
        // most reliable engine on CN networks. It is the default and the final
        // fallback for every other engine.
        if ("index-translate".equals(engine)) {
            String r = viaIndexTranslate(text, lang);
            if (r != null && !r.isEmpty()) return r;
            return viaMyMemory(text, lang);
        }
        if ("custom".equals(engine)) {
            String r = viaCustom(text, lang);
            if (r != null && !r.isEmpty()) return r;
            r = viaIndexTranslate(text, lang);   // custom failed -> free fallback
            if (r != null && !r.isEmpty()) return r;
            return viaMyMemory(text, lang);
        }
        if ("mymemory".equals(engine)) {
            String r = viaMyMemory(text, lang);
            if (r != null && !r.isEmpty()) return r;
            // Quota exhausted or unreachable -> fall back to the free AI engine.
            return viaIndexTranslate(text, lang);
        }
        // google: unreachable on many CN networks; try, then fall back.
        try {
            String r = viaGoogle(text, lang);
            if (r != null && !r.isEmpty()) return r;
        } catch (Throwable ignored) {
            Log.d(TAG, "google engine failed, falling back");
        }
        String r = viaIndexTranslate(text, lang);
        if (r != null && !r.isEmpty()) return r;
        return viaMyMemory(text, lang);
    }

    /** Run the blocking HTTP request off the calling (UI) thread, but wait for it. */
    private static String requestOffMain(final String text, final String lang) throws Exception {
        Future<String> future = IO.submit(new Callable<String>() {
            @Override
            public String call() throws Exception {
                return request(text, lang);
            }
        });
        try {
            // Must cover the slowest engine (index-translate read timeout = 6s).
            return future.get(7500, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            future.cancel(true);
            Log.w(TAG, "translation request timeout/interrupted: " + e);
            return null;
        }
    }

    private static String viaGoogle(String text, String lang) throws Exception {
        String url = "https://translate.googleapis.com/translate_a/single"
                + "?client=gtx&sl=auto&tl=" + encode(lang)
                + "&dt=t&q=" + encode(text);
        String body = httpGet(url);
        if (body == null || body.isEmpty()) return null;
        JSONArray outer = new JSONArray(body);
        JSONArray segs = outer.getJSONArray(0);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < segs.length(); i++) {
            JSONArray seg = segs.getJSONArray(i);
            if (seg.length() > 0 && !seg.isNull(0)) sb.append(seg.getString(0));
        }
        return sb.toString();
    }

    private static String viaMyMemory(String text, String lang) throws Exception {
        // If this engine is in quota cooldown, skip it immediately so the
        // fallback chain can use Index-Translate without wasting a request.
        if (System.currentTimeMillis() < sCooldownUntilMs) return null;
        String pair = "en|" + lang;
        String url = "https://api.mymemory.translated.net/get?q=" + encode(text)
                + "&langpair=" + encode(pair);
        String body = httpGet(url);
        if (body == null || body.isEmpty()) return null;
        JSONObject root = new JSONObject(body);
        JSONObject data = root.optJSONObject("responseData");
        if (data == null) return null;
        String out = data.optString("translatedText", "");
        // MyMemory may return HTTP 200 with a quota warning in this field.
        if (out.toUpperCase().contains("MYMEMORY WARNING")
                || root.optBoolean("quotaFinished", false)) {
            sCooldownUntilMs = System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS;
            Log.w(TAG, "translation quota exhausted (warning); cooling down");
            return null;
        }
        if (out.isEmpty()) return null;
        return out;
    }

    private static String viaCustom(String text, String lang) throws Exception {
        String tpl = Config.customEndpoint();
        if (tpl == null || tpl.isEmpty()) return null;
        String url = tpl.replace("{q}", encode(text))
                .replace("{sl}", "auto")
                .replace("{tl}", encode(lang));
        String body = httpGet(url);
        if (body == null || body.isEmpty()) return null;
        body = body.trim();
        if (body.startsWith("{")) {
            JSONObject o = new JSONObject(body);
            if (o.has("translatedText")) return o.getString("translatedText");
            if (o.has("data")) return o.getString("data");
            if (o.has("result")) return o.getString("result");
        }
        return body;
    }

    /**
     * Bilibili's free public translation API (OpenAI-compatible, no key,
     * reachable on CN networks). POSTs a chat/completions request asking the
     * model to output the translation only, then extracts the message content.
     */
    private static String viaIndexTranslate(String text, String lang) throws Exception {
        String targetName = langName(lang);
        String system = "You are a translation engine. Translate the user's message into "
                + targetName + ". Output ONLY the translation, no explanation, no quotes, "
                + "no notes. Preserve line breaks and formatting.";
        JSONObject sysMsg = new JSONObject();
        sysMsg.put("role", "system");
        sysMsg.put("content", system);
        JSONObject userMsg = new JSONObject();
        userMsg.put("role", "user");
        userMsg.put("content", text);
        JSONArray messages = new JSONArray();
        messages.put(sysMsg);
        messages.put(userMsg);
        JSONObject payload = new JSONObject();
        payload.put("model", "Index-Translate-35B-A3B");
        payload.put("messages", messages);
        payload.put("temperature", 0);
        payload.put("enable_thinking", false);

        String body = httpPost("https://index-translate.bilibili.com/v1/chat/completions",
                payload.toString());
        if (body == null || body.isEmpty()) return null;
        JSONObject root = new JSONObject(body);
        JSONArray choices = root.optJSONArray("choices");
        if (choices == null || choices.length() == 0) return null;
        JSONObject first = choices.optJSONObject(0);
        if (first == null) return null;
        JSONObject msg = first.optJSONObject("message");
        if (msg == null) return null;
        String out = msg.optString("content", "");
        if (out.isEmpty()) return null;
        // Some models wrap the answer in quotes despite instructions; strip them.
        out = out.trim();
        if (out.length() >= 2 && ((out.startsWith("\"") && out.endsWith("\""))
                || (out.startsWith("「") && out.endsWith("」")))) {
            out = out.substring(1, out.length() - 1).trim();
        }
        return out;
    }

    /** Map a locale code to a human-readable language name for the system prompt. */
    private static String langName(String lang) {
        if (lang == null || lang.isEmpty()) return "Simplified Chinese";
        String l = lang.toLowerCase();
        if (l.startsWith("zh")) {
            if (l.contains("tw") || l.contains("hk") || l.contains("mo")) return "Traditional Chinese";
            return "Simplified Chinese";
        }
        if (l.startsWith("en")) return "English";
        if (l.startsWith("ja")) return "Japanese";
        if (l.startsWith("ko")) return "Korean";
        if (l.startsWith("es")) return "Spanish";
        if (l.startsWith("fr")) return "French";
        if (l.startsWith("de")) return "German";
        if (l.startsWith("ru")) return "Russian";
        return lang;
    }

    private static String httpPost(String url, String jsonBody) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("POST");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        // AI translation is slower than a dictionary lookup; allow more time.
        conn.setReadTimeout(6000);
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
        conn.setRequestProperty("Authorization", "Bearer index");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) FluxerTranslator/1.0");
        try {
            byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
            conn.getOutputStream().write(bytes);
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                Log.w(TAG, "index-translate HTTP " + code);
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[2048];
                int n;
                while ((n = r.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 1_000_000) break;
                }
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    private static String encode(String s) throws Exception {
        return URLEncoder.encode(s, StandardCharsets.UTF_8.name());
    }

    private static String httpGet(String url) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setDoInput(true);
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android) FluxerTranslator/1.0");
        try {
            int code = conn.getResponseCode();
            if (code < 200 || code >= 300) {
                if (code == 429) {
                    // Free daily quota exhausted; open a cooldown window.
                    sCooldownUntilMs = System.currentTimeMillis() + RATE_LIMIT_COOLDOWN_MS;
                    Log.w(TAG, "translation quota exhausted (429); cooling down "
                            + (RATE_LIMIT_COOLDOWN_MS / 1000) + "s");
                } else {
                    Log.w(TAG, "translation HTTP " + code);
                }
                return null;
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                char[] buf = new char[2048];
                int n;
                while ((n = r.read(buf)) != -1) {
                    sb.append(buf, 0, n);
                    if (sb.length() > 1_000_000) break;
                }
            }
            return sb.toString();
        } finally {
            conn.disconnect();
        }
    }

    /**
     * Batch mode: return ONLY the translated text, without appending the
     * 〔原文〕 suffix. The batch writer appends that suffix itself when it
     * rewrites the SQLite content column. Ignores the per-message skip rules
     * (minLen / translateOwn) because batch translation is an explicit action.
     *
     * @return pure translation, or null when unavailable / unchanged.
     */
    public static String translatePlain(String text) {
        if (text == null || text.isEmpty()) return null;
        String lang = Config.targetLang();
        String key = "plain\u0000" + lang + "\u0000" + text;
        synchronized (CACHE) {
            String hit = CACHE.get(key);
            if (hit != null) return hit;
        }
        String result;
        try {
            result = requestOffMain(text, lang);
        } catch (Throwable t) {
            return null;
        }
        if (result == null || result.isEmpty() || result.equals(text)) return null;
        synchronized (CACHE) {
            CACHE.put(key, result);
        }
        return result;
    }

    /** Diagnostic used by the native layer / tests. */
    public static String selfTest(String text) {
        return translate(text, "", "");
    }
}
