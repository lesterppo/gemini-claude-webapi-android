# Claude WebAPI on Android — sign-in, cookie extraction, generation

Use **Anthropic Claude from an Android app with no API key** — via the
claude.ai web app's own cookie-authenticated protocol, with in-app
sign-in and automatic `sessionKey` extraction. This is the Claude
counterpart of the Gemini path in the README; the core lesson is the
same: **generate inside the signed-in WebView, not from a raw HTTP
client.**

> Unofficial. This talks to undocumented Anthropic web endpoints with
> the user's own signed-in session. It can break when Anthropic changes
> the protocol, and heavy automated use can get an account flagged.
> For production/commercial use, prefer the official Anthropic API.
> Never ship anyone's cookies in your app — each user signs in with
> their own account, on their own device.

## Status — what is proven, what is not

- **Google sign-in inside the WebView: proven live on a real device
  (2026-12-06)**, after the login hardening below. Email-code login is
  the reliable fallback route.
- **Cookie extraction: proven live** — `sessionKey` + full cookie
  header extracted from the WebView jar, including the polling watcher
  fix for post-OAuth SPA redirects (see Troubleshooting).
- **Authenticated generation: proven live on a real device
  (2026-12-11)** via follow-up chat (small prompt, no chart). The
  large report prompt + chart PNG path still fails
  (`TypeError: Failed to fetch`) — see Troubleshooting 14–15;
  `generate()` now retries text-only. Earlier status was: The protocol
  shapes come from 2026 captures of the claude.ai web app (minimal
  completion body live-validated by a third party 2026-07-13;
  create-conversation-before-completion is required). The payload
  builders and SSE parser are unit-tested (`test/TestClaudeWebApi.java`,
  no login, no network). Treat the first real generation as a test:
  sign in → `testConnection` (org check, no generation) → one short
  prompt, and report the exact stage/error if it fails.
