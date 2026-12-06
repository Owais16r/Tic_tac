/* =====================================================================
   Multiplayer Tic-Tac-Toe - browser client (core)
   Modes: AI (server engine), Local pass-and-play, Online (server-authoritative rooms over WebSocket)
   Relies on features.js (settings, sounds, toasts, inspector, profiles, emotes).
   ===================================================================== */
const BACKEND_URL = window.location.origin;
const symbols = ["X", "O", "\u25B3", "\u25A1", "\u2605", "\u2665"];   // X O triangle square star heart
const $ = (id) => document.getElementById(id);
const BASE_TITLE = 'Multiplayer Tic-Tac-Toe';

let board = [];
let currentPlayerIndex = 0;
let gameMode = 'ai';
let playerCount = 2;
let BOARD_SIZE = 3;
let WIN = 3;
let gameActive = false;
let gamePaused = false;
let roomCode = '';
let currentUser = null;
let authToken = null;
let isSpectator = false;
let moveHistoryLog = [];
let soundEnabled = true;
let heatmapActive = false;
let myPlayerIndex = 0;
let matchToken = 0;                 // bumped for every new/ended match so stale async callbacks can bail out
let localLast = -1, localWinCells = [];
let pendingAchievements = [];
let achievementCatalog = {};
let lastRoomSettings = null;
let pendingInvite = null;           // {room, spectate} from ?room=CODE
const online = { inRoom: false, state: null, moves: [] };

// ---------------------------------------------------------------- DOM references
let turnTimer = null;
let timeLeft = 10;
let timerTotal = 10;

const winAuth = $('window-auth');
const winSetup = $('window-setup');
const winGame = $('window-game');
const winLeaderboard = $('window-leaderboard');

const loginBtn = $('login-btn');
const registerBtn = $('register-btn');
const logoutBtn = $('logout-btn');
const authUsernameInput = $('auth-username');
const authPasswordInput = $('auth-password');
const authStatus = $('auth-status');
const displayUsername = $('display-username');
const displayElo = $('display-elo');
const tierBadge = $('tier-badge');
const connStatus = $('conn-status');
const soundToggleBtn = $('sound-toggle-btn');

const startMatchBtn = $('start-match-btn');
const pauseResumeBtn = $('pause-resume-btn');
const endMatchBtn = $('end-match-btn');
const resignBtn = $('resign-btn');
const drawBtn = $('draw-btn');
const backToSetupBtn = $('back-to-setup-btn');
const rematchBtn = $('rematch-btn');
const reviewGameBtn = $('review-game-btn');

const gameModeSelect = $('game-mode');
const playerCountSelect = $('player-count');
const aiDifficultySelect = $('ai-difficulty');
const winLengthContainer = $('win-length-container');
const winLengthSelect = $('win-length-select');
const rulesBox = $('rules-box');
const boardElement = $('board');
const statusMessage = $('status-message');
const participantsList = $('participants-list');
const spectatorCount = $('spectator-count');
const roomBadge = $('room-badge');
const copyInviteBtn = $('copy-invite-btn');

const createRoomBtn = $('create-room-btn');
const quickMatchBtn = $('quick-match-btn');
const quickMatchStatus = $('quick-match-status');
const turnTimerSelect = $('turn-timer-select');
const privateRoomCheck = $('private-room-check');
const joinRoomBtn = $('join-btn');
const spectateBtn = $('spectate-btn');
const roomCodeInput = $('room-code');
const roomDisplay = $('room-display');
const openRoomsList = $('open-rooms-list');
const refreshRoomsBtn = $('refresh-rooms-btn');

const chatInput = $('chat-input');
const sendChatBtn = $('send-chat-btn');
const chatBox = $('chat-box');
const timerDisplay = $('timer-display');
const timeRemainingSpan = $('time-remaining');
const timerTrack = $('timer-track');
const timerBarFill = $('timer-bar-fill');
const drawBar = $('draw-offer-bar');

const heatmapBtn = $('heatmap-btn');
const getHintBtn = $('get-hint-btn');
const hintText = $('ai-hint-text');
const aiProbBar = $('ai-prob-bar');
const probText = $('prob-text');
const matchResultSummary = $('match-result-summary');
const matchEloSummary = $('match-elo-summary');

function switchWindow(targetWin) {
    [winAuth, winSetup, winGame, winLeaderboard].forEach(w => w.classList.add('hidden'));
    targetWin.classList.remove('hidden');
    window.scrollTo(0, 0);
    if (typeof Music !== 'undefined') Music.setScene(targetWin === winGame ? 'game' : 'lobby');   // drums + full lead join during matches
}
function setStatusLine(el_, text, color) { el_.textContent = text; el_.style.color = color || ''; }
const sleep = (ms) => new Promise(r => setTimeout(r, ms));

function jsonHeaders() {
    const h = { 'Content-Type': 'application/json' };
    if (authToken) h['Authorization'] = `Bearer ${authToken}`;
    return h;
}

// ---------------------------------------------------------------- session persistence (per tab)
function saveSession() {
    try {
        if (authToken) sessionStorage.setItem('ttt.session', JSON.stringify({
            token: authToken, user: currentUser, room: online.inRoom ? roomCode : '', spectator: isSpectator
        }));
    } catch (e) { /* storage may be unavailable */ }
}
function clearSession() { try { sessionStorage.removeItem('ttt.session'); } catch (e) {} }
function loadSession() {
    try { return JSON.parse(sessionStorage.getItem('ttt.session') || 'null'); } catch (e) { return null; }
}

// ---------------------------------------------------------------- sound toggle
soundToggleBtn.addEventListener('click', () => {
    soundEnabled = !soundEnabled;
    soundToggleBtn.textContent = soundEnabled ? '\uD83D\uDD0A SFX: ON' : '\uD83D\uDD07 SFX: OFF';
    if (soundEnabled) playSound('click');
});

// ---------------------------------------------------------------- setup: rules / mode
function updateRulesUI() {
    const pCount = parseInt(playerCountSelect.value);
    const previous = winLengthSelect.value;
    winLengthSelect.innerHTML = '';
    let options, defaultWin;
    if (pCount === 2) {
        winLengthContainer.classList.add('hidden');
        BOARD_SIZE = 3; WIN = 3;
        rulesBox.textContent = 'Rules to Win (2 Players - 3x3): Align 3 consecutive symbols horizontally, vertically, or diagonally.';
        return;
    }
    winLengthContainer.classList.remove('hidden');
    if (pCount <= 4) { BOARD_SIZE = 5; options = [4, 5]; defaultWin = 4; }
    else { BOARD_SIZE = 7; options = [4, 5, 6]; defaultWin = 5; }
    options.forEach(val => {
        const opt = document.createElement('option');
        opt.value = val; opt.textContent = `${val} consecutive symbols`;
        winLengthSelect.appendChild(opt);
    });
    winLengthSelect.value = options.includes(parseInt(previous)) ? previous : String(defaultWin);
    WIN = parseInt(winLengthSelect.value);
    rulesBox.textContent = `Rules to Win (${pCount} Players - ${BOARD_SIZE}x${BOARD_SIZE}): Align ${WIN} consecutive symbols to win!`;
}

function updateModeUI() {
    const mode = gameModeSelect.value;
    if (mode === 'ai') { playerCountSelect.value = '2'; playerCountSelect.disabled = true; }
    else { playerCountSelect.disabled = false; }
    aiDifficultySelect.disabled = mode !== 'ai';
    updateRulesUI();
}

playerCountSelect.addEventListener('change', updateRulesUI);
gameModeSelect.addEventListener('change', updateModeUI);
winLengthSelect.addEventListener('change', () => {
    WIN = parseInt(winLengthSelect.value);
    rulesBox.textContent = `Rules to Win: Align ${WIN} consecutive matching symbols on the ${BOARD_SIZE}x${BOARD_SIZE} grid.`;
});

// ---------------------------------------------------------------- auth
function clearAuthFields() { authUsernameInput.value = ''; authPasswordInput.value = ''; }

