# gemini-claude-webapi-android

Use **Google Gemini and Anthropic Claude from an Android app with no
API key** — via each provider's WebAPI (the same cookie-authenticated
protocol the gemini.google.com / claude.ai web apps use), with in-app
sign-in and automatic session-cookie extraction.

- **Gemini:** proven live on a real device (2026-12-05): text chat,
  structured JSON reports, and image (chart PNG) vision analysis all
  work.
- **Claude:** Google sign-in and `sessionKey` extraction proven live
  on a real device (2026-12-06); authenticated generation **proven
  live (2026-12-11)** via follow-up chat. The large-prompt + chart
  PNG report path still fails (`TypeError: Failed to fetch`) and
  now retries text-only — see
  [docs/CLAUDE_WEBAPI.md](docs/CLAUDE_WEBAPI.md) and
  docs/TROUBLESHOOTING.md entries 14–15.

> Unofficial. This talks to undocumented Google/Anthropic web
> endpoints with the user's own signed-in session. It can break when
> either provider changes the protocol, and heavy automated use can
> get an account flagged. For production/commercial use, prefer the
> official Gemini / Anthropic APIs. Never ship anyone's cookies in
> your app — each user signs in with their own account, on their own
> device.

## The one insight that matters

**Do not POST StreamGenerate from a raw HTTP client.**
`HttpURLConnection` (and OkHttp) requests — even with perfect
cookies, tokens and headers — get:

```
HTTP 400  )]}' [["er",null,null,null,null,400,null,null,null,3],...]
          [["e",4,null,null,138]]
```

Google fingerprints the non-browser client (TLS/header shape).
Desktop tools get around this with browser-impersonating HTTP stacks
(e.g. curl_cffi). On Android the clean equivalent is:

> **Run the request inside the signed-in WebView via JS `fetch`.**
> Load `https://gemini.google.com/app` in a hidden WebView that
> shares the sign-in session, extract page tokens from the DOM, and
> `fetch()` StreamGenerate with `credentials: 'include'`. Google
> sees a real browser session — because it is one.

The same rule holds for Claude: `sessionKey` alone gets HTTP 403
(it needs the Cloudflare/device cookies from the same jar), and even
the full jar gets 403 from a raw HTTP stack. Generate inside the
signed-in claude.ai WebView instead — details in
[docs/CLAUDE_WEBAPI.md](docs/CLAUDE_WEBAPI.md).

Two WebView gotchas that will hang you forever if missed:

1. **Attach the WebView to the activity window** (2×2 px, alpha 0).
   An unattached WebView throttles JS timers/network and the fetch
   never completes — no error, just an infinite spinner.
2. **Read the response as a stream with an abort timeout.**
   StreamGenerate is a long-lived streaming response; awaiting
   `r.text()` can wait indefinitely. Read chunks with
   `r.body.getReader()`, abort after ~75 s, and use partial text if
   data already arrived. Add stage callbacks + a hard cap (~110 s)
   so failures report *where* they stalled.

## Architecture (Gemini)

```
┌──────────────────────────── Android app ────────────────────────────┐
│                                                                     │
│  1. GeminiLoginDialog   Full-screen WebView → Google sign-in        │
│                         (Firefox UA — see below). After login,      │
│                         extract __Secure-1PSID / __Secure-1PSIDTS   │
│                         + full cookie jar from CookieManager.       │
│                                                                     │
│  2. GeminiWebTransport  PRIMARY generation path. Hidden, attached   │
│                         WebView loads gemini.google.com/app, JS     │
│                         extracts SNlM0e/cfb2h/FdrFJe/TuX5cc/qKIAYe  │
│                         from the page, uploads optional PNG via     │
│                         content-push, POSTs StreamGenerate via      │
│                         fetch(credentials:'include'), streams the   │
│                         response back through a JavascriptInterface │
│                         bridge.                                     │
│                                                                     │
│  3. GeminiWebApi        Protocol layer: 81-slot inner request       │
│                         builder, StreamGenerate response parser,    │
│                         cookie parsing, RotateCookies, and a raw-   │
│                         HTTP fallback client (kept for completeness │
│                         — expect HTTP 400 from it on Android).      │
└─────────────────────────────────────────────────────────────────────┘
```