- **Region limits are real.** Claude is not officially supported in
  every region (e.g. Hong Kong is not in Anthropic's supported list).
  Sign-in/generation from an unsupported region may be refused. This
  code does not circumvent that.
- **No guest mode.** Without a signed-in session the transport throws
  a clear "sign in first" error. Nothing here logs in by itself, and
  no credentials are bundled.

## The one insight that matters

**Do not call claude.ai APIs from a raw HTTP client with an extracted
`sessionKey`.** Two independent walls:

1. `sessionKey` alone gets **HTTP 403** — the session also needs the
   Cloudflare/device cookies (`cf_clearance`, `__cf_bm`,
   `anthropic-device-id`, …) from the same browser jar.
2. Even with the full jar, raw HTTP stacks get **403 from Cloudflare
   TLS/client fingerprinting**.

> **Run the request inside the signed-in WebView via JS `fetch`.**
> Load `https://claude.ai` in a hidden WebView that shares the sign-in
> session and `fetch()` with `credentials: 'include'`. Anthropic sees
> a real browser session — because it is one.

Same WebView gotchas as Gemini:

1. **Attach the transport WebView to the activity window** (2×2 px,
   alpha 0). An unattached WebView throttles JS timers/network and the
   fetch never completes.
2. **Stream + abort + salvage partial.** Read the completion SSE
   with `r.body.getReader()`, keep stage callbacks, bridge the
   partial body incrementally (`onPartial`) and return it on
   timeout — AbortController does not reliably interrupt
   `reader.read()` in WebView (hit live 2026-12-11: stalled at
   1,313 chars, partial discarded). Add a JS idle race (75 s with
   no chunk → cancel reader, use partial), break on
   `message_stop`, and size timeouts for long generations
   (240 s abort / 270 s latch).
3. **Keep the transport UA identical to the login UA** (Chrome Android
   by default). `cf_clearance` is bound to the browser fingerprint
   that earned it; changing UA between login and generation can
   invalidate it.

## Architecture

```
┌──────────────────────────── Android app ────────────────────────────┐
│                                                                     │
│  1. ClaudeLoginDialog   Full-screen WebView → claude.ai/login.      │
│                         Chrome Android UA default (engine-aligned), │
│                         UA cycle as fallback, login hardening.      │
│                         After sign-in, extract sessionKey + full    │
│                         cookie header from CookieManager. Polling   │
│                         watcher handles post-OAuth SPA redirects;   │
│                         Extract button always tappable, with        │
│                         page + cookie-NAME diagnostics (no values). │
│                                                                     │
│  2. ClaudeWebTransport  PRIMARY generation path. Hidden, attached   │
│                         WebView loads claude.ai, JS fetch with      │
│                         credentials:'include':                      │
│                         GET /api/organizations → org UUID,          │
│                         discover model slug (unless configured),    │
│                         POST temporary conversation, optional PNG   │
│                         upload (best-effort), POST completion,      │
│                         stream SSE back via JavascriptInterface.    │
│                                                                     │
│  3. ClaudeWebApi        Pure protocol layer: create-conversation /  │
│                         completion payload builders, org/model      │
│                         parsing, SSE parser (text deltas; thinking  │
│                         deltas excluded), error parser.             │
│                         Unit-tested, no Android dependencies.       │
│                                                                     │
│  4. WebViewLoginHardening  Shared sign-in hardening (also usable    │
│                         for the Gemini dialog): UA-aligned JS       │
│                         fingerprint, accounts.google.com GET proxy  │
│                         without X-Requested-With, keyboard-safe     │
│                         dialog layout.                              │
└─────────────────────────────────────────────────────────────────────┘
```

## Sign-in that Google doesn't block

"Continue with Google" inside a WebView is stricter for Claude than
for Gemini: Google hard-blocked the embedded WebView
(`disallowed_useragent`, "目前無法登入帳戶" / "This browser or app may
not be secure") under both Firefox and Desktop Chrome UAs. What works:

- **Chrome Android UA by default** — it matches the Chromium engine
  underneath, so the JS fingerprint can be made consistent.
- **UA-aligned JS fingerprint** (`WebViewLoginHardening.fingerprintJs`):
  for Chrome, `userAgentData` brands (Google Chrome/Chromium), vendor
  and `window.chrome`; for Firefox, vendor/productSub/buildID and no
  `window.chrome`. Hide `navigator.webdriver` either way.
- **Proxy `accounts.google.com` GETs natively**
  (`WebViewLoginHardening.proxyGoogleGet`): Google detects embedded
  WebViews via the `X-Requested-With: <package>` header and the
  `"; wv"` UA marker. Re-issuing GETs without `X-Requested-With`,
  carrying the cookie jar both ways, removes that tell. POSTs cannot
  be proxied (`shouldInterceptRequest` has no body) and go direct.
- **Email-code login as the fallback**: "Continue with email" → code
  or link from Anthropic → auto-save. Keep an **Email login** button
  that resets to `claude.ai/login`, and intercept Google OAuth
  navigation with guidance if the block page appears.
- Explicit-height WebView (~68% of screen) and a **two-row dialog
  footer** — a single weighted row squeezes the Extract button to
  zero width next to a long UA label.

After sign-in, read cookies from `CookieManager.getCookie(...)` across
claude.ai origins:

- Extract **`sessionKey` + the full cookie header**, not `sessionKey`
  alone (see the 403 walls above). Save app-private only
  (`MODE_PRIVATE`, `allowBackup=false`), mask cookie fields in any
  settings UI (password transformation).
- **Poll for extraction**: after OAuth, the SPA may sit on `/login`
  with `sessionKey` already set and no `onPageFinished` auto-extract.
  Poll ~1.5 s; extract as soon as `sessionKey` exists off the login
  page, or after ~4.5 s even on `/login`. Keep Extract always
  tappable, with diagnostics showing page path + cookie **names**
  only.
- A manually pasted `sessionKey` can be injected into the WebView jar
  best-effort (`ClaudeLoginDialog.injectSessionKey`:
  `Domain=.claude.ai; Path=/; Secure`), but without the Cloudflare
  cookies it may still 403 — in-app sign-in is the supported route.
- The WebView session itself is the real credential for the
  transport; extracted cookies are for status/fallback. Clearing the
  web session clears the shared WebView cookie jar (Google + Claude
  both) — warn the user.

## Protocol summary (claude.ai web API)

All calls in-page via `fetch(..., {credentials: 'include'})`, header
`anthropic-client-platform: web_claude_ai`:

1. `GET /api/organizations` → organization UUID (first org).
   `ClaudeWebTransport.testConnection` stops here — a session check
   with no generation. Never log org data.
2. Model slug: configured value, else discover from the conversation
   list, else `ClaudeWebApi.DEFAULT_MODEL`. Slugs rotate; discovery
   beats hard-coding.
3. `POST /api/organizations/{org}/chat_conversations`
   `{uuid, name, is_temporary: true, model}` — temporary so app
   traffic doesn't pollute the user's history.
   Create-before-completion is required.
4. Optional image: `POST .../conversations/{id}/wiggle/upload-file`,
   then reference `files: [file_uuid]` in the completion. Best-effort
   from captures; failure degrades to text-only, never blocks.
5. `POST /api/organizations/{org}/chat_conversations/{id}/completion`
   with the minimal completion body from
   `ClaudeWebApi.buildCompletion` (prompt, model, timezone, …).
   Response is SSE; `ClaudeWebApi.parseSse` collects `text_delta`
   (and legacy completion) shapes and excludes thinking deltas.

## Files

- `src/main/java/com/example/claudewebapi/ClaudeLoginDialog.java` —
  sign-in dialog + `sessionKey`/full-header extraction, polling
  watcher, pasted-key injection, cookie-name diagnostics.
- `src/main/java/com/example/claudewebapi/ClaudeWebTransport.java` —
  WebView-fetch generation + `testConnection` org check.
- `src/main/java/com/example/claudewebapi/ClaudeWebApi.java` —
  pure payload builders / SSE parser (unit-tested).
- `src/main/java/com/example/claudewebapi/WebViewLoginHardening.java` —
  UA-aligned fingerprint, Google-accounts GET proxy, keyboard-safe
  dialog.
- `examples/ClaudeIntegrationExample.java` — minimal wiring.
- `test/TestClaudeWebApi.java` — JVM protocol tests (no login, no
  network): compile `ClaudeWebApi.java` + the test against an
  `org.json` jar and run it.

No Gradle required: plain `javac` against `android.jar` (org.json is
in the framework). Java 8 source level, lambdas + static nested
classes only (see AGENTS.md for the d8 inner-class NPE). Permissions:
`INTERNET` (+ `ACCESS_NETWORK_STATE` optional). minSdk 26+ as shipped.

## Privacy rules for forks/agents

- No real cookies, session keys, tokens, account emails, org UUIDs, or
  screenshots with unmasked cookie fields — ever — in code, docs,
  issues, or commits.
- Cookie values must never be logged. Log cookie **names**, stages,
  and HTTP status only. Diagnostics UI shows names, never values.
- Cookies are credentials: app-private storage, masked UI, no
  analytics, no transmission anywhere except Anthropic (and Google
  during Google sign-in).
- Each end user signs in with their own account on their own device.
  If Anthropic blocks the account or changes the protocol, degrade to
  a clear "sign in again / unavailable" state — don't retry-loop.

## License

MIT. Not affiliated with Anthropic. "Claude" is a trademark of
Anthropic.