async function handleRegister() {
    const username = authUsernameInput.value.trim();
    const password = authPasswordInput.value;
    if (!username || !password || username.length < 3 || password.length < 6) {
        setStatusLine(authStatus, 'Error: Username \u2265 3 chars, Password \u2265 6 chars.', 'var(--bad)'); return;
    }
    try {
        const response = await fetch(`${BACKEND_URL}/register`, { method: 'POST', headers: jsonHeaders(), body: JSON.stringify({ username, password }) });
        const data = await response.json();
        if (response.ok && data.success) {
            clearAuthFields();                                   // a finished registration must not leave the credentials lying in the form
            setStatusLine(authStatus, 'Account created! Now type your username and password to log in.', 'var(--good)');
            authUsernameInput.focus();
        } else setStatusLine(authStatus, data.message || 'Registration failed.', 'var(--bad)');
    } catch (e) { setStatusLine(authStatus, 'Server offline.', 'var(--bad)'); }
}

async function handleLogin() {
    const username = authUsernameInput.value.trim();
    const password = authPasswordInput.value;
    if (!username || !password) { setStatusLine(authStatus, 'Please enter your username and password.', 'var(--bad)'); return; }
    try {
        const response = await fetch(`${BACKEND_URL}/login`, { method: 'POST', headers: jsonHeaders(), body: JSON.stringify({ username, password }) });
        const data = await response.json();
        if (response.ok && data.success) enterApp(data.username || username, data.access_token, data.elo);
        else setStatusLine(authStatus, data.message || 'Invalid username or password.', 'var(--bad)');
    } catch (e) { setStatusLine(authStatus, 'Server offline.', 'var(--bad)'); }
}

function enterApp(username, token, elo) {
    currentUser = username;
    authToken = token;
    displayUsername.textContent = currentUser;
    if (elo !== undefined) displayElo.textContent = elo;
    clearAuthFields();                                           // nothing typed here survives a successful login
    authStatus.textContent = '';
    switchWindow(winSetup);
    saveSession();
    fetchProfile();
    fetchMatchHistory();
    fetchOpenRooms();
    loadAchievementCatalog();
    connectSocket();
}

function logout() {
    wsWantOpen = false;
    if (ws) { try { ws.close(); } catch (e) {} }
    resetOnline();
    stopLocalGame();
    resetQuickMatchUI();
    clearSession();
    authToken = null; currentUser = null;
    $('admin-btn').classList.add('hidden');
    setConn(false);
    clearAuthFields(); authStatus.textContent = '';
    switchWindow(winAuth);
}

registerBtn.addEventListener('click', handleRegister);
loginBtn.addEventListener('click', handleLogin);
logoutBtn.addEventListener('click', logout);
authPasswordInput.addEventListener('keypress', (e) => { if (e.key === 'Enter') handleLogin(); });
authUsernameInput.addEventListener('keypress', (e) => { if (e.key === 'Enter') authPasswordInput.focus(); });

async function fetchProfile() {
    try {
        const res = await fetch(`${BACKEND_URL}/me`, { headers: jsonHeaders() });
        if (res.status === 401) return false;
        const d = await res.json();
        if (d.success) {
            displayElo.textContent = d.elo;
            if (d.tier) { tierBadge.textContent = d.tier.icon; tierBadge.title = `${d.tier.name} tier`; }
            $('admin-btn').classList.toggle('hidden', !d.admin);
            return true;
        }
    } catch (e) {}
    return true;
}

async function loadAchievementCatalog() {
    try {
        const list = await (await fetch(`${BACKEND_URL}/achievements`)).json();
        achievementCatalog = {};
        list.forEach(a => { achievementCatalog[a.id] = a; });
    } catch (e) {}
}

// ---------------------------------------------------------------- WebSocket client
let ws = null;
let wsReady = false;
let wsWantOpen = false;
let wsBackoff = 500;
let wsPingTimer = null;
const wsQueue = [];

function setConn(on) {
    const rtt = NetLog.lastRtt();
    connStatus.textContent = on ? '\u25CF online' + (rtt !== null ? ` \u00B7 ${rtt} ms` : '') : '\u25CF offline';
    connStatus.className = 'conn ' + (on ? 'on' : 'off');
    NetLog.state = on ? 'open' : (wsWantOpen ? 'reconnecting' : 'closed');
    NetLog.renderStats();
}

function connectSocket() {
    if (!authToken) return;
    wsWantOpen = true;
    if (ws && (ws.readyState === WebSocket.CONNECTING || ws.readyState === WebSocket.OPEN)) return;
    const proto = window.location.protocol === 'https:' ? 'wss' : 'ws';
    ws = new WebSocket(`${proto}://${window.location.host}/ws`);
    const mine = ws;
    NetLog.state = 'connecting'; NetLog.renderStats();
    mine.onopen = () => { const m = JSON.stringify({ type: 'auth', token: authToken }); NetLog.record('out', m.replace(authToken, '\u2026token\u2026')); mine.send(m); };
    mine.onmessage = (e) => { NetLog.record('in', e.data); let m; try { m = JSON.parse(e.data); } catch (x) { return; } handleServerMessage(m); };
    mine.onclose = () => {
        if (ws !== mine) return;
        wsReady = false; setConn(false);
        clearInterval(wsPingTimer);
        if (wsWantOpen) { setTimeout(connectSocket, wsBackoff); wsBackoff = Math.min(wsBackoff * 2, 8000); }
    };
    mine.onerror = () => {};
}

function sendWS(obj, queueIfDown) {
    if (wsReady && ws && ws.readyState === WebSocket.OPEN) {
        const text = JSON.stringify(obj);
        NetLog.record('out', text);
        ws.send(text);
        return true;
    }
    if (queueIfDown) { wsQueue.push(obj); connectSocket(); return true; }
    return false;
}

function sendPing() { sendWS({ type: 'ping', t: Date.now() }); }

function onSocketAuthenticated(msg) {
    wsReady = true; wsBackoff = 500; setConn(true);
    if (msg.elo !== undefined) displayElo.textContent = msg.elo;
    if (msg.tier) tierBadge.textContent = msg.tier.icon;
    clearInterval(wsPingTimer);
    sendPing();
    wsPingTimer = setInterval(sendPing, 10000);
    // After a dropped connection (or a page reload) take our seat back.
    const saved = loadSession();
    if (online.inRoom && roomCode) sendWS({ type: 'join_room', room: roomCode, spectator: isSpectator });
    else if (pendingInvite) {
        const inv = pendingInvite; pendingInvite = null;
        try { history.replaceState(null, '', window.location.pathname); } catch (e) {}
        isSpectator = inv.spectate;
        sendWS({ type: 'join_room', room: inv.room, spectator: inv.spectate });
    } else if (saved && saved.room && !online.inRoom && !winSetup.classList.contains('hidden') && !wsQueue.length) {
        roomCode = saved.room; isSpectator = !!saved.spectator;
        sendWS({ type: 'join_room', room: saved.room, spectator: !!saved.spectator });
    }
    while (wsQueue.length) sendWS(wsQueue.shift());
}

function handleServerMessage(msg) {
    switch (msg.type) {
        case 'auth_ok': onSocketAuthenticated(msg); break;
        case 'pong': if (typeof msg.t === 'number' && msg.t > 0) { NetLog.rtt(Math.max(0, Date.now() - msg.t)); setConn(true); } break;
        case 'room_joined': onRoomJoined(msg); break;
        case 'state': handleState(msg); break;
        case 'notification': appendChat('SYSTEM', msg.message, true); break;
        case 'chat': appendChat(msg.username + (msg.role === 'spectator' ? ' (spectator)' : ''), msg.msg, false); break;
        case 'emote': showEmote(msg.seat, msg.id, msg.from); break;
        case 'achievements': onAchievements(msg.ids || []); break;
        case 'queue_status': onQueueStatus(msg); break;
        case 'left_room': break;
        case 'kicked': alert(msg.message || 'You were disconnected from the room.'); resetOnline(); switchWindow(winSetup); break;
        case 'error': onServerError(msg); break;
    }
}

