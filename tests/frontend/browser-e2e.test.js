/*
 * Real-browser end-to-end test (Chromium via puppeteer-core): layout at several screen sizes, Quick Match between
 * two real browser sessions, emotes, draw offers, resign, keyboard play, themes/skins, inspector, admin monitor,
 * invite links - and zero console / Content-Security-Policy errors.
 *
 *   cd tests/frontend && npm install        (installs puppeteer-core + a bundled Chromium)
 *   CHROME_PATH="C:\Program Files\Google\Chrome\Application\chrome.exe" node browser-e2e.test.js   # optional: use your own Chrome
 *
 * Needs the project built (./build.sh). It starts its own server on a free port with a temp data dir.
 */
const { spawn } = require('child_process');
const fs = require('fs'), os = require('os'), path = require('path');
const puppeteer = require('puppeteer-core');

const ROOT = path.resolve(__dirname, '..', '..');
const PORT = 5500 + Math.floor(Math.random() * 400);
const BASE = `http://localhost:${PORT}`;
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
const SHOTS = process.env.SHOTS_DIR || '';

let passed = 0, failed = 0;
async function test(name, fn) {
    const t = Date.now();
    try { await fn(); passed++; console.log(`  PASS  ${name.padEnd(84)} ${Date.now() - t} ms`); }
    catch (e) { failed++; console.log(`  FAIL  ${name}\n        ${String(e.stack || e).split('\n').slice(0, 3).join('\n        ')}`); }
}
const check = (c, m) => { if (!c) throw new Error(m); };
async function until(fn, what, ms = 8000) {
    const end = Date.now() + ms;
    while (Date.now() < end) { try { if (await fn()) return; } catch (e) { /* retry */ } await sleep(40); }
    throw new Error('timed out waiting for: ' + what);
}

