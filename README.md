# Multiplayer Tic-Tac-Toe - Java socket-programming edition

**CN project** · Name: Owais Tariq Sufi · USN: 1BG24CS117

A real-time **multiplayer** Tic-Tac-Toe / Gomoku-style game (2-6 players) written in **pure Java 17 with zero external libraries**.
The server is built directly on `java.net.ServerSocket` with its own **HTTP/1.1 parser** and its own **RFC 6455 WebSocket implementation**
(handshake, framing, masking, ping/pong, fragmentation, close codes). Gemini powers the AI coach.

```
Browser (HTML/CSS/JS)                         Java server  (one process, one TCP port)
 ┌────────────────────┐   HTTP/1.1 (REST)    ┌──────────────────────────────────────────────┐
 │ index.html         │ ───────────────────► │ WebServer  (ServerSocket accept loop,        │
 │ style.css          │                      │   thread per connection, hand-written parser) │
 │ script.js          │   WebSocket /ws      │   ├─ Api        REST: auth, profile, AI...    │
 │ features.js        │ ◄──────────────────► │   └─ Realtime   WebSocket game protocol       │
 └────────────────────┘   (JSON messages)    │        ├─ Room / RoomManager (game state)     │
                                             │        └─ Matchmaker (ELO-based Quick Match)  │
                                             │ Engine (minimax+heuristics) · Review · Gemini │
                                             │ Store (files) · Crypto (PBKDF2, JWT, SHA-1)   │
                                             └──────────────────────────────────────────────┘
```

## Quick start
Requirements: **JDK 17 or newer** (`javac -version`). Nothing else - no Maven, pip or npm to run the game.

```bash
./build.sh              # compiles to out/ and dist/tictactoe.jar            (Windows: build.bat)
cp .env.example .env    # then put your Gemini key in .env
./check-gemini.sh       # one real Gemini request - tells you exactly what works / what fails
./run.sh                # http://localhost:5000                              (Windows: run.bat)
```
Register two users in two browser windows to play online. On first start the server prints a generated **admin** password
(or set `ADMIN_PASSWORD`). The admin sees a **Server Monitor** button.

## Features
**Game modes:** vs AI (easy/medium/hard-minimax), local pass-and-play, online · 2-6 players · 3x3 / 5x5 / 7x7 · selectable win length.

**Online multiplayer (server-authoritative):**
* **Quick Match** - ELO-based matchmaking; the accepted rating gap starts at ±100 and widens every second, so nobody waits forever
* Rooms by code, **open-room lobby with live matches to Watch**, **invite links** (`/?room=CODE`), spectators, chat
* **Room options:** turn timer 5-60 s or **no limit**, **private rooms**
* **Resign**, **draw offers** (all active players must agree; max 3 per game), **rematch** (starter rotates, also after a resign)
* **Emotes** (10 quick reactions, bubble over the player), pause/resume, 30 s **reconnect grace** with automatic re-seating after reloads/network drops
* **Latency display** (RTT measured over the WebSocket) and a live **Network Inspector** that lists every WebSocket frame with its size - ideal for demonstrating the protocol

**Progression:** real ELO (also for N-player games), **rank tiers** (Bronze → Master), win streaks, **13 achievements**, ELO-history graph,
public **player profiles** (click any name), leaderboard with tiers.

**AI:**
* **AI Coach** - Gemini proposes a move + explanation; the local engine **validates it** (legal? respects forced win/block?) and replaces it if not, so a bad answer can never hurt you. Engine fallback when Gemini is unavailable.
* **Match Review** - every move of a finished game is rated (best / good / inaccuracy / mistake / blunder; exact minimax on 3x3), per-player accuracy, turning point, clickable move chips in the replay viewer, optional **Gemini commentary**
* Win-probability bar (Monte-Carlo) and a heatmap of the best cells

