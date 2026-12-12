package com.example.claudewebapi;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.TimeZone;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Claude completion executed inside the signed-in WebView via JS fetch.
 * Raw HTTP requests get 403 from Cloudflare TLS fingerprinting, and
 * sessionKey alone (without cf_clearance/__cf_bm/device cookies) also
 * gets 403. Inside the WebView the request carries the real browser
 * session, cookies and TLS shape, exactly like claude.ai itself.
 *
 * Flow (all in-page): GET /api/organizations -> org UUID; discover a
 * current model slug from the conversation list unless one is set;
 * POST create temporary conversation; optional chart PNG upload via
 * wiggle/upload-file (best-effort); POST completion, stream SSE back.
 *
 * Claude has no guest mode: without a signed-in session this throws a
 * clear "sign in first" error. Nothing here logs in by itself.
 */
public final class ClaudeWebTransport {
    private ClaudeWebTransport() {}

    // Same UA as the login dialog default: cf_clearance is bound to the
    // browser fingerprint that earned it, so keep transport consistent.
    private static final String LOGIN_UA =
            "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36";

    public static class Bridge {
        final CountDownLatch latch = new CountDownLatch(1);
        volatile int status;
        volatile String body = "";
        volatile String error = "";
        volatile String stage = "starting";
        volatile int partialStatus;
        volatile String partialBody = "";
        volatile boolean timedOut;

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

        /** Incremental SSE body, so a timeout can salvage partial text. */
        @JavascriptInterface
        public void onPartial(int status, String body) {
            this.partialStatus = status;
            if (body != null && body.length() > partialBody.length()) {
                this.partialBody = body;
            }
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
            if (started || url == null || !url.contains("claude.ai")) return;
            if (url.contains("claude.ai/login")
                    && ClaudeLoginDialog.currentSessionKey() == null) {
                bridge.onError("No signed-in Claude session — Claude has no guest "
                        + "mode. Tap Sign in & extract first (note: Claude is not "
                        + "officially supported in Hong Kong).");
                return;
            }
            started = true;
            // Let the app shell settle before fetching.
            view.postDelayed(() -> web.evaluateJavascript(js, null), 2500);
        }
    }