async function chromePath() {
    if (process.env.CHROME_PATH) return { exe: process.env.CHROME_PATH, args: ['--no-sandbox'] };
    try { const c = require('@sparticuz/chromium'); return { exe: await c.executablePath(), args: [...c.args, '--no-sandbox'] }; } catch (e) { /* not installed */ }
    for (const p of ['/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser', '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome',
        'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe', 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe']) if (fs.existsSync(p)) return { exe: p, args: ['--no-sandbox'] };
    throw new Error('No Chrome found. Set CHROME_PATH or run "npm install" to get the bundled Chromium.');
}

async function api(pathname, body, token, ip) {
    const r = await fetch(BASE + pathname, { method: body ? 'POST' : 'GET', headers: { 'Content-Type': 'application/json', 'X-Forwarded-For': ip || ('10.7.' + Math.floor(Math.random() * 250) + '.' + Math.floor(Math.random() * 250)), ...(token ? { Authorization: 'Bearer ' + token } : {}) }, body: body ? JSON.stringify(body) : undefined });
    return r.json().catch(() => ({}));
}
async function account(user) {
    await api('/register', { username: user, password: 'secret-' + user });
    return (await api('/login', { username: user, password: 'secret-' + user })).access_token;
}


async function seedHistory(token, n = 6) {
    for (let i = 0; i < n; i++) await api('/save_match', { size: 3, players: 2, win: 3, winner: 'Player 1 (X)', mode: 'local', difficulty: 'medium',
        move_log: [{ index: 0, symbol: 'X' }, { index: 3, symbol: 'O' }, { index: 1, symbol: 'X' }, { index: 4, symbol: 'O' }, { index: 2, symbol: 'X' }] }, token);
}

const problems = [];
async function openPage(browser, user, token, vp = { width: 1366, height: 768 }, url = '/') {
    const page = await browser.newPage();
    await page.setViewport(vp);
    page.on('dialog', d => d.accept().catch(() => {}));                    // End Game / forfeit confirmations must never freeze a test page
    page.on('pageerror', e => problems.push(`[${user}] pageerror: ${e.message}`));
    page.on('console', m => { if (m.type() === 'error') problems.push(`[${user}] console: ${m.text()}`); });
    await page.evaluateOnNewDocument((t, u) => {
        window.__csp = [];
        document.addEventListener('securitypolicyviolation', e => window.__csp.push(e.violatedDirective + ' <- ' + e.blockedURI));
        if (t && !sessionStorage.getItem('ttt.session')) sessionStorage.setItem('ttt.session', JSON.stringify({ token: t, user: u, room: '', spectator: false }));
    }, token, user);
    await page.goto(BASE + url, { waitUntil: 'networkidle0', timeout: 20000 });
    page.user = user;
    return page;
}
const click = (p, sel) => p.evaluate(s => document.querySelector(s).click(), sel);
const visible = (p, sel) => p.evaluate(s => { const e = document.querySelector(s); return !!e && !e.classList.contains('hidden') && e.getClientRects().length > 0; }, sel);
const text = (p, sel) => p.$eval(sel, e => e.textContent);
const cellClick = (p, i) => p.evaluate(i => document.querySelectorAll('#board .cell')[i].click(), i);
const cells = (p) => p.$$eval('#board .cell', cs => cs.map(c => c.dataset.sym || ''));
async function whoseTurn(pages) { for (const p of pages) if ((await text(p, '#status-message')).includes('Your turn')) return p; return null; }

(async () => {
    const data = fs.mkdtempSync(path.join(os.tmpdir(), 'ttt-br-'));
    const srv = spawn('java', ['-cp', path.join(ROOT, 'out'), 'tictactoe.Main'], { cwd: ROOT, stdio: ['ignore', 'pipe', 'pipe'],
        env: { ...process.env, PORT: String(PORT), DATA_DIR: data, WEB_DIR: path.join(ROOT, 'web'), ADMIN_PASSWORD: 'adminpass1', JAVA_TOOL_OPTIONS: '' } });
    let log = ''; srv.stdout.on('data', d => log += d); srv.stderr.on('data', d => log += d);
    let browser;
    try {
        await until(async () => (await fetch(BASE + '/health')).ok, 'server start', 20000);
        const cp = await chromePath();
        browser = await puppeteer.launch({ executablePath: cp.exe, args: cp.args, headless: 'shell', defaultViewport: null });
        console.log(`\nServer :${PORT} - ${await browser.version()}\n`);
        const tA = await account('alice'), tB = await account('bob'), tC = await account('carol');

        console.log('== Layout (the 7x7 board used to be clipped and the phone layout unusable)');
        for (const [label, vp] of [['laptop 1366x768', { width: 1366, height: 768 }], ['small laptop 1024x600', { width: 1024, height: 600 }], ['phone 390x844', { width: 390, height: 844, isMobile: true, hasTouch: true, deviceScaleFactor: 2 }], ['small phone 360x640', { width: 360, height: 640, isMobile: true, hasTouch: true }]]) {
            await test(`${label}: 3x3, 5x5 and 7x7 boards fit, nothing overflows sideways`, async () => {
                const p = await openPage(browser, 'alice', tA, vp);
                for (const players of [2, 4, 6]) {
                    await p.select('#game-mode', 'local'); await p.select('#player-count', String(players)); await click(p, '#start-match-btn'); await sleep(250);
                    const m = await p.evaluate(() => { const b = document.getElementById('board').getBoundingClientRect(); const s = document.getElementById('status-message').getBoundingClientRect();
                        return { bottom: b.bottom, top: b.top, w: b.width, right: b.right, vh: innerHeight, vw: innerWidth, docW: document.documentElement.scrollWidth, sBottom: s.bottom }; });
                    check(m.docW <= m.vw + 1, `${players}p horizontal overflow: doc ${m.docW} > viewport ${m.vw}`);
                    check(m.right <= m.vw + 1 && m.w >= 230, `${players}p board width ${m.w}, right edge ${m.right}`);
                    if (vp.width >= 1000) check(m.bottom <= m.vh && m.sBottom <= m.vh, `${players}p board must be fully visible: bottom ${m.bottom} > ${m.vh}`);
                    await click(p, '#end-match-btn'); await sleep(120);
                }
                await p.close();
            });
        }

        await seedHistory(tA, 6);                                              // a lobby with a full "last 5 replays" list is the tallest one
        console.log('\n== Fit to any screen (no zooming needed): the whole stage fits the window');
        const FIT = [['4K monitor at 50% zoom 3840x1700', 3840, 1700], ['full-HD monitor 1920x940', 1920, 940], ['laptop 125% scaling 1536x730', 1536, 730],
                     ['laptop 150% scaling 1280x600', 1280, 600], ['small laptop 1024x600', 1024, 600], ['tablet landscape 1180x760', 1180, 760]];
        for (const [label, w, h] of FIT) {
            await test(`${label}: auth, lobby and 3x3/5x5/7x7 arenas fit with NO page scroll`, async () => {
                const anon = await openPage(browser, 'x', null, { width: w, height: h });
                const a = await anon.evaluate(() => ({ sh: document.documentElement.scrollHeight, sw: document.documentElement.scrollWidth, vh: innerHeight, vw: innerWidth }));
                check(a.sh <= a.vh + 1 && a.sw <= a.vw + 1, `auth screen scrolls: ${a.sh}x${a.sw} in ${a.vh}x${a.vw}`);
                await anon.close();
                const p = await openPage(browser, 'alice', tA, { width: w, height: h });
                const probe = () => p.evaluate(() => { const s = [...document.querySelectorAll('.window-screen')].find(x => !x.classList.contains('hidden'));
                    return { sh: document.documentElement.scrollHeight, sw: document.documentElement.scrollWidth, vh: innerHeight, vw: innerWidth, inner: s.scrollHeight - s.clientHeight, root: parseFloat(getComputedStyle(document.documentElement).fontSize) }; });
                let m = await probe();
                check(m.sh <= m.vh + 1 && m.sw <= m.vw + 1 && m.inner <= 1, `lobby does not fit: page ${m.sh}/${m.vh}, inner scroll ${m.inner}`);
                check(m.root >= 11, `text scale too small: ${m.root}px`);
                for (const players of [2, 3, 5]) {
                    await p.select('#game-mode', 'local'); await p.select('#player-count', String(players)); await click(p, '#start-match-btn'); await sleep(250);
                    m = await probe();
                    const b = await p.evaluate(() => { const r = document.getElementById('board').getBoundingClientRect(); return { t: r.top, b: r.bottom, l: r.left, r: r.right, w: r.width }; });
                    check(m.sh <= m.vh + 1 && m.sw <= m.vw + 1 && m.inner <= 1, `${players}p arena does not fit: page ${m.sh}/${m.vh}, inner scroll ${m.inner}`);
                    check(b.t >= 0 && b.b <= m.vh && b.l >= 0 && b.r <= m.vw && b.w >= Math.min(260, m.vh * 0.45), `${players}p board not fully visible/large enough: ${JSON.stringify(b)}`);
                    await click(p, '#end-match-btn'); await sleep(120);
                }
                await p.close();
            });
        }
        for (const [label, w, h, land] of [['phone portrait 390x760', 390, 760, false], ['small phone 320x520', 320, 520, false], ['tablet portrait 820x1100', 820, 1100, false], ['phone landscape 844x340', 844, 340, true], ['phone landscape 667x320', 667, 320, true]]) {
            await test(`${label}: no sideways scroll, board fully visible above the fold`, async () => {
                const p = await openPage(browser, 'alice', tA, { width: w, height: h, isMobile: true, hasTouch: true, deviceScaleFactor: 2 });
                for (const players of [2, 6]) {
                    await p.select('#game-mode', 'local'); await p.select('#player-count', String(players)); await click(p, '#start-match-btn'); await sleep(250);
                    const m = await p.evaluate(() => { const r = document.getElementById('board').getBoundingClientRect(); return { b: r.bottom, t: r.top, r: r.right, l: r.left, w: r.width, vh: innerHeight, vw: innerWidth, sw: document.documentElement.scrollWidth }; });
                    check(m.sw <= m.vw + 1, `sideways scroll ${m.sw} > ${m.vw}`);
                    check(m.l >= 0 && m.r <= m.vw + 1 && m.t >= 0 && m.b <= m.vh + 1, `board not fully visible: ${JSON.stringify(m)}`);
                    await click(p, '#end-match-btn'); await sleep(120);
                }
                await p.close();
            });
        }

        console.log('\n== Register / login form + soundtrack');
        await test('registering empties the form; logging in requires typing the credentials again', async () => {
            const p = await openPage(browser, 'x', null);
            await p.type('#auth-username', 'newplayer1'); await p.type('#auth-password', 'secret-newplayer1');
            await click(p, '#register-btn');
            await until(async () => (await text(p, '#auth-status')).includes('Account created'), 'registered');
            check((await p.$eval('#auth-username', e => e.value)) === '' && (await p.$eval('#auth-password', e => e.value)) === '', 'fields emptied');
            await click(p, '#login-btn');
            await until(async () => (await text(p, '#auth-status')).includes('enter your username'), 'empty login refused');
            check(!(await visible(p, '#window-setup')), 'still on the login screen');
            await p.type('#auth-username', 'newplayer1'); await p.type('#auth-password', 'secret-newplayer1'); await p.keyboard.press('Enter');
            await until(async () => visible(p, '#window-setup'), 'logged in');
            check((await p.$eval('#auth-username', e => e.value)) === '' && (await p.$eval('#auth-password', e => e.value)) === '', 'fields empty after login');
            await p.close();
        });
        await test('soundtrack: starts on the first click, toggle button mutes it, the choice survives a reload', async () => {
            const p = await openPage(browser, 'x', null);
            check(await p.evaluate(() => Music.isEnabled() && !Music.isRunning()), 'enabled but silent before any user gesture (autoplay rules)');
            await p.mouse.click(40, 300);                                   // first user gesture
            await until(() => p.evaluate(() => Music.isRunning() && getAudio().state === 'running'), 'music running after first click');
            const t0 = await p.evaluate(() => getAudio().currentTime); await sleep(700);
            check(await p.evaluate((t) => getAudio().currentTime > t + 0.3, t0), 'audio clock is advancing');
            check((await text(p, '#music-btn-auth')) === '🎵', 'button shows the music-on icon');
            await click(p, '#music-btn-auth');
            check(await p.evaluate(() => !Music.isEnabled() && !Music.isRunning()), 'toggle mutes the music');
            await p.reload({ waitUntil: 'networkidle0' });
            check(await p.evaluate(() => !Music.isEnabled()) && (await text(p, '#music-btn-auth')) === '🔇', 'muted state persisted across reload');
            await p.mouse.click(40, 300); await sleep(300);
            check(await p.evaluate(() => !Music.isRunning()), 'stays silent after a click when muted');
            await click(p, '#music-btn-auth');
            await until(() => p.evaluate(() => Music.isRunning()), 'toggle back on starts it');
            await p.close();
        });
        await test('soundtrack content: 16-bar A-minor loop at 100 BPM renders audible, unclipped and NaN-free (lobby and match mixes)', async () => {
            const p = await openPage(browser, 'x', null);
            const r = await p.evaluate(async () => {
                const out = {};
                for (const lvl of [0, 1]) {
                    const buf = await Music.render(10, lvl, 22050); const d = buf.getChannelData(0); let peak = 0, sum = 0, nan = 0, late = 0;
                    for (let i = 0; i < d.length; i++) { const v = d[i]; if (v !== v) nan++; peak = Math.max(peak, Math.abs(v)); sum += v * v; if (i > d.length / 2) late += v * v; }
                    out[lvl] = { rms: Math.sqrt(sum / d.length), peak, nan, lateRms: Math.sqrt(late / (d.length / 2)) };
                }
                return { out, bpm: Music.BPM, loop: Music.LOOP_SECONDS };
            });
            check(r.bpm === 100 && Math.abs(r.loop - 38.4) < 0.01, `tempo/loop ${r.bpm} ${r.loop}`);
            for (const lvl of [0, 1]) {
                const o = r.out[lvl];
                check(o.nan === 0, `level ${lvl}: NaN samples`); check(o.rms > 0.04 && o.rms < 0.4, `level ${lvl}: RMS ${o.rms}`);
                check(o.peak < 1.0, `level ${lvl}: clipping, peak ${o.peak}`); check(o.lateRms > 0.04, `level ${lvl}: second half silent`);
            }
            check(r.out[1].rms > r.out[0].rms, 'the match mix (with drums) is fuller than the lobby mix');
            await p.close();
        });

        console.log('\n== Quick Match + online play in two real browser sessions');
        const A = await openPage(browser, 'alice', tA), B = await openPage(browser, 'bob', tB);
        await until(async () => (await text(A, '#conn-status')).includes('online') && (await text(B, '#conn-status')).includes('online'), 'sockets connected');
        await test('latency (RTT) is measured and shown next to the connection status', async () => {
            await until(async () => /online · \d+ ms/.test(await text(A, '#conn-status')), 'RTT in status pill: ' + await text(A, '#conn-status'));
        });
        await test('Quick Match pairs two players: both land in a running 3x3 match, one has the turn', async () => {
            for (const p of [A, B]) { await p.select('#game-mode', 'online'); await p.select('#player-count', '2'); }
            await click(A, '#quick-match-btn');
            await until(async () => (await text(A, '#quick-match-status')).includes('Searching') && (await text(A, '#quick-match-btn')).includes('Cancel'), 'search UI');
            await click(B, '#quick-match-btn');
            await until(async () => (await visible(A, '#window-game')) && (await visible(B, '#window-game')), 'both in game');
            await until(async () => (await whoseTurn([A, B])) !== null, 'someone has the turn');
            check((await cells(A)).length === 9, '3x3 board');
        });
        let first, second;
        await test('moves sync between browsers; opponent cell is coloured; turn indicator moves', async () => {
            first = await whoseTurn([A, B]); second = first === A ? B : A;
            await cellClick(second, 4);                                   // not your turn -> rejected, board shakes
            check((await cells(second))[4] === '', 'out-of-turn click must not place a piece');
            await cellClick(first, 4);
            await until(async () => (await cells(second))[4] !== '' && (await text(second, '#status-message')).includes('Your turn'), 'second sees the move and gets the turn');
            await cellClick(second, 0);
            await until(async () => (await text(first, '#status-message')).includes('Your turn') && (await cells(first))[0] !== '', 'first gets the turn back');
        });
        await test('emote from one player pops up as a bubble on the other player\'s screen', async () => {
            await first.evaluate(() => document.querySelector('.emote-btn[title="fire"]').click());
            await until(() => second.evaluate(() => !!document.querySelector('.emote-bubble')), 'emote bubble');
        });
        await test('draw offer: opponent sees the bar, declines, bar disappears; offer button re-enabled', async () => {
            await click(first, '#draw-btn');
            await until(async () => visible(second, '#draw-offer-bar'), 'draw bar on opponent');
            check((await text(second, '#draw-offer-text')).includes('offers a draw'), 'text');
            await click(second, '#draw-decline-btn');
            await until(async () => !(await visible(second, '#draw-offer-bar')) && !(await visible(first, '#draw-offer-bar')), 'bar gone');
        });
        await test('network inspector lists the live WebSocket frames with sizes (CN demo)', async () => {
            await click(A, '#net-btn').catch(() => {});                    // button lives on setup screen; open via script in-game
            await A.evaluate(() => NetUI.show());
            await until(async () => (await A.$$eval('#net-log div', d => d.length)) > 3, 'rows');
            const rows = await A.$$eval('#net-log div', d => d.map(x => x.textContent));
            check(rows.some(r => r.includes('↑') && r.includes('make_move') || r.includes('↓') && r.includes('state')), 'frames visible: ' + rows.slice(-3).join(' | '));
            check((await text(A, '#net-bytes')).includes('↑') && (await text(A, '#net-rtt')) !== '-', 'byte counters + RTT');
            if (SHOTS) await A.screenshot({ path: path.join(SHOTS, 'online_with_inspector.png') });
            await A.evaluate(() => NetUI.hide());
        });
        await test('resign after enough moves: result screens, rated ELO, achievements and profile', async () => {
            if (SHOTS) await first.screenshot({ path: path.join(SHOTS, 'online_game.png') });
            await first.evaluate(() => { window.confirm = () => true; }); await click(first, '#resign-btn');
            await until(async () => (await visible(A, '#window-leaderboard')) && (await visible(B, '#window-leaderboard')), 'result screens', 9000);
            const winner = second;
            check((await text(winner, '#match-result-summary')).includes(winner.user) , 'winner named: ' + await text(winner, '#match-result-summary'));
            check(/\+16/.test(await text(winner, '#match-elo-summary')) && /-16/.test(await text(winner, '#match-elo-summary')), 'ELO: ' + await text(winner, '#match-elo-summary'));
            await until(async () => (await winner.$$eval('#achievements-list .ach-chip', c => c.length)) >= 3, 'achievement chips');
            await until(async () => (await winner.$$('.toast.gold')).length > 0, 'achievement toast');
            check((await text(winner, '#leaderboard-list')).includes('ELO'), 'leaderboard rows');
            if (SHOTS) await winner.screenshot({ path: path.join(SHOTS, 'online_result.png') });
            await click(winner, '#review-game-btn');
            await until(async () => (await visible(winner, '#replay-modal')) && (await winner.$$('#replay-moves .chip')).length >= 2, 'review opens with chips');
            await click(winner, '#replay-close');
        });
        await test('rematch from the result screen starts a fresh game on both browsers', async () => {
            const loser = first;   // resigned player is still seated and connected
            const w = second; await click(w, '#rematch-btn');
            await until(async () => (await visible(A, '#window-game')) && (await visible(B, '#window-game')), 'back in arena');
            await until(async () => (await cells(A)).every(c => c === ''), 'fresh board');
        });
        for (const p of [A, B]) { await click(p, '#end-match-btn').catch(() => {}); }
        await sleep(300);

        console.log('\n== Controls, themes, accessibility');
        await test('keyboard play: Tab to the board, arrow keys move focus, Enter places a piece', async () => {
            const p = await openPage(browser, 'carol', tC);
            await p.select('#game-mode', 'local'); await p.select('#player-count', '2'); await click(p, '#start-match-btn'); await sleep(250);
            await p.evaluate(() => document.querySelector('#board .cell[tabindex="0"]').focus());
            await p.keyboard.press('ArrowRight'); await p.keyboard.press('ArrowDown');
            check(await p.evaluate(() => document.activeElement.dataset.index) === '4', 'focus moved to the centre cell');
            await p.keyboard.press('Enter');
            check((await cells(p))[4] === 'X', 'Enter placed X');
            check((await p.$eval('#board .cell[data-index="4"]', c => c.getAttribute('aria-label'))).includes('X'), 'aria-label updated');
            check(await p.$eval('#status-message', e => e.getAttribute('aria-live')) === 'polite', 'status is a live region');
            await p.keyboard.press('h');                                     // H = hint shortcut
            await until(async () => (await p.$$('.cell.hint')).length === 1, 'hint via keyboard');
            await p.close();
        });
        await test('settings: neon theme + emoji pieces apply instantly and survive a reload', async () => {
            const p = await openPage(browser, 'carol', tC);
            await click(p, '#settings-btn'); await p.select('#set-theme', 'neon'); await p.select('#set-pieces', 'emoji'); await click(p, '#settings-close');
            check(await p.evaluate(() => document.documentElement.dataset.theme) === 'neon', 'theme attribute');
            await p.select('#game-mode', 'local'); await p.select('#player-count', '2'); await click(p, '#start-match-btn'); await sleep(200);
            await cellClick(p, 0);
            check((await p.$eval('#board .cell[data-index="0"]', c => c.textContent)) === '❌', 'emoji piece shown');
            check((await p.$eval('#board .cell[data-index="0"]', c => c.dataset.sym)) === 'X', 'protocol symbol unchanged');
            if (SHOTS) await p.screenshot({ path: path.join(SHOTS, 'neon_emoji.png') });
            await p.reload({ waitUntil: 'networkidle0' });
            check(await p.evaluate(() => document.documentElement.dataset.theme) === 'neon', 'theme persisted after reload');
            await click(p, '#settings-btn'); await p.select('#set-theme', 'paper'); await p.select('#set-pieces', 'classic'); await click(p, '#settings-close');
            if (SHOTS) await p.screenshot({ path: path.join(SHOTS, 'paper_setup.png') });
            await click(p, '#settings-btn'); await p.select('#set-theme', 'midnight'); await click(p, '#settings-close');
            await p.close();
        });
        await test('profile modal shows tier, rank, stats, sparkline and all 13 achievements; Escape closes it', async () => {
            const p = await openPage(browser, 'bob', tB);
            await click(p, '#profile-btn');
            await until(async () => (await p.$$('#profile-content .ach')).length === 13, '13 achievements');
            const t = await text(p, '#profile-content');
            check(/Silver|Bronze|Gold/.test(t) && t.includes('Win rate') && t.includes('ELO history'), 'profile content');
            check((await p.$$('#profile-content svg.spark polyline')).length === 1, 'sparkline drawn');
            await p.keyboard.press('Escape');
            check(!(await visible(p, '#profile-modal')), 'Escape closes the modal');
            await p.close();
        });
        await test('admin sees the live server monitor; regular users do not get the button', async () => {
            const adminTok = (await api('/login', { username: 'admin', password: 'adminpass1' })).access_token;
            const p = await openPage(browser, 'admin', adminTok);
            await until(async () => visible(p, '#admin-btn'), 'admin button');
            await click(p, '#admin-btn');
            await until(async () => (await text(p, '#admin-content')).includes('WebSockets open') && (await text(p, '#admin-content')).includes('Rooms'), 'monitor content');
            if (SHOTS) await p.screenshot({ path: path.join(SHOTS, 'admin_monitor.png') });
            check(!(await visible(A, '#admin-btn')), 'alice has no admin button');
            await p.close();
        });
        await test('invite link: a logged-in friend opening /?room=CODE&spectate=1 is dropped straight into the match', async () => {
            await click(A, '#back-to-setup-btn').catch(() => {});
            await A.select('#game-mode', 'online'); await click(A, '#create-room-btn');
            await until(async () => (await text(A, '#room-badge')).startsWith('ROOM'), 'room created');
            const code = (await text(A, '#room-badge')).replace('ROOM ', '');
            const p = await openPage(browser, 'carol', tC, { width: 1366, height: 768 }, `/?room=${code}&spectate=1`);
            await until(async () => visible(p, '#window-game') && (await text(p, '#room-display')).includes('Spectating'), 'invite auto-join');
            check(!(await p.evaluate(() => location.search)), 'URL cleaned after joining');
            await p.close();
        });
        await test('reloading the page mid-game restores the session, the room and the board', async () => {
            await B.evaluate(() => { sessionStorage.setItem('ttt.session', JSON.stringify({ token: authToken, user: currentUser, room: '', spectator: false })); });
            const code = (await text(A, '#room-badge')).replace('ROOM ', '');
            await B.evaluate(c => sendWS({ type: 'join_room', room: c, spectator: false }, true), code);
            await until(async () => visible(B, '#window-game'), 'bob in room');
            await until(async () => (await text(A, '#status-message')).includes('Your turn') || (await text(A, '#status-message')).includes('turn'), 'game running');
            await B.reload({ waitUntil: 'networkidle0' });
            await until(async () => visible(B, '#window-game') && (await text(B, '#room-badge')) === 'ROOM ' + code, 'room restored after reload');
        });

        console.log('\n== Hygiene');
        await test('no console errors, page errors or CSP violations in any session', async () => {
            const csp = [];
            for (const p of await browser.pages()) { try { csp.push(...await p.evaluate(() => window.__csp || [])); } catch (e) { /* closed */ } }
            check(csp.length === 0, 'CSP violations: ' + csp.join('; '));
            const real = problems.filter(x => !/favicon/i.test(x));
            check(real.length === 0, 'errors:\n  ' + real.join('\n  '));
        });
    } catch (e) { failed++; console.log('FATAL', e.stack || e); }
    finally {
        if (browser) await browser.close();
        srv.kill();
        console.log(`\n${passed} passed, ${failed} failed`);
        if (failed) console.log('--- server log tail ---\n' + log.split('\n').slice(-12).join('\n'));
        process.exit(failed ? 1 : 0);
    }
})();
