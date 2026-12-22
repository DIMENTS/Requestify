/*
 * The overlay's page. Requestify sends all it shows as one state (OverlayState.kt) whenever something changes; this
 * page only draws it, moves like the app does (Motion.kt, NowPlayingPane.kt), and runs the progress by itself.
 *
 * Viewers choose the titles and the names: they only ever go in as text (textContent), never as HTML.
 * OBS 28 to 30 run Chromium 103: nothing newer is used here.
 */
'use strict';

const page = document.documentElement;
const el = (id) => document.getElementById(id);
const card = el('card'), art = el('art'), track = el('track'), line = el('line'), next = el('next'), rows = el('rows');

const isPreview = new URLSearchParams(location.search).has('preview');
if (isPreview) page.dataset.preview = '';

/** How long a new song shows when the overlay is not always on screen. */
const SONG_SHOWS_MS = 10_000;
/** The preview of that shows the song again after this, or the page would stay empty. */
const PREVIEW_AGAIN_MS = 3_000;
/** Compact: how long the requester and the next request show in turn. When a song shows for 10 s, both must fit in it. */
const REQUESTER_TURN_MS = 14_000, NEXT_TURN_MS = 7_000, SHORT_TURN_MS = 5_500;
/** A new song waits this long at most for its album art, so they come in together. */
const ART_WAIT_MS = 1_500;
/** Requestify gone for this long: the card goes too. A shorter gap is not seen. */
const GONE_AFTER_MS = 2_500;
const RECONNECT_MS = 5_000;

// ---------------------------------------------------------------------------------------------------------- Motion

const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');

/** A spring as Compose has them, as the steps of an animation. */
function spring(damping, stiffness) {
    const speed = Math.sqrt(stiffness) / 1000;
    const decay = damping * speed;
    const swing = speed * Math.sqrt(1 - damping * damping);
    const ms = Math.ceil(Math.log(1000) / decay);
    const count = Math.ceil(ms / 16);
    const steps = Array.from({ length: count + 1 }, (_, i) => {
        const t = (i / count) * ms;
        return i === count ? 1 : 1 - Math.exp(-decay * t) * (Math.cos(swing * t) + (decay / swing) * Math.sin(swing * t));
    });
    return { ms, steps };
}

const ART_POP = spring(0.5, 400), SPATIAL = spring(0.8, 380), SLOW_SPATIAL = spring(0.8, 200);

/** Moves [element] through [frame] of 0 to 1 on [spec]; without motion it is there at once. */
function move(element, spec, frame, delay = 0) {
    if (reducedMotion.matches) return null;
    return element.animate(spec.steps.map(frame), { duration: spec.ms, delay, fill: 'backwards' });
}

const fadeIn = (element, ms = 220, delay = 80) =>
    element.animate([{ opacity: 0 }, { opacity: 1 }], { duration: ms, delay, easing: 'ease-out', fill: 'backwards' });

const fadeOut = (element, ms = 100) =>
    element.animate([{ opacity: 1 }, { opacity: 0 }], { duration: ms, easing: 'ease-out', fill: 'forwards' });

/**
 * Does [then] once an animation of [ms] is over: by the clock, never by the end of the animation itself. OBS draws no
 * frames of a page that is not on screen, and without frames no animation ends; what it leaves behind would pile up.
 */
const afterwards = (ms, then) => setTimeout(then, ms + 40);

/** Fades [element] out and takes it off the page. */
function fadeAway(element) {
    fadeOut(element, 100);
    afterwards(100, () => element.remove());
}

const mix = (from, to, at) => from + (to - from) * at;

/** Changes the content of [element]: the old fades out where it was, the new rises in as it fades in. */
function fadeThrough(element, change) {
    const old = element.cloneNode(true);
    old.removeAttribute('id');
    for (const part of old.querySelectorAll('[id]')) part.removeAttribute('id');
    Object.assign(old.style, {
        position: 'absolute', margin: '0',
        left: `${element.offsetLeft}px`, top: `${element.offsetTop}px`,
        width: `${element.offsetWidth}px`, height: `${element.offsetHeight}px`,
    });
    element.parentNode.append(old);
    fadeAway(old);
    change();
    fadeIn(element);
    const rise = element.offsetHeight / 3;
    move(element, SPATIAL, (at) => ({ transform: `translateY(${mix(rise, 0, at)}px)` }));
}

/** Makes [change], and lets the card grow or shrink to its new height. */
function resizing(change) {
    const from = card.offsetHeight;
    change();
    const to = card.offsetHeight;
    if (from > 0 && from !== to) move(card, SPATIAL, (at) => ({ height: `${mix(from, to, at)}px` }));
}

