// eTV: the website's own player, on the TV (PageActivity). Runs in every frame of the page, before
// the page's own scripts (or as soon as it can, on TVs whose web view can't do that).
//
// - Finds the film (the <video> that plays, else the biggest), makes it fill the screen and hides
//   the rest of the page; in a frame, the frame fills the screen of the page around it.
// - Starts it the way you would: play, or the player's own Play button.
// - Tells eTV how it plays (where, how long, playing or not, finished), for the phones and the remote.
// - Does what the remote asks: play, pause, toggle, seek, seekBy.
// - Pop-up windows (ads) don't open.
//
// The film is played by the website's own player, as in a browser: nothing is copied or unscrambled.
(() => {
  "use strict";
  if (window.__etvPageScript) return;
  try {
    Object.defineProperty(window, "__etvPageScript", { value: true });
  } catch (_) {
    return;
  }

  const NONCE = "__ETV_NONCE__";
  const TAG = "__etvPage";
  const isTop = window === window.top;
  const bridge = () => window.__etvBridge; // eTV, in every frame

  // Pop-ups (ads, mostly): never.
  try {
    window.open = function () {
      return null;
    };
  } catch (_) {}

  // ---------------- the film ----------------

  const SHORT = 45; // seconds: a video shorter than this is an ad, not the film

  /** Every <video>, also inside players' shadow roots. */
  const allVideos = () => {
    const out = Array.from(document.getElementsByTagName("video"));
    if (out.length) return out;
    const walk = (root) => {
      try {
        for (const el of root.querySelectorAll("*")) {
          if (el.shadowRoot) {
            for (const v of el.shadowRoot.querySelectorAll("video")) out.push(v);
            walk(el.shadowRoot);
          }
        }
      } catch (_) {}
    };
    walk(document);
    return out;
  };

  // Something to play (a <video> whose link failed has nothing).
  const hasSource = (v) => !!(v && !v.error && (v.currentSrc || v.src || v.readyState > 0));
  // Knows what it plays (its length): only such a film is told to eTV.
  const known = (v) => !!(v && !v.error && v.readyState >= 1);

  /** How likely a <video> is the film: playing, long, big. */
  const worth = (v) => {
    let w = 1;
    try {
      const r = v.getBoundingClientRect();
      w += Math.min(4e6, Math.max(0, r.width) * Math.max(0, r.height));
      if (!v.paused && !v.ended) w += 1e9;
      if (v.currentTime > 0) w += 1e8;
      if (v.duration === Infinity || (isFinite(v.duration) && v.duration >= SHORT)) w += 1e7;
      if (isFinite(v.duration) && v.duration > 0 && v.duration < SHORT) w -= 5e8;
      if (hasSource(v)) w += 1e6;
    } catch (_) {}
    return w;
  };

  let film = null; // this frame's film
  let filmWorth = 0;
  // A frame below that has a film: its <iframe>, how likely it's the film, when it last said so.
  let child = null;
  let childWorth = 0;
  let childAt = 0;
  let everPlayed = false;
  let watched = null;

  const choose = () => {
    let best = null;
    let bw = 0;
    for (const v of allVideos()) {
      const w = worth(v);
      if (w > bw) {
        best = v;
        bw = w;
      }
    }
    film = best;
    filmWorth = best && hasSource(best) ? bw : 0;
  };

  const childFresh = () => child && child.isConnected && Date.now() - childAt < 4000;

  /** The film is in a frame below (that frame says it's likelier the film than ours). */
  const below = () => childFresh() && childWorth > filmWorth;

  // ---------------- filling the screen ----------------

  const imp = (el, list) => {
    const st = el.style;
    if (!st) return;
    for (const [k, v] of list) {
      try {
        if (st.getPropertyValue(k) !== v || st.getPropertyPriority(k) !== "important") st.setProperty(k, v, "important");
      } catch (_) {}
    }
  };
  const FULL = [
    ["position", "fixed"], ["left", "0px"], ["top", "0px"], ["right", "auto"], ["bottom", "auto"],
    ["width", "100vw"], ["height", "100vh"], ["max-width", "none"], ["max-height", "none"],
    ["min-width", "0px"], ["min-height", "0px"], ["margin", "0px"], ["padding", "0px"], ["border", "0px"],
    ["z-index", "2147483647"], ["background", "#000"], ["object-fit", "contain"], ["transform", "none"],
    ["visibility", "visible"], ["opacity", "1"], ["display", "block"], ["clip-path", "none"],
    ["pointer-events", "auto"],
  ];
  // Whatever holds the film: nothing that would keep it from covering the screen.
  const PATH = [
    ["transform", "none"], ["filter", "none"], ["contain", "none"], ["perspective", "none"],
    ["will-change", "auto"], ["clip-path", "none"], ["opacity", "1"], ["visibility", "visible"],
    ["pointer-events", "auto"],
  ];
  const HIDE = [["visibility", "hidden"], ["opacity", "0"], ["pointer-events", "none"]];
  const SKIP_TAGS = /^(SCRIPT|STYLE|LINK|META|TITLE|HEAD|NOSCRIPT|TEMPLATE)$/;

  const up = (el) => {
    if (el.parentElement) return el.parentElement;
    const root = el.getRootNode && el.getRootNode();
    return root && root.host ? root.host : null;
  };
  const kids = (el) => (el.shadowRoot ? Array.from(el.shadowRoot.children) : Array.from(el.children));

  /** [el] (the film, or the frame it's in) fills the screen; the rest of the page hides. */
  const fill = (el) => {
    imp(el, FULL);
    const path = new Set([el]);
    const chain = [];
    for (let a = up(el); a; a = up(a)) {
      path.add(a);
      chain.push(a);
    }
    for (const a of chain) {
      imp(a, PATH);
      for (const c of kids(a)) if (!path.has(c) && !SKIP_TAGS.test(c.tagName)) imp(c, HIDE);
    }
    for (const x of [document.documentElement, document.body]) if (x) imp(x, [["background", "#000"], ["overflow", "hidden"]]);
    // A player that sets its <video>'s size again: it fills the screen again at once (only the
    // one filling it now: one that did before is hidden like the rest).
    if (watched !== el) {
      watched = el;
      if (el.tagName === "VIDEO") try {
        new MutationObserver(() => {
          if (watched === el) imp(el, FULL);
        }).observe(el, { attributes: true, attributeFilter: ["style", "class"] });
      } catch (_) {}
    }
  };

  // ---------------- frames ----------------

  const frames = () => {
    const out = Array.from(document.getElementsByTagName("iframe"));
    return out;
  };

  const frameOf = (win) => {
    for (const f of frames()) {
      try {
        if (f.contentWindow === win) return f;
      } catch (_) {}
    }
    return null;
  };

  /** Tells the page around this frame that the film is here (and how likely). */
  const tellParent = (w) => {
    if (isTop) return;
    try {
      window.parent.postMessage({ [TAG]: "film", n: NONCE, w }, "*");
    } catch (_) {}
  };

  addEventListener(
    "message",
    (e) => {
      const d = e.data;
      if (!d || typeof d !== "object" || d.n !== NONCE) return;
      if (d[TAG] === "film") {
        const f = frameOf(e.source);
        if (!f) return;
        const w = Number(d.w) || 0;
        if (f === child || !childFresh() || w >= childWorth) {
          child = f;
          childWorth = w;
          childAt = Date.now();
        }
      } else if (d[TAG] === "cmd") {
        run(String(d.c || ""), d.v);
      }
    },
    true,
  );

  // ---------------- what the remote asks ----------------

  const play = (v) => {
    try {
      const p = v.play();
      if (p && p.catch) p.catch(() => {});
    } catch (_) {}
  };

  const act = (v, c, value) => {
    const d = isFinite(v.duration) ? v.duration : 0;
    const clamp = (t) => Math.max(0, d > 0 ? Math.min(t, d - 1) : t);
    try {
      switch (c) {
        case "play":
          play(v);
          break;
        case "pause":
          v.pause();
          break;
        case "toggle":
          if (v.paused || v.ended) play(v);
          else v.pause();
          break;
        case "seek":
          v.currentTime = clamp(Number(value) || 0);
          break;
        case "seekBy":
          v.currentTime = clamp((v.currentTime || 0) + (Number(value) || 0));
          break;
      }
    } catch (_) {}
    setTimeout(report, 60);
  };

  /** A command from eTV: for this frame's film, or passed on to the frame that has it. */
  const run = (c, value) => {
    choose();
    if (below()) {
      try {
        child.contentWindow.postMessage({ [TAG]: "cmd", n: NONCE, c, v: value }, "*");
      } catch (_) {}
      return;
    }
    if (film && hasSource(film)) {
      act(film, c, value);
    } else if (c === "play" || c === "toggle") {
      start(true);
      // Nothing here yet: the frames below may have it.
      for (const f of frames()) {
        try {
          f.contentWindow.postMessage({ [TAG]: "cmd", n: NONCE, c, v: value }, "*");
        } catch (_) {}
      }
    }
  };
  try {
    Object.defineProperty(window, "__etvCmd", { value: (c, value) => run(String(c), value) });
  } catch (_) {}

  // ---------------- telling eTV ----------------

  const report = () => {
    const v = film;
    const b = bridge();
    if (!v || !b || !known(v) || below()) return;
    const d = v.duration;
    try {
      b.state(
        NONCE,
        JSON.stringify({
          w: filmWorth,
          playing: !v.paused && !v.ended,
          loading: !v.paused && !v.ended && v.readyState < 3,
          position: v.currentTime || 0,
          duration: isFinite(d) && d > 0 ? d : 0,
          live: d === Infinity,
          ended: !!v.ended,
          height: v.videoHeight || 0,
        }),
      );
    } catch (_) {}
  };

  for (const ev of ["play", "playing", "pause", "waiting", "seeked", "ended", "loadedmetadata", "durationchange"]) {
    document.addEventListener(
      ev,
      (e) => {
        if (e.target && e.target.tagName === "VIDEO") setTimeout(tick, 0);
      },
      true,
    );
  }

  // ---------------- starting it ----------------

  // Players' own Play buttons (many only fetch the film once it's pressed).
  const PLAY_BUTTONS = [
    ".jw-display-icon-display", ".jw-icon-display", ".vjs-big-play-button", ".plyr__control--overlaid",
    ".fp-play", ".mejs__overlay-button", ".dplayer-mobile-play", ".art-control-play", ".xgplayer-start",
    "[class*='big-play']", "[class*='play-button']", "[class*='playButton']", "[class*='btn-play']",
    "[id*='play-button']", "button[aria-label*='play' i]", "[role='button'][aria-label*='play' i]",
    "button[title*='play' i]",
  ];
  const shown = (el) => {
    try {
      const r = el.getBoundingClientRect();
      return r.width > 4 && r.height > 4;
    } catch (_) {
      return false;
    }
  };
  let tries = 0;
  let lastTry = 0;

  const start = (force) => {
    const now = Date.now();
    if (!force && (everPlayed || tries >= 8 || now - lastTry < 2500)) return;
    lastTry = now;
    tries++;
    if (film && hasSource(film)) {
      if (film.paused) play(film);
      return;
    }
    for (const sel of PLAY_BUTTONS) {
      let b = null;
      try {
        b = document.querySelector(sel);
      } catch (_) {}
      if (b && shown(b)) {
        try {
          b.click();
        } catch (_) {}
        return;
      }
    }
  };

  // ---------------- every moment ----------------

  function tick() {
    try {
      choose();
      if (below()) {
        fill(child);
        tellParent(childWorth);
      } else if (film && hasSource(film)) {
        fill(film);
        tellParent(filmWorth);
        if (!film.paused && !everPlayed) {
          everPlayed = true;
          // Started muted (as players do when they start by themselves): the TV wants the sound.
          if (film.muted) film.muted = false;
        }
        report();
      }
      // Until the film first plays: press play (in the player's frame, or the page itself).
      if (!everPlayed && !childFresh() && (isTop || allVideos().length)) start(false);
    } catch (_) {}
  }

  setInterval(tick, 1000);
  if (document.readyState === "loading") document.addEventListener("DOMContentLoaded", tick, { once: true });
  else tick();
})();
