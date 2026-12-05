package com.example.geminiwebapi;

import android.app.Activity;
import android.widget.Toast;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimal wiring: sign in once (dialog), then generate from a
 * background thread. The transport needs an Activity context so it
 * can attach its hidden WebView to the window.
 */
public class IntegrationExample {
    private final Activity activity;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    public IntegrationExample(Activity activity) {
        this.activity = activity;
    }

    /** Call from a "Sign in to Gemini" settings button. */
    public void signIn() {
        GeminiLoginDialog.show(activity, new GeminiLoginDialog.Callback() {
            @Override
            public void onCookies(String sid, String ts, String fullJar) {
                // Persist app-private (e.g. SharedPreferences MODE_PRIVATE).
                // NEVER log these values. Mask them in any settings UI.
                Toast.makeText(activity, "Gemini session saved", Toast.LENGTH_SHORT).show();
            }

        });
    }

    /** Text generation. pngBase64 may be null; pass a PNG for vision. */
    public void ask(String prompt, String pngBase64, boolean extendedThinking) {
        executor.execute(() -> {
            try {
                String answer = GeminiWebTransport.generate(
                        activity, prompt, pngBase64, extendedThinking);
                activity.runOnUiThread(() ->
                        Toast.makeText(activity, answer, Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                // Message includes the stage where it failed, e.g.
                // "timed out at stage: streaming response HTTP 200"
                // or a re-login prompt if the session expired.
                activity.runOnUiThread(() ->
                        Toast.makeText(activity, e.getMessage(), Toast.LENGTH_LONG).show());
            }
        });
    }
}
