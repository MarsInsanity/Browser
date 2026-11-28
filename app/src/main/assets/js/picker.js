// Block Element picker. Injected on demand; __BRIDGE__ and __NONCE__ are filled in natively.
(function () {
  'use strict';
  if (window.__strataPicker) { window.__strataPicker.cancel(); }
  const B = window['__BRIDGE__'];
  const NONCE = '__NONCE__';
  const host = document.createElement('div');
  host.style.cssText = 'all:initial;position:fixed;inset:0;z-index:2147483647;pointer-events:none;';
  const root = host.attachShadow({ mode: 'closed' });
  root.innerHTML = `
    <style>
      .hl{position:fixed;background:rgba(43,108,196,.22);outline:2px solid #2B6CC4;border-radius:4px;pointer-events:none;transition:all .08s ease-out}
      .bar{position:fixed;left:50%;bottom:16px;transform:translateX(-50%);max-width:min(560px,calc(100vw - 24px));width:100%;
        background:#FFFDF7;color:#172238;border-radius:16px;box-shadow:0 6px 24px rgba(0,0,0,.25);padding:12px;
        font:14px/1.35 system-ui,-apple-system,Roboto,sans-serif;pointer-events:auto;box-sizing:border-box}
      @media (prefers-color-scheme: dark){.bar{background:#28251F;color:#FFFDF7}}
      .sel{font:12px ui-monospace,Menlo,monospace;opacity:.8;word-break:break-all;margin:0 2px 10px;max-height:4.2em;overflow:auto}
      .hint{margin:0 2px 10px;font-weight:600}
      .row{display:flex;gap:8px;flex-wrap:wrap}
      button{flex:1 1 auto;min-height:40px;border:0;border-radius:12px;padding:0 12px;font:600 14px system-ui,Roboto,sans-serif;
        background:rgba(23,34,56,.08);color:inherit;cursor:pointer}
      @media (prefers-color-scheme: dark){button{background:rgba(255,253,247,.12)}}
      button.primary{background:#B23225;color:#fff}
      button:disabled{opacity:.4}
    </style>
    <div class="hl" style="display:none"></div>
    <div class="bar">
      <div class="hint">Tap the element you want to hide</div>
      <div class="sel"></div>
      <div class="row">
        <button data-a="up">Element around it</button>
        <button data-a="down">Element inside</button>
      </div>
      <div class="row" style="margin-top:8px">
        <button data-a="cancel">Cancel</button>
        <button data-a="block" class="primary" disabled>Block</button>
      </div>
    </div>`;
  const hl = root.querySelector('.hl');
  const sel = root.querySelector('.sel');
  const hint = root.querySelector('.hint');
  const blockBtn = root.querySelector('[data-a="block"]');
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
      const classes = Array.from(node.classList).filter((c) => !/\d{4,}|^is-|^has-|active|hover|focus/.test(c)).slice(0, 2);
      if (classes.length) part += classes.map((c) => '.' + cssEscape(c)).join('');
      const parent = node.parentElement;
      if (parent && !classes.length) {
        const same = Array.from(parent.children).filter((c) => c.localName === node.localName);
        if (same.length > 1) part += ':nth-of-type(' + (same.indexOf(node) + 1) + ')';
      }
      parts.unshift(part);
      const candidate = parts.join(' > ');
      try { if (document.querySelectorAll(candidate).length === 1) return candidate; } catch (e) {}
      if (node.id && !/\d{3,}/.test(node.id)) { parts[0] = '#' + cssEscape(node.id) + (parts.length > 1 ? '' : ''); return parts.join(' > '); }
      node = parent;
    }
    return parts.join(' > ');
  }

  function show(el) {
    target = el;
    if (!el) { hl.style.display = 'none'; sel.textContent = ''; blockBtn.disabled = true; return; }
    const r = el.getBoundingClientRect();
    Object.assign(hl.style, { display: 'block', left: r.left + 'px', top: r.top + 'px', width: r.width + 'px', height: r.height + 'px' });
    sel.textContent = selectorFor(el);
    hint.textContent = 'Hide this element on ' + location.hostname + '?';
    blockBtn.disabled = false;
  }

  function pick(e) {
    const path = e.composedPath ? e.composedPath() : [e.target];
    if (path.includes(host)) return;
    e.preventDefault();
    e.stopPropagation();
    host.style.pointerEvents = 'none';
    const el = document.elementFromPoint(e.clientX, e.clientY);
    if (el && el !== document.documentElement && el !== document.body) { trail.length = 0; show(el); }
  }

  function hover(e) {
    if (e.pointerType !== 'mouse' || target) return;
    const el = document.elementFromPoint(e.clientX, e.clientY);
    if (el && el !== host) {
      const r = el.getBoundingClientRect();
      Object.assign(hl.style, { display: 'block', left: r.left + 'px', top: r.top + 'px', width: r.width + 'px', height: r.height + 'px' });
    }
  }

  function cleanup() {
    document.removeEventListener('click', pick, true);
    document.removeEventListener('pointermove', hover, true);
    window.removeEventListener('scroll', reposition, true);
    host.remove();
    delete window.__strataPicker;
  }

  function reposition() { if (target) show(target); }

  // Clicks on the bar stay out of the page. Stopped any earlier (on .bar), they would never get here.
  root.addEventListener('click', (e) => {
    e.stopPropagation();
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
  window.__strataPicker = { cancel: cleanup };
})();