function onServerError(msg) {
    if (msg.code === 'auth') {
        wsWantOpen = false;
        alert(msg.message);
        logout();
        return;
    }
    if (msg.code === 'move') { shakeBoard(); playSound('invalid'); buzz(60); }
    if (msg.code === 'queue') resetQuickMatchUI();
    if (msg.code === 'join' && !online.inRoom) {
        roomCode = '';
        saveSession();
        roomDisplay.textContent = msg.message;
        roomDisplay.style.color = 'var(--bad)';
        roomDisplay.classList.remove('hidden');
        return;
    }
    if (winGame.classList.contains('hidden')) {
        roomDisplay.textContent = msg.message;
        roomDisplay.style.color = 'var(--bad)';
        roomDisplay.classList.remove('hidden');
    } else {
        statusMessage.textContent = msg.message;
        toast(msg.message, 'bad');
    }
}

function shakeBoard() {
    boardElement.classList.remove('shake');
    void boardElement.offsetWidth;
    boardElement.classList.add('shake');
    setTimeout(() => boardElement.classList.remove('shake'), 350);
}

// ---------------------------------------------------------------- achievements
function onAchievements(ids) {
    ids.forEach((id, k) => {
        const a = achievementCatalog[id];
        setTimeout(() => { toast(`${a ? a.icon : '\uD83C\uDFC5'} Achievement unlocked: ${a ? a.name : id}`, 'gold', 4200); playSound('achievement'); buzz([30, 40, 30]); }, k * 600);
    });
    pendingAchievements = pendingAchievements.concat(ids);
    renderAchievementStrip();
}
function renderAchievementStrip() {
    const box = $('achievements-list');
    box.textContent = '';
    pendingAchievements.forEach(id => {
        const a = achievementCatalog[id];
        box.appendChild(el('span', 'ach-chip', `${a ? a.icon : '\uD83C\uDFC5'} ${a ? a.name : id}`));
    });
}

// ---------------------------------------------------------------- online rooms & quick match
function currentRoomSettings() {
    const players = parseInt(playerCountSelect.value);
    const win = players === 2 ? 3 : (parseInt(winLengthSelect.value) || (players <= 4 ? 4 : 5));
    return { players, win, turnSeconds: parseInt(turnTimerSelect.value), private: privateRoomCheck.checked };
}

function createRoom() {
    const s = currentRoomSettings();
    lastRoomSettings = s;
    if (!sendWS({ type: 'create_room', players: s.players, win: s.win, turnSeconds: s.turnSeconds, private: s.private }, true)) alert('Not connected to the server.');
}

function joinRoom(code, spectator) {
    code = (code || '').trim().toUpperCase();
    if (!code) { alert(spectator ? 'Enter room code to spectate.' : 'Enter room code.'); return; }
    isSpectator = spectator;
    sendWS({ type: 'join_room', room: code, spectator }, true);
}

createRoomBtn.addEventListener('click', createRoom);
joinRoomBtn.addEventListener('click', () => joinRoom(roomCodeInput.value, false));
spectateBtn.addEventListener('click', () => joinRoom(roomCodeInput.value, true));
roomCodeInput.addEventListener('keypress', (e) => { if (e.key === 'Enter') joinRoom(roomCodeInput.value, false); });
refreshRoomsBtn.addEventListener('click', fetchOpenRooms);

let searching = false, searchStart = 0, searchTimer = null, searchPlayers = 2;
quickMatchBtn.addEventListener('click', () => {
    if (searching) { sendWS({ type: 'cancel_match' }); resetQuickMatchUI(); return; }
    searchPlayers = parseInt(playerCountSelect.value);
    if (!sendWS({ type: 'find_match', players: searchPlayers }, true)) alert('Not connected to the server.');
});
function onQueueStatus(msg) {
    if (msg.state === 'searching') {
        searching = true; searchStart = Date.now(); searchPlayers = msg.players;
        quickMatchBtn.textContent = '\u2716 Cancel search';
        quickMatchStatus.classList.remove('hidden');
        clearInterval(searchTimer);
        const tick = () => { const s = Math.floor((Date.now() - searchStart) / 1000); quickMatchStatus.textContent = `\uD83D\uDD0D Searching for a ${searchPlayers}-player match with similar rating\u2026 ${Math.floor(s / 60)}:${String(s % 60).padStart(2, '0')}`; };
        tick(); searchTimer = setInterval(tick, 1000);
    } else if (msg.state === 'found') {
        resetQuickMatchUI();
        toast('\u26A1 Match found!', 'good'); playSound('join');
    } else {
        resetQuickMatchUI();
    }
}
function resetQuickMatchUI() {
    searching = false; clearInterval(searchTimer);
    quickMatchBtn.textContent = '\u26A1 Quick Match';
    quickMatchStatus.classList.add('hidden');
}

function onRoomJoined(msg) {
    gameMode = 'online';
    online.inRoom = true;
    roomCode = msg.room;
    isSpectator = msg.role === 'spectator';
    myPlayerIndex = msg.seat;
    playerCount = msg.players; BOARD_SIZE = msg.size; WIN = msg.win;
    matchToken++;
    online.moves = []; online.state = null;
    saveSession();
    resetQuickMatchUI();
    roomDisplay.style.color = '';
    roomDisplay.textContent = isSpectator ? `Spectating Room: ${roomCode}` : `Room Code: ${roomCode}`;
    roomDisplay.classList.remove('hidden');
    roomBadge.textContent = `ROOM ${roomCode}`;
    roomBadge.classList.remove('hidden');
    copyInviteBtn.classList.remove('hidden');
    chatBox.innerHTML = '';
    hintText.classList.add('hidden');
    heatmapActive = false; heatmapBtn.classList.remove('active');
    gameActive = false; gamePaused = false;
    clearInterval(turnTimer); timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
    participantsList.innerHTML = ''; spectatorCount.textContent = '';
    statusMessage.textContent = `Joined room ${roomCode}\u2026`;       // replaced as soon as the first state arrives
    setProbability(50);
    pendingAchievements = []; renderAchievementStrip();
    buildBoardDom(BOARD_SIZE);
    buildEmoteBar((id) => sendWS({ type: 'emote', id }));
    $('emote-bar').classList.remove('hidden');
    switchWindow(winGame);
    updateGameButtons();
    if (Settings.data.inspector) NetUI.show();
    playSound('join');
}

function resetOnline() {
    online.inRoom = false; online.state = null; online.moves = [];
    roomCode = ''; isSpectator = false;
    roomDisplay.classList.add('hidden');
    roomBadge.classList.add('hidden'); copyInviteBtn.classList.add('hidden');
    $('emote-bar').classList.add('hidden'); drawBar.classList.add('hidden');
    clearInterval(turnTimer);
    timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
    gameActive = false; gamePaused = false;
    matchToken++;
    saveSession();
    document.title = BASE_TITLE;
}

copyInviteBtn.addEventListener('click', async () => {
    const link = `${window.location.origin}/?room=${roomCode}`;
    try { await navigator.clipboard.writeText(link); toast('\uD83D\uDD17 Invite link copied', 'good'); }
    catch (e) { toast(link, '', 6000); }
});

async function fetchOpenRooms() {
    try {
        const res = await fetch(`${BACKEND_URL}/rooms`);
        const rooms = await res.json();
        openRoomsList.innerHTML = '';
        if (!Array.isArray(rooms) || rooms.length === 0) {
            openRoomsList.appendChild(el('li', 'muted', 'No open rooms right now. Create one or try Quick Match!'));
            return;
        }
        rooms.forEach(r => {
            const li = document.createElement('li');
            const info = el('span', null, `${r.room} \u00B7 ${r.host} \u00B7 ${r.seated}/${r.players}p \u00B7 ${r.size}x${r.size} \u00B7 ${r.turnSeconds ? r.turnSeconds + 's' : '\u221E'}`);
            const pill = el('span', 'pill ' + (r.open ? 'open' : 'live'), r.open ? 'OPEN' : (r.spectators ? `LIVE \u00B7 \uD83D\uDC41${r.spectators}` : 'LIVE'));
            const btn = el('button', 'btn btn-secondary btn-small', r.open ? 'Join' : 'Watch');
            btn.addEventListener('click', () => joinRoom(r.room, !r.open));
            li.appendChild(info); li.appendChild(pill); li.appendChild(btn);
            openRoomsList.appendChild(li);
        });
    } catch (e) {}
}
setInterval(() => { if (authToken && !winSetup.classList.contains('hidden')) fetchOpenRooms(); }, 5000);

