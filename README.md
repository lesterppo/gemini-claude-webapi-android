# gemini-webapi-android

Use **Google Gemini from an Android app with no API key** — via the
Gemini WebAPI (the same cookie-authenticated protocol the
gemini.google.com web app uses), with in-app Google sign-in and
automatic cookie extraction.

Proven live on a real device (2026-12-05): text chat, structured
JSON reports, and image (chart PNG) vision analysis all work.

> Unofficial. This talks to an undocumented Google web endpoint with
> the user's own signed-in session. It can break when Google changes
> the protocol, and heavy automated use can get an account flagged.
> For production/commercial use, prefer the official Gemini API.
> Never ship anyone's cookies in your app — each user signs in with
> their own account, on their own device.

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

## Architecture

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

## Sign-in that Google doesn't block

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

## Protocol summary (StreamGenerate)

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

## Files

- `src/main/java/com/example/geminiwebapi/GeminiLoginDialog.java` —
  sign-in dialog + cookie extraction. Programmatic UI, no resources.
- `src/main/java/com/example/geminiwebapi/GeminiWebTransport.java` —
  WebView-fetch generation (primary path).
- `src/main/java/com/example/geminiwebapi/GeminiWebApi.java` —
  protocol builder/parser + raw-HTTP fallback.
- `examples/IntegrationExample.java` — minimal wiring.
- `docs/TROUBLESHOOTING.md` — every failure we hit, in order, and
  the fix. Read this before debugging.
- `AGENTS.md` — instructions for AI coding agents.

No Gradle required: these compile with plain `javac` against
`android.jar` (org.json is in the framework). Java 8 source level,
lambdas + static nested classes only (see AGENTS.md for the d8
inner-class NPE). Permissions: `INTERNET` (+
`ACCESS_NETWORK_STATE` optional). minSdk 26+ as shipped.

## Privacy rules for forks/agents

- No real cookies, tokens, account emails, or screenshots with
  unmasked cookie fields — ever — in code, docs, issues, or commits.
- Cookie values must never be logged. Log names/stages/status only.
- Each end user signs in with their own account on their own device.

## License

MIT. Not affiliated with Google. "Gemini" is a trademark of Google.