    private static Bridge runInWebView(Context context, String js, int timeoutSec)
            throws Exception {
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
            settings.setUserAgentString(LOGIN_UA);
            CookieManager cm = CookieManager.getInstance();
            cm.setAcceptCookie(true);
            cm.setAcceptThirdPartyCookies(web, true);
            web.addJavascriptInterface(bridge, "AndroidBridge");
            web.setWebViewClient(new TransportClient(web, js, bridge));
            web.loadUrl("https://claude.ai/new");
        });
        boolean done = bridge.latch.await(timeoutSec, TimeUnit.SECONDS);
        main.post(() -> {
            if (holder[0] != null) {
                holder[0].stopLoading();
                if (holder[0].getParent() instanceof android.view.ViewGroup) {
                    ((android.view.ViewGroup) holder[0].getParent()).removeView(holder[0]);
                }
                holder[0].destroy();
            }
        });
        if (!done) {
            // Salvage whatever SSE arrived instead of discarding it:
            // AbortController does not reliably interrupt reader.read()
            // in WebView, so the JS side may never call onResult.
            if (!bridge.partialBody.isEmpty()) {
                bridge.timedOut = true;
                bridge.status = bridge.partialStatus;
                bridge.body = bridge.partialBody;
                return bridge;
            }
            throw new Exception("Claude web request timed out at stage: "
                    + bridge.stage);
        }
        if (!bridge.error.isEmpty()) throw new Exception(bridge.error
                + " (stage: " + bridge.stage + ")");
        return bridge;
    }

    private static String snippet(String body) {
        String s = body == null ? "" : body.replaceAll("\\s+", " ").trim();
        return s.length() > 220 ? s.substring(0, 220) : s;
    }

    /**
     * Generate via WebView fetch. model may be empty (= discover a
     * current slug at runtime). pngBase64 may be null.
     */
    public static String generate(Context context, String prompt, String pngBase64,
                                  String model) throws Exception {
        // Attempt ladder, each with a fresh transport WebView:
        // 1) with chart (if any)  2) text-only (chart shape unverified)
        // 3) text-only again if the page landed on an opaque-origin
        //    error document (SecurityError / org fetch Failed to fetch,
        //    live 2026-12-11) — a fresh WebView usually lands cleanly,
        //    as follow-up chat proves.
        Exception last = null;
        boolean[] withChart = pngBase64 != null && !pngBase64.isEmpty()
                ? new boolean[]{true, false, false}
                : new boolean[]{false, false};
        for (int i = 0; i < withChart.length; i++) {
            try {
                return generateOnce(context, prompt,
                        withChart[i] ? pngBase64 : null, model);
            } catch (Exception e) {
                last = e;
                String m = e.getMessage() == null ? "" : e.getMessage();
                if (m.contains("No signed-in")) throw e;
                boolean pageRace = m.contains("SecurityError")
                        || m.contains("not on claude.ai")
                        || m.contains("resolving organization");
                if (i == 0 && withChart.length == 3) continue; // text-only next
                if (!pageRace) break;
                try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
            }
        }
        throw new Exception(last.getMessage()
                + " | prompt " + prompt.length() + " chars");
    }

    private static String generateOnce(Context context, String prompt, String pngBase64,
                                       String model) throws Exception {
        if (ClaudeLoginDialog.currentSessionKey() == null) {
            throw new Exception("No signed-in Claude session — Claude has no guest "
                    + "mode. Tap Sign in & extract first (note: Claude is not "
                    + "officially supported in Hong Kong).");
        }
        String convUuid = UUID.randomUUID().toString();
        String timezone = TimeZone.getDefault().getID();
        String js = buildGenerateJs(prompt, pngBase64, model, convUuid, timezone);
        Bridge bridge = runInWebView(context, js, 270);
        if (bridge.status < 200 || bridge.status >= 300) {
            String err = ClaudeWebApi.parseError(bridge.body);
            throw new Exception("Claude web generate failed (HTTP " + bridge.status
                    + ", WebView transport)"
                    + (err.isEmpty() ? " · " + snippet(bridge.body) : " · " + err));
        }
        String text = ClaudeWebApi.parseSse(bridge.body);
        if (text.trim().isEmpty()) {
            String err = ClaudeWebApi.parseError(bridge.body);
            throw new Exception("Claude web returned no text"
                    + (bridge.timedOut ? " (timed out at stage: " + bridge.stage + ")" : "")
                    + " · SSE " + bridge.body.length() + " chars ["
                    + ClaudeWebApi.summarizeSse(bridge.body) + "]"
                    + (err.isEmpty() ? "" : " · " + err));
        }
        return text;
    }

    /**
     * Session check without generating: GET /api/organizations inside
     * the WebView. Returns the number of organizations visible.
     * Throws a clear error when signed out. Never logs org data.
     */
    public static int testConnection(Context context) throws Exception {
        if (ClaudeLoginDialog.currentSessionKey() == null) {
            throw new Exception("No Claude session in WebView — sign in first "
                    + "(Claude has no guest mode).");
        }
        String js = "(async () => { try {"
                + "  AndroidBridge.onStage('checking Claude session');"
                + "  const r = await fetch('/api/organizations', {credentials: 'include',"
                + "    headers: {'anthropic-client-platform': 'web_claude_ai'}});"
                + "  AndroidBridge.onResult(r.status, await r.text());"
                + "} catch (e) { AndroidBridge.onError(String(e)); } })();";
        Bridge bridge = runInWebView(context, js, 60);
        if (bridge.status < 200 || bridge.status >= 300) {
            throw new Exception("Claude session check failed (HTTP " + bridge.status
                    + ") · " + snippet(bridge.body));
        }
        JSONArray orgs = new JSONArray(bridge.body);
        if (ClaudeWebApi.firstOrgUuid(bridge.body) == null) {
            throw new Exception("Claude session check: no organization returned · "
                    + snippet(bridge.body));
        }
        return orgs.length();
    }

    private static String buildGenerateJs(String prompt, String pngBase64, String model,
                                          String convUuid, String timezone) {
        String pngLiteral = pngBase64 != null && !pngBase64.isEmpty()
                ? JSONObject.quote(pngBase64) : "null";
        String modelLiteral = model != null && !model.trim().isEmpty()
                ? JSONObject.quote(model.trim()) : "null";
        return "(async () => {"
                + "try {"
                + "  const prompt = " + JSONObject.quote(prompt) + ";"
                + "  const pngB64 = " + pngLiteral + ";"
                + "  let model = " + modelLiteral + ";"
                + "  const convUuid = " + JSONObject.quote(convUuid) + ";"
                + "  const deviceId = (() => { try { return (document.cookie.match(/anthropic-device-id=([^;]+)/) || [])[1]; } catch (e) { return null; } })()"
                + "    || (window.crypto && crypto.randomUUID ? crypto.randomUUID() : 'webapichat');"
                + "  const headers = {'Content-Type': 'application/json',"
                + "    'anthropic-client-platform': 'web_claude_ai',"
                + "    'anthropic-device-id': deviceId};"
                + "  const sleep = ms => new Promise(res => setTimeout(res, ms));"
                + "  const fetchRetry = async (url, opts, tries) => {"
                + "    let lastErr = null;"
                + "    for (let i = 0; i < tries; i++) {"
                + "      try { return await fetch(url, opts); }"
                + "      catch (e) { lastErr = e;"
                + "        AndroidBridge.onStage('fetch retry ' + (i + 1)"
                + "          + ' after ' + String(e));"
                + "        await sleep(1500 * (i + 1) * (i + 1)); }"
                + "    }"
                + "    throw lastErr;"
                + "  };"
                + "  for (let i = 0; i < 20; i++) {"
                + "    if (location.hostname.indexOf('claude.ai') >= 0"
                + "        && document.readyState !== 'loading') break;"
                + "    await sleep(500);"
                + "  }"
                + "  if (location.hostname.indexOf('claude.ai') < 0) {"
                + "    throw new Error('transport page not on claude.ai: '"
                + "      + (location.hostname || 'opaque origin')); }"
                + "  AndroidBridge.onStage('resolving organization');"
                + "  const orgRes = await fetchRetry('https://claude.ai/api/organizations',"
                + "    {credentials: 'include', headers: headers}, 4);"
                + "  const orgText = await orgRes.text();"
                + "  if (!orgRes.ok) { AndroidBridge.onResult(orgRes.status, orgText); return; }"
                + "  const orgs = JSON.parse(orgText);"
                + "  const org = orgs && orgs[0] && orgs[0].uuid;"
                + "  if (!org) throw new Error('no organization in Claude session');"
                + "  if (!model) {"
                + "    AndroidBridge.onStage('discovering current model');"
                + "    try {"
                + "      const listRes = await fetch('/api/organizations/' + org"
                + "        + '/chat_conversations', {credentials: 'include', headers: headers});"
                + "      const listText = await listRes.text();"
                + "      const m = listText.match(/\"model\"\\s*:\\s*\"([^\"]+)\"/);"
                + "      if (m) model = m[1];"
                + "    } catch (e) {}"
                + "    if (!model) model = '" + ClaudeWebApi.DEFAULT_MODEL + "';"
                + "  }"
                + "  AndroidBridge.onStage('creating temporary conversation (' + model + ')');"
                + "  const createRes = await fetchRetry('https://claude.ai/api/organizations/' + org"
                + "    + '/chat_conversations', {method: 'POST', credentials: 'include',"
                + "    headers: headers, body: JSON.stringify({uuid: convUuid,"
                + "      name: 'WebAPI Chat', is_temporary: true, model: model})}, 3);"
                + "  if (!createRes.ok) {"
                + "    AndroidBridge.onResult(createRes.status, await createRes.text()); return; }"
                + "  let files = [];"
                + "  if (pngB64) {"
                + "    try {"
                + "      AndroidBridge.onStage('uploading chart image');"
                + "      const bin = atob(pngB64);"
                + "      const bytes = new Uint8Array(bin.length);"
                + "      for (let i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);"
                + "      const fd = new FormData();"
                + "      fd.append('file', new Blob([bytes], {type: 'image/png'}), 'chart.png');"
                + "      const up = await fetch('/api/organizations/' + org"
                + "        + '/conversations/' + convUuid + '/wiggle/upload-file',"
                + "        {method: 'POST', credentials: 'include', body: fd,"
                + "         headers: {'anthropic-client-platform': 'web_claude_ai',"
                + "                   'anthropic-device-id': deviceId}});"
                + "      if (up.ok) {"
                + "        const upJson = JSON.parse(await up.text());"
                + "        if (upJson.file_uuid) files = [upJson.file_uuid];"
                + "      } else {"
                + "        AndroidBridge.onStage('chart upload HTTP ' + up.status"
                + "          + ' — continuing text-only');"
                + "      }"
                + "    } catch (e) {"
                + "      AndroidBridge.onStage('chart upload failed — continuing text-only');"
                + "    }"
                + "  }"
                + "  const uuid = () => (window.crypto && crypto.randomUUID)"
                + "    ? crypto.randomUUID() : 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'"
                + "        .replace(/[xy]/g, c => { const r = Math.random() * 16 | 0;"
                + "          return (c === 'x' ? r : (r & 0x3 | 0x8)).toString(16); });"
                + "  const body = {prompt: prompt, model: model,"
                + "    timezone: " + JSONObject.quote(timezone) + ", locale: 'en-US',"
                + "    rendering_mode: 'messages', attachments: [], files: files,"
                + "    sync_sources: [], tools: [],"
                + "    turn_message_uuids: {human_message_uuid: uuid(),"
                + "      assistant_message_uuid: uuid()}};"
                + "  AndroidBridge.onStage('sending completion');"
                + "  const ctrl = new AbortController();"
                + "  const timer = setTimeout(() => ctrl.abort(), 240000);"
                + "  const r = await fetch('/api/organizations/' + org"
                + "    + '/chat_conversations/' + convUuid + '/completion',"
                + "    {method: 'POST', credentials: 'include', signal: ctrl.signal,"
                + "     headers: Object.assign({}, headers, {'Accept': 'text/event-stream'}),"
                + "     body: JSON.stringify(body)});"
                + "  AndroidBridge.onStage('streaming response HTTP ' + r.status);"
                + "  let text = '';"
                + "  try {"
                + "    const reader = r.body.getReader();"
                + "    const decoder = new TextDecoder();"
                + "    let lastSent = 0;"
                + "    while (true) {"
                + "      const chunk = await Promise.race([reader.read(),"
                + "        new Promise(res => setTimeout(() => res({idle:true}), 120000))]);"
                + "      if (chunk.idle) {"
                + "        AndroidBridge.onStage('stream idle 120s at ' + text.length"
                + "          + ' chars — using partial');"
                + "        try { reader.cancel(); } catch (e) {}"
                + "        break;"
                + "      }"
                + "      if (chunk.done) break;"
                + "      text += decoder.decode(chunk.value, {stream: true});"
                + "      AndroidBridge.onStage('received ' + text.length + ' chars');"
                + "      if (text.length - lastSent >= 2000) {"
                + "        lastSent = text.length;"
                + "        AndroidBridge.onPartial(r.status, text);"
                + "      }"
                + "      if (text.indexOf('message_stop') >= 0"
                + "          || text.indexOf('[DONE]') >= 0) {"
                + "        try { reader.cancel(); } catch (e) {}"
                + "        break;"
                + "      }"
                + "    }"
                + "    AndroidBridge.onPartial(r.status, text);"
                + "  } catch (readErr) {"
                + "    if (!text) throw readErr;"
                + "  } finally { clearTimeout(timer); }"
                + "  AndroidBridge.onResult(r.status, text);"
                + "} catch (e) { AndroidBridge.onError(String(e)); }"
                + "})();";
    }
}
