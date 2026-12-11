package com.example.claudewebapi;

import android.app.AlertDialog;
import android.content.Context;
import android.graphics.Color;
import android.view.Gravity;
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
 * In-app Claude sign-in for Claude WebAPI session extraction.
 * Opens claude.ai/login in a WebView; the user signs in on Anthropic's
 * own page (email code, Google, or Apple — credentials never touch app
 * code), then the app reads the sessionKey cookie from the WebView jar.
 *
 * Claude has no guest mode, so this sign-in is required before the
 * Claude backend can generate. Note: Hong Kong is not in Anthropic's
 * supported regions; sign-in from a HK connection may be refused by
 * Anthropic regardless of this dialog.
 */
public final class ClaudeLoginDialog {
    private ClaudeLoginDialog() {}

    public interface Callback {
        void onSession(String sessionKey, String fullCookieHeader);
    }

    /** Parse a Cookie header string into a map. Pure; unit-testable. */
    public static java.util.Map<String, String> parseCookies(String cookieHeader) {
        java.util.Map<String, String> out = new java.util.HashMap<>();
        if (cookieHeader == null) return out;
        for (String part : cookieHeader.split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            String n = part.substring(0, eq).trim();
            String v = part.substring(eq + 1).trim();
            if (!n.isEmpty() && !v.isEmpty()) out.put(n, v);
        }
        return out;
    }

    // Google OAuth blocks embedded WebViews (disallowed_useragent);
    // Firefox UA is historically allowed. Email-code login avoids OAuth
    // entirely and works under any UA. Desktop/Chrome kept as fallbacks.
    // Chrome Android first: the engine IS Chromium, so a Chrome-aligned
    // UA + fingerprint removes the mismatch Google's risk check flags.
    // Firefox (proven for Gemini ServiceLogin) and Desktop are fallbacks.
    private static final String[] USER_AGENTS = {
            "Mozilla/5.0 (Linux; Android 14; SM-S928B) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/145.0.0.0 Mobile Safari/537.36",
            "Mozilla/5.0 (Android 14; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0",
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
                    + "(KHTML, like Gecko) Chrome/145.0.0.0 Safari/537.36",
    };
    private static final String[] UA_NAMES = {"Android", "Firefox", "Desktop"};
    private static final int UA_FIREFOX_INDEX = 1;
    private static final String LOGIN_URL = "https://claude.ai/login";
    private static final String HOME_URL = "https://claude.ai/new";

