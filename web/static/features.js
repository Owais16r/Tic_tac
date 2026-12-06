/* =====================================================================
   Multiplayer Tic-Tac-Toe - feature layer (loaded before script.js)
   Settings/themes, sound engine, toasts, confetti, network inspector,
   profiles, admin monitor, emotes. No inline handlers (CSP-safe).
   ===================================================================== */
'use strict';

const byId = (id) => document.getElementById(id);

/** Tiny DOM builder: el('div', 'cls', 'text' | [children]) - text is always set via textContent (XSS-safe). */
function el(tag, cls, content) {
    const n = document.createElement(tag);
    if (cls) n.className = cls;
    if (Array.isArray(content)) content.forEach(c => c && n.appendChild(c));
    else if (content !== undefined && content !== null) n.textContent = content;
    return n;
}

// ---------------------------------------------------------------- settings
const SETTINGS_KEY = 'ttt.settings';
const Settings = {
    data: { theme: 'midnight', pieces: 'classic', volume: 70, music: true, musicVolume: 50, haptics: true, anim: true, inspector: false },
    load() { try { Object.assign(this.data, JSON.parse(localStorage.getItem(SETTINGS_KEY) || '{}')); } catch (e) { /* storage unavailable */ } },
    save() { try { localStorage.setItem(SETTINGS_KEY, JSON.stringify(this.data)); } catch (e) { /* ignore */ } },
    apply() {
        document.documentElement.setAttribute('data-theme', this.data.theme);
        document.body.classList.toggle('skin-emoji', this.data.pieces === 'emoji');
        document.body.classList.toggle('no-anim', !this.data.anim);
        const meta = document.querySelector('meta[name="theme-color"]');
        if (meta) meta.setAttribute('content', { midnight: '#05030d', neon: '#12002b', toxic: '#020703', paper: '#eef2f9' }[this.data.theme] || '#05030d');
    }
};
Settings.load();

const EMOJI_SKIN = { 'X': '\u274C', 'O': '\u2B55', '\u25B3': '\uD83D\uDD3A', '\u25A1': '\uD83D\uDFE6', '\u2605': '\u2B50', '\u2665': '\uD83D\uDC96' };
/** Text shown in a cell for a protocol symbol, according to the chosen piece skin. */
function symText(sym) { return Settings.data.pieces === 'emoji' && EMOJI_SKIN[sym] ? EMOJI_SKIN[sym] : sym; }

// ---------------------------------------------------------------- audio + haptics
let _audio = null;
function getAudio() {
    if (_audio) return _audio;
    try { _audio = new (window.AudioContext || window.webkitAudioContext)(); } catch (e) { _audio = null; }
    return _audio;
}

function tone(ctx, freq, dur, type, vol, delay, slideTo) {
    const t0 = ctx.currentTime + (delay || 0);
    const osc = ctx.createOscillator(), gain = ctx.createGain();
    osc.type = type || 'sine';
    osc.frequency.setValueAtTime(freq, t0);
    if (slideTo) osc.frequency.exponentialRampToValueAtTime(slideTo, t0 + dur);
    const v = Math.max(0.0001, vol * (Settings.data.volume / 100));
    gain.gain.setValueAtTime(v, t0);
    gain.gain.exponentialRampToValueAtTime(0.0001, t0 + dur);
    osc.connect(gain); gain.connect(ctx.destination);
    osc.start(t0); osc.stop(t0 + dur + 0.02);
}