let popTimer = 0, popChange = null;

/** The album art shrinks to a circle, and pops back to its shape with [change] made. */
function popArt(change) {
    clearTimeout(popTimer);
    if (popChange) popChange(); // the art was still shrinking for this one
    popChange = null;
    if (reducedMotion.matches) {
        change();
        fadeIn(art, 220, 0);
        return;
    }
    for (const running of art.getAnimations()) running.cancel();
    const style = getComputedStyle(art);
    const circle = art.offsetWidth / 2;
    const corners = [style.borderTopLeftRadius, style.borderTopRightRadius, style.borderBottomRightRadius, style.borderBottomLeftRadius]
        .map((corner) => corner.endsWith('%') ? parseFloat(corner) * circle / 50 : parseFloat(corner));
    const shape = (at) => ({
        borderRadius: corners.map((corner) => `${mix(circle, corner, Math.min(1, Math.max(0, at)))}px`).join(' '),
        transform: `scale(${mix(0.86, 1, at)})`,
    });
    const shrink = art.animate([shape(1), shape(0)], { duration: 110, easing: 'ease-in', fill: 'forwards' });
    popChange = change;
    popTimer = afterwards(110, () => {
        popChange = null;
        change();
        move(art, ART_POP, shape);
        shrink.cancel();
    });
}

// ------------------------------------------------------------------------------------------------------------ State

/** The newest state from Requestify. */
let latest = null;
/** The song on the card, and the new one that still waits for its art. */
let shown = null, incoming = null;
/** When the example started: it plays from when the page got it. */
let exampleSince = 0;
let online = false;
let onScreen = false;
/** Until when (performance.now) the song shows, when it does not always. */
let showsUntil = 0;

function onState(state) {
    latest = state;
    if (state.song) paint(state.palette); // without one the card fades out in the colours it has
    arrange(state);
    if (!state.song) incoming = null;
    else if (isSameSong(shown, state.song)) {
        incoming = null;
        shown = state.song;
        catchUp();
        resizing(() => showLine());
    } else bring(state.song);
    if (!incoming) resizing(() => showNext(state.next));
    settle();
}

/** The same track that plays on, also when only now it is known who asked for it. */
function isSameSong(before, now) {
    if (!before) return false;
    if (before.key === now.key) return true;
    return before.title === now.title && before.artist === now.artist && before.artUrl === now.artUrl &&
        positionOf(now) > positionOf(before) - 10_000;
}

/** Puts a new song on the card, together with its art. */
async function bring(song) {
    const loading = incoming && incoming.key === song.key;
    incoming = song;
    if (loading) return;
    const picture = song.artUrl ? newPicture(song.artUrl) : null;
    if (picture) await Promise.race([picture.ready, new Promise((done) => setTimeout(done, ART_WAIT_MS))]);
    if (!incoming || incoming.key !== song.key) return; // another song meanwhile, or none
    shown = incoming;
    incoming = null;
    if (!shown.sampledAtEpochMs) exampleSince = Date.now();
    turn = 'who';
    showsUntil = performance.now() + SONG_SHOWS_MS;
    if (onScreen) {
        resizing(() => {
            popArt(() => showPicture(song, picture));
            fadeThrough(track, showText);
            showLine();
            showNext(latest.next);
        });
        catchUp();
    } else {
        showPicture(song, picture);
        showText();
        showLine();
        showNext(latest.next);
        catchUp(false);
    }
    settle();
}

/** Album art that loads; [ready] also when it cannot be loaded. */
function newPicture(url) {
    const image = new Image();
    image.alt = '';
    image.src = url;
    const picture = { image, loaded: false, ready: null };
    picture.ready = image.decode().then(() => { picture.loaded = true; }, () => {});
    return picture;
}

/** The art of [song], while that is on the card; art that is late comes in when it is there, over the note. */
function showPicture(song, picture) {
    if (shown.key !== song.key) return;
    for (const old of art.querySelectorAll('img')) old.remove();
    if (!picture) return;
    const add = () => { if (picture.loaded && shown.key === song.key) art.append(picture.image); };
    if (picture.loaded) add();
    else picture.ready.then(() => { add(); fadeIn(picture.image, 300, 0); });
}

function showText() {
    el('title').textContent = shown.title;
    el('artist').textContent = shown.artist;
}

