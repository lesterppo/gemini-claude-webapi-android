package com.example.geminiwebapi;

import android.content.Context;
import android.graphics.Bitmap;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * StreamGenerate executed inside the signed-in WebView via JS fetch.
 * Raw HttpURLConnection requests get HTTP 400 (["e",4,...,138]) —
 * Google fingerprints the non-browser TLS/header shape. Inside the
 * WebView the request carries the real browser session, cookies and
 * headers, exactly like gemini.google.com itself.
 */
public final class GeminiWebTransport {
    private GeminiWebTransport() {}

    private static final String DESKTOP_UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36";

    public static class Bridge {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int status;
        volatile String body = "";
        volatile String error = "";
        volatile String stage = "starting";

        @JavascriptInterface
        public void onStage(String stage) {
            this.stage = stage != null ? stage : "";
        }

        @JavascriptInterface
        public void onResult(int status, String body) {
            this.status = status;
            this.body = body != null ? body : "";
            latch.countDown();
        }

        @JavascriptInterface
        public void onError(String error) {
            this.error = error != null ? error : "unknown JS error";
            latch.countDown();
        }
    }

    private static class TransportClient extends WebViewClient {
        private final WebView web;
        private final String js;
        private final Bridge bridge;
        private boolean started;

        TransportClient(WebView web, String js, Bridge bridge) {
            this.web = web;
            this.js = js;
            this.bridge = bridge;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (started) return;
            if (url != null && url.contains("accounts.google.com")) {
                bridge.onError("WebView session signed out — sign in again in ⚙ settings.");
                return;
            }
            if (url != null && url.contains("gemini.google.com")) {
                started = true;
                // Let the app shell settle (tokens rotate in page JS).
                view.postDelayed(() -> web.evaluateJavascript(js, null), 1200);
            }
        }
    }

    /**
     * Generate via WebView fetch. Returns response text (parsed).
     * Throws with Google's snippet on HTTP error.
     */
    public static String generate(Context context, String prompt, String pngBase64,
                                  boolean extendedThinking) throws Exception {
        String[] cookies = GeminiLoginDialog.currentCookies();
        if (cookies == null) {
            throw new Exception("No signed-in Gemini session in WebView — sign in in ⚙ settings.");
        }
        String uuid = UUID.randomUUID().toString().toUpperCase();
        // Inner request built here; file slot filled in JS after upload.
        JSONArray inner = GeminiWebApi.buildStreamRequest(prompt, "en",
                true, extendedThinking, null, uuid);
        String js = buildJs(inner.toString(), uuid, pngBase64);

        Bridge bridge = new Bridge();
        Handler main = new Handler(Looper.getMainLooper());
        WebView[] holder = new WebView[1];
        main.post(() -> {
            WebView web = new WebView(context);
            holder[0] = web;
            // Unattached WebViews throttle JS timers/network and hang.
            // Attach invisibly (2x2, alpha 0) to the activity window.
            if (context instanceof android.app.Activity) {
                android.view.ViewGroup decor = (android.view.ViewGroup)
                        ((android.app.Activity) context).getWindow().getDecorView();
                android.widget.FrameLayout.LayoutParams lp =
                        new android.widget.FrameLayout.LayoutParams(2, 2);
                web.setAlpha(0f);
                decor.addView(web, lp);
            }
            WebSettings settings = web.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setUserAgentString(DESKTOP_UA);
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(web, true);
            web.addJavascriptInterface(bridge, "AndroidBridge");
            web.setWebViewClient(new TransportClient(web, js, bridge));
            web.loadUrl("https://gemini.google.com/app");
        });
        boolean done = bridge.latch.await(110, TimeUnit.SECONDS);
        main.post(() -> {
            if (holder[0] != null) {
                holder[0].stopLoading();
                if (holder[0].getParent() instanceof android.view.ViewGroup) {
                    ((android.view.ViewGroup) holder[0].getParent()).removeView(holder[0]);
                }
                holder[0].destroy();
            }
        });
        if (!done) throw new Exception("Gemini web generate timed out at stage: "
                + bridge.stage);
        if (!bridge.error.isEmpty()) {
            throw new Exception("Gemini web generate failed: " + bridge.error);
        }
        if (bridge.status < 200 || bridge.status >= 300) {
            String snippet = bridge.body.replaceAll("\\s+", " ").trim();
            if (snippet.length() > 220) snippet = snippet.substring(0, 220);
            throw new Exception("Gemini web generate failed (HTTP " + bridge.status
                    + ", WebView transport) · " + snippet);
        }
        String text = GeminiWebApi.parseStreamResponse(bridge.body);
        if (text.isEmpty()) {
            String snippet = bridge.body.replaceAll("\\s+", " ").trim();
            if (snippet.length() > 220) snippet = snippet.substring(0, 220);
            throw new Exception("Gemini web returned no text · " + snippet);
        }
        return text;
    }

