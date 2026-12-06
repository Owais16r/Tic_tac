/*
 * End-to-end UI test: runs the real index.html + script.js in jsdom windows against the real Java server.
 *
 *   cd tests/frontend && npm install jsdom@24 && node ui-e2e.test.js
 *
 * (needs the project built: ./build.sh). It starts its own server on a free port with a temp data dir.
 */
const { JSDOM, ResourceLoader } = require('jsdom');
const { spawn } = require('child_process');
const path = require('path');
const os = require('os');
const fs = require('fs');

const ROOT = path.resolve(__dirname, '..', '..');
const PORT = 5100 + Math.floor(Math.random() * 400);
const BASE = `http://localhost:${PORT}`;
const sleep = (ms) => new Promise(r => setTimeout(r, ms));

let passed = 0, failed = 0;
async function test(name, fn) {
    const t = Date.now();
    try { await fn(); passed++; console.log(`  PASS  ${name.padEnd(80)} ${Date.now() - t} ms`); }
    catch (e) { failed++; console.log(`  FAIL  ${name}\n        ${e.stack.split('\n').slice(0, 3).join('\n        ')}`); }
}
function check(c, m) { if (!c) throw new Error(m); }
async function until(cond, what, ms = 6000) {
    const end = Date.now() + ms;
    while (Date.now() < end) { if (await cond()) return; await sleep(25); }
    throw new Error('timed out waiting for: ' + what);
}

// ------------------------------------------------------------------ a simulated browser tab
class LocalOnly extends ResourceLoader {            // never touch the internet (Font Awesome CDN etc.)
    fetch(url, o) { return url.startsWith(BASE) ? super.fetch(url, o) : Promise.resolve(Buffer.from('')); }
}
async function openBrowser(name) {
    const alerts = [];
    const dom = await JSDOM.fromURL(BASE + '/', {
        runScripts: 'dangerously', resources: new LocalOnly(), pretendToBeVisual: true,
        beforeParse(w) {
            w.fetch = (u, o) => fetch(u, o);
            w.scrollTo = () => {}; w.HTMLCanvasElement.prototype.getContext = () => null;     // jsdom lacks both
            w.alert = (m) => alerts.push(m);
            w.confirm = () => true;
        }
    });
    const w = dom.window, d = w.document;
    await until(() => w.document.readyState === 'complete' && typeof w.eval('typeof handleLogin') === 'string' && w.eval('typeof handleLogin') === 'function', 'script load');
    const $ = (id) => d.getElementById(id);
    const b = {
        name, w, d, $, alerts,
        visible: (id) => !$(id).classList.contains('hidden'),
        click: (id) => $(id).dispatchEvent(new w.MouseEvent('click', { bubbles: true })),
        set: (id, v) => { $(id).value = v; $(id).dispatchEvent(new w.Event('change', { bubbles: true })); },
        cell: (i) => $('board').children[i],
        cells: () => [...$('board').children].map(c => c.textContent),
        status: () => $('status-message').textContent,
        async register(user, pass) {
            b.set('auth-username', user); b.set('auth-password', pass);
            b.click('register-btn');
            await until(() => $('auth-status').textContent.includes('Account created'), 'registration');
        },
        async login(user, pass) {
            b.set('auth-username', user); b.set('auth-password', pass);
            b.click('login-btn');
            await until(() => b.visible('window-setup'), 'login -> setup window');
        },
        close() { w.eval('wsWantOpen = false'); try { w.eval('ws && ws.close()'); } catch (e) {} w.close(); }
    };
    return b;
}

