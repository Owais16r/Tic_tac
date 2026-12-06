/* =====================================================================
   Multiplayer Tic-Tac-Toe - soundtrack
   "Neon Gridlock": an original synthwave track generated live with the Web Audio API.
   No audio files, nothing to download, nothing copyrighted.  100 BPM, A minor, 16 bars (~38 s), then it loops.
   Layers: warm pad, driving bass, plucked arpeggio with a dotted-eighth echo, lead melody and drums.
   Lobby = pad + bass + arpeggio + soft lead + gentle beat.   Match = full drums, fills and the full lead.
   Browsers only allow sound after the first click / key press, so the track starts on your first interaction.
   ===================================================================== */
'use strict';
const Music = (() => {
    const BPM = 100, STEP = 60 / BPM / 4, BAR = 16, BARS = 16;             // one step = a sixteenth note
    const mtof = (m) => 440 * Math.pow(2, (m - 69) / 12);

    // ---- harmony: Am F C G | Am F C G | F G Am Em | F G C G  (all diatonic to A minor, so every melody note is consonant)
    const CH = {
        Am: { root: 45, pad: [57, 60, 64] }, F: { root: 41, pad: [57, 60, 65] }, C: { root: 48, pad: [55, 60, 64] },
        G: { root: 43, pad: [55, 59, 62] }, Em: { root: 40, pad: [55, 59, 64] }
    };
    const PROG = ['Am', 'F', 'C', 'G', 'Am', 'F', 'C', 'G', 'F', 'G', 'Am', 'Em', 'F', 'G', 'C', 'G'];
    const ARP = [0, 1, 2, 3, 2, 1, 2, 1];                                   // indices into [t0, t1, t2, t0+octave], one per eighth

    // ---- lead melody: per bar, [startStep, midiNote, lengthInSteps]
    const MEL = [
        [[0, 76, 4], [4, 72, 2], [6, 74, 2], [8, 76, 6], [14, 72, 2]],
        [[0, 77, 4], [4, 76, 2], [6, 72, 2], [8, 69, 8]],
        [[0, 72, 4], [4, 76, 4], [8, 79, 6], [14, 76, 2]],
        [[0, 74, 4], [4, 71, 2], [6, 69, 2], [8, 71, 4], [12, 74, 4]],
        [[0, 76, 4], [4, 81, 4], [8, 79, 4], [12, 76, 4]],
        [[0, 77, 4], [4, 81, 4], [8, 77, 4], [12, 72, 4]],
        [[0, 79, 4], [4, 76, 4], [8, 72, 4], [12, 76, 4]],
        [[0, 74, 6], [6, 71, 2], [8, 67, 8]],
        [[0, 81, 6], [6, 79, 2], [8, 77, 4], [12, 72, 4]],
        [[0, 79, 6], [6, 74, 2], [8, 71, 4], [12, 74, 4]],
        [[0, 76, 4], [4, 81, 8], [12, 79, 2], [14, 76, 2]],
        [[0, 76, 6], [6, 74, 2], [8, 71, 4], [12, 67, 4]],
        [[0, 77, 4], [4, 81, 4], [8, 84, 6], [14, 81, 2]],
        [[0, 83, 4], [4, 79, 4], [8, 74, 4], [12, 79, 4]],
        [[0, 84, 4], [4, 79, 4], [8, 76, 4], [12, 72, 4]],
        [[0, 74, 4], [4, 71, 4], [8, 67, 4], [12, 71, 2], [14, 74, 2]]
    ];

    // ---------------------------------------------------------------- audio graph
    function impulse(c, seconds) {                                          // dark synthetic hall: decaying, smoothed noise
        const len = Math.floor(c.sampleRate * seconds), buf = c.createBuffer(2, len, c.sampleRate);
        let seed = 1234567;
        const rnd = () => { seed = (seed * 1664525 + 1013904223) >>> 0; return seed / 4294967296 * 2 - 1; };
        for (let ch = 0; ch < 2; ch++) {
            const d = buf.getChannelData(ch); let lp = 0;
            for (let i = 0; i < len; i++) { lp += (rnd() - lp) * 0.35; d[i] = lp * Math.pow(1 - i / len, 2.6); }
        }
        return buf;
    }
    function sub(c, dest, gain, sends) {                                    // a gain stage feeding the master and optional effect sends
        const g = c.createGain(); g.gain.value = gain; g.connect(dest);
        (sends || []).forEach(([node, amt]) => { const s = c.createGain(); s.gain.value = amt; g.connect(s); s.connect(node); });
        return g;
    }
    function makeBus(c, outGain) {
        const master = c.createGain(); master.gain.value = outGain;
        const comp = c.createDynamicsCompressor();
        comp.threshold.value = -20; comp.knee.value = 14; comp.ratio.value = 4; comp.attack.value = 0.005; comp.release.value = 0.22;
        master.connect(comp); comp.connect(c.destination);

        const revIn = c.createGain(), conv = c.createConvolver(), revOut = c.createGain();
        conv.buffer = impulse(c, 2.4); revOut.gain.value = 0.7;
        revIn.connect(conv); conv.connect(revOut); revOut.connect(master);

        const dIn = c.createGain(), dly = c.createDelay(1), fb = c.createGain(), lp = c.createBiquadFilter(), dOut = c.createGain();
        dly.delayTime.value = 60 / BPM * 0.75; fb.gain.value = 0.36; lp.type = 'lowpass'; lp.frequency.value = 6000; dOut.gain.value = 0.8;
        dIn.connect(dly); dly.connect(lp); lp.connect(fb); fb.connect(dly); lp.connect(dOut); dOut.connect(master); dOut.connect(revIn);

        const noise = c.createBuffer(1, c.sampleRate, c.sampleRate), nd = noise.getChannelData(0);
        let seed = 98765; for (let i = 0; i < nd.length; i++) { seed = (seed * 1664525 + 1013904223) >>> 0; nd[i] = seed / 4294967296 * 2 - 1; }

        return {
            c, master, noise,
            pad: sub(c, master, 0.9, [[revIn, 0.5]]),
            bass: sub(c, master, 1.0, []),
            arp: sub(c, master, 0.9, [[dIn, 0.6], [revIn, 0.18]]),
            lead: sub(c, master, 0.9, [[dIn, 0.34], [revIn, 0.38]]),
            drums: sub(c, master, 1.0, []),
            snare: sub(c, master, 1.0, [[revIn, 0.3]])
        };
    }

    // ---------------------------------------------------------------- instruments
    function voice(c, dest, t, dur, freq, o) {
        const g = c.createGain(), f = c.createBiquadFilter();
        f.type = 'lowpass'; f.Q.value = o.q || 0.7;
        f.frequency.setValueAtTime(o.cut, t);
        if (o.cutEnd) f.frequency.exponentialRampToValueAtTime(o.cutEnd, t + (o.sweep || dur));
        const a = o.a || 0.005, r = o.r || 0.08;
        g.gain.setValueAtTime(0.0001, t);
        g.gain.linearRampToValueAtTime(o.vol, t + a);
        let end;
        if (o.pluck) { g.gain.exponentialRampToValueAtTime(0.0001, t + a + dur); end = t + a + dur + 0.05; }
        else { g.gain.setValueAtTime(o.vol, t + dur); g.gain.linearRampToValueAtTime(0.0001, t + dur + r); end = t + dur + r + 0.05; }
        (o.detune || [0]).forEach(d => {
            const osc = c.createOscillator();
            osc.type = o.type; osc.frequency.value = freq; osc.detune.value = d;
            if (o.vib) {
                const lfo = c.createOscillator(), lg = c.createGain();
                lfo.frequency.value = o.vib.rate; lg.gain.setValueAtTime(0, t); lg.gain.linearRampToValueAtTime(o.vib.depth, t + 0.25);
                lfo.connect(lg); lg.connect(osc.detune); lfo.start(t); lfo.stop(end);
            }
            osc.connect(f); osc.start(t); osc.stop(end);
        });
        f.connect(g);
        let out = g;
        if (o.pan && c.createStereoPanner) { const p = c.createStereoPanner(); p.pan.value = o.pan; g.connect(p); out = p; }
        out.connect(dest);
    }
    function kick(b, t, vol) {
        const c = b.c, o = c.createOscillator(), g = c.createGain();
        o.type = 'sine'; o.frequency.setValueAtTime(155, t); o.frequency.exponentialRampToValueAtTime(42, t + 0.14);
        g.gain.setValueAtTime(vol, t); g.gain.exponentialRampToValueAtTime(0.0001, t + 0.34);
        o.connect(g); g.connect(b.drums); o.start(t); o.stop(t + 0.36);
    }
    function noiseHit(b, dest, t, vol, dur, type, freq, q) {
        const c = b.c, s = c.createBufferSource(), f = c.createBiquadFilter(), g = c.createGain();
        s.buffer = b.noise; f.type = type; f.frequency.value = freq; f.Q.value = q || 0.7;
        g.gain.setValueAtTime(vol, t); g.gain.exponentialRampToValueAtTime(0.0001, t + dur);
        s.connect(f); f.connect(g); g.connect(dest);
        s.start(t, (t * 7.13) % 0.5); s.stop(t + dur + 0.02);
    }
    function snare(b, t, vol) {
        noiseHit(b, b.snare, t, vol, 0.2, 'bandpass', 1900, 0.8);
        const c = b.c, o = c.createOscillator(), g = c.createGain();
        o.type = 'triangle'; o.frequency.setValueAtTime(190, t); o.frequency.exponentialRampToValueAtTime(120, t + 0.1);
        g.gain.setValueAtTime(vol * 0.55, t); g.gain.exponentialRampToValueAtTime(0.0001, t + 0.12);
        o.connect(g); g.connect(b.snare); o.start(t); o.stop(t + 0.14);
    }
    const hat = (b, t, vol) => noiseHit(b, b.drums, t, vol, 0.045, 'highpass', 7500, 0.7);

    // ---------------------------------------------------------------- the arrangement (shared by live playback and offline rendering)
    /** level 0 = lobby, 1 = match. n = global sixteenth-note counter. */
    function scheduleStep(b, t, n, level) {
        const c = b.c, s = n % BAR, bar = Math.floor(n / BAR) % BARS, ch = CH[PROG[bar]], match = level >= 1;

        if (s === 0) {                                                       // pad: three detuned saws per chord tone, slow swell
            ch.pad.forEach((m, i) => voice(c, b.pad, t, BAR * STEP + 0.25, mtof(m), {
                type: 'sawtooth', detune: [-9, 8], vol: 0.028, a: 0.5, r: 0.7, cut: 600 + i * 60, cutEnd: 3200, sweep: BAR * STEP, pan: (i - 1) * 0.35 }));
        }
        if (s % 2 === 0) {
            const k = s / 2;
            const up = (k === 2 || k === 6) ? 12 : 0;                         // bass: eighth-note pulse with octave pops
            voice(c, b.bass, t, STEP * 1.7, mtof(ch.root + up), { type: 'sawtooth', vol: 0.165, a: 0.004, pluck: true, cut: 1300, cutEnd: 240, sweep: 0.2, q: 2 });
            voice(c, b.bass, t, STEP * 1.7, mtof(ch.root), { type: 'sine', vol: 0.17, a: 0.004, pluck: true, cut: 400 });
            const tones = [ch.pad[0] + 12, ch.pad[1] + 12, ch.pad[2] + 12, ch.pad[0] + 24];   // plucked arpeggio, panned left/right
            voice(c, b.arp, t, 0.2, mtof(tones[ARP[k]]), { type: 'sawtooth', detune: [-6, 6], vol: match ? 0.075 : 0.062, a: 0.004, pluck: true, cut: 6200, cutEnd: 1900, sweep: 0.22, pan: k % 2 ? 0.4 : -0.4 });
        }
        (MEL[bar] || []).forEach(([st, midi, len]) => {                       // lead melody
            if (st !== s) return;
            voice(c, b.lead, t, len * STEP * 0.94, mtof(midi), {
                type: 'sawtooth', detune: [-5, 6], vol: match ? 0.06 : 0.04, a: 0.025, r: 0.2, cut: 4600, vib: { rate: 5.4, depth: 7 } });
            voice(c, b.lead, t, len * STEP * 0.94, mtof(midi), {
                type: 'triangle', detune: [-3, 3], vol: match ? 0.07 : 0.05, a: 0.025, r: 0.2, cut: 3200, vib: { rate: 5.4, depth: 7 } });
        });

        // drums
        if (match) {
            if (s % 4 === 0) kick(b, t, 0.7);                                // four on the floor
            if (s === 4 || s === 12) snare(b, t, 0.3);
            if (s % 4 === 2) hat(b, t, 0.2);                                 // off-beat hats
            else if (s % 2 === 1) hat(b, t, 0.06);                            // ghost sixteenths
            if ((bar % 8) === 7 && s >= 12) snare(b, t, 0.12 + (s - 12) * 0.07);   // fill every 8 bars
        } else {
            if (s === 0 || s === 8) kick(b, t, 0.34);
            if (s % 4 === 2) hat(b, t, 0.06);
        }
    }

    // ---------------------------------------------------------------- live playback
    let ctx = null, bus = null, timer = null, nextTime = 0, step = 0, running = false, hidden = false, armed = false;
    let enabled = true, volume = 50, level = 0;
    const outGain = (v) => Math.pow(Math.max(0, Math.min(100, v)) / 100, 1.5) * 0.9;

    function ensure() {
        ctx = typeof getAudio === 'function' ? getAudio() : null;
        if (!ctx || typeof ctx.createGain !== 'function') return false;
        if (!bus || bus.c !== ctx) bus = makeBus(ctx, 0.0001);
        return true;
    }
    function pump() {
        if (!running || !ctx) return;
        while (nextTime < ctx.currentTime + 0.35) { scheduleStep(bus, nextTime, step, level); nextTime += STEP; step++; }
    }
    function start() {
        if (!enabled || running || hidden || volume <= 0 || !ensure()) return;
        try { if (ctx.state === 'suspended') ctx.resume(); } catch (e) { /* needs a user gesture */ }
        step = Math.ceil(step / BAR) * BAR;                                  // always (re)enter on a bar line
        nextTime = ctx.currentTime + 0.08; running = true;
        const now = ctx.currentTime;
        bus.master.gain.cancelScheduledValues(now); bus.master.gain.setValueAtTime(0.0001, now);
        bus.master.gain.setTargetAtTime(outGain(volume), now, 0.7);          // fade in
        timer = setInterval(pump, 40); pump(); sync();
    }
    function stop() {
        if (!running) return;
        running = false; clearInterval(timer); timer = null; sync();
        try { const now = ctx.currentTime; bus.master.gain.cancelScheduledValues(now); bus.master.gain.setTargetAtTime(0.0001, now, 0.12); } catch (e) { /* ignore */ }
    }
    function applyVolume() {
        if (running && bus) { const now = ctx.currentTime; bus.master.gain.cancelScheduledValues(now); bus.master.gain.setTargetAtTime(outGain(volume), now, 0.08); }
        if (volume <= 0) stop(); else if (enabled && armed === 'used') start();
    }

    // ---------------------------------------------------------------- UI sync + settings
    function sync() {
        const on = enabled && volume > 0;
        document.querySelectorAll('[data-music-toggle]').forEach(btn => {
            const full = btn.id === 'music-btn';
            btn.textContent = on ? (full ? '🎵 Music: ON' : '🎵') : (full ? '🔇 Music: OFF' : '🔇');
            btn.classList.toggle('music-on', on);
            btn.setAttribute('aria-pressed', on ? 'true' : 'false');
            btn.title = on ? 'Music on - now playing: Neon Gridlock (click to mute)' : 'Music off (click to play)';
        });
        const cb = byId('set-music'); if (cb) cb.checked = enabled;
        const sl = byId('set-music-volume'); if (sl) sl.value = volume;
        const lb = byId('set-music-volume-val'); if (lb) lb.textContent = volume + '%';
    }
    function persist() { Settings.data.music = enabled; Settings.data.musicVolume = volume; Settings.save(); }

    function arm() {                                                         // browsers require a user gesture before audio may start
        if (armed) return; armed = true;
        const go = () => {
            ['pointerdown', 'keydown', 'touchend'].forEach(ev => document.removeEventListener(ev, go, true));
            armed = 'used'; if (enabled) start();
        };
        ['pointerdown', 'keydown', 'touchend'].forEach(ev => document.addEventListener(ev, go, true));
    }

    const api = {
        BPM, LOOP_SECONDS: BARS * BAR * STEP, TITLE: 'Neon Gridlock',
        isEnabled: () => enabled, isRunning: () => running, getLevel: () => level, getVolume: () => volume,
        setEnabled(on) { enabled = !!on; persist(); sync(); if (enabled) { armed = 'used'; start(); } else stop(); },
        toggle() { api.setEnabled(!(enabled && volume > 0)); if (enabled && volume <= 0) api.setVolume(40); },
        setVolume(v) { volume = Math.max(0, Math.min(100, Math.round(v))); persist(); sync(); applyVolume(); },
        setScene(name) { level = name === 'game' ? 1 : 0; },
        /** Offline render of the arrangement (used by the tests and for exporting a preview). Resolves to an AudioBuffer. */
        render(seconds, lvl, rate) {
            const OAC = window.OfflineAudioContext || window.webkitOfflineAudioContext;
            if (!OAC) return Promise.resolve(null);
            const sr = rate || 44100, oc = new OAC(2, Math.ceil((seconds || 20) * sr), sr), b = makeBus(oc, 1);
            const steps = Math.ceil((seconds || 20) / STEP);
            for (let n = 0; n < steps; n++) scheduleStep(b, n * STEP, n, lvl === undefined ? 1 : lvl);
            return oc.startRendering();
        }
    };

    // ---------------------------------------------------------------- wiring
    enabled = Settings.data.music !== false;
    volume = Number.isFinite(Settings.data.musicVolume) ? Settings.data.musicVolume : 50;
    document.querySelectorAll('[data-music-toggle]').forEach(btn => btn.addEventListener('click', () => api.toggle()));
    const cb = byId('set-music'), sl = byId('set-music-volume');
    if (cb) cb.addEventListener('input', () => api.setEnabled(cb.checked));
    if (sl) sl.addEventListener('input', () => { api.setVolume(parseInt(sl.value, 10)); });
    document.addEventListener('visibilitychange', () => {                    // be polite: no background music from a hidden tab
        hidden = document.hidden;
        if (hidden) stop(); else if (enabled && armed === 'used') start();
    });
    sync(); arm();
    return api;
})();