function paint(palette) {
    const colours = {
        '--card': palette.card, '--row': palette.row, '--text': palette.text, '--text-quiet': palette.textQuiet,
        '--accent': palette.accent, '--track': palette.track, '--art': palette.art,
    };
    for (const [name, colour] of Object.entries(colours)) page.style.setProperty(name, colour);
}

/** The layout the streamer chose, and its words. */
function arrange(state) {
    const nextOn = state.showNext ? 'on' : 'off';
    if (page.dataset.layout !== state.layout || page.dataset.next !== nextOn) {
        page.dataset.layout = state.layout;
        page.dataset.next = nextOn;
        if (onScreen) fadeIn(card, 300, 0);
    }
    el('now-label').textContent = state.nowPlayingLabel;
    el('next-label').textContent = state.nextLabel;
}

// ----------------------------------------------------------------------------------------- Requester and next requests

function make(tag, className, text) {
    const made = document.createElement(tag);
    made.className = className;
    if (text !== undefined) {
        made.textContent = text;
        made.dir = 'auto';
    }
    return made;
}

/** The chip of how a viewer asked and the name; only the words when the streamer chose the song. */
function requesterOf(requester) {
    const parts = [];
    const colours = requester.source && latest.palette.chips[requester.source];
    if (requester.chip && colours) {
        const chip = make('span', 'chip', requester.chip);
        chip.style.background = colours.container;
        chip.style.color = colours.content;
        parts.push(chip);
    }
    parts.push(make('span', 'name', requester.name));
    return parts;
}

let turn = 'who', turnTimer = 0;
/** What the line says (as JSON), and the element that says it. */
let lineShown = null, lineNow = null;

/** Who asked for the song; in the compact layout the next request takes turns with it. */
function showLine() {
    const who = shown.requester;
    const soon = latest.layout === 'compact' && latest.showNext && latest.next[0] || null;
    line.hidden = !who && !soon;
    const showsSoon = soon && (!who || turn === 'soon');
    const content = showsSoon ? { soon: soon.key, label: latest.nextLabel } : who && { who, chips: latest.palette.chips };
    const now = JSON.stringify(content);
    if (now !== lineShown) {
        lineShown = now;
        // What shows now fades out; what was still on its way out goes at once.
        for (const old of [...line.children]) if (onScreen && old === lineNow) fadeAway(old); else old.remove();
        lineNow = null;
        if (content) {
            const added = make('div', showsSoon ? 'soon' : 'who');
            if (showsSoon) added.append(make('span', 'label', latest.nextLabel), make('span', 'soon-title', soon.artist ? `${soon.title} – ${soon.artist}` : soon.title));
            else added.append(...requesterOf(who));
            line.append(added);
            lineNow = added;
            if (onScreen) fadeIn(added);
        }
    }
    clearTimeout(turnTimer);
    turnTimer = 0;
    if (who && soon && onScreen) {
        const always = latest.visibility === 'always';
        turnTimer = setTimeout(() => {
            turn = turn === 'who' ? 'soon' : 'who';
            showLine();
        }, !always ? SHORT_TURN_MS : turn === 'who' ? REQUESTER_TURN_MS : NEXT_TURN_MS);
    }
}

/** The row of each next request, by its key. */
const nextRows = new Map();

/** The list of next requests of the large layout: rows that stay move to their new place, others come and go. */
function showNext(requests) {
    const wanted = latest.layout === 'large' && latest.showNext ? requests : [];
    const tops = new Map([...nextRows].map(([key, row]) => [key, row.offsetTop]));
    const animate = onScreen && !next.hidden;
    for (const [key, row] of nextRows) {
        if (wanted.some((request) => request.key === key)) continue;
        nextRows.delete(key);
        if (animate && wanted.length > 0) leave(row); else row.remove();
    }
    next.hidden = wanted.length === 0;
    for (const request of wanted) {
        const signature = JSON.stringify([request, latest.palette.chips]);
        let row = nextRows.get(request.key);
        if (!row || row.dataset.signature !== signature) {
            const fresh = rowOf(request);
            fresh.dataset.signature = signature;
            if (row) row.remove();
            row = fresh;
            nextRows.set(request.key, row);
        }
        rows.append(row);
    }
    if (!onScreen) return;
    for (const [key, row] of nextRows) {
        const from = tops.get(key);
        if (from === undefined) {
            fadeIn(row, 260, 90);
            move(row, SPATIAL, (at) => ({ transform: `translateY(${mix(16, 0, at)}px)` }), 60);
        } else if (from !== row.offsetTop) {
            const distance = from - row.offsetTop;
            move(row, SPATIAL, (at) => ({ transform: `translateY(${mix(distance, 0, at)}px)` }));
        }
    }
}