(async () => {
    const data = fs.mkdtempSync(path.join(os.tmpdir(), 'ttt-ui-'));
    const srv = spawn('java', ['-cp', path.join(ROOT, 'out'), 'tictactoe.Main'], {
        cwd: ROOT, env: { ...process.env, PORT: String(PORT), DATA_DIR: data, WEB_DIR: path.join(ROOT, 'web'), TURN_SECONDS: '10', ADMIN_PASSWORD: 'adminpass1', JAVA_TOOL_OPTIONS: '' },
        stdio: ['ignore', 'pipe', 'pipe']
    });
    let log = '';
    srv.stdout.on('data', d => log += d); srv.stderr.on('data', d => log += d);
    try {
        await until(async () => { try { return (await fetch(BASE + '/health')).ok; } catch (e) { return false; } }, 'server start', 15000);
        console.log(`\nServer up on :${PORT}\n`);

        const A = await openBrowser('alice'), B = await openBrowser('bob');

        console.log('== Auth & setup screen');
        await test('page loads with the auth window only; no leftover template or legacy-socket markers', async () => {
            check(A.visible('window-auth') && !A.visible('window-setup'), 'auth first');
            check(!A.d.documentElement.innerHTML.includes('socket.io') && !A.d.documentElement.innerHTML.includes('{{'), 'no template/socket.io remnants');
        });
        await test('register validation messages; successful register then login shows profile + ELO + online status', async () => {
            A.set('auth-username', 'ab'); A.set('auth-password', '123'); A.click('register-btn');
            check(A.$('auth-status').textContent.includes('Error'), 'client-side validation');
            await A.register('alice', 'secret-alice');
            A.set('auth-username', 'alice'); A.set('auth-password', 'wrong-pass'); A.click('login-btn');
            await until(() => A.$('auth-status').textContent.includes('Invalid'), 'bad password message');
            await A.login('alice', 'secret-alice');
            check(A.$('display-username').textContent === 'alice', 'username shown');
            check(A.$('display-elo').textContent === '1200', 'elo shown');
            await until(() => A.$('conn-status').textContent.includes('online'), 'websocket connected');
        });
        await test('rules box follows player count; AI mode locks players to 2', async () => {
            A.set('game-mode', 'local'); A.set('player-count', '4');
            check(A.visible('win-length-container') && A.$('win-length-select').options.length === 2, '4 players -> win 4/5');
            check(A.$('rules-box').textContent.includes('5x5'), 'mentions 5x5');
            A.set('player-count', '6'); check(A.$('win-length-select').options.length === 3, '6 players -> win 4/5/6');
            A.set('game-mode', 'ai'); check(A.$('player-count').value === '2' && A.$('player-count').disabled, 'AI locks to 2 players');
            check(!A.visible('win-length-container'), 'no win-length for 2 players');
        });


        console.log('\n== Register / login form hygiene + soundtrack controls');
        await test('after Register the form is emptied, so the user must type the credentials again to log in', async () => {
            const T = await openBrowser('formtest');
            T.set('auth-username', 'formuser'); T.set('auth-password', 'secret-formuser'); T.click('register-btn');
            await until(() => T.$('auth-status').textContent.includes('Account created'), 'registration message');
            check(T.$('auth-username').value === '' && T.$('auth-password').value === '', 'username and password must both be cleared after registering');
            T.click('login-btn');                                           // nothing typed -> must NOT log in
            await until(() => T.$('auth-status').textContent.includes('enter your username'), 'empty-form login refused');
            check(!T.visible('window-setup'), 'must not be logged in with an empty form');
            T.set('auth-username', 'formuser'); T.set('auth-password', 'secret-formuser'); T.click('login-btn');
            await until(() => T.visible('window-setup'), 'login after typing again');
            check(T.$('auth-username').value === '' && T.$('auth-password').value === '', 'form cleared after a successful login');
            T.click('logout-btn');
            check(T.visible('window-auth') && T.$('auth-username').value === '' && T.$('auth-password').value === '', 'form still empty after logout');
            check(T.$('auth-username').getAttribute('autocomplete') === 'off' && T.$('auth-password').getAttribute('autocomplete') === 'new-password', 'browser auto-fill disabled on the auth fields');
            T.close();
        });
        await test('a failed registration (name taken) keeps what was typed so it can be corrected', async () => {
            const T = await openBrowser('formtest2');
            T.set('auth-username', 'formuser'); T.set('auth-password', 'another-secret'); T.click('register-btn');
            await until(() => /exists|taken/i.test(T.$('auth-status').textContent), 'duplicate message: ' + T.$('auth-status').textContent);
            check(T.$('auth-username').value === 'formuser', 'username kept after a failed registration');
            T.close();
        });
        await test('music controls: toggle button, settings checkbox and volume persist; engine degrades gracefully without Web Audio', async () => {
            const T = await openBrowser('musictest');
            const M = T.w.eval('Music');
            check(M.isEnabled() === true && T.$('music-btn').textContent.includes('Music: ON'), 'music defaults to ON');
            check(T.w.eval('Settings.data.musicVolume') === 50, 'default music volume 50');
            T.click('music-btn-auth');
            check(M.isEnabled() === false && T.$('music-btn').textContent.includes('Music: OFF') && T.w.eval('Settings.data.music') === false, 'toggle -> OFF and saved');
            check(T.w.localStorage.getItem('ttt.settings').includes('"music":false'), 'persisted in localStorage');
            T.click('music-btn-auth');
            check(M.isEnabled() === true, 'toggle -> ON again');
            T.$('set-music-volume').value = '80'; T.$('set-music-volume').dispatchEvent(new T.w.Event('input', { bubbles: true }));
            check(M.getVolume() === 80 && T.$('set-music-volume-val').textContent === '80%', 'volume slider updates engine and label');
            T.$('set-music-volume').value = '0'; T.$('set-music-volume').dispatchEvent(new T.w.Event('input', { bubbles: true }));
            check(T.$('music-btn').textContent.includes('Music: OFF'), 'volume 0 shows as off');
            T.close();
        });

        console.log('\n== Play vs AI (server engine)');
        await test('hard AI: answers every move, never loses; result window + history + replay work', async () => {
            A.set('game-mode', 'ai'); A.set('ai-difficulty', 'hard'); A.click('start-match-btn');
            check(A.visible('window-game') && A.$('board').children.length === 9, 'game window, 3x3');
            let moves = 0;
            while (!A.visible('window-leaderboard') && moves < 20) {
                const turnIsMine = A.status().includes('Player 1') || moves === 0 || A.status().includes('Match Live');
                const free = [...A.$('board').children].findIndex(c => c.textContent === '');
                if (free < 0) break;
                const before = A.cells().filter(x => x).length;
                A.cell(free).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
                moves++;
                await until(() => A.visible('window-leaderboard') || A.cells().filter(x => x).length >= before + 2, 'AI reply');
            }
            await until(() => A.visible('window-leaderboard'), 'game ends', 8000);
            const summary = A.$('match-result-summary').textContent;
            check(/Draw|Player 2 \(O\)/.test(summary), 'hard AI must not lose, got: ' + summary);
            check(A.$('match-elo-summary').textContent.includes('ELO'), 'ELO line shown for an AI game');
            check(A.$('leaderboard-list').children.length >= 1, 'leaderboard populated');
            check(A.$('rematch-btn').classList.contains('hidden'), 'no rematch button offline');
            A.click('back-to-setup-btn');
            await until(() => A.$('match-history-list').querySelectorAll('button').length >= 1, 'history has a replayable entry');
            A.$('match-history-list').querySelector('button').dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
            check(A.visible('replay-modal'), 'replay opens');
            A.click('replay-next'); A.click('replay-next');
            check(A.$('replay-status').textContent.startsWith('Step 2 /'), 'replay steps forward');
            check(A.$('replay-board').children.length === 9 && A.$('replay-board').children[0].textContent !== '', 'replay board shows moves');
            A.click('replay-prev'); check(A.$('replay-status').textContent.startsWith('Step 1 /'), 'prev works');
            A.click('replay-close'); check(!A.visible('replay-modal'), 'replay closes');
        });
        await test('easy AI can be beaten and the win is saved with a verified ELO gain', async () => {
            A.set('ai-difficulty', 'easy');
            let won = false;
            for (let attempt = 0; attempt < 6 && !won; attempt++) {
                A.click('start-match-btn');
                // greedy human: take win cells / block like a sane player using the board text
                for (let step = 0; step < 6 && !A.visible('window-leaderboard'); step++) {
                    const cells = A.cells();
                    const lines = [[0,1,2],[3,4,5],[6,7,8],[0,3,6],[1,4,7],[2,5,8],[0,4,8],[2,4,6]];
                    let pick = -1;
                    for (const sym of ['X', 'O']) for (const l of lines) {
                        const vals = l.map(i => cells[i]);
                        if (vals.filter(v => v === sym).length === 2 && vals.includes('')) { const c = l[vals.indexOf('')]; if (pick < 0 || sym === 'X') pick = c; }
                    }
                    if (pick < 0) pick = cells[4] === '' ? 4 : cells.findIndex(c => c === '');
                    const before = cells.filter(x => x).length;
                    A.cell(pick).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
                    await until(() => A.visible('window-leaderboard') || A.cells().filter(x => x).length >= before + 2, 'AI reply');
                }
                await until(() => A.visible('window-leaderboard'), 'result');
                won = A.$('match-result-summary').textContent.includes('Player 1');
                if (won) check(/ELO \+\d+/.test(A.$('match-elo-summary').textContent), 'ELO gain: ' + A.$('match-elo-summary').textContent);
                A.click('back-to-setup-btn');
            }
            check(won, 'should beat the easy AI within a few games');
            const me = await (await fetch(BASE + '/me', { headers: { Authorization: 'Bearer ' + A.w.eval('authToken') } })).json();
            check(String(me.elo) === A.$('display-elo').textContent, `header ELO ${A.$('display-elo').textContent} must equal the server's ${me.elo}`);
        });
        await test('hint (no Gemini key here -> local engine) highlights a cell and explains; heatmap toggles; probability bar moves', async () => {
            A.set('ai-difficulty', 'medium'); A.click('start-match-btn');
            A.cell(0).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
            await until(() => A.cells().filter(x => x).length === 2, 'AI reply');
            A.click('get-hint-btn');
            await until(() => !A.$('ai-hint-text').classList.contains('hidden') && A.$('ai-hint-text').textContent.includes('Play cell'), 'hint text');
            check(A.$('ai-hint-text').textContent.includes('Local engine'), 'labels the source');
            check(A.d.querySelectorAll('.cell.hint').length === 1, 'recommended cell highlighted');
            A.click('heatmap-btn');
            await until(() => [...A.$('board').children].some(c => c.style.background.includes('rgba')), 'heatmap painted');
            check(A.$('heatmap-btn').classList.contains('active'), 'button state');
            A.click('heatmap-btn'); check(![...A.$('board').children].some(c => c.style.background.includes('rgba')), 'heatmap cleared');
            check(/^\d+%$/.test(A.$('prob-text').textContent), 'probability shown: ' + A.$('prob-text').textContent);
            A.click('pause-resume-btn'); check(A.status() === 'Game Paused.', 'paused');
            const emptyIdx = A.cells().findIndex(c => c === '');
            A.cell(emptyIdx).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true })); check(A.cells()[emptyIdx] === '', 'no moves while paused');
            A.click('pause-resume-btn'); check(A.$('pause-resume-btn').textContent.includes('Pause'), 'resumed');
            A.click('end-match-btn'); check(A.visible('window-setup'), 'end game returns to setup');
        });
        await test('local pass-and-play, 3 players on 5x5, win length 4, ends with a result', async () => {
            A.set('game-mode', 'local'); A.set('player-count', '3'); A.set('win-length-select', '4'); A.click('start-match-btn');
            check(A.$('board').children.length === 25, '5x5'); check(A.$('participants-list').children.length === 3, '3 participants listed');
            for (const i of [0, 1, 2, 5, 6, 7, 10, 11, 12, 15]) A.cell(i).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
            check(A.status().includes('Player 1') && A.status().includes('Wins'), 'status: ' + A.status());
            check(A.d.querySelectorAll('.cell.win').length === 4, 'winning line highlighted');
            await until(() => A.visible('window-leaderboard'), 'result window');
            check(A.$('match-elo-summary').textContent === '', 'no ELO for local games');
            A.click('back-to-setup-btn');
        });

        console.log('\n== Online multiplayer (two browser windows)');
        await B.register('bob', 'secret-bob'); await B.login('bob', 'secret-bob');
        await until(() => B.$('conn-status').textContent.includes('online'), 'bob connected');
        let code;
        await test('alice creates a room; it appears in bob\'s open-room list; bob joins from the list', async () => {
            A.set('game-mode', 'online'); A.set('player-count', '2'); A.click('create-room-btn');
            await until(() => A.visible('window-game') && A.$('room-badge').textContent.startsWith('ROOM'), 'alice in room');
            code = A.$('room-badge').textContent.replace('ROOM ', '');
            await until(() => A.status().includes('Waiting for players (1/2)') && A.status().includes(code), 'waiting status');
            check(A.$('participants-list').textContent.includes('alice') && A.$('participants-list').textContent.includes('Waiting for player'), 'participants');
            B.click('refresh-rooms-btn');
            await until(() => B.$('open-rooms-list').textContent.includes(code), 'room listed for bob');
            B.$('open-rooms-list').querySelector('button').dispatchEvent(new B.w.MouseEvent('click', { bubbles: true }));
            await until(() => B.visible('window-game') && A.status().includes('Your turn (X)'), 'both seated, match running');
            await until(() => B.status().includes("alice's turn"), 'bob sees whose turn: ' + B.status());
            check(A.$('timer-display').classList.contains('hidden') === false, 'timer visible');
        });
        await test('moves sync both ways; out-of-turn click is blocked client-side and server-side', async () => {
            B.cell(4).dispatchEvent(new B.w.MouseEvent('click', { bubbles: true }));
            await until(() => B.status().includes('Not your turn'), 'blocked: ' + B.status());
            A.cell(0).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
            await until(() => B.cells()[0] === 'X' && B.status().includes('Your turn (O)'), 'bob sees X and gets the turn');
            await until(() => A.cells()[0] === 'X' && A.status().includes("bob's turn"), 'alice status');
            check(B.cell(0).classList.contains('sym-0'), 'symbol coloured');
        });
        await test('chat is delivered to the other player and HTML in messages is NOT interpreted (XSS-safe)', async () => {
            A.set('chat-input', '<b id="pwn">hi</b><img src=x onerror="window.pwned=1">'); A.click('send-chat-btn');
            await until(() => B.$('chat-box').textContent.includes('<b id="pwn">hi</b>'), 'message arrives as text');
            check(!B.d.getElementById('pwn') && B.$('chat-box').querySelectorAll('img,b').length === 0, 'no HTML injected');
            check(B.w.pwned === undefined, 'no script ran');
        });
        await test('hint is only available on your turn online; spectator joins and sees live state', async () => {
            A.click('get-hint-btn');
            await until(() => A.$('ai-hint-text').textContent.includes('your turn'), 'alice told to wait');
            B.click('get-hint-btn');
            await until(() => B.$('ai-hint-text').textContent.includes('Play cell'), 'bob gets a hint on his turn');
            const C = await openBrowser('carol');
            await C.register('carol', 'secret-carol'); await C.login('carol', 'secret-carol');
            await until(() => C.$('conn-status').textContent.includes('online'), 'carol connected');
            C.set('room-code', code.toLowerCase()); C.click('spectate-btn');
            await until(() => C.visible('window-game') && C.cells()[0] === 'X', 'spectator sees the board');
            check(C.$('room-display').textContent.includes('Spectating'), 'spectating label');
            check(C.$('get-hint-btn').disabled && C.$('pause-resume-btn').disabled, 'spectator controls disabled');
            await until(() => A.$('spectator-count').textContent.includes('1 spectator'), 'players see the spectator count');
            C.cell(5).dispatchEvent(new C.w.MouseEvent('click', { bubbles: true })); check(C.cells()[5] === '', 'spectator cannot move');
            C.click('end-match-btn');
            await until(() => A.$('spectator-count').textContent === '', 'spectator left');
            C.close();
        });
        await test('dropping bob\'s socket auto-reconnects and he keeps his seat; pause/resume works for both', async () => {
            B.w.eval('ws.close()');
            await until(() => B.$('conn-status').textContent.includes('offline'), 'offline detected');
            await until(() => B.$('conn-status').textContent.includes('online'), 'auto-reconnected', 8000);
            await until(() => B.visible('window-game') && B.cells()[0] === 'X' && B.status().includes('Your turn (O)'), 'seat and board restored: ' + B.status());
            A.click('pause-resume-btn');
            await until(() => B.status() === 'Game Paused.' && B.$('pause-resume-btn').textContent.includes('Resume'), 'bob sees pause');
            B.click('pause-resume-btn');
            await until(() => A.status().includes("bob's turn") && A.$('pause-resume-btn').textContent.includes('Pause'), 'resumed for both');
        });
        await test('alice wins the top row: both windows show the result, highlight the line and ELO deltas', async () => {
            B.cell(3).dispatchEvent(new B.w.MouseEvent('click', { bubbles: true }));
            await until(() => A.status().includes('Your turn'), 'alice turn');
            A.cell(1).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
            await until(() => B.status().includes('Your turn'), 'bob turn');
            B.cell(4).dispatchEvent(new B.w.MouseEvent('click', { bubbles: true }));
            await until(() => A.status().includes('Your turn'), 'alice turn');
            A.cell(2).dispatchEvent(new A.w.MouseEvent('click', { bubbles: true }));
            await until(() => A.status().includes('alice (X) Wins') && B.status().includes('alice (X) Wins'), 'status in both');
            check(A.d.querySelectorAll('.cell.win').length === 3, 'line highlighted');
            await until(() => A.visible('window-leaderboard') && B.visible('window-leaderboard'), 'result windows', 4000);
            check(A.$('match-result-summary').textContent.includes('alice (X) wins'), 'summary');
            check(A.$('match-elo-summary').textContent.includes('alice +16') && A.$('match-elo-summary').textContent.includes('bob -16'), 'elo: ' + A.$('match-elo-summary').textContent);
            check(!A.$('rematch-btn').classList.contains('hidden'), 'rematch offered');
            await until(() => A.$('display-elo').textContent === '1216' || Number(A.$('display-elo').textContent) > 1200, 'header ELO refreshed');
            check(A.$('leaderboard-list').textContent.includes('alice'), 'leaderboard lists alice');
        });
        await test('rematch brings both players back to a fresh board with bob starting', async () => {
            A.click('rematch-btn');
            await until(() => A.visible('window-game') && B.visible('window-game'), 'both back in the arena');
            await until(() => A.cells().every(c => c === '') && B.status().includes('Your turn (O)'), 'fresh board, bob first: ' + B.status());
            check(A.d.querySelectorAll('.cell.win').length === 0, 'old highlight cleared');
        });
        await test('leaving mid-match: End Game asks for confirmation, forfeits, opponent is told', async () => {
            let asked = 0; A.w.confirm = () => { asked++; return true; };
            A.click('end-match-btn');
            check(asked === 1 && A.visible('window-setup'), 'confirm shown, back on setup');
            await until(() => B.status().includes('bob (O) Wins') || B.status().includes('Wins'), 'bob wins by forfeit: ' + B.status());
        });
        await test('a bad room code shows an inline error and does not change screen', async () => {
            A.set('room-code', 'NOPE1'); A.click('join-btn');
            await until(() => A.$('room-display').textContent.includes('not found'), 'error shown');
            check(A.visible('window-setup'), 'still on setup');
        });
        await test('page reload restores the session and drops you back into your room', async () => {
            B.click('back-to-setup-btn');
            await sleep(100);
            A.set('game-mode', 'online'); A.click('create-room-btn');
            await until(() => A.visible('window-game') && A.$('room-badge').textContent.startsWith('ROOM'), 'new room');
            const room2 = A.$('room-badge').textContent.replace('ROOM ', '');
            const sess = A.w.sessionStorage.getItem('ttt.session');
            check(sess && JSON.parse(sess).room === room2, 'room saved in sessionStorage');
            // simulate a reload: a new tab-like window seeded with the same sessionStorage contents
            const A2 = await JSDOM.fromURL(BASE + '/', {
                runScripts: 'dangerously', resources: new LocalOnly(), pretendToBeVisual: true,
                beforeParse(w) { w.fetch = (u, o) => fetch(u, o); w.scrollTo = () => {}; w.HTMLCanvasElement.prototype.getContext = () => null; w.alert = () => {}; w.confirm = () => true; w.sessionStorage.setItem('ttt.session', sess); }
            });
            await until(() => A2.window.document.getElementById('window-game') && !A2.window.document.getElementById('window-game').classList.contains('hidden'), 'restored into the game window', 8000);
            check(A2.window.document.getElementById('room-badge').textContent === 'ROOM ' + room2, 'same room');
            A2.window.eval('wsWantOpen=false; ws.close()'); A2.window.close();
        });
        await test('logout returns to the login screen and clears the session', async () => {
            B.click('logout-btn'); check(B.visible('window-auth'), 'login screen');
            check(B.w.sessionStorage.getItem('ttt.session') === null, 'session cleared');
        });
        A.close(); B.close();
    } catch (e) {
        failed++; console.log('FATAL', e.stack);
    } finally {
        srv.kill();
        console.log(`\n${passed} passed, ${failed} failed`);
        if (failed) console.log('--- server log tail ---\n' + log.split('\n').slice(-15).join('\n'));
        process.exit(failed ? 1 : 0);
    }
})();
