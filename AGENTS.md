# AGENTS.md — for AI coding agents building Gemini / Claude WebAPI into an Android app

Read README.md first, then docs/TROUBLESHOOTING.md, and
docs/CLAUDE_WEBAPI.md before touching the Claude classes. The short
version:

## Gemini — do this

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

## Claude — do this

Status first: Google sign-in + `sessionKey` extraction are proven
live on a real device (2026-12-06); authenticated generation is
implemented + unit-tested but **not yet device-verified**. Do not
claim otherwise. Region limits apply (e.g. Hong Kong unsupported);
do not circumvent them. No guest mode.

1. **Generate inside the signed-in WebView** (`ClaudeWebTransport`):
   hidden, attached (2×2, alpha 0) WebView → `claude.ai` → JS
   `fetch` with `credentials:'include'` → org UUID → discover model
   slug unless configured → create **temporary** conversation →
   optional PNG upload (best-effort, text-only fallback) → completion
   SSE → bridge back to Java. Stream + abort + stage callbacks, same
   as Gemini.
2. **Sign in via `ClaudeLoginDialog`**: Chrome Android UA default
   (engine-aligned) + `WebViewLoginHardening` (UA-aligned JS
   fingerprint; `accounts.google.com` GETs proxied natively without
   `X-Requested-With`, cookie jar both ways; POSTs go direct).
   Email-code login is the fallback — keep the Email login button.
   Firefox/Desktop-Chrome UAs were hard-blocked by Google on the
   Claude OAuth path.
3. **Extract `sessionKey` + the full cookie header**, app-private,
   masked UI. Poll ~1.5 s after sign-in (post-OAuth SPA may sit on
   `/login` with `sessionKey` already set); Extract always tappable
   with page + cookie-**name** diagnostics only.
4. **Keep transport UA identical to login UA** — `cf_clearance` is
   bound to the fingerprint that earned it.
5. `testConnection` (in-WebView `GET /api/organizations`) is the
   session check — no generation. Never log org data/UUIDs.
6. First real generation is a test: sign in → testConnection → one
   short prompt; surface the exact stage/HTTP error, don't retry-loop.

## Do not do this (all tried, all fail)

- POST StreamGenerate via HttpURLConnection/OkHttp with extracted
  cookies → HTTP 400 `["e",4,null,null,138]` every time, regardless
  of cookie set (SID/TS pair vs full jar), `at` token (present vs
  empty), Referer, or UUID header correctness. It is client
  fingerprinting, not a header bug. Don't burn hours re-trying
  header permutations; `GeminiWebApi.chat` keeps the HTTP client
  only as a documented fallback.
- Call claude.ai APIs from raw HTTP with an extracted `sessionKey`
  → HTTP 403. `sessionKey` alone lacks the Cloudflare/device cookies
  (`cf_clearance`, `__cf_bm`, `anthropic-device-id`); even the full
  jar gets 403 from Cloudflare TLS fingerprinting. Use the WebView
  transport.
- Desktop-Chrome or Chrome-Android UA for the *Gemini login* WebView
  → "browser or app may not be secure" block. (Claude login is the
  opposite: Chrome Android + hardening is the proven route.)
- Weight-only WebView (`layout_height=0dp` + weight) inside an
  AlertDialog → collapses to zero height; user sees no login form.
  Give the WebView an explicit height (e.g. 68% of screen). Single-row
  dialog footer → Extract button squeezed to zero width; use two rows.
- Awaiting `response.text()` on StreamGenerate / completion SSE →
  hangs on the open stream.
- Rotating cookies (RotateCookies) without persisting the new
  1PSIDTS immediately → stored session goes stale.
- Clearing the web session to "test" a login change — the jar is
  shared (Google + Claude); you will sign the user out of both.
- Logging, committing, or screenshotting cookie values (SID/TS,
  `sessionKey`, full headers, org UUIDs). Log cookie *names*, stages,
  and HTTP status only.

## Build notes (no-Gradle path)

- Plain `javac` against `android.jar`; org.json ships in-framework.
- Java 8 source level. **Lambdas and static nested classes only**:
  build-tools 34 `d8` throws an NPE on anonymous/non-static inner
  classes compiled by JDK 21 (minimal repro confirmed 2026-12-05).
- Pipeline: `aapt2 → javac → d8 → zipalign → apksigner`. Keep the
  same signing key across versions so APKs upgrade in place.
- Permissions: INTERNET (+ ACCESS_NETWORK_STATE). minSdk 26+.
- `ClaudeWebApi` is pure Java: `test/TestClaudeWebApi.java` runs on
  the JVM against an `org.json` jar, no login, no network.

## Privacy / safety

- These are unofficial protocols using the end user's own session.
  Say so in your app. Never bundle a developer's cookies.
- Cookies are credentials: app-private storage (`allowBackup=false`),
  masked UI, no logs, no analytics, no transmission anywhere except
  Google / Anthropic respectively.
- If a provider blocks the account or changes the protocol, degrade
  to a clear "sign in again / unavailable" state — don't retry-loop
  against Google/Anthropic (rate limits / account flags are real).
