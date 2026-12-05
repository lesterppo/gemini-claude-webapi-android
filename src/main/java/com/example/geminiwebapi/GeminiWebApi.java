package com.example.geminiwebapi;

import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Gemini WebAPI client — cookie auth, no API key. Same protocol as Peter's
 * hermes-gem-cli (gemini-webapi): GET gemini.google.com/app with
 * __Secure-1PSID/__Secure-1PSIDTS cookies, extract SNlM0e/cfb2h/FdrFJe
 * tokens, POST StreamGenerate with the 81-slot inner request.
 * Chart images upload via content-push.googleapis.com (Push-ID header).
 * __Secure-1PSIDTS rotation via accounts.google.com/RotateCookies.
 */
public final class GeminiWebApi {
    private static final String UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36";
    private static final String BASE = "https://gemini.google.com";

    private GeminiWebApi() {}

    public static class Result {
        public String text = "";
        public String rotatedTs; // non-null when Google rotated __Secure-1PSIDTS
    }

    public static class Tokens {
        public String at, bl, sid, language, pushId;
    }

    // ---------- protocol (pure, unit-tested) ----------
    public static Tokens extractTokens(String html) {
        Tokens t = new Tokens();
        t.at = extractOne(html, "SNlM0e");
        t.bl = extractOne(html, "cfb2h");
        t.sid = extractOne(html, "FdrFJe");
        t.language = extractOne(html, "TuX5cc");
        t.pushId = extractOne(html, "qKIAYe");
        return t;
    }

    private static String extractOne(String html, String key) {
        Matcher m = Pattern.compile("\"" + Pattern.quote(key) + "\":\\s*\"(.*?)\"").matcher(html);
        return m.find() ? m.group(1) : null;
    }

    /** 81-slot StreamGenerate inner request, mirroring gemini-webapi _generate. */
    public static JSONArray buildStreamRequest(String prompt, String language,
                                               boolean temporary, boolean extendedThinking,
                                               JSONArray fileData) throws Exception {
        return buildStreamRequest(prompt, language, temporary, extendedThinking, fileData,
                UUID.randomUUID().toString().toUpperCase());
    }

    public static JSONArray buildStreamRequest(String prompt, String language,
                                               boolean temporary, boolean extendedThinking,
                                               JSONArray fileData, String uuid) throws Exception {
        JSONArray req = new JSONArray();
        for (int i = 0; i < 81; i++) req.put(JSONObject.NULL);
        JSONArray message = new JSONArray();
        message.put(prompt).put(0).put(JSONObject.NULL)
                .put(fileData != null ? fileData : JSONObject.NULL)
                .put(JSONObject.NULL).put(JSONObject.NULL).put(0);
        req.put(0, message);
        req.put(1, new JSONArray().put(language != null ? language : "en"));
        JSONArray metadata = new JSONArray();
        metadata.put("").put("").put("");
        for (int i = 0; i < 6; i++) metadata.put(JSONObject.NULL);
        metadata.put("");
        req.put(2, metadata);
        req.put(6, new JSONArray().put(1));
        req.put(7, 1);
        req.put(10, 1);
        req.put(11, 0);
        req.put(17, new JSONArray().put(new JSONArray().put(0)));
        req.put(18, 0);
        req.put(27, 1);
        req.put(30, new JSONArray().put(4));
        req.put(41, new JSONArray().put(1));
        if (temporary) req.put(45, 1);
        req.put(53, 0);
        req.put(59, uuid);
        req.put(61, new JSONArray());
        req.put(68, 1);
        req.put(79, 1); // model number: account default
        req.put(80, extendedThinking ? 2 : 1);
        return req;
    }

    /** Parse StreamGenerate body; returns last candidate text ("" if none). */
    public static String parseStreamResponse(String body) {
        String text = "";
        if (body == null) return text;
        for (String rawLine : body.split("\n")) {
            String line = rawLine.trim();
            if (line.startsWith(")]}'")) line = line.substring(4).trim();
            if (line.isEmpty()) continue;
            try {
                Object v = new org.json.JSONTokener(line).nextValue();
                String found = visitStream(v);
                if (!found.isEmpty()) text = found;
            } catch (Exception ignored) {}
        }
        return text;
    }