/** names: move(arg=player index) invalid turn tick win lose draw achievement emote join click */
function playSound(name, arg) {
    if (typeof soundEnabled !== 'undefined' && !soundEnabled) return;
    if (Settings.data.volume <= 0) return;
    const ctx = getAudio();
    if (!ctx) return;
    try {
        if (ctx.state === 'suspended') ctx.resume();
        switch (name) {
            case 'move': tone(ctx, 380 + 60 * (arg || 0), 0.09, 'sine', 0.18, 0, 760 + 60 * (arg || 0)); break;
            case 'invalid': tone(ctx, 150, 0.13, 'square', 0.1, 0, 110); break;
            case 'turn': tone(ctx, 880, 0.12, 'sine', 0.12); tone(ctx, 1320, 0.16, 'sine', 0.1, 0.1); break;
            case 'tick': tone(ctx, 1000, 0.03, 'square', 0.05); break;
            case 'win': [523, 659, 784, 1047].forEach((f, i) => tone(ctx, f, 0.22, 'triangle', 0.2, i * 0.1)); break;
            case 'lose': [330, 262, 196].forEach((f, i) => tone(ctx, f, 0.3, 'triangle', 0.18, i * 0.16)); break;
            case 'draw': tone(ctx, 300, 0.3, 'sawtooth', 0.12, 0, 150); break;
            case 'achievement': [880, 1175, 1568].forEach((f, i) => tone(ctx, f, 0.18, 'sine', 0.16, i * 0.08)); break;
            case 'emote': tone(ctx, 600, 0.08, 'sine', 0.1, 0, 950); break;
            case 'join': tone(ctx, 520, 0.1, 'sine', 0.12); tone(ctx, 660, 0.12, 'sine', 0.12, 0.09); break;
            case 'click': tone(ctx, 700, 0.04, 'sine', 0.08); break;
            default: break;
        }
    } catch (e) { /* audio is optional */ }
}

function buzz(pattern) {
    try { if (Settings.data.haptics && navigator.vibrate) navigator.vibrate(pattern); } catch (e) { /* unsupported */ }
}

// ---------------------------------------------------------------- toasts
function toast(msg, kind, ms) {
    const box = byId('toasts');
    if (!box) return;
    const t = el('div', 'toast ' + (kind || ''), msg);
    box.appendChild(t);
    while (box.children.length > 4) box.removeChild(box.firstChild);
    setTimeout(() => t.remove(), ms || 3200);
}

// ---------------------------------------------------------------- confetti
let _confettiRaf = 0;
function confetti() {
    if (!Settings.data.anim) return;
    const c = byId('fx-canvas');
    if (!c || !c.getContext) return;
    let ctx = null;
    try { ctx = c.getContext('2d'); } catch (e) { return; }
    if (!ctx) return;
    const dpr = window.devicePixelRatio || 1;
    c.width = Math.floor(window.innerWidth * dpr); c.height = Math.floor(window.innerHeight * dpr);
    const colors = ['#00e5ff', '#ff2bd6', '#b6ff00', '#ffb300', '#a78bfa', '#ff6a3d'];
    const parts = Array.from({ length: 140 }, () => ({
        x: c.width / 2 + (Math.random() - 0.5) * c.width * 0.3, y: c.height * 0.35,
        vx: (Math.random() - 0.5) * 16 * dpr, vy: (-Math.random() * 14 - 4) * dpr,
        w: (6 + Math.random() * 6) * dpr, h: (4 + Math.random() * 5) * dpr, r: Math.random() * 6, vr: (Math.random() - 0.5) * 0.4,
        color: colors[Math.floor(Math.random() * colors.length)]
    }));
    const start = performance.now();
    cancelAnimationFrame(_confettiRaf);
    (function frame(now) {
        const age = now - start;
        ctx.clearRect(0, 0, c.width, c.height);
        parts.forEach(p => {
            p.vy += 0.38 * dpr; p.x += p.vx; p.y += p.vy; p.r += p.vr;
            ctx.save(); ctx.translate(p.x, p.y); ctx.rotate(p.r);
            ctx.globalAlpha = Math.max(0, 1 - age / 2800);
            ctx.fillStyle = p.color; ctx.fillRect(-p.w / 2, -p.h / 2, p.w, p.h); ctx.restore();
        });
        if (age < 2800) _confettiRaf = requestAnimationFrame(frame); else ctx.clearRect(0, 0, c.width, c.height);
    })(start);
}