/** Fades a row out where it stood, while the others take its place. */
function leave(row) {
    const style = getComputedStyle(row);
    Object.assign(row.style, {
        position: 'absolute', borderRadius: style.borderRadius,
        left: `${row.offsetLeft}px`, top: `${row.offsetTop}px`, width: `${row.offsetWidth}px`,
    });
    rows.before(row);
    row.style.top = `${parseFloat(row.style.top) + rows.offsetTop}px`;
    fadeAway(row);
}

function rowOf(request) {
    const row = make('li', 'row');
    const picture = make('div', 'art');
    picture.append(art.querySelector('.note').cloneNode(true));
    if (request.artUrl) {
        const { image, ready } = newPicture(request.artUrl);
        ready.then(() => { if (image.naturalWidth > 0) picture.append(image); });
    }
    const about = make('div', 'about');
    about.append(make('p', 'row-title', request.title), make('p', 'row-artist', request.artist));
    row.append(picture, about);
    if (request.requester) {
        const by = make('div', 'by');
        by.append(...requesterOf(request.requester));
        row.append(by);
    }
    return row;
}

// --------------------------------------------------------------------------------------------------------- Progress

/** Where [song] is now, in ms: it ran on since Requestify heard it (on the same PC, so on the same clock). */
function positionOf(song) {
    const since = song.sampledAtEpochMs ? Date.now() - song.sampledAtEpochMs : (Date.now() - exampleSince) % song.durationMs;
    return Math.min(song.durationMs, Math.max(0, song.progressMs + since));
}

const formatTime = (ms) => {
    const seconds = Math.floor(ms / 1000);
    const two = (n) => String(n).padStart(2, '0');
    const [h, m, s] = [Math.floor(seconds / 3600), Math.floor(seconds / 60) % 60, seconds % 60];
    return h > 0 ? `${h}:${two(m)}:${two(s)}` : `${m}:${two(s)}`;
};

/** What the bar shows is [lag] ahead of or behind the song, and runs towards it; so does the height of its wave. */
let lag = 0, height = 0, drawn = 0, drawTimer = 0, lastDraw = 0;

const fractionOf = (song) => song.durationMs > 0 ? positionOf(song) / song.durationMs : 0;

/** The bar glides to where the song really is; without [smoothly] it is there at once. */
function catchUp(smoothly = true) {
    lag = smoothly && !reducedMotion.matches ? drawn - fractionOf(shown) : 0;
    if (!smoothly) height = waveHeight(fractionOf(shown));
    if (onScreen) draw();
}

/** As in the app the wave is flat at both ends of the song, and with animations off. */
const waveHeight = (fraction) => reducedMotion.matches || fraction <= 0.1 || fraction >= 0.95 ? 0 : 1;

/**
 * Draws the progress, four times a second (the bar moves a pixel or two in that time) and on every frame only while it
 * glides. The wave itself stands still, as in the app: a source in OBS costs the least while nothing on it moves.
 */
function draw() {
    cancelAnimationFrame(drawTimer);
    clearTimeout(drawTimer);
    if (!shown || !onScreen) return;
    const now = performance.now();
    const glide = Math.exp(-Math.min(100, now - lastDraw) / 130);
    lastDraw = now;
    const position = positionOf(shown), fraction = fractionOf(shown), target = waveHeight(fraction);
    lag *= glide;
    height = target + (height - target) * glide;
    const gliding = Math.abs(lag) > 0.0005 || Math.abs(height - target) > 0.01;
    if (!gliding) { lag = 0; height = target; }
    drawn = Math.min(1, Math.max(0, fraction + lag));
    drawWave();
    setText(el('elapsed'), formatTime(position));
    setText(el('duration'), formatTime(shown.durationMs));
    drawTimer = gliding ? requestAnimationFrame(draw) : setTimeout(draw, 250);
}

const setText = (element, text) => { if (element.textContent !== text) element.textContent = text; };