// ---------------------------------------------------------------- board DOM (accessible grid)
let focusIndex = 0;
function buildBoardDom(size) {
    boardElement.style.setProperty('--grid-size', size);
    boardElement.innerHTML = '';
    boardElement.setAttribute('aria-rowcount', size); boardElement.setAttribute('aria-colcount', size);
    focusIndex = 0;
    for (let i = 0; i < size * size; i++) {
        const cell = document.createElement('div');
        cell.classList.add('cell');
        cell.dataset.index = i;
        cell.setAttribute('role', 'gridcell');
        cell.tabIndex = i === 0 ? 0 : -1;
        cell.setAttribute('aria-label', `Row ${Math.floor(i / size) + 1}, column ${i % size + 1}, empty`);
        cell.addEventListener('click', () => handleCellClick(i));
        cell.addEventListener('focus', () => { focusIndex = i; });
        cell.addEventListener('keydown', (e) => onCellKey(e, i));
        boardElement.appendChild(cell);
    }
}

function onCellKey(e, i) {
    const n = BOARD_SIZE; let next = -1;
    if (e.key === 'ArrowRight') next = (i % n < n - 1) ? i + 1 : i;
    else if (e.key === 'ArrowLeft') next = (i % n > 0) ? i - 1 : i;
    else if (e.key === 'ArrowDown') next = (i + n < n * n) ? i + n : i;
    else if (e.key === 'ArrowUp') next = (i - n >= 0) ? i - n : i;
    else if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); handleCellClick(i); return; }
    if (next >= 0) {
        e.preventDefault();
        const cells = boardElement.children;
        cells[i].tabIndex = -1; cells[next].tabIndex = 0; cells[next].focus();
    }
}

function cellEl(i) { return boardElement.children[i]; }
function symClass(sym) { const k = symbols.indexOf(sym); return k < 0 ? '' : `sym-${k}`; }

function paintCell(i, sym) {
    const c = cellEl(i);
    if (!c) return;
    const wasEmpty = !c.classList.contains('taken');
    const had = c.dataset.sym || '';
    c.className = 'cell';
    c.textContent = '';
    delete c.dataset.sym;
    const n = BOARD_SIZE;
    if (sym !== ' ') {
        c.classList.add('taken'); const sc = symClass(sym); if (sc) c.classList.add(sc);
        c.style.background = '';
        c.dataset.sym = sym;
        const piece = el('span', 'piece', symText(sym));
        if (!wasEmpty && had === sym) piece.style.animation = 'none';       // do not replay the pop on repaint
        c.appendChild(piece);
    }
    c.setAttribute('aria-label', `Row ${Math.floor(i / n) + 1}, column ${i % n + 1}, ${sym === ' ' ? 'empty' : sym}`);
    if (i === focusIndex) c.tabIndex = 0;
}

/** Repaints every board after a skin change. */
function repaintBoards() {
    if (online.inRoom && online.state) applyOnlineBoard(online.state);
    else if (board.length && boardElement.children.length === board.length) {
        board.forEach((v, i) => paintCell(i, v));
        if (localLast >= 0 && cellEl(localLast)) cellEl(localLast).classList.add('last');
        localWinCells.forEach(i => cellEl(i) && cellEl(i).classList.add('win'));
    }
    if (!$('replay-modal').classList.contains('hidden')) renderReplayStep();
}

// ---------------------------------------------------------------- online state rendering
function applyOnlineBoard(st) {
    const winCells = new Set(st.line || []);
    for (let i = 0; i < st.board.length; i++) {
        paintCell(i, st.board[i]);
        const c = cellEl(i);
        if (winCells.has(i)) c.classList.add('win');
        else if (i === st.lastMove) c.classList.add('last');
        c.classList.toggle('locked', st.status !== 'active' || st.you < 0 || st.turn !== st.you);
    }
}

function handleState(st) {
    if (!online.inRoom || st.room !== roomCode) return;
    const prev = online.state;
    online.state = st;
    BOARD_SIZE = st.size; WIN = st.win; playerCount = st.players;
    board = st.board.slice();
    currentPlayerIndex = st.turn;
    myPlayerIndex = st.you; isSpectator = st.you < 0;
    gamePaused = st.status === 'paused';
    gameActive = st.status === 'active' || st.status === 'paused';

    if (boardElement.children.length !== st.size * st.size) buildBoardDom(st.size);
    const newGame = !prev || prev.game !== st.game;
    if (newGame) { online.moves = []; hintText.classList.add('hidden'); heatmapActive = false; heatmapBtn.classList.remove('active'); pendingAchievements = []; renderAchievementStrip(); }
    if (st.moves === 0) online.moves = [];
    if (prev && st.moves > prev.moves && st.lastMove >= 0) {                 // client-side move log (used for instant review)
        online.moves.push({ index: st.lastMove, symbol: st.board[st.lastMove] });
        const who = st.board[st.lastMove]; playSound('move', Math.max(0, symbols.indexOf(who)));
    }
    applyOnlineBoard(st);

    renderOnlineParticipants(st);
    statusMessage.textContent = onlineStatusText(st);
    syncServerTimer(st);
    updateGameButtons();
    updateDrawBar(st);
    if (st.status !== 'waiting') refreshAnalysis();

    // "your turn" cue
    const myTurn = st.status === 'active' && st.you >= 0 && st.turn === st.you;
    if (myTurn && (!prev || prev.turn !== st.turn || prev.status !== 'active')) {
        if (prev) { playSound('turn'); buzz(40); }
        if (document.hidden) document.title = '\u2757 Your turn - ' + BASE_TITLE;
    }

    if (st.status === 'finished') {
        if (!prev || prev.status !== 'finished' || prev.game !== st.game) {
            const iWon = st.you >= 0 && st.winner === st.you;
            const iLost = st.you >= 0 && st.winner >= 0 && st.winner !== st.you;
            playSound(st.draw ? 'draw' : iLost ? 'lose' : 'win');
            if (iWon) { confetti(); buzz([60, 40, 60]); }
            const token = matchToken, g = st.game;
            setTimeout(() => { if (token === matchToken && online.state && online.state.status === 'finished' && online.state.game === g) showOnlineResult(online.state); }, 1400);
        }
    } else if (!winLeaderboard.classList.contains('hidden')) {
        switchWindow(winGame);              // rematch started while the result was showing
    }
}

document.addEventListener('visibilitychange', () => { if (!document.hidden) document.title = BASE_TITLE; });

function onlineStatusText(st) {
    const seat = (i) => (st.seats[i] && !st.seats[i].empty) ? st.seats[i].name : `Player ${i + 1}`;
    if (st.status === 'waiting') {
        const seated = st.seats.filter(s => !s.empty).length;
        return `Waiting for players (${seated}/${st.players}). Share room code ${st.room}`;
    }
    if (st.status === 'paused') return 'Game Paused.';
    if (st.status === 'finished') {
        if (st.draw) return 'Match Draw!';
        if (st.winner >= 0) return `${seat(st.winner)} (${st.symbols[st.winner]}) Wins!`;
        return 'Match abandoned.';
    }
    if (st.you === st.turn) return `Your turn (${st.symbols[st.turn]})!`;
    return `${seat(st.turn)}'s turn (${st.symbols[st.turn]})`;
}

function renderOnlineParticipants(st) {
    participantsList.innerHTML = '';
    st.seats.forEach((s, i) => {
        const div = document.createElement('div');
        div.className = 'participant';
        div.dataset.seat = i;
        if (st.status === 'active' && st.turn === i) div.classList.add('turn');
        if (i === st.you) div.classList.add('me');
        const left = el('span', 'pname');
        if (s.empty) {
            left.textContent = 'Waiting for player\u2026'; left.classList.add('muted');
        } else {
            if (!s.active) div.classList.add('out');
            left.appendChild(el('span', 'dot ' + (s.connected ? 'on' : 'off')));
            const nm = el('strong', null, s.name);
            left.appendChild(document.createTextNode((s.tier || '') + ' '));
            left.appendChild(nm);
            left.appendChild(document.createTextNode((i === st.you ? ' (you)' : '') + ' \u00B7 ' + s.elo));
            left.classList.add('link'); left.title = 'View profile';
            left.addEventListener('click', () => openProfile(s.account));
        }
        const sym = el('strong', 'psym sym-' + i, symText(s.symbol));
        div.appendChild(left); div.appendChild(sym);
        participantsList.appendChild(div);
    });
    spectatorCount.textContent = st.spectators > 0 ? `\uD83D\uDC41 ${st.spectators} spectator${st.spectators > 1 ? 's' : ''}` : '';
}