    private static String visitStream(Object v) {
        if (!(v instanceof JSONArray)) return "";
        JSONArray arr = (JSONArray) v;
        // frame shape: [?, ?, "<inner JSON string>", ...]
        if (arr.length() >= 3 && arr.opt(2) instanceof String) {
            try {
                Object inner = new org.json.JSONTokener(arr.optString(2)).nextValue();
                return processInner(inner);
            } catch (Exception ignored) {}
        }
        // bare inner shape: [null, metadata, null, null, candidates, ...]
        if (arr.length() >= 5 && arr.opt(4) instanceof JSONArray && arr.opt(1) instanceof JSONArray) {
            return processInner(arr);
        }
        String text = "";
        for (int i = 0; i < arr.length(); i++) {
            String found = visitStream(arr.opt(i));
            if (!found.isEmpty()) text = found;
        }
        return text;
    }

    private static String processInner(Object v) {
        if (!(v instanceof JSONArray)) return "";
        JSONArray pj = (JSONArray) v;
        JSONArray cands = pj.optJSONArray(4);
        if (cands == null) return "";
        String text = "";
        for (int i = 0; i < cands.length(); i++) {
            JSONArray cand = cands.optJSONArray(i);
            if (cand == null) continue;
            JSONArray textArr = cand.optJSONArray(1);
            if (textArr != null && textArr.length() > 0) {
                String t = textArr.optString(0, "");
                if (!t.isEmpty()) text = t;
            }
        }
        return text;
    }

    // ---------- HTTP ----------
    private static String cookieHeader(String sid, String ts) {
        return cookieHeader(sid, ts, null);
    }

    /** Full WebView cookie jar wins: StreamGenerate needs more than SID/TS
     *  (SAPISID etc.); pair-only requests get HTTP 400. */
    private static String cookieHeader(String sid, String ts, String fullCookies) {
        if (fullCookies != null && fullCookies.contains("__Secure-1PSID=")) {
            String header = fullCookies;
            if (ts != null && !ts.trim().isEmpty()) {
                header = header.replaceAll("__Secure-1PSIDTS=[^;]*",
                        "__Secure-1PSIDTS=" + ts.trim());
                if (!header.contains("__Secure-1PSIDTS=")) {
                    header += "; __Secure-1PSIDTS=" + ts.trim();
                }
            }
            return header;
        }
        StringBuilder sb = new StringBuilder("__Secure-1PSID=").append(sid);
        if (ts != null && !ts.trim().isEmpty()) sb.append("; __Secure-1PSIDTS=").append(ts.trim());
        return sb.toString();
    }

    private static class Response {
        int status;
        String body = "";
        Map<String, List<String>> headers;
    }

