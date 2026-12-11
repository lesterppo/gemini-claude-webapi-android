package com.example.claudewebapi;

import android.app.AlertDialog;
import android.view.View;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.WebView;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Hardening for Google sign-in inside an Android WebView.
 *
 * Google blocks OAuth in embedded WebViews (disallowed_useragent /
 * "目前無法登入帳戶", enforced since 2021). Detection signals include:
 *  - the {@code X-Requested-With: <package>} header Android WebView
 *    adds to every request,
 *  - "; wv" in the default WebView user agent,
 *  - JS fingerprint mismatches (Firefox UA on a Chromium engine,
 *    "Android WebView" brand in navigator.userAgentData, missing
 *    window.chrome, navigator.webdriver, ...).
 *
 * Gemini's ServiceLogin tolerated the Firefox-UA trick (proven on
 * device 2026-12-05), but Claude's Google OAuth blocked under both
 * Firefox and Desktop UAs (device test 2026-12-06). This helper:
 *  1. fingerprintJs(): aligns the JS environment with the chosen UA
 *     (Chrome-Android-aligned or Firefox-aligned), and
 *  2. proxyGoogleGet(): re-issues GETs to accounts.google.com from
 *     native code WITHOUT X-Requested-With, carrying the WebView
 *     cookie jar both ways, so the header signal never reaches Google.
 *     POSTs cannot be proxied (shouldInterceptRequest exposes no body)
 *     and still go direct — this is best-effort hardening, not a
 *     guarantee; email-code login remains the reliable Claude route.
 */
public final class WebViewLoginHardening {
    private WebViewLoginHardening() {}

