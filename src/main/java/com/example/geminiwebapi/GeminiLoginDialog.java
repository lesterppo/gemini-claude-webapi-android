package com.example.geminiwebapi;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.HashMap;
import java.util.Map;

/**
 * In-app Google sign-in for Gemini WebAPI cookie extraction.
 * Opens gemini.google.com in a WebView (desktop UA — Google rejects
 * obvious WebView user agents); the user signs in on Google's own page
 * (password/2FA never touch app code), then the app reads
 * __Secure-1PSID/__Secure-1PSIDTS from the WebView cookie jar.
 */
public final class GeminiLoginDialog {
    private GeminiLoginDialog() {}

    public interface Callback {
        void onCookies(String sid, String ts, String fullCookieHeader);
    }

    /** Every cookie in the jar for Google origins, as one Cookie header. */
    public static String fullCookieHeader() {
        CookieManager cm = CookieManager.getInstance();
        Map<String, String> cookies = new HashMap<>();
        String[] urls = {
                "https://www.google.com", "https://accounts.google.com",
                "https://gemini.google.com", "https://gemini.google.com/app",
        };
        for (String url : urls) {
            for (Map.Entry<String, String> e : parseCookies(cm.getCookie(url)).entrySet()) {
                if (!e.getValue().isEmpty()) cookies.put(e.getKey(), e.getValue());
            }
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : cookies.entrySet()) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    // Google blocks embedded WebViews (disallowed_useragent). Firefox UA is
    // historically allowed; desktop/Chrome Android kept as fallbacks.
    private static final String[] USER_AGENTS = {
            "Mozilla/5.0 (Android 14; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0",
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36",
    };
    private static final String[] UA_NAMES = {"Firefox", "Desktop Chrome", "Chrome Android"};
    private static final String LOGIN_URL = "https://accounts.google.com/ServiceLogin"
            + "?service=wise&continue=https%3A%2F%2Fgemini.google.com%2Fapp";

    /** Parse a Cookie header string into a map. Pure; unit-tested. */
    public static Map<String, String> parseCookies(String cookieHeader) {
        Map<String, String> out = new HashMap<>();
        if (cookieHeader == null) return out;
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String name = part.substring(0, eq).trim();
            String value = part.substring(eq + 1).trim();
            if (!name.isEmpty() && !value.isEmpty()) out.put(name, value);
        }
        return out;
    }

    /** Current Gemini session cookies from the WebView jar, or null. */
    public static String[] currentCookies() {
        CookieManager cm = CookieManager.getInstance();
        Map<String, String> cookies = new HashMap<>();
        // 1PSIDTS is host/path-scoped and only appears after Gemini's page
        // rotates it, so probe every relevant origin; later wins.
        String[] urls = {
                "https://www.google.com",
                "https://accounts.google.com",
                "https://accounts.google.com/RotateCookies",
                "https://gemini.google.com",
                "https://gemini.google.com/app",
        };
        for (String url : urls) {
            for (Map.Entry<String, String> e : parseCookies(cm.getCookie(url)).entrySet()) {
                if (!e.getValue().isEmpty()) cookies.put(e.getKey(), e.getValue());
            }
        }
        String sid = cookies.get("__Secure-1PSID");
        String ts = cookies.get("__Secure-1PSIDTS");
        if (sid == null || sid.isEmpty()) return null;
        return new String[]{sid, ts != null ? ts : ""};
    }

    public static void clearSession() {
        CookieManager cm = CookieManager.getInstance();
        cm.removeAllCookies(null);
        cm.flush();
    }

    private static class LoginClient extends WebViewClient {
        private final TextView status;
        private final Button extractBtn;
        Callback callback;
        AlertDialog dialog;
        boolean pendingExtract;

        LoginClient(TextView status, Button extractBtn) {
            this.status = status;
            this.extractBtn = extractBtn;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return false; // keep Google sign-in flow inside the WebView
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            // WebView lacks window.chrome; Google's risk check notices.
            view.evaluateJavascript(
                    "try{window.chrome=window.chrome||{runtime:{}};"
                            + "Object.defineProperty(navigator,'webdriver',{get:()=>undefined});"
                            + "}catch(e){}", null);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            CookieManager.getInstance().flush();
            String[] cookies = currentCookies();
            if (pendingExtract && url != null && url.contains("gemini.google.com")
                    && cookies != null) {
                pendingExtract = false;
                if (cookies[1].isEmpty()) {
                    // Give Gemini's rotation script a moment, then capture.
                    view.postDelayed(() -> {
                        CookieManager.getInstance().flush();
                        String[] fresh = currentCookies();
                        if (fresh != null && callback != null) {
                            callback.onCookies(fresh[0], fresh[1], fullCookieHeader());
                        }
                        if (dialog != null) dialog.dismiss();
                    }, 2500);
                    status.setText("Capturing session cookies…");
                } else {
                    if (callback != null) callback.onCookies(cookies[0], cookies[1], fullCookieHeader());
                    if (dialog != null) dialog.dismiss();
                }
                return;
            }
            boolean onGemini = url != null && url.contains("gemini.google.com");
            if (cookies != null && onGemini) {
                status.setText("✓ Signed in — Gemini session detected. Tap Extract & save.");
                status.setTextColor(Color.parseColor("#3FB950"));
                extractBtn.setEnabled(true);
                extractBtn.setAlpha(1f);
            } else if (cookies != null) {
                status.setText("Google session found — finishing sign-in…");
                extractBtn.setEnabled(true);
                extractBtn.setAlpha(1f);
            } else {
                status.setText("Sign in with your Google account on Google's page above. "
                        + "Your password goes only to Google; the app reads the session cookies after.");
                extractBtn.setEnabled(false);
                extractBtn.setAlpha(0.45f);
            }
        }
    }