    private static Response http(String method, String url, String cookie,
                                 String contentType, byte[] payload,
                                 Map<String, String> extraHeaders) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(180000);
        conn.setRequestMethod(method);
        conn.setRequestProperty("User-Agent", UA);
        if (cookie != null) conn.setRequestProperty("Cookie", cookie);
        if (contentType != null) conn.setRequestProperty("Content-Type", contentType);
        if (extraHeaders != null) {
            for (Map.Entry<String, String> e : extraHeaders.entrySet()) {
                conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (payload != null) {
            conn.setDoOutput(true);
            try (OutputStream out = conn.getOutputStream()) { out.write(payload); }
        }
        Response r = new Response();
        r.status = conn.getResponseCode();
        r.headers = conn.getHeaderFields();
        InputStream in = r.status >= 400 ? conn.getErrorStream() : conn.getInputStream();
        if (in != null) {
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line).append('\n');
            }
            r.body = sb.toString();
        }
        conn.disconnect();
        return r;
    }

    /** Rotate/mint __Secure-1PSIDTS; returns new value or null. Best-effort.
     *  Attempted even with empty TS — RotateCookies can mint one from SID. */
    public static String rotateTs(String sid, String ts) {
        return rotateTs(sid, ts, null);
    }

    public static String rotateTs(String sid, String ts, String fullCookies) {
        try {
            Map<String, String> rotateHeaders = new java.util.HashMap<>();
            rotateHeaders.put("Origin", "https://accounts.google.com");
            Response r = http("POST", "https://accounts.google.com/RotateCookies",
                    cookieHeader(sid, ts, fullCookies), "application/json",
                    "[000,\"-0000000000000000000\"]".getBytes(StandardCharsets.UTF_8),
                    rotateHeaders);
            List<String> setCookies = r.headers != null ? r.headers.get("Set-Cookie") : null;
            if (setCookies != null) {
                for (String sc : setCookies) {
                    if (sc.startsWith("__Secure-1PSIDTS=")) {
                        String value = sc.substring("__Secure-1PSIDTS=".length());
                        int semi = value.indexOf(';');
                        if (semi >= 0) value = value.substring(0, semi);
                        if (!value.isEmpty() && !value.equals(ts.trim())) return value;
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static Tokens init(String sid, String ts, String fullCookies) throws Exception {
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Accept-Language", "en");
        Response r = http("GET", BASE + "/app", cookieHeader(sid, ts, fullCookies), null, null, headers);
        if (r.status < 200 || r.status >= 300) {
            throw new Exception("Gemini web session rejected (HTTP " + r.status
                    + ") — cookies expired? Re-copy __Secure-1PSID/__Secure-1PSIDTS.");
        }
        Tokens t = extractTokens(r.body);
        if (t.at == null) {
            throw new Exception("Gemini web session expired (no SNlM0e) — "
                    + "re-copy __Secure-1PSID/__Secure-1PSIDTS from gemini.google.com.");
        }
        return t;
    }

    /** Upload PNG bytes to content-push; returns uploaded URL. */
    private static String uploadPng(String sid, String ts, String fullCookies, Tokens tokens, byte[] png)
            throws Exception {
        String boundary = "----GeminiWebApi" + UUID.randomUUID().toString().replace("-", "");
        java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
        String head = "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"chart.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n";
        bos.write(head.getBytes(StandardCharsets.UTF_8));
        bos.write(png);
        bos.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Origin", BASE);
        headers.put("Referer", BASE + "/");
        headers.put("X-Tenant-Id", "bard-storage");
        headers.put("Push-ID", tokens.pushId != null ? tokens.pushId : "feeds/mcudyrk2a4khkz");
        Response r = http("POST", "https://content-push.googleapis.com/upload",
                cookieHeader(sid, ts, fullCookies), "multipart/form-data; boundary=" + boundary,
                bos.toByteArray(), headers);
        if (r.status < 200 || r.status >= 300 || r.body.trim().isEmpty()) {
            throw new Exception("Chart upload failed (HTTP " + r.status + ")");
        }
        return r.body.trim();
    }

    private static String generate(String sid, String ts, String fullCookies, Tokens tokens, String prompt,
                                   JSONArray fileData, boolean temporary,
                                   boolean extendedThinking) throws Exception {
        // Request-shape variants: gemini-webapi sends only the SID/TS pair;
        // some sessions need the full jar; SNlM0e may be dead (at="").
        String[][] variants = {
                {cookieHeader(sid, ts, null), tokens.at != null ? tokens.at : ""},
                {cookieHeader(sid, ts, fullCookies), tokens.at != null ? tokens.at : ""},
                {cookieHeader(sid, ts, null), ""},
                {cookieHeader(sid, ts, fullCookies), ""},
        };
        Exception lastError = null;
        java.util.Set<String> tried = new java.util.HashSet<>();
        for (String[] variant : variants) {
            String key = variant[0].length() + "|" + variant[1];
            if (!tried.add(key)) continue;
            try {
                String text = generateOnce(variant[0], variant[1], tokens, prompt,
                        fileData, temporary, extendedThinking);
                if (!text.isEmpty()) return text;
            } catch (Exception e) {
                lastError = e;
            }
        }
        if (lastError != null) throw lastError;
        return "";
    }

    private static String generateOnce(String cookie, String at, Tokens tokens, String prompt,
                                       JSONArray fileData, boolean temporary,
                                       boolean extendedThinking) throws Exception {
        String uuid = UUID.randomUUID().toString().toUpperCase();
        JSONArray inner = buildStreamRequest(prompt, tokens.language,
                temporary, extendedThinking, fileData, uuid);
        JSONArray outer = new JSONArray();
        outer.put(JSONObject.NULL).put(inner.toString());
        String lang = tokens.language != null ? tokens.language : "en";
        StringBuilder url = new StringBuilder(BASE)
                .append("/_/BardChatUi/data/assistant.lamda.BardFrontendService/StreamGenerate")
                .append("?hl=").append(URLEncoder.encode(lang, "UTF-8"))
                .append("&_reqid=").append(100000 + (int) (Math.random() * 900000))
                .append("&rt=c");
        if (tokens.bl != null) url.append("&bl=").append(URLEncoder.encode(tokens.bl, "UTF-8"));
        if (tokens.sid != null) url.append("&f.sid=").append(URLEncoder.encode(tokens.sid, "UTF-8"));
        String form = "at=" + URLEncoder.encode(at, "UTF-8")
                + "&f.req=" + URLEncoder.encode(outer.toString(), "UTF-8");
        Map<String, String> headers = new java.util.HashMap<>();
        headers.put("Origin", BASE);
        headers.put("Referer", BASE + "/");
        headers.put("X-Same-Domain", "1");
        // Must carry the same UUID as inner slot 59 (gemini-webapi).
        headers.put("x-goog-ext-525005358-jspb", "[\"" + uuid + "\",1]");
        Response r = http("POST", url.toString(), cookie,
                "application/x-www-form-urlencoded;charset=UTF-8",
                form.getBytes(StandardCharsets.UTF_8), headers);
        if (r.status < 200 || r.status >= 300) {
            String snippet = r.body.replaceAll("\\s+", " ").trim();
            if (snippet.length() > 220) snippet = snippet.substring(0, 220);
            throw new Exception("Gemini web generate failed (HTTP " + r.status + ")"
                    + (r.status == 401 || r.status == 403
                            ? " — session expired, sign in again." : "")
                    + (snippet.isEmpty() ? "" : " · " + snippet));
        }
        return parseStreamResponse(r.body);
    }

    /**
     * One-shot chat. pngBase64 (nullable) is uploaded and attached for vision.
     * Temporary chat first (doesn't pollute Gemini history); retries as a
     * normal chat if temporary returns nothing.
     */
    public static Result chat(String sid, String ts, String prompt, String pngBase64,
                              boolean extendedThinking) throws Exception {
        return chat(sid, ts, null, prompt, pngBase64, extendedThinking);
    }

    public static Result chat(String sid, String ts, String fullCookies, String prompt,
                              String pngBase64, boolean extendedThinking) throws Exception {
        if (sid == null || sid.trim().isEmpty()) {
            throw new Exception("No Gemini web cookies saved (⚙ settings).");
        }
        sid = sid.trim();
        ts = ts != null ? ts.trim() : "";
        Result result = new Result();
        String rotated = rotateTs(sid, ts, fullCookies);
        if (rotated != null) {
            ts = rotated;
            result.rotatedTs = rotated;
        }
        Tokens tokens = init(sid, ts, fullCookies);
        JSONArray fileData = null;
        if (pngBase64 != null && !pngBase64.isEmpty()) {
            byte[] png = Base64.decode(pngBase64, Base64.DEFAULT);
            String uploaded = uploadPng(sid, ts, fullCookies, tokens, png);
            JSONArray fileEntry = new JSONArray();
            fileEntry.put(new JSONArray().put(uploaded)).put("chart.png");
            fileData = new JSONArray().put(fileEntry);
        }
        String text = generate(sid, ts, fullCookies, tokens, prompt, fileData, true, extendedThinking);
        if (text.isEmpty()) {
            text = generate(sid, ts, fullCookies, tokens, prompt, fileData, false, extendedThinking);
        }
        if (text.isEmpty()) {
            throw new Exception("Gemini web returned an empty response "
                    + "(session may be rate-limited or expired).");
        }
        result.text = text;
        return result;
    }

    /** Validate cookies without generating. Returns rotated TS or null. */
    public static String testConnection(String sid, String ts) throws Exception {
        return testConnection(sid, ts, null);
    }

    public static String testConnection(String sid, String ts, String fullCookies)
            throws Exception {
        if (sid == null || sid.trim().isEmpty()) throw new Exception("No __Secure-1PSID saved.");
        ts = ts != null ? ts.trim() : "";
        String rotated = rotateTs(sid.trim(), ts, fullCookies);
        init(sid.trim(), rotated != null ? rotated : ts, fullCookies);
        return rotated;
    }
}