    /** Every cookie in the jar for claude.ai, as one Cookie header. */
    public static String fullCookieHeader() {
        CookieManager cm = CookieManager.getInstance();
        Map<String, String> cookies = new HashMap<>();
        String[] urls = {"https://claude.ai", "https://claude.ai/login",
                "https://claude.ai/new", "https://claude.ai/api/organizations"};
        for (String url : urls) {
            for (Map.Entry<String, String> e
                    : parseCookies(cm.getCookie(url)).entrySet()) {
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

    /** Current sessionKey from the WebView jar, or null if signed out. */
    public static String currentSessionKey() {
        CookieManager cm = CookieManager.getInstance();
        String[] urls = {"https://claude.ai", "https://claude.ai/new",
                "https://claude.ai/api/organizations"};
        for (String url : urls) {
            String key = parseCookies(cm.getCookie(url)).get("sessionKey");
            if (key != null && !key.isEmpty()) return key;
        }
        return null;
    }

    /** Inject a manually pasted sessionKey into the WebView jar.
     *  Best-effort: Cloudflare/device cookies are still earned by
     *  loading claude.ai; a pasted key alone may still get 403. */
    public static void injectSessionKey(String sessionKey) {
        if (sessionKey == null || sessionKey.trim().isEmpty()) return;
        CookieManager cm = CookieManager.getInstance();
        cm.setAcceptCookie(true);
        cm.setCookie("https://claude.ai",
                "sessionKey=" + sessionKey.trim() + "; Domain=.claude.ai; Path=/; Secure");
        cm.flush();
    }

    /** Cookie names present for claude.ai (names only — safe to show). */
    public static String cookieNames() {
        String header = fullCookieHeader();
        if (header == null || header.isEmpty()) return "(none)";
        StringBuilder out = new StringBuilder();
        for (String part : header.split(";")) {
            String name = part.trim().split("=", 2)[0];
            if (name.isEmpty()) continue;
            if (out.length() > 0) out.append(", ");
            out.append(name);
        }
        return out.length() > 0 ? out.toString() : "(none)";
    }

    private static String pathOf(String url) {
        if (url == null) return "(loading)";
        try {
            android.net.Uri uri = android.net.Uri.parse(url);
            return uri.getHost() + (uri.getPath() != null ? uri.getPath() : "");
        } catch (Exception e) {
            return "(unknown page)";
        }
    }

    private static class LoginClient extends WebViewClient {
        private final TextView status;
        private final Button extractBtn;
        Callback callback;
        AlertDialog dialog;
        boolean autoExtracted;
        int[] uaIndex = {0};

        LoginClient(TextView status, Button extractBtn) {
            this.status = status;
            this.extractBtn = extractBtn;
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return false; // keep the whole sign-in flow inside the WebView
        }

        @Override
        public android.webkit.WebResourceResponse shouldInterceptRequest(
                WebView view, WebResourceRequest request) {
            // Strip the X-Requested-With WebView marker from Google
            // account GETs (see WebViewLoginHardening). Null = direct.
            if (WebViewLoginHardening.isGoogleAccounts(request.getUrl().toString())) {
                return WebViewLoginHardening.proxyGoogleGet(request,
                        USER_AGENTS[uaIndex[0]]);
            }
            return null;
        }

        @Override
        public void onPageStarted(WebView view, String url, android.graphics.Bitmap favicon) {
            view.evaluateJavascript(WebViewLoginHardening.fingerprintJs(
                    uaIndex[0] == UA_FIREFOX_INDEX), null);
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            CookieManager.getInstance().flush();
            String key = currentSessionKey();
            boolean onLogin = url != null && url.contains("claude.ai/login");
            if (url != null && url.contains("accounts.google.com")) {
                // Redirects bypass shouldOverrideUrlLoading; detect the
                // Google block page by its text and guide to email login.
                view.evaluateJavascript(
                        "(function(){var t=document.body?document.body.innerText:'';"
                                + "return t.indexOf('\\u7121\\u6cd5\\u767b\\u5165')>=0"
                                + "||t.indexOf('may not be secure')>=0;})()",
                        value -> {
                            if ("true".equals(value)) {
                                status.setText("Google still blocked this sign-in "
                                        + "(\u76ee\u524d\u7121\u6cd5\u767b\u5165\u5e33\u6236). "
                                        + "Tap UA below to try another browser identity, "
                                        + "or EMAIL LOGIN and use \u201cContinue with "
                                        + "email\u201d (always works).");
                                status.setTextColor(Color.parseColor("#F85149"));
                            }
                        });
                return;
            }
            if (key != null && !onLogin && url != null && url.contains("claude.ai")) {
                status.setText("✓ Signed in — saving Claude session…");
                status.setTextColor(Color.parseColor("#3FB950"));
                extractBtn.setEnabled(true);
                extractBtn.setAlpha(1f);
                if (!autoExtracted && callback != null) {
                    autoExtracted = true;
                    String sessionKey = key;
                    view.postDelayed(() -> {
                        CookieManager.getInstance().flush();
                        String fresh = currentSessionKey();
                        callback.onSession(fresh != null ? fresh : sessionKey,
                                fullCookieHeader());
                        if (dialog != null) dialog.dismiss();
                    }, 800);
                }
            } else if (key != null) {
                status.setText("Session cookie found — finishing sign-in…");
                extractBtn.setEnabled(true);
                extractBtn.setAlpha(1f);
            } else {
                status.setText("Sign in above (Google or email). Session saves "
                        + "automatically. Note: Claude is not officially supported "
                        + "in Hong Kong — Anthropic may refuse HK sign-in.");
                status.setTextColor(Color.parseColor("#8B949E"));
                extractBtn.setAlpha(0.7f);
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
        status.setText("Loading Claude sign-in…");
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
        // Reserve room for title + status + two button rows: 68% of
        // screen overflowed and clipped the footer (screenshot
        // 2026-12-06, Google consent page, Extract cut off).
        int screenH = context.getResources().getDisplayMetrics().heightPixels;
        int webH = Math.max(Math.round(screenH * 0.40f), screenH - dp(context, 320));
        LinearLayout.LayoutParams webLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, webH);
        root.addView(web, webLp);

        LinearLayout buttons = new LinearLayout(context);
        buttons.setOrientation(LinearLayout.VERTICAL);
        buttons.setPadding(dp(context, 12), dp(context, 8), dp(context, 12), dp(context, 12));

        Button extractBtn = new Button(context);
        extractBtn.setText("Extract session & save");
        buttons.addView(extractBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout buttonRow = new LinearLayout(context);
        buttonRow.setOrientation(LinearLayout.HORIZONTAL);
        buttonRow.setGravity(Gravity.CENTER_VERTICAL);
        buttons.addView(buttonRow);

        Button emailBtn = new Button(context);
        emailBtn.setText("Email login");
        emailBtn.setOnClickListener(v -> {
            status.setText("On the Claude page, enter your email and tap "
                    + "\u201cContinue with email\u201d (not Google). Anthropic emails "
                    + "a code/link; enter it here and the session saves automatically.");
            status.setTextColor(Color.parseColor("#8B949E"));
            web.loadUrl(LOGIN_URL);
        });
        LinearLayout.LayoutParams emailLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT);
        emailLp.weight = 1;
        buttonRow.addView(emailBtn, emailLp);

        Button reloadBtn = new Button(context);
        reloadBtn.setText("Reload");
        reloadBtn.setOnClickListener(v -> web.loadUrl(LOGIN_URL));
        buttonRow.addView(reloadBtn);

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
        buttonRow.addView(uaBtn);

        Button closeBtn = new Button(context);
        closeBtn.setText("Close");
        buttonRow.addView(closeBtn);
        root.addView(buttons);

        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle("Sign in to Claude")
                .setView(root)
                .create();
        LoginClient client = new LoginClient(status, extractBtn);
        client.uaIndex = uaIndex;
        client.callback = callback;
        client.dialog = dialog;
        web.setWebViewClient(client);
        final boolean[] extracted = {false};
        Runnable extractNow = () -> {
            if (extracted[0]) return;
            String key = currentSessionKey();
            if (key == null) return;
            extracted[0] = true;
            client.autoExtracted = true;
            CookieManager.getInstance().flush();
            callback.onSession(key, fullCookieHeader());
            dialog.dismiss();
        };
        extractBtn.setOnClickListener(v -> {
            if (currentSessionKey() == null) {
                status.setText("No sessionKey cookie yet. Page: " + pathOf(web.getUrl())
                        + " · cookies: " + cookieNames()
                        + " — finish signing in, then wait a few seconds.");
                status.setTextColor(Color.parseColor("#F85149"));
                return;
            }
            extractNow.run();
        });
        closeBtn.setOnClickListener(v -> dialog.dismiss());

        // Poll for the session cookie: Claude is an SPA, so sign-in can
        // complete without onPageFinished, and the post-OAuth redirect
        // can sit on /login with the cookie already set (device report
        // 2026-12-06: Google login OK, extraction stuck). Extract as
        // soon as sessionKey exists off the login page, or after it has
        // been present ~4.5s even on /login.
        final int[] loginKeyPolls = {0};
        final boolean[] watcherStopped = {false};
        Runnable[] watcher = new Runnable[1];
        watcher[0] = () -> {
            if (watcherStopped[0] || extracted[0]) return;
            String url = web.getUrl();
            String key = currentSessionKey();
            if (key != null && url != null && url.contains("claude.ai")) {
                if (!url.contains("claude.ai/login")) {
                    status.setText("✓ Signed in — saving Claude session…");
                    status.setTextColor(Color.parseColor("#3FB950"));
                    extractNow.run();
                    return;
                }
                loginKeyPolls[0]++;
                status.setText("Session cookie found on " + pathOf(url)
                        + " — saving in a few seconds if the page does not move…");
                status.setTextColor(Color.parseColor("#3FB950"));
                if (loginKeyPolls[0] >= 3) {
                    extractNow.run();
                    return;
                }
            } else {
                loginKeyPolls[0] = 0;
            }
            web.postDelayed(watcher[0], 1500);
        };
        dialog.setOnDismissListener(d -> {
            watcherStopped[0] = true;
            web.stopLoading();
            web.destroy();
        });
        web.postDelayed(watcher[0], 1500);

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT);
        }
        WebViewLoginHardening.enableKeyboard(dialog, web);
        // If a session already exists, /new lands signed-in; the login
        // page itself also redirects when signed in.
        web.loadUrl(LOGIN_URL);
    }

    private static int dp(Context c, int value) {
        return Math.round(value * c.getResources().getDisplayMetrics().density);
    }
}