// ---------------------------------------------------------------- modals
const _modalOpener = {};
function openModal(id) {
    const m = byId(id);
    if (!m) return;
    _modalOpener[id] = document.activeElement;
    m.classList.remove('hidden');
    const first = m.querySelector('button, select, input');
    if (first) try { first.focus({ preventScroll: true }); } catch (e) { /* ignore */ }
}
function closeModal(id) {
    const m = byId(id);
    if (!m) return;
    m.classList.add('hidden');
    const o = _modalOpener[id];
    if (o && o.focus && document.contains(o)) try { o.focus({ preventScroll: true }); } catch (e) { /* ignore */ }
    if (id === 'admin-modal') stopAdminRefresh();
}
document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    const open = [...document.querySelectorAll('.modal-overlay')].filter(m => !m.classList.contains('hidden'));
    if (open.length) closeModal(open[open.length - 1].id);
});
document.querySelectorAll('.modal-overlay').forEach(m => m.addEventListener('mousedown', (e) => { if (e.target === m) closeModal(m.id); }));

// ---------------------------------------------------------------- network inspector (great for demonstrating the protocol)
const NetUI = {
    visible: false,
    show() { this.visible = true; byId('net-panel').classList.remove('hidden'); NetLog.render(); },
    hide() { this.visible = false; byId('net-panel').classList.add('hidden'); },
    toggle() { this.visible ? this.hide() : this.show(); }
};
const NetLog = {
    rows: [], up: 0, down: 0, rtts: [], state: 'closed',
    bytes(text) { try { return new TextEncoder().encode(text).length; } catch (e) { return text.length; } },
    record(dir, text) {
        const b = this.bytes(text);
        if (dir === 'out') this.up += b; else this.down += b;
        let type = '?';
        try { type = JSON.parse(text).type || '?'; } catch (e) { /* not json */ }
        this.rows.push({ t: Date.now(), dir, type, bytes: b, text });
        if (this.rows.length > 250) this.rows.shift();
        if (NetUI.visible) this.render();
    },
    rtt(ms) { this.rtts.push(ms); if (this.rtts.length > 20) this.rtts.shift(); this.renderStats(); },
    lastRtt() { return this.rtts.length ? this.rtts[this.rtts.length - 1] : null; },
    fmt(n) { return n < 1024 ? n + ' B' : (n / 1024).toFixed(1) + ' KB'; },
    renderStats() {
        const r = byId('net-rtt'); if (!r) return;
        const avg = this.rtts.length ? Math.round(this.rtts.reduce((a, b) => a + b, 0) / this.rtts.length) : null;
        r.textContent = this.lastRtt() === null ? '-' : `${this.lastRtt()} ms (avg ${avg})`;
        byId('net-bytes').textContent = `\u2191${this.fmt(this.up)} \u2193${this.fmt(this.down)}`;
        byId('net-state').textContent = 'ws: ' + this.state;
    },
    render() {
        const log = byId('net-log'); if (!log) return;
        const hidePing = byId('net-filter-ping').checked;
        log.textContent = '';
        this.rows.filter(r => !(hidePing && (r.type === 'ping' || r.type === 'pong'))).slice(-80).forEach(r => {
            const d = new Date(r.t);
            const row = el('div', r.dir, `${d.toTimeString().slice(0, 8)}.${String(d.getMilliseconds()).padStart(3, '0')} ${r.dir === 'out' ? '\u2191' : '\u2193'} ${r.type} ${r.bytes}B  ${r.text}`);
            row.title = r.text;
            log.appendChild(row);
        });
        log.scrollTop = log.scrollHeight;
        this.renderStats();
    },
    clear() { this.rows = []; this.render(); }
};
byId('net-btn').addEventListener('click', () => NetUI.toggle());
byId('net-close').addEventListener('click', () => NetUI.hide());
byId('net-clear').addEventListener('click', () => NetLog.clear());
byId('net-filter-ping').addEventListener('change', () => NetLog.render());

