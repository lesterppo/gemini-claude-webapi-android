package com.example.claudewebapi;

import android.app.Activity;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal Claude wiring: sign in once (dialog, extracts sessionKey +
 * full cookie header), check the session without generating, then
 * generate from a background thread. The transport needs an Activity
 * context so it can attach its hidden WebView to the window.
 *
 * Claude has no guest mode: generate/test throw a clear "sign in
 * first" error until the user has signed in. Authenticated generation
 * is not yet device-verified — see docs/CLAUDE_WEBAPI.md.
 */
public class ClaudeIntegrationExample {
    private final Activity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public ClaudeIntegrationExample(Activity activity) {
        this.activity = activity;
    }

    /** Call from a "Sign in to Claude" settings button. */
    public void signIn() {
        ClaudeLoginDialog.show(activity, (sessionKey, fullCookieHeader) -> {
            // Persist app-private (e.g. SharedPreferences MODE_PRIVATE,
            // allowBackup=false). NEVER log these values. Mask them in
            // any settings UI. Save the FULL header, not sessionKey
            // alone — sessionKey alone gets HTTP 403.
            Toast.makeText(activity, "Claude session saved", Toast.LENGTH_SHORT).show();
        });
    }

    /** Session check with no generation: counts visible organizations. */
    public void test() {
        executor.execute(() -> {
            try {
                int orgs = ClaudeWebTransport.testConnection(activity);
                activity.runOnUiThread(() -> Toast.makeText(activity,
                        "Claude session OK (" + orgs + " org)", Toast.LENGTH_SHORT).show());
            } catch (Exception e) {
                activity.runOnUiThread(() ->
                        Toast.makeText(activity, e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }

    /**
     * Text generation. pngBase64 may be null; pass a PNG for vision
     * (best-effort upload, text-only fallback). model may be empty to
     * auto-discover a current slug at runtime.
     */
    public void ask(String prompt, String pngBase64, String model) {
        executor.execute(() -> {
            try {
                String answer = ClaudeWebTransport.generate(
                        activity, prompt, pngBase64, model);
                activity.runOnUiThread(() ->
                        Toast.makeText(activity, answer, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                // Message names the failure (HTTP status / stage), e.g.
                // a re-login prompt if the session expired. It never
                // contains cookie values.
                activity.runOnUiThread(() ->
                        Toast.makeText(activity, e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }
}