## Claude WebAPI (extraction tool + transport)

The Claude counterpart, in `com.example.claudewebapi`:

- **`ClaudeLoginDialog`** — full-screen WebView → `claude.ai/login`.
  Chrome Android UA by default (engine-aligned; Google blocks
  embedded WebViews harder on the Claude OAuth path than on Gemini),
  UA cycle + email-code fallback, shared login hardening
  (`WebViewLoginHardening`: UA-aligned JS fingerprint,
  `accounts.google.com` GET proxy without `X-Requested-With`).
  Extracts **`sessionKey` + full cookie header** — never `sessionKey`
  alone — with a polling watcher for post-OAuth SPA redirects and an
  always-tappable Extract button showing page + cookie-**name**
  diagnostics (never values). A pasted `sessionKey` can be injected
  best-effort.
- **`ClaudeWebTransport`** — generation inside the signed-in WebView
  via JS `fetch(credentials:'include')`, attached 2×2 alpha-0,
  streamed SSE + abort, stage diagnostics, transport UA kept
  identical to the login UA (`cf_clearance` is fingerprint-bound).
  Flow: `GET /api/organizations` → org UUID → discover model slug
  (unless configured) → `POST` temporary conversation → optional PNG
  upload (best-effort) → `POST` completion. `testConnection` does
  the org check only, no generation.
- **`ClaudeWebApi`** — pure payload builders + SSE parser (text
  deltas, thinking deltas excluded), unit-tested in
  `test/TestClaudeWebApi.java` with no login and no network.

Honest limits: **no guest mode** (sign-in required, nothing logs in
by itself, no bundled credentials); **region limits apply** (e.g.
Hong Kong is not Anthropic-supported — this code does not circumvent
that); **chart-image upload shape unverified** (generation retries
text-only when the with-chart attempt fails). Full write-up:
[docs/CLAUDE_WEBAPI.md](docs/CLAUDE_WEBAPI.md).

## Sign-in that Google doesn't block (Gemini)

Loading Google sign-in in a WebView with a Chrome/Android UA gets
the *"This browser or app may not be secure"*
(`disallowed_useragent`) block page. What works:

- **Firefox Android user agent** for the login WebView:
  `Mozilla/5.0 (Android 14; Mobile; rv:133.0) Gecko/133.0 Firefox/133.0`
- JS fingerprint spoof before page load: define `window.chrome`,
  hide `navigator.webdriver`.
- Start at
  `https://accounts.google.com/ServiceLogin?service=wise&continue=https://gemini.google.com/app`
- Offer a UA-cycle button (Firefox → Desktop Chrome → Chrome
  Android) as a fallback if Google changes its mind.

(For Claude's Google OAuth, Firefox was *not* enough — see
docs/CLAUDE_WEBAPI.md for the Chrome-Android + hardening route, with
email-code login as fallback.)

After sign-in, read cookies from `CookieManager.getCookie(...)`
across origins (`gemini.google.com`, `.google.com`,
`accounts.google.com`, …). Notes:

- `__Secure-1PSIDTS` often appears only after `gemini.google.com/app`
  loads and its rotation script runs — load `/app`, wait ~2.5 s,
  then extract (auto-capture loop).
- Save the **full cookie jar**, not just SID/TS, and mask cookie
  fields in any settings UI (password transformation). Cookies are
  credentials: app-private storage only, never log them, never put
  them in screenshots/bug reports.
- The WebView session itself is the real credential for the
  transport; extracted cookies are for status/fallback. If the
  WebView session signs out, generation must ask the user to sign
  in again — detect the redirect to `accounts.google.com`.

## Protocol summary (Gemini StreamGenerate)

`POST /_/BardChatUi/data/assistant.lamda.BardFrontendService/StreamGenerate?hl=<lang>&_reqid=<rand>&rt=c&bl=<cfb2h>&f.sid=<FdrFJe>`

Form fields: `at` = SNlM0e token (may be empty — SNlM0e has been
largely dead since mid-2026), `f.req` = `[null, "<inner JSON>"]`.

Inner request is an 81-slot array; the slots that matter:

