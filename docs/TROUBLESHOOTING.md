# Troubleshooting — failure chronology (all hit live, 2026-12-05)

In the order encountered while building a working app. Each entry:
symptom → cause → fix.

## 1. Login dialog shows no account/password fields
WebView sized by weight only inside an `AlertDialog` collapses to
0 height. **Fix:** explicit WebView height (~68% of screen) + a
Reload button.

## 2. "This browser or app may not be secure" (disallowed_useragent)
Google blocks sign-in from WebViews presenting Chrome UAs.
**Fix:** Firefox Android UA
(`Mozilla/5.0 (Android 14; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0`),
spoof `window.chrome`, hide `navigator.webdriver`, start at
`accounts.google.com/ServiceLogin?service=wise&continue=https://gemini.google.com/app`.
Keep a UA-cycle fallback button (Firefox → Desktop Chrome →
Chrome Android).

## 3. `__Secure-1PSID` extracted but `__Secure-1PSIDTS` empty
1PSIDTS is minted by the rotation script on `gemini.google.com/app`,
not during sign-in. **Fix:** after login, load `/app`, wait ~2.5 s,
auto-capture; probe `CookieManager` across origins
(gemini.google.com, .google.com, accounts.google.com, …) and save
the full jar.

## 4. Cookie values visible in settings UI / screenshots
Plain-text EditText. **Fix:** `PasswordTransformationMethod` on
SID/TS/key fields. Treat screenshots of settings as credential
leaks; warn users.

## 5. Generate → HTTP 400 `["e",4,null,null,138]` (the big one)
Raw `HttpURLConnection` POST to StreamGenerate. Tried, in order —
all still 400:
- SID only → SID+TS → full cookie jar
- RotateCookies before generate (mints TS from SID)
- `x-goog-ext-525005358-jspb` fixed to `["<uuid>",1]` matching
  inner slot 59 (was `["",1]`)
- Referer `https://gemini.google.com/` (was `/app`)
- `at` token present vs empty (SNlM0e is largely dead since
  mid-2026; desktop libraries send empty)
- All four combinations of {pair, full jar} × {token, empty}

**Cause:** client fingerprinting of the non-browser HTTP stack
(desktop tools survive via browser-impersonating stacks like
curl_cffi). **Fix:** run StreamGenerate inside the signed-in
WebView via JS `fetch(credentials:'include')`
(`GeminiWebTransport`). First try after the switch: works,
including PNG vision upload via in-page FormData fetch to
content-push.

## 6. Chat/report stuck on "Thinking…" forever (no error)
Two stacked causes:
a. Transport WebView not attached to a window → JS/network
   throttled, fetch never completes. **Fix:** attach 2×2 alpha-0
   to the activity decor view; remove + destroy after.
b. `await r.text()` on a streaming response that stays open.
   **Fix:** `getReader()` chunk loop + AbortController (75 s),
   use partial text on abort, hard cap 110 s, and stage callbacks
   (`page loaded → sending → streaming HTTP n → received N chars`)
   so any future hang names its stage.

## 7. Session goes stale after a failed generate
RotateCookies succeeded but the new 1PSIDTS was only persisted on
generate success; failure discarded it, stored TS now invalid.
**Fix:** persist rotated TS immediately, or don't rotate per
request (the WebView transport doesn't need to).

## 8. d8 NPE during build (no-Gradle, JDK 21)
`NullPointerException: Cannot invoke "String.length()"...` from
build-tools 34 d8 on anonymous/non-static inner classes.
**Fix:** lambdas + static nested classes only.

## Diagnostic checklist for new failures

- Error mentions stage? Page-load stage = session signed out or
  network; sending/streaming = protocol change or rate limit.
- Redirect to accounts.google.com in transport = WebView session
  expired → prompt re-login; don't retry-loop.
- HTTP 400 with code 138 from raw HTTP = expected; use transport.
- Empty candidate text with HTTP 200 = parser drift; capture frame
  shape (names/structure only, no cookie values) and check
  `parseStreamResponse` indices.