function updateGameButtons() {
    const isOnline = gameMode === 'online';
    const st = online.state;
    const live = isOnline && st && !isSpectator && (st.status === 'active' || st.status === 'paused');
    if (isOnline) {
        pauseResumeBtn.disabled = isSpectator || !st || (st.status !== 'active' && st.status !== 'paused');
        getHintBtn.disabled = isSpectator;
    } else {
        pauseResumeBtn.disabled = false; getHintBtn.disabled = false;
    }
    resignBtn.classList.toggle('hidden', !live);
    drawBtn.classList.toggle('hidden', !live);
    drawBtn.disabled = !st || st.status !== 'active' || st.drawOffer >= 0;
    pauseResumeBtn.textContent = gamePaused ? 'Resume Game' : 'Pause Game';
}

function updateDrawBar(st) {
    const offer = st.drawOffer;
    if (offer < 0 || st.status !== 'active' || st.you < 0 || !st.seats[st.you] || !st.seats[st.you].active) { drawBar.classList.add('hidden'); return; }
    const offerer = st.seats[offer] ? st.seats[offer].name : 'A player';
    const voted = (st.drawVotes || []).includes(st.you);
    $('draw-offer-text').textContent = voted ? 'Draw offered \u2013 waiting for the other player(s)\u2026' : `\uD83E\uDD1D ${offerer} offers a draw`;
    $('draw-accept-btn').classList.toggle('hidden', voted);
    $('draw-decline-btn').classList.toggle('hidden', voted);
    if (drawBar.classList.contains('hidden') && !voted) { playSound('turn'); toast(`${offerer} offers a draw`, ''); }
    drawBar.classList.remove('hidden');
}
drawBtn.addEventListener('click', () => sendWS({ type: 'offer_draw' }));
$('draw-accept-btn').addEventListener('click', () => sendWS({ type: 'respond_draw', accept: true }));
$('draw-decline-btn').addEventListener('click', () => sendWS({ type: 'respond_draw', accept: false }));
resignBtn.addEventListener('click', () => { if (confirm('Resign this match? Your opponents win, but you can stay and watch.')) sendWS({ type: 'resign' }); });

// server-driven countdown (display only; the server enforces the deadline)
function syncServerTimer(st) {
    clearInterval(turnTimer);
    if (st.status === 'active' || st.status === 'paused') {
        timerTotal = st.turnSeconds || 0;
        timerDisplay.classList.remove('hidden');
        if (!timerTotal) {
            timeRemainingSpan.textContent = '\u221E'; timerDisplay.classList.remove('low'); timerTrack.classList.add('hidden');
            return;
        }
        timeLeft = st.timeLeft;
        timerTrack.classList.remove('hidden');
        renderTime();
        if (st.status === 'active') {
            turnTimer = setInterval(() => {
                timeLeft = Math.max(0, timeLeft - 1); renderTime();
                if (timeLeft > 0 && timeLeft <= 3 && st.you >= 0 && st.turn === st.you) { playSound('tick'); buzz(15); }
            }, 1000);
        }
    } else {
        timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
    }
}
function renderTime() {
    timeRemainingSpan.textContent = timeLeft;
    timerDisplay.classList.toggle('low', timeLeft <= 3);
    if (timerTotal > 0) { timerBarFill.style.width = Math.max(0, Math.min(100, (timeLeft / timerTotal) * 100)) + '%'; timerBarFill.classList.toggle('low', timeLeft <= 3); }
}

async function showOnlineResult(st) {
    const seat = (i) => st.seats[i] ? st.seats[i].name : `Player ${i + 1}`;
    matchResultSummary.textContent = 'Result: ' + (st.draw ? 'Draw' : st.winner >= 0 ? `${seat(st.winner)} (${st.symbols[st.winner]}) wins` : 'Abandoned');
    const deltas = Object.entries(st.elo || {});
    matchEloSummary.textContent = deltas.length ? 'ELO: ' + deltas.map(([n, d]) => `${n} ${d >= 0 ? '+' : ''}${d}`).join(' \u00B7 ') : (st.reason ? `Ended: ${st.reason} (unrated)` : '');
    rematchBtn.classList.toggle('hidden', st.you < 0);
    reviewGameBtn.classList.toggle('hidden', st.moves === 0);
    renderAchievementStrip();
    await Promise.all([fetchLeaderboardModal(), fetchProfile()]);
    if (!online.state || online.state.status !== 'finished') return;      // a rematch started while loading
    switchWindow(winLeaderboard);
}

// ---------------------------------------------------------------- starting matches
startMatchBtn.addEventListener('click', () => {
    gameMode = gameModeSelect.value;
    playerCount = parseInt(playerCountSelect.value);
    if (gameMode === 'ai') { playerCount = 2; BOARD_SIZE = 3; WIN = 3; }
    else if (playerCount === 2) { BOARD_SIZE = 3; WIN = 3; }
    else if (playerCount <= 4) { BOARD_SIZE = 5; WIN = parseInt(winLengthSelect.value) || 4; }
    else { BOARD_SIZE = 7; WIN = parseInt(winLengthSelect.value) || 5; }

    if (gameMode === 'online') {
        if (online.inRoom) switchWindow(winGame); else createRoom();
        return;
    }
    if (online.inRoom) { sendWS({ type: 'leave_room' }); resetOnline(); }
    initializeLocalMatch();
});

function initializeLocalMatch() {
    matchToken++;
    switchWindow(winGame);
    buildBoardDom(BOARD_SIZE);
    board = Array(BOARD_SIZE * BOARD_SIZE).fill(' ');
    currentPlayerIndex = 0; gameActive = true; gamePaused = false; moveHistoryLog = []; heatmapActive = false;
    localLast = -1; localWinCells = [];
    isSpectator = false; myPlayerIndex = 0;
    heatmapBtn.classList.remove('active');
    hintText.classList.add('hidden');
    chatBox.innerHTML = '';
    appendChat('SYSTEM', 'Chat is available in online rooms.', true);
    roomBadge.classList.add('hidden'); copyInviteBtn.classList.add('hidden');
    $('emote-bar').classList.add('hidden'); drawBar.classList.add('hidden');
    spectatorCount.textContent = '';
    pendingAchievements = []; renderAchievementStrip();
    updateGameButtons();
    renderParticipantsSidebar();
    statusMessage.textContent = `Match Live! Player 1 (${symbols[0]}) turn.`;
    refreshAnalysis();
    startTimer();
    if (Settings.data.inspector) NetUI.show();
}

function stopLocalGame() {
    gameActive = false; gamePaused = false;
    clearInterval(turnTimer);
    timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
    matchToken++;
}

function renderParticipantsSidebar() {
    participantsList.innerHTML = '';
    for (let i = 0; i < playerCount; i++) {
        const div = document.createElement('div');
        div.className = 'participant' + (gameActive && i === currentPlayerIndex ? ' turn' : '');
        div.dataset.seat = i;
        const label = gameMode === 'ai' ? (i === 0 ? 'You' : `AI (${aiDifficultySelect.value})`) : `Player ${i + 1}`;
        div.appendChild(el('span', 'pname', label));
        div.appendChild(el('strong', 'psym sym-' + i, symText(symbols[i])));
        participantsList.appendChild(div);
    }
}

// ---------------------------------------------------------------- pause / end
pauseResumeBtn.addEventListener('click', () => {
    if (gameMode === 'online') { sendWS({ type: 'pause_toggle' }); return; }
    if (!gameActive) return;
    gamePaused = !gamePaused;
    if (gamePaused) {
        clearInterval(turnTimer); timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
        statusMessage.textContent = 'Game Paused.';
    } else {
        statusMessage.textContent = 'Game Resumed!';
        startTimer();
    }
    updateGameButtons();
});