// ---------------------------------------------------------------- settings UI
function initSettingsUI() {
    const d = Settings.data;
    byId('set-theme').value = d.theme; byId('set-pieces').value = d.pieces; byId('set-volume').value = d.volume;
    byId('set-volume-val').textContent = d.volume + '%';
    byId('set-music').checked = d.music !== false; byId('set-music-volume').value = d.musicVolume; byId('set-music-volume-val').textContent = d.musicVolume + '%';
    byId('set-haptics').checked = d.haptics; byId('set-anim').checked = d.anim; byId('set-inspector').checked = d.inspector;
}
function bindSetting(id, key, read, after) {
    byId(id).addEventListener('input', () => {
        Settings.data[key] = read(byId(id)); Settings.save(); Settings.apply();
        if (id === 'set-volume') byId('set-volume-val').textContent = Settings.data.volume + '%';
        if (after) after();
    });
}
bindSetting('set-theme', 'theme', n => n.value);
bindSetting('set-pieces', 'pieces', n => n.value, () => { if (typeof repaintBoards === 'function') repaintBoards(); });
bindSetting('set-volume', 'volume', n => parseInt(n.value, 10), () => playSound('click'));
bindSetting('set-haptics', 'haptics', n => n.checked, () => buzz(30));
bindSetting('set-anim', 'anim', n => n.checked);
bindSetting('set-inspector', 'inspector', n => n.checked);
byId('settings-btn').addEventListener('click', () => { initSettingsUI(); openModal('settings-modal'); });
byId('settings-close').addEventListener('click', () => closeModal('settings-modal'));
byId('help-btn').addEventListener('click', () => openModal('help-modal'));
byId('help-close').addEventListener('click', () => closeModal('help-modal'));
Settings.apply();

// ---------------------------------------------------------------- profile
const TIER_NAMES_FALLBACK = 'Bronze';
async function apiGetJson(path) {
    const res = await fetch(`${window.location.origin}${path}`, { headers: typeof authToken === 'string' && authToken ? { Authorization: 'Bearer ' + authToken } : {} });
    let body = null;
    try { body = await res.json(); } catch (e) { /* not json */ }
    return { ok: res.ok, status: res.status, body };
}

function sparkline(points) {
    const ns = 'http://www.w3.org/2000/svg';
    const svg = document.createElementNS(ns, 'svg');
    svg.setAttribute('viewBox', '0 0 300 70'); svg.setAttribute('class', 'spark'); svg.setAttribute('preserveAspectRatio', 'none');
    svg.setAttribute('role', 'img'); svg.setAttribute('aria-label', 'ELO history');
    if (points.length < 2) return svg;
    const ys = points.map(p => p[1]), min = Math.min(...ys), max = Math.max(...ys), span = Math.max(1, max - min);
    const coords = points.map((p, i) => `${(i / (points.length - 1)) * 292 + 4},${62 - ((p[1] - min) / span) * 52}`);
    const line = document.createElementNS(ns, 'polyline');
    line.setAttribute('points', coords.join(' ')); line.setAttribute('fill', 'none'); line.setAttribute('stroke', 'var(--accent)');
    line.setAttribute('stroke-width', '2.5'); line.setAttribute('stroke-linejoin', 'round'); line.setAttribute('stroke-linecap', 'round');
    svg.appendChild(line);
    const last = coords[coords.length - 1].split(',');
    const dot = document.createElementNS(ns, 'line');                 // round cap + non-scaling stroke = a perfect dot at any size
    dot.setAttribute('x1', last[0]); dot.setAttribute('x2', last[0]); dot.setAttribute('y1', last[1]); dot.setAttribute('y2', last[1]);
    dot.setAttribute('stroke', 'var(--accent)'); dot.setAttribute('stroke-width', '9'); dot.setAttribute('stroke-linecap', 'round');
    dot.setAttribute('vector-effect', 'non-scaling-stroke');
    svg.appendChild(dot);
    line.setAttribute('vector-effect', 'non-scaling-stroke');
    return svg;
}

