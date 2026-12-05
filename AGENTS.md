# AGENTS.md — for AI coding agents building Gemini WebAPI into an Android app

Read README.md first, then docs/TROUBLESHOOTING.md. The short version:

## Do this

1. **Generate inside the signed-in WebView** (`GeminiWebTransport`):
   hidden WebView → `gemini.google.com/app` → JS `fetch` with
   `credentials:'include'` → stream response → JavascriptInterface
   bridge back to Java. This is the only path proven to work.
2. **Attach the transport WebView to the activity window**
   (2×2, alpha 0). Unattached = JS/network throttling = infinite hang.
3. **Stream + abort**: `r.body.getReader()`, AbortController ~75 s,
   hard cap ~110 s, stage callbacks so a hang reports where it died.
4. **Sign in with a Firefox Android UA** + `window.chrome` /
   `navigator.webdriver` spoof, starting at
   `accounts.google.com/ServiceLogin?service=wise&continue=https://gemini.google.com/app`.
   Chrome UAs in WebView get Google's `disallowed_useragent` block.
5. **Extract cookies after `/app` loads + ~2.5 s** (1PSIDTS appears
   late), probe several origins, save the full jar app-private,
   mask cookie fields in UI.
6. Temporary chat (inner slot 45 = 1) so app traffic doesn't pollute
   the user's Gemini history. Same UUID in slot 59 and in the
   `x-goog-ext-525005358-jspb` header `["<uuid>",1]`.
7. Run generation on a background thread; the transport posts the
   WebView work to the main thread and blocks on a latch.

## Do not do this (all tried, all fail)

- POST StreamGenerate via HttpURLConnection/OkHttp with extracted
  cookies → HTTP 400 `["e",4,null,null,138]` every time, regardless
  of cookie set (SID/TS pair vs full jar), `at` token (present vs
  empty), Referer, or UUID header correctness. It is client
  fingerprinting, not a header bug. Don't burn hours re-trying
  header permutations; `GeminiWebApi.chat` keeps the HTTP client
  only as a documented fallback.
- Desktop-Chrome or Chrome-Android UA for the *login* WebView →
  "browser or app may not be secure" block.
- Weight-only WebView (`layout_height=0dp` + weight) inside an
  AlertDialog → collapses to zero height; user sees no login form.
  Give the WebView an explicit height (e.g. 68% of screen).
- Awaiting `response.text()` on StreamGenerate → hangs on the open
  stream.
- Rotating cookies (RotateCookies) without persisting the new
  1PSIDTS immediately → stored session goes stale.
- Logging, committing, or screenshotting cookie values. Log cookie
  *names*, stages, and HTTP status only.

## Build notes (no-Gradle path)

- Plain `javac` against `android.jar`; org.json ships in-framework.
- Java 8 source level. **Lambdas and static nested classes only**:
  build-tools 34 `d8` throws an NPE on anonymous/non-static inner
  classes compiled by JDK 21 (minimal repro confirmed 2026-12-05).
- Pipeline: `aapt2 → javac → d8 → zipalign → apksigner`. Keep the
  same signing key across versions so APKs upgrade in place.
- Permissions: INTERNET (+ ACCESS_NETWORK_STATE). minSdk 26+.

## Privacy / safety

- This is an unofficial protocol using the end user's own session.
  Say so in your app. Never bundle a developer's cookies.
- Cookies are credentials: app-private storage, masked UI, no logs,
  no analytics, no transmission anywhere except Google.
- If Google blocks the account or changes the protocol, degrade to
  a clear "sign in again / unavailable" state — don't retry-loop
  against Google (rate limits / account flags are real).