**Polish:**
* **Fits every screen** - the whole UI scales fluidly from the viewport (rem units + container-sized board): phones, tablets, laptops, desktops and 4K, portrait or landscape. On desktop the lobby and match screens fit with no page scroll; the 7x7 board always fits.
* **Gaming look** - 4 themes: *Cyber Arena* (default, black-violet with cyan/magenta neon), *Synthwave*, *Toxic Green* and *Daylight* (light); glowing pieces, neon panels, perspective grid backdrop.
* **Soundtrack** - a built-in synthwave track ("Neon Gridlock", 100 BPM, A minor) generated live with the Web Audio API (no audio files, works offline). Calm in the lobby, full drums during a match. Starts on your first click (browser autoplay rule); on/off + volume in Settings, a music button on every screen. Effects have their own volume.
* **Forms** - after *Register* succeeds the username/password fields are cleared and you type them again to *Log in* (they are also cleared on login and logout).
* Emoji or classic pieces, animations + confetti, vibration on phones, toasts, full **keyboard play** (arrows + Enter, `H` hint, `P` pause) and screen-reader labels, installable PWA manifest, no CDN dependencies (works offline on a LAN).

### Gemini setup
1. Create a key at <https://aistudio.google.com/apikey> → `.env`: `GEMINI_API_KEY=...`
2. `./check-gemini.sh` → it prints the model used, the answer, or the precise error (bad key / quota / no internet).
Model names change: by default the server tries `gemini-3.7-flash`, `3.5-flash`, `2.5-flash`, `2.0-flash` and remembers the first that exists. The key is sent in the `x-goog-api-key` header only.

## Socket-programming notes (for the CN report)
| Layer | Implementation |
|---|---|
| TCP server | `ServerSocket` accept loop, thread per connection, `TCP_NODELAY`, read time-outs, connection cap (`WebServer`) |
| HTTP/1.1 | Request line, headers, `Content-Length` bodies, 413/431 limits, CORS preflight, CSP + security headers, static files with traversal guard |
| WebSocket handshake | `Sec-WebSocket-Accept = base64(SHA-1(key + GUID))`, verified against the RFC 6455 example (`Crypto.wsAccept`) |
| WebSocket framing | 7/16/64-bit lengths, masking enforced, fragmentation, ping→pong, close codes 1000/1002/1008/1009 (`WsSession`) |
| Concurrency | reader thread + bounded-queue writer thread per socket (a slow client can never block a room); per-room locks; scheduled turn timers |
| Application protocol | JSON over WebSocket (below) |

**Client → server:** `auth` · `ping{t}` · `create_room{players,win,turnSeconds,private}` · `join_room{room,spectator}` · `leave_room` · `find_match{players}` · `cancel_match` ·
`make_move{index}` · `pause_toggle` · `resign` · `offer_draw` · `respond_draw{accept}` · `chat{msg}` · `emote{id}` · `rematch`
**Server → client:** `auth_ok` · `pong{t,server}` · `room_joined` · `state{...}` · `notification` · `chat` · `emote` · `achievements` · `queue_status` · `error{code,message}` · `kicked` · `left_room`

**REST:** `POST /register /login /save_match /ai_move /get_heatmap /ai_hint /review` · `GET /me /profile?user= /achievements /history /leaderboard /rooms /health /admin/dashboard`