    /**
     * Make the soft keyboard appear when a login field in the dialog's
     * WebView is tapped. AlertDialog windows carry FLAG_ALT_FOCUSABLE_IM,
     * which keeps the IME away from the dialog, and a WebView that is
     * not focusable-in-touch-mode never takes input focus — together
     * the username/password fields accept paste but no keyboard
     * (device report 2026-12-08). Call after dialog.show().
     */
    public static void enableKeyboard(AlertDialog dialog, WebView web) {
        if (dialog.getWindow() != null) {
            dialog.getWindow().clearFlags(
                    WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM);
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        web.setFocusable(true);
        web.setFocusableInTouchMode(true);
        web.setOnTouchListener((v, event) -> {
            if (!v.hasFocus()) v.requestFocus(View.FOCUS_DOWN);
            return false;
        });
        web.requestFocus(View.FOCUS_DOWN);
    }

    public static boolean isGoogleAccounts(String url) {
        return url != null && url.contains("accounts.google.com");
    }

    /**
     * JS to evaluate on page start/finish. firefoxUa=true aligns the
     * environment with a Firefox UA; false aligns with Chrome Android
     * (the engine actually is Chromium, so Chrome alignment removes
     * the UA/engine mismatch BotGuard looks for).
     */
    public static String fingerprintJs(boolean firefoxUa) {
        if (firefoxUa) {
            return "try{"
                    + "Object.defineProperty(navigator,'webdriver',{get:()=>undefined});"
                    + "Object.defineProperty(navigator,'vendor',{get:()=>''});"
                    + "Object.defineProperty(navigator,'productSub',{get:()=>'20100101'});"
                    + "Object.defineProperty(navigator,'buildID',{get:()=>'20250101'});"
                    + "Object.defineProperty(navigator,'userAgentData',{get:()=>undefined});"
                    + "try{delete window.chrome;}catch(e){window.chrome=undefined;}"
                    + "}catch(e){}";
        }
        return "try{"
                + "Object.defineProperty(navigator,'webdriver',{get:()=>undefined});"
                + "Object.defineProperty(navigator,'vendor',{get:()=>'Google Inc.'});"
                + "Object.defineProperty(navigator,'productSub',{get:()=>'20030107'});"
                + "var brands=[{brand:'Google Chrome',version:'145'},"
                + "{brand:'Chromium',version:'145'},{brand:'Not:A-Brand',version:'99'}];"
                + "var uaData={brands:brands,mobile:true,platform:'Android',"
                + "getHighEntropyValues:function(hints){return Promise.resolve({"
                + "architecture:'arm',bitness:'64',brands:brands,mobile:true,"
                + "model:'SM-S928B',platform:'Android',platformVersion:'14.0.0',"
                + "uaFullVersion:'145.0.0.0',"
                + "fullVersionList:brands.map(function(b){return{brand:b.brand,"
                + "version:b.version+'.0.0.0'};})});},"
                + "toJSON:function(){return{brands:brands,mobile:true,platform:'Android'};}};"
                + "Object.defineProperty(navigator,'userAgentData',{get:()=>uaData});"
                + "window.chrome=window.chrome||{};"
                + "window.chrome.app=window.chrome.app||{isInstalled:false};"
                + "window.chrome.runtime=window.chrome.runtime||{};"
                + "window.chrome.csi=window.chrome.csi||function(){return{};};"
                + "window.chrome.loadTimes=window.chrome.loadTimes||function(){return{};};"
                + "Object.defineProperty(navigator,'hardwareConcurrency',{get:()=>8});"
                + "Object.defineProperty(navigator,'deviceMemory',{get:()=>8});"
                + "Object.defineProperty(navigator,'maxTouchPoints',{get:()=>5});"
                + "}catch(e){}";
    }

    /**
     * Re-issue a GET to accounts.google.com without X-Requested-With.
     * Returns null on any failure so the WebView loads it directly
     * (previous behavior) instead of breaking the flow.
     * Called from shouldInterceptRequest (background thread).
     */
    public static WebResourceResponse proxyGoogleGet(WebResourceRequest request,
                                                     String userAgent) {
        try {
            String url = request.getUrl().toString();
            if (!"GET".equalsIgnoreCase(request.getMethod())) return null;
            if (!isGoogleAccounts(url)) return null;
            HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(20000);
            conn.setRequestProperty("User-Agent", userAgent);
            Map<String, String> reqHeaders = request.getRequestHeaders();
            if (reqHeaders != null) {
                for (Map.Entry<String, String> e : reqHeaders.entrySet()) {
                    String name = e.getKey();
                    if (name == null) continue;
                    // The whole point: never forward the WebView marker,
                    // and let HttpURLConnection own framing/encoding.
                    if (name.equalsIgnoreCase("X-Requested-With")
                            || name.equalsIgnoreCase("Cookie")
                            || name.equalsIgnoreCase("Accept-Encoding")
                            || name.equalsIgnoreCase("Content-Length")
                            || name.equalsIgnoreCase("Host")) continue;
                    conn.setRequestProperty(name, e.getValue());
                }
            }
            CookieManager cm = CookieManager.getInstance();
            String cookies = cm.getCookie(url);
            if (cookies != null && !cookies.isEmpty()) {
                conn.setRequestProperty("Cookie", cookies);
            }
            int status = conn.getResponseCode();
            // Persist any Set-Cookie into the WebView jar.
            Map<String, List<String>> respHeaders = conn.getHeaderFields();
            Map<String, String> outHeaders = new HashMap<>();
            String contentType = "text/html";
            String encoding = "UTF-8";
            if (respHeaders != null) {
                for (Map.Entry<String, List<String>> e : respHeaders.entrySet()) {
                    String name = e.getKey();
                    if (name == null || e.getValue() == null || e.getValue().isEmpty()) {
                        continue;
                    }
                    if (name.equalsIgnoreCase("Set-Cookie")) {
                        for (String cookie : e.getValue()) cm.setCookie(url, cookie);
                        continue;
                    }
                    if (name.equalsIgnoreCase("Content-Encoding")
                            || name.equalsIgnoreCase("Content-Length")
                            || name.equalsIgnoreCase("Transfer-Encoding")) continue;
                    if (name.equalsIgnoreCase("Content-Type")) {
                        String ct = e.getValue().get(0);
                        String[] parts = ct.split(";");
                        contentType = parts[0].trim();
                        for (String part : parts) {
                            String p = part.trim();
                            if (p.toLowerCase().startsWith("charset=")) {
                                encoding = p.substring(8).trim();
                            }
                        }
                        continue;
                    }
                    outHeaders.put(name, e.getValue().get(0));
                }
            }
            cm.flush();
            InputStream body;
            try {
                body = status >= 400 ? conn.getErrorStream() : conn.getInputStream();
            } catch (Exception e) {
                body = null;
            }
            if (body == null) body = new ByteArrayInputStream(new byte[0]);
            String reason = conn.getResponseMessage();
            if (reason == null || reason.isEmpty()) reason = "OK";
            return new WebResourceResponse(contentType, encoding, status, reason,
                    outHeaders, body);
        } catch (Exception e) {
            return null; // fall back to direct WebView load
        }
    }
}