endMatchBtn.addEventListener('click', () => {
    if (gameMode === 'online') {
        const st = online.state;
        if (st && !isSpectator && (st.status === 'active' || st.status === 'paused') &&
            !confirm('Leave the match? You will forfeit and your opponents continue without you.')) return;
        sendWS({ type: 'leave_room' });
        resetOnline();
    } else {
        stopLocalGame();
    }
    switchWindow(winSetup);
    fetchMatchHistory(); fetchOpenRooms(); fetchProfile();
});

backToSetupBtn.addEventListener('click', () => {
    if (gameMode === 'online' && online.inRoom) { sendWS({ type: 'leave_room' }); resetOnline(); }
    switchWindow(winSetup);
    fetchMatchHistory(); fetchOpenRooms();
});

rematchBtn.addEventListener('click', () => sendWS({ type: 'rematch' }));

// ---------------------------------------------------------------- local / AI turn timer
function startTimer() {
    clearInterval(turnTimer);
    if (gameMode === 'online') return;
    if (!gameActive || gamePaused) return;
    if (gameMode === 'ai' && currentPlayerIndex === 1) { timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden'); return; }
    timeLeft = 10; timerTotal = 10; renderTime();
    timerDisplay.classList.remove('hidden'); timerTrack.classList.remove('hidden');
    const token = matchToken;
    turnTimer = setInterval(() => {
        if (token !== matchToken || !gameActive || gamePaused) { clearInterval(turnTimer); timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden'); return; }
        timeLeft--; renderTime();
        if (timeLeft > 0 && timeLeft <= 3) playSound('tick');
        if (timeLeft <= 0) { clearInterval(turnTimer); handleTimeOut(); }
    }, 1000);
}

async function handleTimeOut() {
    if (!gameActive || gamePaused) return;
    currentPlayerIndex = (currentPlayerIndex + 1) % playerCount;
    renderParticipantsSidebar();
    statusMessage.textContent = 'Turn timed out! Next player turn.';
    if (gameMode === 'ai' && currentPlayerIndex === 1) { await processAIMove(); return; }   // the AI must still answer
    startTimer();
}

// ---------------------------------------------------------------- clicking cells
async function handleCellClick(index) {
    if (isSpectator && gameMode === 'online') return;
    if (!gameActive || gamePaused) return;
    if (board[index] !== ' ') { shakeBoard(); playSound('invalid'); return; }

    if (gameMode === 'online') {
        if (currentPlayerIndex !== myPlayerIndex) { statusMessage.textContent = 'Not your turn!'; shakeBoard(); playSound('invalid'); return; }
        sendWS({ type: 'make_move', index });          // server validates and broadcasts the new state
        return;
    }
    if (gameMode === 'ai' && currentPlayerIndex !== 0) return;

    const sym = symbols[currentPlayerIndex];
    moveHistoryLog.push({ index, symbol: sym });
    makeMoveLocally(index, sym);
    if (gameMode === 'ai' && gameActive && !gamePaused && currentPlayerIndex === 1) {
        await processAIMove();
    }
}

function makeMoveLocally(index, symbol) {
    board[index] = symbol;
    paintCell(index, symbol);
    document.querySelectorAll('.cell.last').forEach(c => c.classList.remove('last'));
    cellEl(index).classList.add('last'); localLast = index;
    playSound('move', Math.max(0, symbols.indexOf(symbol)));
    buzz(12);

    if (check_win(symbol)) {
        clearInterval(turnTimer); timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
        const winnerSeat = symbols.indexOf(symbol);
        const winnerName = `Player ${winnerSeat + 1} (${symbol})`;
        statusMessage.textContent = `${winnerName} Wins!`;
        gameActive = false;
        const aiWon = gameMode === 'ai' && winnerSeat === 1;
        playSound(aiWon ? 'lose' : 'win'); if (!aiWon) { confetti(); buzz([60, 40, 60]); }
        const line = findWinLine(symbol, index);
        localWinCells = line || [];
        if (line) line.forEach(i => cellEl(i).classList.add('win'));
        saveMatchAndShowLeaderboard(winnerName);
        return;
    }
    if (!board.includes(' ')) {
        clearInterval(turnTimer); timerDisplay.classList.add('hidden'); timerTrack.classList.add('hidden');
        statusMessage.textContent = 'Match Draw!';
        gameActive = false; playSound('draw');
        saveMatchAndShowLeaderboard('Draw');
        return;
    }
    currentPlayerIndex = (currentPlayerIndex + 1) % playerCount;
    renderParticipantsSidebar();
    statusMessage.textContent = `Player ${currentPlayerIndex + 1} turn.`;
    refreshAnalysis();
    startTimer();
}

// ---------------------------------------------------------------- AI opponent (server-side engine)
async function processAIMove() {
    const token = matchToken;
    statusMessage.textContent = 'AI thinking...';
    const empty = board.map((v, i) => v === ' ' ? i : null).filter(v => v !== null);
    if (empty.length === 0) return;
    let move = empty[Math.floor(Math.random() * empty.length)];      // offline fallback
    try {
        const res = await fetch(`${BACKEND_URL}/ai_move`, {
            method: 'POST', headers: jsonHeaders(),
            body: JSON.stringify({ board, players: 2, win: WIN, turn: 1, difficulty: aiDifficultySelect.value })
        });
        const data = await res.json();
        if (data.success && Number.isInteger(data.move) && board[data.move] === ' ') move = data.move;
    } catch (e) { /* keep fallback */ }
    await sleep(450);
    while (gamePaused && gameActive && token === matchToken) await sleep(200);   // do not lose the AI move on pause
    if (!gameActive || token !== matchToken) return;
    if (board[move] !== ' ') move = empty.find(i => board[i] === ' ');
    moveHistoryLog.push({ index: move, symbol: symbols[1] });
    makeMoveLocally(move, symbols[1]);
}

// ---------------------------------------------------------------- analysis: win probability + heatmap
let analysisSeq = 0;
async function refreshAnalysis() {
    const seq = ++analysisSeq;
    if (board.length === 0) return;
    try {
        const res = await fetch(`${BACKEND_URL}/get_heatmap`, {
            method: 'POST', headers: jsonHeaders(),
            body: JSON.stringify({ board, players: playerCount, win: WIN, turn: currentPlayerIndex })
        });
        const data = await res.json();
        if (seq !== analysisSeq || !data.success) return;
        const watch = (gameMode === 'online' && myPlayerIndex >= 0) ? myPlayerIndex : 0;
        setProbability(Math.round(data.probabilities[watch] || 0));
        if (heatmapActive && gameActive) paintHeatmap(data.heatmap);
    } catch (e) {
        if (seq === analysisSeq) updateWinProbabilityFallback();
    }
}

function setProbability(p) { aiProbBar.style.width = `${p}%`; probText.textContent = `${p}%`; }

function updateWinProbabilityFallback() {
    const empty = board.filter(v => v === ' ').length, total = BOARD_SIZE * BOARD_SIZE;
    setProbability(Math.floor(((total - empty) / total) * 50 + 50));
}

function paintHeatmap(values) {
    values.forEach((val, idx) => {
        const c = cellEl(idx);
        if (c && board[idx] === ' ') c.style.background = `rgba(56, 189, 248, ${(0.1 + 0.5 * val).toFixed(2)})`;
    });
}

function clearHeatmap() {
    document.querySelectorAll('#board .cell').forEach(c => { c.style.background = ''; });
}

heatmapBtn.addEventListener('click', async () => {
    if (!gameActive || gamePaused) return;
    heatmapActive = !heatmapActive;
    heatmapBtn.classList.toggle('active', heatmapActive);
    if (heatmapActive) await refreshAnalysis(); else clearHeatmap();
});

// ---------------------------------------------------------------- AI hint (Gemini via server, local engine fallback)
function showHint(text, source) {
    hintText.classList.remove('hidden', 'local');
    if (source !== 'gemini') hintText.classList.add('local');
    hintText.textContent = '';
    hintText.appendChild(el('span', null, text));
    if (source) hintText.appendChild(el('span', 'src', source === 'gemini' ? '\u2728 Gemini AI coach' : '\u2699 Local engine'));
}

getHintBtn.addEventListener('click', async () => {
    if (!gameActive || gamePaused) return;
    if (gameMode === 'online' && currentPlayerIndex !== myPlayerIndex) { showHint('Hints are available on your turn.', null); return; }
    if (gameMode === 'ai' && currentPlayerIndex !== 0) return;
    if (!board.includes(' ')) return;
    getHintBtn.disabled = true;
    showHint('Asking the AI coach\u2026', null);
    try {
        const res = await fetch(`${BACKEND_URL}/ai_hint`, {
            method: 'POST', headers: jsonHeaders(),
            body: JSON.stringify({ board, players: playerCount, win: WIN, turn: currentPlayerIndex })
        });
        const data = await res.json();
        if (!res.ok || !data.success) { showHint(data.message || 'The AI coach is unavailable right now.', null); return; }
        const cell = cellEl(data.move);
        if (cell) {
            cell.classList.add('hint');
            setTimeout(() => cell.classList.remove('hint'), 3500);
        }
        const text = `Play cell ${data.move + 1} (row ${Math.floor(data.move / BOARD_SIZE) + 1}, column ${data.move % BOARD_SIZE + 1}). ${data.reasoning || ''}`;
        showHint(text.trim(), data.source);
        statusMessage.textContent = 'AI Coach Hint: recommended cell highlighted!';
        playSound('click');
    } catch (e) {
        showHint('Could not reach the server for a hint.', null);
    } finally {
        getHintBtn.disabled = gameMode === 'online' && isSpectator;
    }
});

// ---------------------------------------------------------------- finishing local/AI matches
let lastFinished = null;       // {log, players, win} of the match that just ended (for Review)

async function saveMatchAndShowLeaderboard(winner) {
    matchResultSummary.textContent = `Result: ${winner}`;
    matchEloSummary.textContent = '';
    rematchBtn.classList.add('hidden');
    reviewGameBtn.classList.remove('hidden');
    lastFinished = { log: moveHistoryLog.slice(), players: playerCount, win: WIN };
    pendingAchievements = []; renderAchievementStrip();
    try {
        const res = await fetch(`${BACKEND_URL}/save_match`, {
            method: 'POST', headers: jsonHeaders(),
            body: JSON.stringify({ size: BOARD_SIZE, players: playerCount, win: WIN, winner, move_log: moveHistoryLog,
                                   mode: gameMode, difficulty: aiDifficultySelect.value })
        });
        const data = await res.json();
        if (data.success && data.elo_delta !== undefined) {
            matchEloSummary.textContent = `ELO ${data.elo_delta >= 0 ? '+' : ''}${data.elo_delta} (now ${data.elo})`;
            displayElo.textContent = data.elo;
            if (data.new_achievements && data.new_achievements.length) onAchievements(data.new_achievements);
        }
    } catch (e) { console.error('Save match error', e); }
    await sleep(900);                                     // let the winning line be seen
    await Promise.all([fetchLeaderboardModal(), fetchProfile()]);
    switchWindow(winLeaderboard);
}

async function fetchLeaderboardModal() {
    try {
        const res = await fetch(`${BACKEND_URL}/leaderboard`);
        const data = await res.json();
        const list = $('leaderboard-list');
        list.innerHTML = '';
        if (Array.isArray(data)) {
            data.forEach((user, idx) => {
                const li = document.createElement('li');
                if (user.username === currentUser) li.className = 'me';
                const a = el('span', 'lname', `#${idx + 1} ${(user.tier && user.tier.icon) || ''} ${user.username}`);
                a.title = 'View profile'; a.addEventListener('click', () => openProfile(user.username));
                const b = el('strong', null, `${user.elo} ELO \u00B7 ${user.wins}W ${user.losses}L ${user.draws}D`);
                li.appendChild(a); li.appendChild(b);
                list.appendChild(li);
            });
        }
    } catch (e) {}
}

// ---------------------------------------------------------------- win detection (local/AI modes)
function horizontal(sym) {
    for (let r = 0; r < BOARD_SIZE; r++) {
        for (let c = 0; c <= BOARD_SIZE - WIN; c++) {
            let cnt = 0; for (let i = 0; i < WIN; i++) if (board[r * BOARD_SIZE + (c + i)] === sym) cnt++;
            if (cnt === WIN) return true;
        }
    }
    return false;
}
function vertical(sym) {
    for (let c = 0; c < BOARD_SIZE; c++) {
        for (let r = 0; r <= BOARD_SIZE - WIN; r++) {
            let cnt = 0; for (let i = 0; i < WIN; i++) if (board[(r + i) * BOARD_SIZE + c] === sym) cnt++;
            if (cnt === WIN) return true;
        }
    }
    return false;
}
function diagonal1(sym) {
    for (let r = 0; r <= BOARD_SIZE - WIN; r++) {
        for (let c = 0; c <= BOARD_SIZE - WIN; c++) {
            let cnt = 0; for (let i = 0; i < WIN; i++) if (board[(r + i) * BOARD_SIZE + (c + i)] === sym) cnt++;
            if (cnt === WIN) return true;
        }
    }
    return false;
}
function diagonal2(sym) {
    for (let r = WIN - 1; r < BOARD_SIZE; r++) {
        for (let c = 0; c <= BOARD_SIZE - WIN; c++) {
            let cnt = 0; for (let i = 0; i < WIN; i++) if (board[(r - i) * BOARD_SIZE + (c + i)] === sym) cnt++;
            if (cnt === WIN) return true;
        }
    }
    return false;
}
function check_win(sym) { return horizontal(sym) || vertical(sym) || diagonal1(sym) || diagonal2(sym); }

/** Cells of the winning run through the last move (for highlighting). */
function findWinLine(sym, idx) {
    const r0 = Math.floor(idx / BOARD_SIZE), c0 = idx % BOARD_SIZE;
    for (const [dr, dc] of [[0, 1], [1, 0], [1, 1], [1, -1]]) {
        const run = [idx];
        for (let k = 1; ; k++) { const r = r0 + dr * k, c = c0 + dc * k; if (r < 0 || r >= BOARD_SIZE || c < 0 || c >= BOARD_SIZE || board[r * BOARD_SIZE + c] !== sym) break; run.push(r * BOARD_SIZE + c); }
        for (let k = 1; ; k++) { const r = r0 - dr * k, c = c0 - dc * k; if (r < 0 || r >= BOARD_SIZE || c < 0 || c >= BOARD_SIZE || board[r * BOARD_SIZE + c] !== sym) break; run.push(r * BOARD_SIZE + c); }
        if (run.length >= WIN) return run;
    }
    return null;
}

// ---------------------------------------------------------------- chat (online rooms)
function appendChat(name, msg, system) {
    const div = document.createElement('div');
    const who = el('span', system ? 'sys' : 'accent', name + ': ');
    div.appendChild(who);
    div.appendChild(document.createTextNode(msg));      // textContent semantics: user text can never inject HTML
    chatBox.appendChild(div);
    chatBox.scrollTop = chatBox.scrollHeight;
}

sendChatBtn.addEventListener('click', sendChat);
chatInput.addEventListener('keypress', (e) => { if (e.key === 'Enter') sendChat(); });

function sendChat() {
    const msg = chatInput.value.trim();
    if (!msg) return;
    if (!online.inRoom) { appendChat('SYSTEM', 'Chat is available in online rooms.', true); return; }
    sendWS({ type: 'chat', msg });
    chatInput.value = '';
}

// ---------------------------------------------------------------- history, replay & AI review
async function fetchMatchHistory() {
    try {
        if (!authToken) return;
        const res = await fetch(`${BACKEND_URL}/history`, { headers: jsonHeaders() });
        const data = await res.json();
        const list = $('match-history-list');
        list.innerHTML = '';
        if (Array.isArray(data) && data.length > 0) {
            data.forEach(match => {
                const li = document.createElement('li');
                li.appendChild(el('span', null, `${match.size}x${match.size} | P:${match.players} | ${match.mode || ''} | Win:${match.winner}`));
                if (match.move_log && match.move_log.length > 0) {
                    const btn = el('button', 'btn btn-secondary btn-small', 'Replay');
                    btn.addEventListener('click', () => openReplayModal(match.move_log, match.size, match.players, match.win));
                    li.appendChild(btn);
                }
                list.appendChild(li);
            });
        } else {
            list.appendChild(el('li', null, 'No personal match history found.'));
        }
    } catch (e) {}
}

const replayModal = $('replay-modal');
const replayBoard = $('replay-board');
const replayStatus = $('replay-status');
let currentReplayLogs = []; let replayStepIndex = 0; let replaySize = 3; let replayPlayers = 2; let replayWin = 3; let replayReview = null;

function openReplayModal(logs, size, players, win, startAtEnd) {
    currentReplayLogs = logs; replaySize = size || 3; replayPlayers = players || 2; replayWin = win || 3;
    replayStepIndex = startAtEnd ? logs.length : 0; replayReview = null;
    $('replay-review-summary').textContent = 'Analysing the game\u2026';
    $('replay-moves').textContent = '';
    $('replay-comment').classList.add('hidden');
    $('replay-commentary-btn').classList.toggle('hidden', !authToken);
    openModal('replay-modal');
    renderReplayStep();
    loadReview(false);
}

async function loadReview(withCommentary) {
    try {
        const res = await fetch(`${BACKEND_URL}/review`, {
            method: 'POST', headers: jsonHeaders(),
            body: JSON.stringify({ players: replayPlayers, win: replayWin, move_log: currentReplayLogs, commentary: withCommentary })
        });
        const data = await res.json();
        if (!res.ok || !data.success) { $('replay-review-summary').textContent = data.message || 'Review unavailable.'; return; }
        if (!withCommentary) { replayReview = data; renderReviewPanel(); renderReplayStep(); }
        return data;
    } catch (e) { $('replay-review-summary').textContent = 'Review unavailable (server unreachable).'; }
}

function renderReviewPanel() {
    const r = replayReview; if (!r) return;
    const sum = $('replay-review-summary'); sum.textContent = '';
    r.accuracy.forEach((a, s) => { if (r.counts[s].some(x => x > 0)) sum.appendChild(el('span', 'acc', `${symText(symbols[s])} ${Math.round(a)}% accuracy`)); });
    sum.appendChild(el('div', null, r.summary));
    const chips = $('replay-moves'); chips.textContent = '';
    r.moves.forEach((m, i) => {
        const c = el('button', 'chip q-' + m.quality, `${m.number}. ${QUALITY_ICON[m.quality] || ''}`);
        c.type = 'button'; c.title = `${QUALITY_LABEL[m.quality]} - ${m.note}`; c.dataset.step = i + 1;
        c.addEventListener('click', () => { replayStepIndex = i + 1; renderReplayStep(); });
        chips.appendChild(c);
    });
}

function renderReplayStep() {
    replayBoard.style.setProperty('--grid-size', replaySize);
    replayBoard.innerHTML = '';
    const displayBoard = Array(replaySize * replaySize).fill(' ');
    for (let s = 0; s < replayStepIndex; s++) {
        const log = currentReplayLogs[s];
        if (log && log.index !== undefined && log.symbol) displayBoard[log.index] = log.symbol;
    }
    const cur = replayStepIndex > 0 ? currentReplayLogs[replayStepIndex - 1] : null;
    const ev = replayReview && replayStepIndex > 0 ? replayReview.moves[replayStepIndex - 1] : null;
    for (let i = 0; i < replaySize * replaySize; i++) {
        const cell = document.createElement('div');
        cell.classList.add('cell');
        if (displayBoard[i] !== ' ') {
            cell.classList.add('taken'); const sc = symClass(displayBoard[i]); if (sc) cell.classList.add(sc);
            cell.appendChild(el('span', 'piece', symText(displayBoard[i])));
        }
        if (cur && cur.index === i) { cell.classList.add('last'); if (ev) cell.classList.add('q-' + ev.quality); }
        replayBoard.appendChild(cell);
    }
    replayStatus.textContent = `Step ${replayStepIndex} / ${currentReplayLogs.length}`;
    const note = $('replay-note');
    note.className = 'replay-note' + (ev ? ' q-' + ev.quality : ' muted');
    note.textContent = ev ? `${QUALITY_ICON[ev.quality]} ${QUALITY_LABEL[ev.quality]} \u2013 ${ev.note}` : (replayStepIndex === 0 ? 'Press Next to step through the game.' : '');
    document.querySelectorAll('#replay-moves .chip').forEach(c => c.classList.toggle('current', Number(c.dataset.step) === replayStepIndex));
}

$('replay-next').addEventListener('click', () => { if (replayStepIndex < currentReplayLogs.length) { replayStepIndex++; renderReplayStep(); } });
$('replay-prev').addEventListener('click', () => { if (replayStepIndex > 0) { replayStepIndex--; renderReplayStep(); } });
$('replay-close').addEventListener('click', () => closeModal('replay-modal'));
$('replay-commentary-btn').addEventListener('click', async () => {
    const btn = $('replay-commentary-btn'); btn.disabled = true;
    const box = $('replay-comment'); box.classList.remove('hidden', 'local'); box.textContent = 'Asking Gemini for commentary\u2026';
    const data = await loadReview(true);
    btn.disabled = false;
    if (!data) { box.textContent = 'Commentary unavailable.'; return; }
    box.textContent = '';
    box.appendChild(el('span', null, data.summary));
    box.appendChild(el('span', 'src', data.summary_source === 'gemini' ? '\u2728 Gemini AI coach' : `\u2699 Engine summary${data.fallback_reason ? ' (' + data.fallback_reason + ')' : ''}`));
    if (data.summary_source !== 'gemini') box.classList.add('local');
});

/** "Review Game" on the result screen: uses the client-side move log, or the server history if it is incomplete. */
reviewGameBtn.addEventListener('click', async () => {
    if (gameMode === 'online') {
        const st = online.state;
        if (st && online.moves.length === st.moves && st.moves > 0) { openReplayModal(online.moves.slice(), st.size, st.players, st.win, true); return; }
        try {
            const h = await (await fetch(`${BACKEND_URL}/history`, { headers: jsonHeaders() })).json();
            if (Array.isArray(h) && h.length) { openReplayModal(h[0].move_log, h[0].size, h[0].players, h[0].win, true); return; }
        } catch (e) {}
        toast('Could not load this game for review.', 'bad');
    } else if (lastFinished && lastFinished.log.length) {
        openReplayModal(lastFinished.log, lastFinished.players === 2 ? 3 : (lastFinished.players <= 4 ? 5 : 7), lastFinished.players, lastFinished.win, true);
    }
});

// ---------------------------------------------------------------- keyboard shortcuts
document.addEventListener('keydown', (e) => {
    const t = e.target && e.target.tagName;
    if (t === 'INPUT' || t === 'SELECT' || t === 'TEXTAREA' || e.ctrlKey || e.metaKey || e.altKey) return;
    if (winGame.classList.contains('hidden')) return;
    if (e.key === 'h' || e.key === 'H') getHintBtn.click();
    else if (e.key === 'p' || e.key === 'P') { if (!pauseResumeBtn.disabled) pauseResumeBtn.click(); }
});

// ---------------------------------------------------------------- boot
(async function boot() {
    updateModeUI();
    try {
        const q = new URLSearchParams(window.location.search);
        if (q.get('room')) pendingInvite = { room: q.get('room').toUpperCase().slice(0, 8), spectate: q.get('spectate') === '1' };
    } catch (e) {}
    const saved = loadSession();
    if (saved && saved.token) {
        authToken = saved.token; currentUser = saved.user;
        const ok = await fetchProfile();
        if (ok) {
            displayUsername.textContent = currentUser;
            switchWindow(winSetup);
            fetchMatchHistory(); fetchOpenRooms(); loadAchievementCatalog();
            connectSocket();                               // auth_ok handler rejoins the saved room / invite
        } else { clearSession(); authToken = null; currentUser = null; }
    }
    if (pendingInvite && !authToken) setStatusLine(authStatus, `Log in to join room ${pendingInvite.room}.`, 'var(--accent)');
})();