| Slot | Value |
|---|---|
| 0 | `[prompt, 0, null, fileDataOrNull, null, null, 0]` |
| 1 | `[language]` e.g. `["en"]` — use the page's `TuX5cc` |
| 2 | conversation metadata `[cid, rid, rcid, null, null, null, null, null, null, ""]` (empty strings for new chat) |
| 45 | `1` = temporary chat (doesn't pollute the user's history) |
| 59 | request UUID (uppercase) |
| 79 | model number (`1` = default) |
| 80 | extended thinking flags when enabled |

Header `x-goog-ext-525005358-jspb` must be `["<same UUID as slot 59>",1]`.

Response: `)]}'`-prefixed, length-prefixed JSON frames. Candidate
text lives at `frame[0][2]` (a JSON string) → `[4][0][1][0]`;
the longest candidate wins. See `GeminiWebApi.parseStreamResponse`.

Image upload: `POST https://content-push.googleapis.com/upload`,
multipart part `file`, headers `X-Tenant-Id: bard-storage` and
`Push-ID: <qKIAYe or feeds/mcudyrk2a4khkz>`; the returned URL goes
into slot 0 as `[[[url], "chart.png"]]`. Do this fetch inside the
WebView too.

Cookie rotation: `POST https://accounts.google.com/RotateCookies`
with body `[000,"-0000000000000000000"]` mints a fresh
`__Secure-1PSIDTS`. If you rotate, persist the new TS immediately —
rotating and then losing the new value (e.g. on a failed generate)
poisons the stored session.

Claude protocol summary: see
[docs/CLAUDE_WEBAPI.md](docs/CLAUDE_WEBAPI.md#protocol-summary-claudeai-web-api).

## Files

Gemini (`com.example.geminiwebapi`):

- `src/main/java/com/example/geminiwebapi/GeminiLoginDialog.java` —
  sign-in dialog + cookie extraction. Programmatic UI, no resources.
- `src/main/java/com/example/geminiwebapi/GeminiWebTransport.java` —
  WebView-fetch generation (primary path).
- `src/main/java/com/example/geminiwebapi/GeminiWebApi.java` —
  protocol builder/parser + raw-HTTP fallback.
- `examples/IntegrationExample.java` — minimal Gemini wiring.

Claude (`com.example.claudewebapi`):

- `src/main/java/com/example/claudewebapi/ClaudeLoginDialog.java` —
  claude.ai sign-in dialog + `sessionKey`/full-header extraction.
- `src/main/java/com/example/claudewebapi/ClaudeWebTransport.java` —
  WebView-fetch generation + org-check `testConnection`.
- `src/main/java/com/example/claudewebapi/ClaudeWebApi.java` —
  pure payload builders / SSE parser.
- `src/main/java/com/example/claudewebapi/WebViewLoginHardening.java` —
  shared UA-aligned fingerprint + Google-accounts GET proxy.
- `examples/ClaudeIntegrationExample.java` — minimal Claude wiring.
- `test/TestClaudeWebApi.java` — JVM protocol tests, no login/network.

Docs:

- `docs/CLAUDE_WEBAPI.md` — Claude status, sign-in, extraction,
  protocol, privacy. Read before using the Claude classes.
- `docs/TROUBLESHOOTING.md` — every failure we hit (Gemini + Claude),
  in order, and the fix. Read this before debugging.
- `AGENTS.md` — instructions for AI coding agents.

No Gradle required: these compile with plain `javac` against
`android.jar` (org.json is in the framework). Java 8 source level,
lambdas + static nested classes only (see AGENTS.md for the d8
inner-class NPE). Permissions: `INTERNET` (+
`ACCESS_NETWORK_STATE` optional). minSdk 26+ as shipped.

## Privacy rules for forks/agents

- No real cookies, session keys, tokens, account emails, org UUIDs,
  or screenshots with unmasked cookie fields — ever — in code, docs,
  issues, or commits.
- Cookie values must never be logged. Log names/stages/status only.
- Cookies are credentials: app-private storage (`allowBackup=false`),
  masked UI, no analytics, no transmission anywhere except the
  provider the user signed in to (Google / Anthropic).
- Each end user signs in with their own account on their own device.

## License

MIT. Not affiliated with Google or Anthropic. "Gemini" is a trademark
of Google; "Claude" is a trademark of Anthropic.
