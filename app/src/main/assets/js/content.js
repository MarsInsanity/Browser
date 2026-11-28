// Strata content script. Injected at document start into every frame by the native engine.
// __BRIDGE__ is replaced with a per-process random name of the Java bridge object.
(function () {
  'use strict';
  const B = window['__BRIDGE__'];
  if (!B) return;
  const FLAG = '__BRIDGE__init';
  if (window[FLAG]) return;
  try { Object.defineProperty(window, FLAG, { value: true }); } catch (e) { return; }

  const isTop = window === window.top;

  // ---- window.chrome --------------------------------------------------------------------------
  // Chrome defines window.chrome; Android WebView doesn't. Pages and sign-in checks that see a
  // Chrome user agent without it treat the browser as an embedded or automated one.
  if (!('chrome' in window)) {
    try {
      const native = (fn) => new Proxy(fn, {});
      const nav = () => (performance.getEntriesByType && performance.getEntriesByType('navigation')[0]) || {};
      const origin = performance.timeOrigin || Date.now();
      const chromeObject = {
        app: {
          isInstalled: false,
          InstallState: { DISABLED: 'disabled', INSTALLED: 'installed', NOT_INSTALLED: 'not_installed' },
          RunningState: { CANNOT_RUN: 'cannot_run', READY_TO_RUN: 'ready_to_run', RUNNING: 'running' },
          getDetails: native(function getDetails() { return null; }),
          getIsInstalled: native(function getIsInstalled() { return false; }),
          installState: native(function installState(cb) { if (typeof cb === 'function') setTimeout(() => cb('not_installed'), 0); }),
          runningState: native(function runningState() { return 'cannot_run'; }),
        },
        csi: native(function csi() {
          const n = nav();
          return { startE: Math.round(origin), onloadT: Math.round(origin + (n.loadEventEnd || 0)), pageT: performance.now(), tran: 15 };
        }),
        loadTimes: native(function loadTimes() {
          const n = nav();
          const t = (v) => (origin + (v || 0)) / 1000;
          return {
            requestTime: t(n.requestStart), startLoadTime: t(n.startTime), commitLoadTime: t(n.responseStart),
            finishDocumentLoadTime: t(n.domContentLoadedEventEnd), finishLoadTime: t(n.loadEventEnd),
            firstPaintTime: t(n.responseEnd), firstPaintAfterLoadTime: 0, navigationType: 'Other',
            wasFetchedViaSpdy: n.nextHopProtocol === 'h2' || n.nextHopProtocol === 'h3',
            wasNpnNegotiated: true, npnNegotiatedProtocol: n.nextHopProtocol || 'h2',
            wasAlternateProtocolAvailable: false, connectionInfo: n.nextHopProtocol || 'h2',
          };
        }),
      };
      Object.defineProperty(window, 'chrome', { value: chromeObject, writable: true, configurable: true, enumerable: true });
    } catch (e) {}
  }

  // ---- Right click (mouse / two-finger trackpad click) ---------------------------------------
  // The page gets the contextmenu event first; if it doesn't handle it, the browser's menu opens.
  document.addEventListener('contextmenu', (e) => {
    if (!e.isTrusted) return;
    setTimeout(() => {
      if (e.defaultPrevented) return;
      const t = e.target && e.target.nodeType === 1 ? e.target : null;
      const a = t && t.closest ? t.closest('a[href]') : null;
      const img = t && t.closest ? t.closest('img') : null;
      const tag = t ? t.tagName : '';
      const editable = !!t && (t.isContentEditable || ((tag === 'INPUT' || tag === 'TEXTAREA') && !t.readOnly && !t.disabled &&
        !/^(button|checkbox|radio|submit|reset|file|image|range|color)$/i.test(t.type || '')));
      let selection = '';
      try { selection = String(window.getSelection() || '').trim().slice(0, 2000); } catch (err) {}
      if (!selection && editable && typeof t.selectionStart === 'number' && t.selectionEnd > t.selectionStart) {
        selection = String(t.value || '').slice(t.selectionStart, t.selectionEnd).slice(0, 2000);
      }
      try {
        B.menu(JSON.stringify({
          link: a ? a.href : null,
          linkText: a ? (a.innerText || a.title || '').trim().slice(0, 300) : null,
          image: img ? (img.currentSrc || img.src || null) : null,
          selection: selection || null,
          editable: editable,
        }));
      } catch (err) {}
    }, 0);
  }, true);

  // ---- Modifier clicks on links (mouse) ---------------------------------------------------------
  const linkOf = (e) => {
    const t = e.target && e.target.nodeType === 1 ? e.target : (e.target && e.target.parentElement);
    const a = t && t.closest ? t.closest('a[href]') : null;
    return a && /^https?:/i.test(a.href) ? a : null;
  };
  document.addEventListener('click', (e) => {
    if (!e.isTrusted || e.button !== 0 || !(e.altKey || e.shiftKey || e.ctrlKey || e.metaKey)) return;
    const a = linkOf(e);
    if (!a) return;
    const ctrl = e.ctrlKey || e.metaKey;
    const action = ctrl && e.shiftKey ? 'foreground' : ctrl ? 'background' : 'peek';
    e.preventDefault();
    e.stopImmediatePropagation();
    try { B.link(action, a.href); } catch (err) {}
  }, true);
  document.addEventListener('auxclick', (e) => {
    if (!e.isTrusted || e.button !== 1) return;
    const a = linkOf(e);
    if (!a) return;
    e.preventDefault();
    try { B.link('background', a.href); } catch (err) {}
  }, true);
  const root = () => document.documentElement || document.head || document.body;

  function whenRoot(fn) {
    if (root()) { fn(); return; }
    const mo = new MutationObserver(() => { if (root()) { mo.disconnect(); fn(); } });
    mo.observe(document, { childList: true, subtree: true });
  }

  function addStyle(css) {
    if (!css) return null;
    const el = document.createElement('style');
    el.setAttribute('data-strata', '');
    el.textContent = css;
    whenRoot(() => root().appendChild(el));
    return el;
  }

  function sameOriginAsTop() {
    if (isTop) return true;
    try { return window.top.location.origin === location.origin; } catch (e) { return false; }
  }

  // ---- Cosmetic filtering ---------------------------------------------------------------------
  let res = null;
  try {
    const raw = B.cosmetic(location.href);
    if (raw) res = JSON.parse(raw);
  } catch (e) { res = null; }

  if (res) {
    if (res.hide && res.hide.length) {
      // One rule per selector: the CSS parser drops an invalid rule on its own, whereas one
      // unsupported selector in a grouped list voids every selector in that group.
      addStyle(res.hide.filter((sel) => sel.indexOf('{') < 0 && sel.indexOf('}') < 0)
        .map((sel) => sel + '{display:none!important}').join('\n'));
    }
    // The top frame (and same-origin frames) get scriptlets from the native per-navigation
    // injection, which is not subject to the page's CSP. Cross-origin frames run them here.
    if (res.script && !sameOriginAsTop()) {
      try { (0, Function)(res.script)(); } catch (e) {
        try {
          const s = document.createElement('script');
          s.textContent = res.script;
          whenRoot(() => { root().appendChild(s); s.remove(); });
        } catch (e2) {}
      }
    }
    if (res.procedural && res.procedural.length) procedural(res.procedural);
    if (!res.generichide) generic(res.exceptions || []);
  }

  function procedural(list) {
    const rules = [];
    for (const raw of list) {
      try { rules.push(JSON.parse(raw)); } catch (e) {}
    }
    if (!rules.length) return;

    const textMatcher = (arg) => {
      if (arg.length > 2 && arg.startsWith('/') && arg.lastIndexOf('/') > 0) {
        const end = arg.lastIndexOf('/');
        try { const re = new RegExp(arg.slice(1, end), arg.slice(end + 1)); return (t) => re.test(t); } catch (e) {}
      }
      return (t) => t.includes(arg);
    };

    const step = (nodes, op) => {
      const out = new Set();
      switch (op.type) {
        case 'css-selector':
          if (nodes === null) {
            try { document.querySelectorAll(op.arg).forEach((n) => out.add(n)); } catch (e) {}
          } else {
            for (const n of nodes) {
              try {
                if (n.matches(op.arg)) out.add(n);
                else n.querySelectorAll(op.arg).forEach((c) => out.add(c));
              } catch (e) {}
            }
          }
          break;
        case 'has-text': {
          const m = textMatcher(op.arg);
          for (const n of nodes || []) if (m(n.textContent || '')) out.add(n);
          break;
        }
        case 'upward': {
          const k = parseInt(op.arg, 10);
          for (const n of nodes || []) {
            if (!isNaN(k)) {
              let p = n; for (let i = 0; i < k && p; i++) p = p.parentElement;
              if (p) out.add(p);
            } else {
              try { const p = n.parentElement && n.parentElement.closest(op.arg); if (p) out.add(p); } catch (e) {}
            }
          }
          break;
        }
        case 'min-text-length': {
          const k = parseInt(op.arg, 10) || 0;
          for (const n of nodes || []) if ((n.textContent || '').length >= k) out.add(n);
          break;
        }
        case 'matches-css': case 'matches-css-before': case 'matches-css-after': {
          const [prop, ...rest] = String(op.arg).split(':');
          const m = textMatcher(rest.join(':').trim());
          const pseudo = op.type === 'matches-css-before' ? '::before' : op.type === 'matches-css-after' ? '::after' : null;
          for (const n of nodes || []) {
            const v = getComputedStyle(n, pseudo).getPropertyValue(prop.trim());
            if (m(v)) out.add(n);
          }
          break;
        }
        case 'xpath': {
          for (const ctx of nodes || [document]) {
            try {
              const r = document.evaluate(op.arg, ctx, null, XPathResult.ORDERED_NODE_SNAPSHOT_TYPE, null);
              for (let i = 0; i < r.snapshotLength; i++) { const n = r.snapshotItem(i); if (n.nodeType === 1) out.add(n); }
            } catch (e) {}
          }
          break;
        }
        default:
          return null; // unsupported operator: skip the rule
      }
      return out;
    };

    const apply = () => {
      for (const rule of rules) {
        if (!Array.isArray(rule.selector)) continue;
        let nodes = null;
        for (const op of rule.selector) {
          nodes = step(nodes, op);
          if (nodes === null || nodes.size === 0) break;
        }
        if (!nodes) continue;
        const action = rule.action;
        for (const n of nodes) {
          if (n.__strataDone) continue;
          n.__strataDone = true;
          if (!action) n.style.setProperty('display', 'none', 'important');
          else if (action.type === 'remove') n.remove();
          else if (action.type === 'style') n.style.cssText += ';' + action.arg;
          else if (action.type === 'remove-attr') n.removeAttribute(action.arg);
          else if (action.type === 'remove-class') n.classList.remove(action.arg);
        }
      }
    };

    let queued = false;
    const schedule = () => {
      if (queued) return;
      queued = true;
      setTimeout(() => { queued = false; apply(); }, 120);
    };
    document.addEventListener('DOMContentLoaded', () => {
      apply();
      new MutationObserver(schedule).observe(document.documentElement, { childList: true, subtree: true });
    });
  }

  function generic(exceptions) {
    const seenClasses = new Set();
    const seenIds = new Set();
    let pendingClasses = [];
    let pendingIds = [];
    const exc = exceptions.join('\n');
    let timer = 0;
    let sheet = null;
    const selectors = [];

    const flush = () => {
      timer = 0;
      if (!pendingClasses.length && !pendingIds.length) return;
      const c = pendingClasses.join('\n');
      const i = pendingIds.join('\n');
      pendingClasses = [];
      pendingIds = [];
      let out = null;
      try { out = B.hidden(c, i, exc); } catch (e) {}
      if (!out) return;
      selectors.push(...out.split('\n'));
      const css = selectors.filter((sel) => sel.indexOf('{') < 0 && sel.indexOf('}') < 0)
        .map((sel) => sel + '{display:none!important}').join('\n');
      if (sheet) sheet.textContent = css; else sheet = addStyle(css);
    };

    const collect = (el) => {
      if (el.nodeType !== 1) return;
      const id = el.id;
      if (id && !seenIds.has(id)) { seenIds.add(id); pendingIds.push(id); }
      const cl = el.classList;
      if (cl) for (let k = 0; k < cl.length; k++) {
        const c = cl[k];
        if (!seenClasses.has(c)) { seenClasses.add(c); pendingClasses.push(c); }
      }
    };

    const scan = (rootEl) => {
      collect(rootEl);
      const all = rootEl.querySelectorAll ? rootEl.querySelectorAll('[id],[class]') : [];
      for (let k = 0; k < all.length; k++) collect(all[k]);
      if (!timer) timer = setTimeout(flush, 60);
    };

    whenRoot(() => {
      scan(document.documentElement);
      new MutationObserver((records) => {
        for (const r of records) {
          if (r.type === 'attributes') collect(r.target);
          else for (const n of r.addedNodes) if (n.nodeType === 1) scan(n);
        }
        if (!timer && (pendingClasses.length || pendingIds.length)) timer = setTimeout(flush, 100);
      }).observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['class', 'id'] });
    });
  }

  // ---- Media elements ---------------------------------------------------------------------
  const isMedia = (t) => !!t && (t.tagName === 'VIDEO' || t.tagName === 'AUDIO');
  // Playing with sound: what keeps a page visible, the notification and Now Playing are for.
  const audible = (m) => !m.paused && !m.ended && !m.muted && m.volume > 0;
  // A player removed from the page while it plays (an SPA route change, a closed video modal)
  // pauses where no document listener hears it. Elements that played get listeners of their own
  // and are remembered while they play out of the document.
  const played = new Set();
  const onPlayedElementEvent = [];
  document.addEventListener('play', (e) => {
    const m = e.target;
    if (!isMedia(m) || played.has(m)) return;
    played.add(m);
    for (const ev of ['pause', 'ended', 'emptied', 'volumechange']) {
      m.addEventListener(ev, () => { if (!m.isConnected) for (const fn of onPlayedElementEvent) fn(m); });
    }
  }, true);
  const mediaElements = () => {
    const out = Array.from(document.querySelectorAll('video, audio'));
    for (const m of played) {
      if (m.isConnected) continue;
      if (m.paused) played.delete(m); else out.push(m);
    }
    return out;
  };

  // ---- Background playback ----------------------------------------------------------------
  // Sites (YouTube's mobile site among them) pause media as soon as the page is hidden: another
  // tab or Space is shown, or the app goes to the background. While something plays, the page
  // keeps seeing itself as visible, as it would in a desktop browser window.
  let bgPlay = false;
  try { bgPlay = !!B.bgPlay(); } catch (e) {}
  if (bgPlay) {
    try {
      // Only media with sound counts: a muted autoplay loop (feeds, hero videos) is let go.
      let playing = false;
      const recompute = () => {
        playing = false;
        for (const m of mediaElements()) if (audible(m)) { playing = true; break; }
      };
      onPlayedElementEvent.push(recompute);
      document.addEventListener('playing', (e) => { if (isMedia(e.target) && audible(e.target)) playing = true; }, true);
      document.addEventListener('play', (e) => { if (isMedia(e.target) && audible(e.target)) playing = true; }, true);
      ['pause', 'ended', 'emptied', 'volumechange'].forEach((ev) => document.addEventListener(ev, (e) => { if (isMedia(e.target)) recompute(); }, true));

      const D = Document.prototype;
      const real = {};
      const spoof = (prop, value) => {
        const d = Object.getOwnPropertyDescriptor(D, prop);
        if (!d || !d.get) return;
        real[prop] = d.get;
        // A Proxy keeps the getter looking native (toString, name, length).
        const get = new Proxy(d.get, { apply: (target, self, args) => (playing ? value : Reflect.apply(target, self, args)) });
        Object.defineProperty(D, prop, { get, set: d.set, enumerable: d.enumerable, configurable: true });
      };
      spoof('hidden', false);
      spoof('visibilityState', 'visible');
      spoof('webkitHidden', false);
      spoof('webkitVisibilityState', 'visible');

      // visibilitychange is fired at the document and passes through window first: a capture
      // listener here runs before any of the page's. Swallow "hidden" while playing, and the
      // matching "visible" afterwards so the page never sees a change.
      let swallowed = false;
      const onVisibility = (e) => {
        if (!e.isTrusted || !real.hidden) return;
        const hidden = Reflect.apply(real.hidden, document, []);
        if (hidden && playing) { swallowed = true; e.stopImmediatePropagation(); }
        else if (!hidden && swallowed) { swallowed = false; e.stopImmediatePropagation(); }
      };
      window.addEventListener('visibilitychange', onVisibility, true);
      window.addEventListener('webkitvisibilitychange', onVisibility, true);

      // YouTube pauses with "Video paused. Continue watching?" when it sees no input for a while.
      if (/(^|\.)youtube\.com$/.test(location.hostname)) {
        setInterval(() => { if (playing) { try { window._lact = Date.now(); } catch (e) {} } }, 60000);
      }
    } catch (e) {}
  }

  // ---- Media (sidebar controls, Keep Loaded heuristics) -----------------------------------
  // Every frame reports for itself (the native side merges the reports by frame).
  const frameId = Math.random().toString(36).slice(2, 12) || 'f';
  let mediaReported = false;
  let mediaTimer = 0;
  const reportMedia = () => {
    mediaTimer = 0;
    const els = mediaElements();
    let playing = false, muted = true, has = false, isVideo = false, title = '';
    for (const m of els) {
      if (!m.currentSrc && !m.src) continue;
      has = true;
      // "playing" means playing with sound: a muted autoplay loop is not.
      if (audible(m)) { playing = true; muted = false; isVideo = isVideo || m.tagName === 'VIDEO'; }
    }
    if (navigator.mediaSession && navigator.mediaSession.metadata) {
      const md = navigator.mediaSession.metadata;
      title = [md.title, md.artist].filter(Boolean).join(' — ');
    }
    if (has) mediaReported = true;
    try { B.media(JSON.stringify({ has, playing, muted, video: isVideo, title, top: isTop, frame: frameId })); } catch (e) {}
  };
  // A frame that goes away (an iframe removed, a navigation) takes its media with it.
  window.addEventListener('pagehide', () => {
    if (!mediaReported) return;
    try { B.media(JSON.stringify({ frame: frameId, gone: true })); } catch (e) {}
  }, true);
  window.addEventListener('pageshow', (e) => { if (e.persisted && mediaReported) reportMedia(); }, true);
  // The element that last played with sound: what Play resumes.
  let lastAudible = null;
  const onMedia = (e) => {
    if (!isMedia(e.target)) return;
    if (audible(e.target)) lastAudible = e.target;
    if (!mediaTimer) mediaTimer = setTimeout(reportMedia, 150);
  };
  ['play', 'pause', 'ended', 'volumechange', 'emptied'].forEach((ev) => document.addEventListener(ev, onMedia, true));
  onPlayedElementEvent.push(() => { if (!mediaTimer) mediaTimer = setTimeout(reportMedia, 150); });

  // Commands from the notification, headset buttons and Now Playing. evaluateJavascript reaches
  // only the top document, so every frame passes them on to its own frames. Play acts only in
  // `target`, the frame that last played (any frame if unknown), so frames never act at odds.
  const CMD = '__BRIDGE__cmd';
  let pausedByCommand = [];
  const play = (m) => { try { const p = m.play(); if (p && p.catch) p.catch(() => {}); } catch (e) {} };
  const command = (cmd, target) => {
    const els = mediaElements().filter((m) => m.currentSrc || m.src);
    const sounding = els.filter(audible);
    if (cmd === 'toggle') cmd = sounding.length ? 'pause' : 'play';
    if (cmd === 'pause') {
      // Only what can be heard: a muted hero or feed video before the player is left alone.
      if (sounding.length) pausedByCommand = sounding;
      sounding.forEach((m) => m.pause());
    } else if (cmd === 'play') {
      if (!sounding.length && (!target || target === frameId)) {
        let resume = pausedByCommand.filter((m) => m.paused);
        if (!resume.length && lastAudible && lastAudible.paused) resume = [lastAudible];
        if (!resume.length && (target === frameId || isTop)) {
          const first = els.find((m) => !m.muted && m.volume > 0) || els[0];
          if (first) resume = [first];
        }
        resume.forEach(play);
      }
      pausedByCommand = [];
    } else if (cmd === 'mute') els.forEach((m) => { m.muted = true; });
    else if (cmd === 'unmute') els.forEach((m) => { m.muted = false; });
    else if (cmd === 'pip' && isTop) {
      const v = els.find((m) => m.tagName === 'VIDEO' && !m.paused) || els.find((m) => m.tagName === 'VIDEO');
      if (v && document.pictureInPictureEnabled) v.requestPictureInPicture().catch(() => {});
    }
    for (let i = 0; i < window.frames.length; i++) {
      try { window.frames[i].postMessage({ [CMD]: cmd, target }, '*'); } catch (e) {}
    }
    if (els.length) setTimeout(reportMedia, 50);
  };
  window['__BRIDGE__media'] = function (cmd, target) { command(String(cmd), typeof target === 'string' ? target : ''); };
  if (!isTop) {
    window.addEventListener('message', (e) => {
      const d = e.data;
      if (e.source !== window.parent || !d || typeof d !== 'object' || typeof d[CMD] !== 'string') return;
      e.stopImmediatePropagation();
      if (['play', 'pause', 'mute', 'unmute'].includes(d[CMD])) command(d[CMD], typeof d.target === 'string' ? d.target : '');
    }, true);
  }

  if (!isTop) return;

  // ---- Link status (desktop-style hover URL) ----------------------------------------------
  let lastHover = null;
  document.addEventListener('pointerover', (e) => {
    if (e.pointerType !== 'mouse') return;
    const a = e.target && e.target.closest ? e.target.closest('a[href]') : null;
    const href = a ? a.href : null;
    if (href !== lastHover) { lastHover = href; try { B.hover(href || ''); } catch (err) {} }
  }, true);
  document.addEventListener('pointerleave', () => {
    if (lastHover) { lastHover = null; try { B.hover(''); } catch (err) {} }
  }, true);

  // ---- Page zoom --------------------------------------------------------------------------
  try {
    const z = B.zoom(location.href);
    if (z && z !== 100) {
      const st = addStyle('html{zoom:' + (z / 100) + ' !important}');
      if (st) st.id = '__BRIDGE__zoom';
    }
  } catch (e) {}
  window['__BRIDGE__setZoom'] = function (z) {
    let st = document.getElementById('__BRIDGE__zoom');
    if (!st) { st = document.createElement('style'); st.id = '__BRIDGE__zoom'; root().appendChild(st); }
    st.textContent = z === 100 ? '' : 'html{zoom:' + (z / 100) + ' !important}';
  };

  // ---- Page info: theme color and best icon ---------------------------------------------
  const pageInfo = () => {
    const meta = document.querySelector('meta[name="theme-color"]:not([media]), meta[name="theme-color"]');
    let best = null, bestSize = -1;
    for (const l of document.querySelectorAll('link[rel~="icon"], link[rel="apple-touch-icon"], link[rel="apple-touch-icon-precomposed"], link[rel="shortcut icon"]')) {
      if (!l.href) continue;
      let size = l.rel.includes('apple-touch') ? 180 : 16;
      const s = (l.getAttribute('sizes') || '').split(/\s+/)[0];
      if (s === 'any') size = 512; else if (/^\d+x\d+$/i.test(s)) size = parseInt(s, 10);
      if (l.type === 'image/svg+xml') size = Math.max(size, 256);
      if (size > bestSize && size <= 512) { best = l.href; bestSize = size; }
    }
    const desc = document.querySelector('meta[name="description"], meta[property="og:description"]');
    try {
      B.pageInfo(JSON.stringify({
        themeColor: meta ? meta.content : null,
        icon: best,
        iconSize: bestSize,
        description: desc ? desc.content : null,
        lang: document.documentElement.lang || null,
      }));
    } catch (e) {}
  };
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', pageInfo);
  else pageInfo();
})();