    private static String buildJs(String innerJson, String uuid, String pngBase64) {
        String pngLiteral = pngBase64 != null && !pngBase64.isEmpty()
                ? JSONObject.quote(pngBase64) : "null";
        return "(async () => {"
                + "try {"
                + "  AndroidBridge.onStage('page loaded, extracting tokens');"
                + "  const html = document.documentElement.outerHTML;"
                + "  const pick = k => { const m = html.match(new RegExp('\"' + k + '\":\\\\s*\"(.*?)\"'));"
                + "    return m ? m[1] : null; };"
                + "  const at = pick('SNlM0e') || '';"
                + "  const bl = pick('cfb2h');"
                + "  const fsid = pick('FdrFJe');"
                + "  const lang = pick('TuX5cc') || 'en';"
                + "  const pushId = pick('qKIAYe') || 'feeds/mcudyrk2a4khkz';"
                + "  const inner = " + innerJson + ";"
                + "  inner[1] = [lang];"
                + "  const pngB64 = " + pngLiteral + ";"
                + "  if (pngB64) {"
                + "    const bin = atob(pngB64);"
                + "    const bytes = new Uint8Array(bin.length);"
                + "    for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);"
                + "    const fd = new FormData();"
                + "    fd.append('file', new Blob([bytes], {type: 'image/png'}), 'chart.png');"
                + "    const up = await fetch('https://content-push.googleapis.com/upload', {"
                + "      method: 'POST', credentials: 'include', body: fd,"
                + "      headers: {'X-Tenant-Id': 'bard-storage', 'Push-ID': pushId}});"
                + "    if (!up.ok) throw new Error('chart upload HTTP ' + up.status);"
                + "    const uploaded = (await up.text()).trim();"
                + "    inner[0][3] = [[[uploaded], 'chart.png']];"
                + "  }"
                + "  const form = new URLSearchParams();"
                + "  form.set('at', at);"
                + "  form.set('f.req', JSON.stringify([null, JSON.stringify(inner)]));"
                + "  let url = '/_/BardChatUi/data/assistant.lamda.BardFrontendService/StreamGenerate'"
                + "    + '?hl=' + encodeURIComponent(lang)"
                + "    + '&_reqid=' + (100000 + Math.floor(Math.random() * 900000)) + '&rt=c';"
                + "  if (bl) url += '&bl=' + encodeURIComponent(bl);"
                + "  if (fsid) url += '&f.sid=' + encodeURIComponent(fsid);"
                + "  AndroidBridge.onStage('sending StreamGenerate');"
                + "  const ctrl = new AbortController();"
                + "  const timer = setTimeout(() => ctrl.abort(), 75000);"
                + "  const r = await fetch(url, {method: 'POST', credentials: 'include',"
                + "    signal: ctrl.signal,"
                + "    headers: {'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8',"
                + "      'x-goog-ext-525005358-jspb': JSON.stringify(['" + uuid + "', 1])},"
                + "    body: form});"
                + "  AndroidBridge.onStage('streaming response HTTP ' + r.status);"
                + "  let text = '';"
                + "  try {"
                + "    const reader = r.body.getReader();"
                + "    const decoder = new TextDecoder();"
                + "    while (true) {"
                + "      const chunk = await reader.read();"
                + "      if (chunk.done) break;"
                + "      text += decoder.decode(chunk.value, {stream: true});"
                + "      AndroidBridge.onStage('received ' + text.length + ' chars');"
                + "    }"
                + "  } catch (readErr) {"
                + "    if (!text) throw readErr;"
                + "  } finally { clearTimeout(timer); }"
                + "  AndroidBridge.onResult(r.status, text);"
                + "} catch (e) { AndroidBridge.onError(String(e)); }"
                + "})();";
    }
}