async function openProfile(username) {
    const box = byId('profile-content');
    box.textContent = 'Loading\u2026';
    openModal('profile-modal');
    const r = await apiGetJson('/profile?user=' + encodeURIComponent(username || ''));
    if (!r.ok || !r.body || !r.body.success) { box.textContent = (r.body && r.body.message) || 'Could not load this profile.'; return; }
    const p = r.body, tier = p.tier || {};
    box.textContent = '';
    const head = el('div', 'profile-head', [
        el('div', 'tier-badge', tier.icon || '\uD83E\uDD48'),
        el('div', null, [el('h2', null, p.username), el('div', 'tier-name', `${tier.name || ''} \u00B7 ELO ${p.elo} \u00B7 Rank #${p.rank}`),
            el('div', 'muted small', 'Member since ' + new Date(p.member_since).toLocaleDateString())])
    ]);
    box.appendChild(head);
    const prog = el('div', 'tier-progress'); const bar = el('div');
    const span = tier.next ? tier.next - tier.min : 1;
    bar.style.width = (tier.next ? Math.max(4, Math.min(100, ((p.elo - tier.min) / span) * 100)) : 100) + '%';
    prog.appendChild(bar); box.appendChild(prog);
    box.appendChild(el('div', 'muted small', tier.next ? `${tier.next - p.elo} ELO to the next tier` : 'Top tier reached \uD83D\uDC51'));
    const stat = (v, l) => el('div', 'stat', [el('b', null, String(v)), el('span', null, l)]);
    box.appendChild(el('div', 'stat-grid', [stat(p.games, 'Games'), stat(p.wins, 'Wins'), stat(p.losses, 'Losses'), stat(p.draws, 'Draws'),
        stat(p.win_rate + '%', 'Win rate'), stat(p.streak, 'Streak'), stat(p.best_streak, 'Best streak'), stat(p.achievements_unlocked + '/' + p.achievements.length, 'Badges')]));
    box.appendChild(el('h3', null, '\uD83D\uDCC8 ELO history'));
    box.appendChild(sparkline(p.elo_history || []));
    if (p.recent && p.recent.length) {
        box.appendChild(el('h3', 'mt8', 'Recent matches'));
        box.appendChild(el('div', 'recent', p.recent.map(m => el('span', 'res ' + m.result, `${m.result.toUpperCase()} \u00B7 ${m.mode} ${m.size}x${m.size}`))));
    }
    box.appendChild(el('h3', 'mt8', '\uD83C\uDFC5 Achievements'));
    box.appendChild(el('div', 'ach-grid', p.achievements.map(a => {
        const n = el('div', 'ach' + (a.unlocked ? '' : ' locked'), [el('span', 'ico', a.icon), el('span', null, [el('b', null, a.name), document.createTextNode(a.description)])]);
        n.title = a.unlocked ? 'Unlocked ' + new Date(a.at).toLocaleDateString() : 'Locked';
        return n;
    })));
}
byId('profile-close').addEventListener('click', () => closeModal('profile-modal'));
byId('profile-btn').addEventListener('click', () => openProfile(typeof currentUser === 'string' ? currentUser : ''));

