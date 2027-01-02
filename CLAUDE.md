# AVA Cinema Remote Companion — project notes for Claude

## Keep the two apps in sync (IMPORTANT)
There are **two separate front-end apps** that share the same behavior:

- **Desktop app** — `public/` (served by `server.js`, packaged with Electron via `main.js`).
- **Browser app** — `web/` (static files: `index.html`, `app.js`, `style.css`, `ava-bg.webp`), hosted on Cloudflare.

**When you change a feature, bug, wording, or look in one, make the matching change in the other too**, unless the feature cannot exist there. Then publish/deploy both so users of each get it automatically.

Browser-only limits (do NOT try to port these to `web/`): LAN discovery, direct LAN connections, the adb/scrcpy method, and the installer/"Update now" banner. The browser app is **relay-only**.

## Dealer Android app (`dealer-android/`)
A native, **relay-only** Kotlin port of the browser controller app (`web/app.js`) — a dealer installs it on their **own** phone/tablet to connect to, view and control remotes (distinct from the companion in `android/`, which runs *on* the remotes). Package `com.homeavpros.avadealer`. It speaks the same framed companion protocol (viewer role) and supports code pairing, live H.264 view (MediaCodec) + touch/keys, Dealer tools (push installer info, Lost Remote Tone, 10% Battery tone, Reachable), and self-update. Built by `.github/workflows/android-dealer.yml`, released as `dealer-latest` (`ava-remote-dealer.apk` + `dealer-version.json`); the app self-updates. It shares no features with the desktop/browser beyond the relay protocol, so **when you change the relay/companion protocol, update `web/app.js`, the companion, AND this app**. Not a Play track (sideload + self-update only).

## How each updates its users
- **Desktop:** run `node scripts/make-update.mjs <version> "<notes>" <minShell>`, then commit + push. Apps pick it up via the in-app update banner. A new installer is only needed when `minShell` must rise. Installers build on GitHub Actions: the Windows `.exe` via `.github/workflows/windows.yml` → `windows-latest` release (`AVA-Cinema-Remote-Companion-Desktop-Setup.exe`), and the Mac `.dmg` via `.github/workflows/mac.yml` → `mac-latest`. (Locally the Windows installer is `RM_EXTRACT_UNINSTALLER=1 npx electron-builder --win nsis --x64`.)

## Public website (`site/`)
Two self-contained pages for Home AV Pros to host on their own site (background image inlined as base64; not auto-deployed — the user uploads them):
- `site/index.html` — **Dealer portal**: downloads of the dealer control apps plus the Remote (companion) app. Buttons point at the browser app (Cloudflare URL) and the `windows-latest` / `mac-latest` / `dealer-latest` / `companion-latest` GitHub release assets. Keep these links in step with the release tags above. Links to `support.html`. Uses the Home AV Pros warm palette (ink `#0a0a0a` bg, cream text, `--sand #e8dcc0` accent) with Inter / Inter Tight (Google Fonts), modern landing-page layout (centered hero with italic accent word, pill buttons, framed app screenshots). App screenshots are inlined WebP (sources in /tmp/mock when rebuilding, regenerable).
- `site/support.html` — **Client (end-user) support**: on-page troubleshooting + how-to videos + contact, and the AVA Cinema Remote help **chat bubble** (wired to the `ava-help` Cloudflare worker, `https://ava-help.holy-dawn-5738.workers.dev`). The chat bubble lives here, not on the dealer page.
The chat bubble's CSS/HTML/JS in `support.html` is copied from the "AVA Cinema Remote | Home AV Pros" artifact; its brand vars are scoped to `#ava-help`.
- **Companion Android app:** `android/`, built by `.github/workflows/android.yml`, released as `companion-latest` (`ava-remote-companion.apk` + `ava-remote-setup.apk`). Remotes self-update.
- **Browser app:** the Cloudflare Worker `ava-remote-web` serves `web/` straight from the repo's `main` branch (≈1-minute cache). Just commit + push `web/`; the live site updates within a minute. Live at https://ava-remote-web.holy-dawn-5738.workers.dev

## Cloudflare (account sales@homeavpros.com)
- Relay Worker `ava-remote-relay` + Durable Object class `Room` (source in `relay/src/index.js`). Default relay URL baked into both apps and the companion: `https://ava-remote-relay.holy-dawn-5738.workers.dev`.
- Deploy via the Cloudflare MCP tools (`mcp__Cloudflare__execute`), not wrangler (the sandbox can't reach the Cloudflare API from the shell). The relay keeps its `ROOMS` Durable Object binding; no new migration when only the code changes.
- The relay's `/pair` endpoint sends CORS headers so the browser app can call it.

## Git
Commit as `user.name=homeavpros`. Push to `origin main`. Repo is public: `homeavpros/ava-cinema-remote-programming`.