/** The app's wavy progress line: 4 thick, waves of 40 long and 3 high, 4 apart from the line that is still to come. */
function drawWave() {
    const unit = parseFloat(getComputedStyle(page).fontSize) / 10;
    const width = el('wave').clientWidth, middle = 5 * unit, cap = 2 * unit;
    const until = cap + drawn * (width - 2 * cap);
    const y = (x) => (middle + 3 * unit * height * Math.sin((x - cap) / (40 * unit) * 2 * Math.PI)).toFixed(2);
    let played = `M${cap} ${y(cap)}`;
    for (let x = cap + 2 * unit; x < until; x += 2 * unit) played += `L${x.toFixed(2)} ${y(x)}`;
    el('played').setAttribute('d', `${played}L${until.toFixed(2)} ${y(until)}`);
    const ahead = until + 2 * cap + 4 * unit;
    el('ahead').setAttribute('d', ahead < width - cap ? `M${ahead.toFixed(2)} ${middle}H${width - cap}` : '');
    el('end').setAttribute('cx', width - cap);
    el('end').setAttribute('cy', middle);
    el('end').setAttribute('r', ahead < width ? cap : 0);
}

addEventListener('resize', draw);

// ------------------------------------------------------------------------------------------------------- On screen or not

let settleTimer = 0, exitTimer = 0;

/** Shows or hides the card, for what is known now. */
function settle() {
    clearTimeout(settleTimer);
    const plays = online && latest && latest.song && shown;
    const left = showsUntil - performance.now();
    const always = latest && latest.visibility === 'always';
    const wanted = plays && (always || left > 0) && (onScreen || !incoming);
    if (wanted && !onScreen) enter();
    else if (!wanted && onScreen) exit();
    if (!plays || always) return;
    if (left > 0) settleTimer = setTimeout(settle, left + 20);
    else if (isPreview) settleTimer = setTimeout(() => { showsUntil = performance.now() + SONG_SHOWS_MS; settle(); }, PREVIEW_AGAIN_MS);
}

function enter() {
    onScreen = true;
    clearTimeout(exitTimer);
    for (const running of card.getAnimations()) running.cancel();
    card.hidden = false;
    turn = 'who';
    showLine();
    catchUp(false);
    fadeIn(card, 260, 0);
    const distance = card.offsetHeight * 0.12;
    move(card, SLOW_SPATIAL, (at) => ({ transform: `translateY(${mix(distance, 0, at)}px) scale(${mix(0.92, 1, at)})` }));
    popArt(() => {});
}

function exit() {
    onScreen = false;
    clearTimeout(turnTimer);
    if (!reducedMotion.matches) card.animate([{ transform: 'none' }, { transform: 'scale(.95)' }], { duration: 260, easing: 'ease-in', fill: 'forwards' });
    fadeOut(card, 260);
    exitTimer = afterwards(260, () => { card.hidden = true; });
}

// ------------------------------------------------------------------------------------------------------- Connection

let events = null, version = null, goneTimer = 0, connectTimer = 0;

/** Listens to Requestify; the browser connects again by itself, but not after an answer that is no stream. */
function connect() {
    events = new EventSource(isPreview ? '/overlay/events?preview=1' : '/overlay/events');
    events.addEventListener('page', (event) => {
        // Another version of this page after an update of Requestify: that one takes over.
        if (version && version !== event.data) location.reload();
        version = event.data;
    });
    events.onmessage = (event) => {
        clearTimeout(goneTimer);
        goneTimer = 0;
        online = true;
        onState(JSON.parse(event.data));
    };
    events.onerror = () => {
        if (!goneTimer) goneTimer = setTimeout(() => { online = false; settle(); }, GONE_AFTER_MS);
        if (events.readyState === EventSource.CLOSED) connectTimer = setTimeout(connect, RECONNECT_MS);
    };
}

/** Hears nothing more, so the card goes at once: a next connection starts with what plays then, not with an old song. */
function disconnect() {
    events.close();
    events = null;
    for (const timer of [goneTimer, connectTimer, settleTimer, turnTimer]) clearTimeout(timer);
    goneTimer = 0;
    online = false;
    onScreen = false;
    card.hidden = true;
}

/** What OBS says of this source: in some versions document.hidden stays false in a scene that is not on screen. */
let sourceShows = true;
let firstFrame = 0;

/**
 * Listens only while the page is on screen. A browser has six connections for all pages of one server together, and OBS
 * keeps a page for every scene with a source of its own: a seventh would not even load. OBS says nothing to a page that
 * starts in another scene, but draws no frames of it either, so the first frame is what the page waits for.
 */
function look() {
    cancelAnimationFrame(firstFrame);
    const visible = !document.hidden && sourceShows;
    if (visible && !events) firstFrame = requestAnimationFrame(connect);
    else if (!visible && events) disconnect();
}

document.addEventListener('visibilitychange', look);
addEventListener('obsSourceVisibleChanged', (event) => { sourceShows = event.detail.visible; look(); });
look();