    public static void show(Context context, Callback callback) {
        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        TextView status = new TextView(context);
        status.setTextSize(13);
        status.setTextColor(Color.parseColor("#8B949E"));
        status.setPadding(dp(context, 16), dp(context, 10), dp(context, 16), dp(context, 8));
        status.setText("Loading Google sign-in…");
        root.addView(status);

        WebView web = new WebView(context);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        final int[] uaIndex = {0};
        settings.setUserAgentString(USER_AGENTS[0]);
        settings.setLoadWithOverviewMode(true);
        settings.setUseWideViewPort(true);
        settings.setSupportZoom(true);
        settings.setBuiltInZoomControls(true);
        settings.setDisplayZoomControls(false);
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setAcceptThirdPartyCookies(web, true);
        // Explicit height: a weight-only WebView collapses to 0 inside an
        // AlertDialog's wrap-content measurement, hiding the sign-in form.
        int screenH = context.getResources().getDisplayMetrics().heightPixels;
        LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(screenH * 0.68f));
        root.addView(web, webLp);

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(Gravity.CENTER_VERTICAL);
        buttons.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 12));

        Button extractBtn = new Button(context);
        extractBtn.setText("Extract cookies & save");
        extractBtn.setEnabled(false);
        extractBtn.setAlpha(0.45f);
        LinearLayout.LayoutParams extractLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT);
        extractLp.weight = 1;
        extractLp.rightMargin = dp(context, 8);
        buttons.addView(extractBtn, extractLp);

        Button reloadBtn = new Button(context);
        reloadBtn.setText("Reload");
        reloadBtn.setOnClickListener(v -> web.loadUrl(LOGIN_URL));
        buttons.addView(reloadBtn);

        Button uaBtn = new Button(context);
        uaBtn.setText("UA: " + UA_NAMES[0]);
        uaBtn.setOnClickListener(v -> {
            uaIndex[0] = (uaIndex[0] + 1) % USER_AGENTS.length;
            web.getSettings().setUserAgentString(USER_AGENTS[uaIndex[0]]);
            uaBtn.setText("UA: " + UA_NAMES[uaIndex[0]]);
            status.setText("Switched browser identity to " + UA_NAMES[uaIndex[0]]
                    + " — reloading sign-in…");
            web.loadUrl(LOGIN_URL);
        });
        buttons.addView(uaBtn);

        Button closeBtn = new Button(context);
        closeBtn.setText("Close");
        buttons.addView(closeBtn);
        root.addView(buttons);

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("Sign in to Gemini")
                .setView(root)
                .create();
        dialog.setOnDismissListener(d -> {
            web.stopLoading();
            web.destroy();
        });

        LoginClient client = new LoginClient(status, extractBtn);
        client.callback = callback;
        client.dialog = dialog;
        web.setWebViewClient(client);
        extractBtn.setOnClickListener(v -> {
            String[] cookies = currentCookies();
            if (cookies == null) {
                status.setText("No Gemini session yet — finish signing in first, "
                        + "then wait for the Gemini page to load.");
                status.setTextColor(Color.parseColor("#F85149"));
                return;
            }
            if (!cookies[1].isEmpty()) {
                callback.onCookies(cookies[0], cookies[1], fullCookieHeader());
                dialog.dismiss();
                return;
            }
            // 1PSIDTS missing: load Gemini so its page rotates/sets it,
            // then auto-extract on page finish.
            client.pendingExtract = true;
            status.setText("SID found; loading Gemini to capture __Secure-1PSIDTS…");
            status.setTextColor(Color.parseColor("#8B949E"));
            web.loadUrl("https://gemini.google.com/app");
        });
        closeBtn.setOnClickListener(v -> dialog.dismiss());

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
        // ServiceLogin with continue=gemini: if a session already exists it
        // lands on Gemini signed-in; otherwise Google shows the login form.
        web.loadUrl(LOGIN_URL);
    }

    private static int dp(Context c, int value) {
        return Math.round(value * c.getResources().getDisplayMetrics().density);
    }
}