## Testing - what was actually verified
```bash
./test.sh                                              # 100 Java tests: unit + integration over real sockets (JDK 17 and 21)
cd tests/frontend && npm install
node ui-e2e.test.js                                    # 21 UI tests in jsdom (fast)
node browser-e2e.test.js                               # 33 UI tests in REAL Chromium (fit-to-screen, two-browser online play, a11y, CSP)
```
* **Java (100):** HTTP/WebSocket protocol abuse (unmasked/oversized/fragmented frames, floods, malformed HTTP, traversal), full 2/3/6-player matches, timers, pause, reconnect/takeover, forfeits, Quick Match (incl. ELO windows, cancel), room options, resign/draw/emotes, achievements, profiles, review, a **mock Gemini server** (good/fenced/wrong/illegal/404-model/429/403/garbage), metrics, headers, 12 concurrent games, persistence.
* **Real Chromium (33):** the app fits with no page scroll on six laptop/desktop sizes (1024x600, 1280x600, 1536x730, 1180x760, 1920x940, 3840x1700), and phones/tablets/landscape fit with no sideways overflow (e.g. 390x844, 360x640) - including a lobby with match history; Quick Match between two browser sessions; moves/emotes/draw offers/resign/rematch; keyboard play; theme + skin persistence; register/login form clearing; soundtrack controls; profile, admin monitor, invite link, session restore; **no console errors or CSP violations**.
* **jsdom (21):** UI logic, forms, settings, music/effects controls.
* **Also checked:** builds and passes on **JDK 17** and **JDK 21**; Dockerfile passes **hadolint**; CI workflow passes **actionlint**; Dockerfile build/run steps were executed manually in a clean directory.
* **Not verifiable in the build environment:** a *live* Gemini call (no access to Google - the request format was checked against Google's current API docs and a mock; run `./check-gemini.sh`), `docker build` itself (no Docker daemon), and the Windows `.bat` scripts (no Windows; they use only `javac`/`jar`/`java` with CRLF line endings).

## Security notes
PBKDF2-SHA256 passwords · HS256 JWT · per-account login throttling · reserved admin name · strict **Content-Security-Policy** (no inline scripts) ·
all user text rendered with `textContent` (XSS-safe) · username allow-list · server-validated moves · replay-verified AI-game ELO · ELO farming guards (self-play, instant forfeits and instant agreed draws are unrated).

## Configuration (`.env` or environment)
`PORT` · `GEMINI_API_KEY` · `GEMINI_MODEL` · `GEMINI_TIMEOUT_SECONDS` · `ADMIN_USERNAME` · `ADMIN_PASSWORD` · `JWT_SECRET_KEY` · `TURN_SECONDS` ·
`RECONNECT_GRACE_SECONDS` · `MATCH_BASE_ELO_WINDOW` · `MATCH_WIDEN_PER_SECOND` · `TRUST_PROXY` (true behind Render/nginx) · `DATA_DIR` · `WEB_DIR`.
Data lives in `data/users.json` and `data/matches.jsonl`. Deploy: `docker compose up --build` or any JDK host; proxies must allow WebSocket upgrades on `/ws`.

## Deploying
The server is **one long-running Java process** that owns a TCP port, keeps every room in memory and holds WebSocket connections open for the whole match - so it needs a host that runs containers or processes. The included `Dockerfile` does this (JRE 17, non-root user, `TRUST_PROXY=true`, `/app/data` volume).

```bash
docker build -t tictactoe .
docker run -p 5000:5000 -v tictactoe-data:/app/data -e GEMINI_API_KEY=... -e JWT_SECRET_KEY=... tictactoe
```
Any Docker-capable host works (Render, Railway, Fly.io, a VPS...): point it at this repo, let it build the `Dockerfile`, expose port 5000 and add the variables from `.env.example` in the host's dashboard. Use a persistent disk/volume for `/app/data` or accounts reset on every deploy.

**Vercel:** Vercel Functions now accept WebSocket connections, but they close when the function reaches its maximum duration (300 s by default), and they run Vercel's own runtimes rather than this Java server. So the game server itself should stay on a container host above. Vercel is a good fit for the static front-end in `web/` only if the client is first changed to call a separate backend URL (backend URL setting, CORS and WebSocket origin allow-list on the server) - that is not done yet.

## Known limitations
* Old SQLite accounts are not migrated (different hash format) - re-register.
* AI-game ELO relies on a browser-submitted move log (replay-verified and rate-limited, but a determined user could fabricate a legal-looking win). Online ELO cannot be faked.
* One server process holds all rooms in memory.
