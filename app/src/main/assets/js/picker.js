// Block Element picker. Injected on demand; __BRIDGE__ and __NONCE__ are filled in natively.
(function () {
  'use strict';
  if (window.__strataPicker) { window.__strataPicker.cancel(); }
  const B = window['__BRIDGE__'];
  const NONCE = '__NONCE__';
  const host = document.createElement('div');
  host.style.cssText = 'all:initial;position:fixed;inset:0;z-index:2147483647;pointer-events:none;';
  const root = host.attachShadow({ mode: 'closed' });
  // Built without markup or a <style>, which pages that enforce Trusted Types or a strict style policy refuse.
  const css = `
      .layer{position:fixed;inset:0;pointer-events:auto;cursor:crosshair}
      .hl{position:fixed;background:rgba(43,108,196,.22);outline:2px solid #2B6CC4;border-radius:4px;pointer-events:none;transition:all .08s ease-out}
      .bar{position:fixed;left:50%;bottom:16px;transform:translateX(-50%);max-width:min(560px,calc(100vw - 24px));width:100%;
        background:#FFFDF7;color:#172238;border-radius:16px;box-shadow:0 6px 24px rgba(0,0,0,.25);padding:12px;
        font:14px/1.35 system-ui,-apple-system,Roboto,sans-serif;pointer-events:auto;box-sizing:border-box}
      @media (prefers-color-scheme: dark){.bar{background:#28251F;color:#FFFDF7}}
      .sel{font:12px ui-monospace,Menlo,monospace;opacity:.8;word-break:break-all;margin:0 2px 10px;max-height:4.2em;overflow:auto}
      .hint{margin:0 2px 10px;font-weight:600}
      .row{display:flex;gap:8px;flex-wrap:wrap}
      .row + .row{margin-top:8px}
      button{flex:1 1 auto;min-height:40px;border:0;border-radius:12px;padding:0 12px;font:600 14px system-ui,Roboto,sans-serif;
        background:rgba(23,34,56,.08);color:inherit;cursor:pointer}
      @media (prefers-color-scheme: dark){button{background:rgba(255,253,247,.12)}}
      button.primary{background:#B23225;color:#fff}
      button:disabled{opacity:.4}`;
  try {
    const sheet = new CSSStyleSheet();
    sheet.replaceSync(css);
    root.adoptedStyleSheets = [sheet];
  } catch (e) {
    root.appendChild(document.createElement('style')).textContent = css;
  }
  const make = (parent, tag, cls, text) => {
    const n = parent.appendChild(document.createElement(tag));
    n.className = cls;
    n.textContent = text || '';
    return n;
  };
  // Over the whole page, so it gets the taps: a frame would keep them, and the page would react to them.
  const layer = make(root, 'div', 'layer');
  const outlines = make(root, 'div', 'outlines');
  const bar = make(root, 'div', 'bar');
  make(bar, 'div', 'hint', 'Tap the element you want to hide');
  make(bar, 'div', 'sel');
  for (const buttons of [[['up', 'Element around it'], ['down', 'Element inside']], [['cancel', 'Cancel'], ['block', 'Block']]]) {
    const row = make(bar, 'div', 'row');
    for (const [action, text] of buttons) make(row, 'button', '', text).setAttribute('data-a', action);
  }
  const sel = root.querySelector('.sel');
  const hint = root.querySelector('.hint');
  const blockBtn = root.querySelector('[data-a="block"]');
  blockBtn.className = 'primary';
  blockBtn.disabled = true;
  document.documentElement.appendChild(host);

  let target = null;
  const trail = [];

  const cssEscape = (s) => (window.CSS && CSS.escape) ? CSS.escape(s) : s.replace(/[^a-zA-Z0-9_-]/g, '\\$&');

  function selectorFor(el) {
    if (el.id && !/\d{3,}/.test(el.id) && document.querySelectorAll('#' + cssEscape(el.id)).length === 1) {
      return '#' + cssEscape(el.id);
    }
    const parts = [];
    let node = el;
    while (node && node.nodeType === 1 && node !== document.documentElement && parts.length < 5) {
      let part = node.localName;
      const from = part === 'iframe' && /^(https?:)?\/\/[^/?#"\\\s]+\/?/i.exec(node.getAttribute('src') || '');
      if (from && node.src && new URL(node.src).origin !== location.origin) part += '[src^="' + from[0] + '"]';
      const classes = Array.from(node.classList).filter((c) => !/\d{4,}|^is-|^has-|active|hover|focus/.test(c)).slice(0, 2);
      if (classes.length) part += classes.map((c) => '.' + cssEscape(c)).join('');
      const parent = node.parentElement;
      if (parent && !classes.length) {
        const same = Array.from(parent.children).filter((c) => c.localName === node.localName);
        if (same.length > 1) part += ':nth-of-type(' + (same.indexOf(node) + 1) + ')';
      }
      parts.unshift(part);
      const candidate = parts.join(' > ');
      // A tag name alone would hide every such element on the site's other pages: all frames, all images.
      try { if (candidate !== node.localName && document.querySelectorAll(candidate).length === 1) return candidate; } catch (e) {}
      if (node.id && !/\d{3,}/.test(node.id)) { parts[0] = '#' + cssEscape(node.id) + (parts.length > 1 ? '' : ''); return parts.join(' > '); }
      node = parent;
    }
    return parts.join(' > ');
  }

  // Outlines the ones of [els] that are on the screen (a list can have thousands).
  function outline(els) {
    // Page zoom counts for the picker's own page coordinates too, unless it is undone here.
    host.style.zoom = 1 / (document.documentElement.currentCSSZoom || 1);
    let n = 0;
    for (const el of els) {
      const r = el.getBoundingClientRect();
      if (n >= 50 || r.bottom < 0 || r.right < 0 || r.top > innerHeight || r.left > innerWidth) continue;
      const hl = outlines.children[n++] || make(outlines, 'div', 'hl');
      Object.assign(hl.style, { left: r.left + 'px', top: r.top + 'px', width: r.width + 'px', height: r.height + 'px' });
    }
    while (outlines.children.length > n) outlines.lastChild.remove();
  }

  function show(el) {
    target = el;
    const s = selectorFor(el);
    // Everything the rule hides: a card's neighbours usually share its class.
    let all = [el];
    try { all = Array.from(document.querySelectorAll(s)).filter((m) => m === el || m.getClientRects().length); } catch (e) {}
    outline(all);
    sel.textContent = s;
    hint.textContent = (all.length > 1 ? 'Hide these ' + all.length + ' elements on ' : 'Hide this element on ') + location.hostname + '?';
    blockBtn.disabled = false;
  }

  function under(e) {
    layer.style.pointerEvents = 'none';
    const el = document.elementFromPoint(e.clientX, e.clientY);
    layer.style.pointerEvents = '';
    return el === host ? null : el;
  }

  function choose(e) {
    e.preventDefault();
    const el = under(e);
    if (el && el !== document.documentElement && el !== document.body) { trail.length = 0; show(el); }
  }

  // What the page shows above everything (a popover) is above the layer too.
  function pick(e) {
    if (e.composedPath().includes(host)) return;
    e.stopPropagation();
    choose(e);
  }

  function hover(e) {
    if (e.pointerType !== 'mouse' || target) return;
    const el = under(e);
    if (el) outline([el]);
  }

  // The page scrolls by itself under the layer; an area that scrolls inside it (all there is in
  // full-height apps) needs moving.
  function scrollInside(el, dx, dy) {
    for (let n = el; n && n !== document.body && n !== document.documentElement; n = n.parentElement || n.getRootNode().host) {
      const st = getComputedStyle(n);
      const can = (overflow, by, pos, max) => by && /auto|scroll/.test(overflow) && (by < 0 ? pos > 0 : pos < max - 1);
      if (can(st.overflowY, dy, n.scrollTop, n.scrollHeight - n.clientHeight) || can(st.overflowX, dx, n.scrollLeft, n.scrollWidth - n.clientWidth)) {
        n.scrollBy({ left: dx, top: dy, behavior: 'instant' });
        return true;
      }
    }
    return false;
  }
  let finger = null;
  layer.addEventListener('wheel', (e) => { if (!e.ctrlKey && scrollInside(under(e), e.deltaX, e.deltaY)) e.preventDefault(); }, { passive: false });
  layer.addEventListener('touchstart', (e) => {
    const t = e.touches[0];
    finger = e.touches.length === 1 ? { x: t.clientX, y: t.clientY, el: under(t), inside: false } : null;
  }, { passive: true });
  layer.addEventListener('touchmove', (e) => {
    if (!finger || !e.cancelable) return;
    const t = e.touches[0];
    if (scrollInside(finger.el, finger.x - t.clientX, finger.y - t.clientY)) finger.inside = true;
    finger.x = t.clientX; finger.y = t.clientY;
    if (finger.inside) e.preventDefault();
  }, { passive: false });
  for (const type of ['pointerdown', 'pointerup', 'mousedown', 'mouseup', 'touchstart', 'touchmove', 'touchend', 'dblclick', 'auxclick', 'contextmenu']) {
    root.addEventListener(type, (e) => {
      e.stopPropagation();
      if (e.target === layer && /^(mousedown|auxclick|contextmenu)$/.test(type)) e.preventDefault();
    });
  }

  function cleanup() {
    document.removeEventListener('click', pick, true);
    document.removeEventListener('pointermove', hover, true);
    window.removeEventListener('scroll', reposition, true);
    window.removeEventListener('resize', reposition);
    host.remove();
    delete window.__strataPicker;
  }

  function reposition() { if (target) show(target); }

  // Clicks on the bar stay out of the page. Stopped any earlier (on .bar), they would never get here.
  root.addEventListener('click', (e) => {
    e.stopPropagation();
    if (e.target === layer) { choose(e); return; }
    const a = e.target && e.target.getAttribute && e.target.getAttribute('data-a');
    if (!a) return;
    if (a === 'cancel') cleanup();
    else if (a === 'up' && target && target.parentElement && target.parentElement !== document.body) { trail.push(target); show(target.parentElement); }
    else if (a === 'down' && target) { const next = trail.pop() || target.firstElementChild; if (next) show(next); }
    else if (a === 'block' && target) {
      const s = selectorFor(target);
      target.style.setProperty('display', 'none', 'important');
      // The new rule applies to the whole page right away: single-page apps re-create the element.
      try {
        const sheet = new CSSStyleSheet();
        sheet.replaceSync(s + '{display:none!important}');
        document.adoptedStyleSheets = [...document.adoptedStyleSheets, sheet];
      } catch (err) {}
      try { B.picked(NONCE, s, location.hostname); } catch (err) {}
      cleanup();
    }
  });

  document.addEventListener('click', pick, true);
  document.addEventListener('pointermove', hover, true);
  window.addEventListener('scroll', reposition, true);
  window.addEventListener('resize', reposition);
  window.__strataPicker = { cancel: cleanup };
  return true; // tells the browser the picker is there
})();
