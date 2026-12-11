# Troubleshooting — failure chronology (all hit live, 2026-12-05/06)

In the order encountered while building working apps. Each entry:
symptom → cause → fix. Entries 1–8 are Gemini; 9–13 are Claude.
See also docs/CLAUDE_WEBAPI.md.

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

## 9. Claude: "Continue with Google" hard-blocked in WebView
Google blocked the embedded WebView (`disallowed_useragent`) under
both Firefox and Desktop Chrome UAs — stricter than Gemini
ServiceLogin, which tolerates Firefox. **Cause:** Google detects
embedded WebViews via the `X-Requested-With: <package>` header, the
`"; wv"` UA marker, and JS fingerprint mismatches (Firefox UA on a
Chromium engine, "Android WebView" brand in `userAgentData`).
**Fix (`WebViewLoginHardening`):** Chrome Android UA default
(engine-aligned), UA-aligned JS fingerprint, and
`accounts.google.com` GETs re-issued natively without
`X-Requested-With` (cookie jar both ways; POSTs direct — no body in
`shouldInterceptRequest`). Keep email-code login as fallback, with
an Email login button resetting to `claude.ai/login`, and detect the
block page by text if a redirect slips through. Proven live
2026-12-06: Google login works with hardening.

## 10. Claude: signed in, but extraction never fires
Post-OAuth SPA navigation can sit on `/login` with `sessionKey`
already set; `onPageFinished` auto-extract never triggers.
**Fix:** 1.5 s polling watcher — extract as soon as `sessionKey`
exists off the login page, or after ~4.5 s even on `/login`.
Extract button always tappable, with diagnostics showing page path
+ cookie **names** only (never values).

## 11. Claude: Extract button invisible / zero width
Single-row dialog footer: the weighted Extract button was squeezed
to zero width by the long UA label. **Fix:** two-row footer in the
login dialogs.

## 12. Claude: API calls with extracted sessionKey → HTTP 403
`sessionKey` alone lacks `cf_clearance` / `__cf_bm` /
`anthropic-device-id`; and even the full jar from a raw HTTP stack
gets 403 from Cloudflare TLS fingerprinting. **Fix:** save the full
cookie header, and generate inside the signed-in WebView via JS
`fetch(credentials:'include')` (`ClaudeWebTransport`), transport UA
identical to login UA (`cf_clearance` is fingerprint-bound).

## 13. Claude: "sign in first" / region refusal
Claude has no guest mode — without a signed-in session the transport
throws a clear sign-in error by design. Separately, Claude is not
officially supported in every region (e.g. Hong Kong); sign-in or
generation from an unsupported region may be refused by Anthropic.
This code does not circumvent that. Authenticated generation is not
yet device-verified: sign in → `testConnection` (org check) → one
short prompt, and capture the exact stage/HTTP error.

## Diagnostic checklist for new failures

- Error mentions stage? Page-load stage = session signed out or
  network; sending/streaming = protocol change or rate limit.
- Redirect to accounts.google.com in transport = WebView session
  expired → prompt re-login; don't retry-loop.
- HTTP 400 with code 138 from raw HTTP = expected; use transport.
- Claude HTTP 403 = raw-HTTP/`sessionKey`-only path, UA mismatch
  with login, or region refusal; use the WebView transport and check
  supported regions.
- Empty candidate text with HTTP 200 = parser drift; capture frame
  shape (names/structure only, no cookie values) and check
  `parseStreamResponse` indices (Gemini) / `ClaudeWebApi.parseSse`
  event shapes (Claude).

## 14. Claude: "timed out at stage: received N chars" (2026-12-11)
First real AI-report attempt: SSE started (1,313 chars received) but
the stream then stalled; the 110 s AbortController did **not**
interrupt `reader.read()` in WebView, and the Java-side 150 s latch
timeout discarded the partial body. **Fix:** bridge partial SSE
incrementally (`onPartial`) and salvage it on timeout; JS idle race
(75 s with no chunk → cancel reader, return partial); break on
`message_stop`/`[DONE]`; completion abort 240 s / Java latch 270 s
for long reports; empty-text errors now include an SSE event-type
summary (`ClaudeWebApi.summarizeSse`, counts only — no text/cookies)
so the next failure names what actually arrived (e.g. only
`message_start`/`ping` vs `text_delta`s).

## 15. Claude: report "TypeError: Failed to fetch", chat works (2026-12-11)
Same session, same transport: follow-up chat (small prompt, no chart)
generated fine, while the AI report (large evidence prompt + chart
PNG upload + `files:[file_uuid]`) failed with a bare
`TypeError: Failed to fetch`. The chart-upload/`files[]` shape is
best-effort from captures and unverified — treat it as the prime
suspect, ahead of prompt size. **Fix:** `generate()` retries once
text-only (no PNG) when the with-chart attempt fails, and JS errors
now carry the stage (`... (stage: sending completion)`) plus prompt
length on double failure, so the next report distinguishes upload,
completion, and prompt-size causes. Authenticated Claude generation
itself is now proven live via the chat path.

## 16. Claude: org fetch "Failed to fetch", chat still works (2026-12-11)
Report retry (text-only, prompt only 10,778 chars) failed at the very
first fetch: `TypeError: Failed to fetch (stage: resolving
organization)` — exonerating chart upload and prompt size. Follow-up
chat on the same session kept working. Likely race: JS starts
1.2 s after `onPageFinished` while the claude.ai SPA is still
navigating/redirecting, and the in-flight fetch is aborted by the
navigation. **Fix:** settle 2.5 s, wait in-page for
`location.hostname` to be claude.ai and `readyState !== 'loading'`,
absolute API URLs, and `fetchRetry` with backoff (org ×4,
create-conversation ×3, stage updates per retry). Completion fetch
is not blindly retried (would double-generate).

## 17. Claude: SecurityError reading document.cookie (2026-12-11)
`SecurityError: Failed to read the 'cookie' property from
'Document': Access is denied for this document. (stage: starting)`
— the transport JS ran in an opaque-origin error document (the
WebView URL still says claude.ai, so URL checks pass). Fetches from
an opaque origin also fail CORS-style as `TypeError: Failed to
fetch`, which explains entry 16. **Fix:** guard `document.cookie`
in try/catch (device-id falls back to a random UUID), assert
`location.hostname` is claude.ai after the settle wait and throw a
named error otherwise, and retry the whole generation once with a
fresh WebView on SecurityError / not-on-claude.ai / org-stage
failures. Attempt ladder: with-chart → text-only → text-only fresh
WebView.