// ---------------------------------------------------------------- admin monitor (live server metrics)
let _adminTimer = null;
function stopAdminRefresh() { clearInterval(_adminTimer); _adminTimer = null; }
async function renderAdmin() {
    const box = byId('admin-content');
    const r = await apiGetJson('/admin/dashboard');
    if (!r.ok || !r.body) { box.textContent = 'Admin access required.'; stopAdminRefresh(); return; }
    const d = r.body, m = d.metrics || {};
    const fmt = (n) => n < 1024 ? n + ' B' : n < 1048576 ? (n / 1024).toFixed(1) + ' KB' : (n / 1048576).toFixed(2) + ' MB';
    const tile = (v, l) => el('div', 'stat', [el('b', null, String(v)), el('span', null, l)]);
    const nodes = [];
    nodes.push(el('div', 'admin-metrics', [tile(m.ws_active, 'WebSockets open'), tile(m.ws_connections_total, 'WS connections total'), tile(m.ws_messages_in, 'Messages in'),
        tile(m.ws_messages_out, 'Messages out'), tile(fmt(m.ws_bytes_in || 0), 'Bytes in'), tile(fmt(m.ws_bytes_out || 0), 'Bytes out'),
        tile(m.http_requests, 'HTTP requests'), tile(m.matches_played, 'Matches played'), tile(d.total_users, 'Accounts'), tile(Math.floor((m.uptime_seconds || 0) / 60) + ' min', 'Uptime')]));
    const table = (cols, rows) => {
        const t = el('table', 't'); const th = el('tr'); cols.forEach(c => th.appendChild(el('th', null, c))); t.appendChild(th);
        rows.forEach(r => { const tr = el('tr'); r.forEach(c => tr.appendChild(el('td', null, String(c)))); t.appendChild(tr); });
        return t;
    };
    nodes.push(el('h3', null, '\uD83C\uDFE0 Rooms (' + (d.rooms || []).length + ')'));
    nodes.push(table(['Code', 'Host', 'Status', 'Players', 'Board', 'Timer', 'Watching', 'Private'],
        (d.rooms || []).map(x => [x.room, x.host, x.status, `${x.seated}/${x.players}`, `${x.size}x${x.size}`, x.turnSeconds ? x.turnSeconds + 's' : '\u221E', x.spectators, x.private ? 'yes' : 'no'])));
    nodes.push(el('h3', null, '\uD83D\uDC65 Top players'));
    const users = (d.users || []).slice().sort((a, b) => b.elo - a.elo).slice(0, 12);
    nodes.push(table(['Player', 'Tier', 'ELO', 'W', 'L', 'D'], users.map(u => [u.username, (u.tier && u.tier.name) || '', u.elo, u.wins, u.losses, u.draws])));
    box.textContent = ''; nodes.forEach(n => box.appendChild(n));
}
async function openAdmin() {
    byId('admin-content').textContent = 'Loading\u2026';
    openModal('admin-modal');
    await renderAdmin();
    stopAdminRefresh();
    _adminTimer = setInterval(renderAdmin, 2000);
}
byId('admin-btn').addEventListener('click', openAdmin);
byId('admin-close').addEventListener('click', () => closeModal('admin-modal'));

// ---------------------------------------------------------------- emotes
const EMOTE_MAP = { gg: '\uD83E\uDD1D', wow: '\uD83D\uDE2E', oops: '\uD83D\uDE05', think: '\uD83E\uDD14', fire: '\uD83D\uDD25', clap: '\uD83D\uDC4F', laugh: '\uD83D\uDE02', hurry: '\u23F0', hi: '\uD83D\uDC4B', sad: '\uD83D\uDE22' };
function buildEmoteBar(onPick) {
    const bar = byId('emote-bar');
    bar.textContent = '';
    Object.keys(EMOTE_MAP).forEach(id => {
        const b = el('button', 'emote-btn', EMOTE_MAP[id]);
        b.type = 'button'; b.title = id; b.setAttribute('aria-label', 'Send reaction ' + id);
        b.addEventListener('click', () => onPick(id));
        bar.appendChild(b);
    });
}
function showEmote(seat, id, from) {
    const glyph = EMOTE_MAP[id];
    if (!glyph) return;
    playSound('emote');
    const card = seat >= 0 ? document.querySelector(`.participant[data-seat="${seat}"]`) : null;
    if (card) { const b = el('span', 'emote-bubble', glyph); card.appendChild(b); setTimeout(() => b.remove(), 1900); }
    else toast(`${from}: ${glyph}`, '', 1800);
}

// ---------------------------------------------------------------- review helpers
const QUALITY_LABEL = { best: 'Best move', good: 'Good move', inaccuracy: 'Inaccuracy', mistake: 'Mistake', blunder: 'Blunder' };
const QUALITY_ICON = { best: '\u2705', good: '\uD83D\uDC4D', inaccuracy: '\u26A0\uFE0F', mistake: '\u274C', blunder: '\uD83D\uDCA5' };
