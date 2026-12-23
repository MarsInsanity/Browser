// Strata content script. Injected at document start into every frame by the native engine.
// __BRIDGE__ is replaced with the random name of the Java bridge object (one per WebView).
(function () {
  'use strict';
  const B = window['__BRIDGE__'];
  if (!B) return;
  const FLAG = '__BRIDGE__init';
  if (window[FLAG]) return;
  try { Object.defineProperty(window, FLAG, { value: true }); } catch (e) { return; }
  // Our globals stay out of Object.keys()/for-in, and the page can't swap the bridge for one of
  // its own (our injected scripts pass it nonces) or replace the helpers below.
  const hideGlobal = (k, v) => { try { Object.defineProperty(window, k, { value: v, enumerable: false, writable: false, configurable: false }); } catch (e) {} };
  hideGlobal('__BRIDGE__', B);

  const isTop = window === window.top;

  // ---- Looking like Chrome to bot checks -------------------------------------------------------
  // Bot checks (Cloudflare's "Just a moment...", hCaptcha, DataDome) compare the page's environment
  // with the browser the user agent names, and keep challenging a browser that doesn't add up.
  // - A wrapped built-in doesn't print like the original ("function () { [native code] }", without
  //   its name), which is how automated browsers give themselves away. The wrappers below are only
  //   needed once the user does something (a Print or Download button, media with sound), so they
  //   are installed then: on the first real tap, click or key press, never in a captcha's own frame
  //   or on a challenge page.
  // - WebView's own identity (kept for sites that challenge the Chrome one, see TabEngine) has no
  //   window.chrome, as WebView doesn't.
  const UA = navigator.userAgent;
  const chromeIdentity = /\bChrome\/\d/.test(UA) && !/; wv\)/.test(UA) && !/\bFirefox\//.test(UA);
  const captchaFrame = (at) => /(^|\.)(challenges\.cloudflare\.com|hcaptcha\.com|recaptcha\.net|arkoselabs\.com|funcaptcha\.com|captcha-delivery\.com)$/.test(at.hostname) ||
    (/^(www\.)?google\.com$/.test(at.hostname) && at.pathname.startsWith('/recaptcha/'));
  const challengePage = (w = window) => {
    if (captchaFrame(w.location)) return true;
    try {
      if (typeof w._cf_chl_opt !== 'undefined') return true;
      return !!w.document.querySelector('script[src*="/cdn-cgi/challenge-platform/"][src*="/orchestrate/"]');
    } catch (e) { return false; }
  };
  const onUse = [];
  const used = (e) => {
    if (!e.isTrusted || challengePage()) return;
    for (const t of USE_EVENTS) window.removeEventListener(t, used, true);
    for (const f of onUse.splice(0)) { try { f(); } catch (err) {} }
  };
  const USE_EVENTS = ['pointerdown', 'mousedown', 'touchstart', 'keydown'];
  for (const t of USE_EVENTS) window.addEventListener(t, used, true);

  // ---- window.chrome --------------------------------------------------------------------------
  // Chrome defines window.chrome; Android WebView doesn't. Pages and sign-in checks that see a
  // Chrome user agent without it treat the browser as an embedded or automated one. Chrome on
  // Android (phones and tablets, desktop-site mode included) has exactly chrome.loadTimes and
  // chrome.csi, both anonymous native functions; chrome.app comes with extensions, which it lacks.
  if (chromeIdentity && !('chrome' in window)) {
    try {
      // A Proxy around an anonymous function prints as "function () { [native code] }", as these do.
      const native = (fn) => new Proxy(fn, {});
      const nav = () => (performance.getEntriesByType && performance.getEntriesByType('navigation')[0]) || {};
      const origin = performance.timeOrigin || Date.now();
      const chromeObject = {};
      chromeObject.loadTimes = native(function () {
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
      });
      chromeObject.csi = native(function () {
        const n = nav();
        return { startE: Math.round(origin), onloadT: Math.round(origin + (n.loadEventEnd || 0)), pageT: performance.now(), tran: 15 };
      });
      Object.defineProperty(window, 'chrome', { value: chromeObject, writable: true, configurable: true, enumerable: true });
    } catch (e) {}
  }

  // ---- window.print ----------------------------------------------------------------------------
  // WebView ignores scripted printing, so pages' own Print buttons (tickets, invoices, boarding
  // passes) open the browser's print dialog instead. The tab prints as it is; a frame's document hands
  // itself over, to be printed on its own.
  // Pages often print a document that never gets a tap: one in a hidden frame (print.js,
  // react-to-print) or written into a blank pop-up. The window that was used lends it a print().
  const lent = new WeakMap(); // window -> { native, ours }
  // Code playgrounds and sketches define a print() of their own, for their output.
  const pagesOwn = (f) => !/\[native code\]/.test(Function.prototype.toString.call(f));
  const lendPrint = (w) => {
    const was = lent.get(w);
    if (typeof w.print !== 'function' || (was && was.ours === w.print) || pagesOwn(w.print)) return;
    const native = w.print;
    const ours = new Proxy(native, { apply: () => { try { B.printPage(printout(w.document), w.document.baseURI, w.document.title); } catch (e) {} } });
    w.print = ours;
    lent.set(w, { native, ours });
  };
  // While the script that is running goes on, print() is ours only once [keep] says so, and so it stays
  // afterwards: the empty frame a bot check makes to look at untouched built-ins, or a blank pop-up on its
  // way to another page, shows its own throughout.
  const lendWhile = (w, keep) => {
    lendPrint(w);
    const l = lent.get(w);
    if (!l || w.print !== l.ours) return;
    const now = () => (keep(w.document) ? l.ours : l.native);
    const settle = (value) => Object.defineProperty(w, 'print', { value, writable: true, enumerable: true, configurable: true });
    Object.defineProperty(w, 'print', { get: now, set: settle, enumerable: true, configurable: true });
    Promise.resolve().then(() => {
      try { if (Object.getOwnPropertyDescriptor(w, 'print').get === now) settle(now()); } catch (e) {}
    });
  };
  const written = (d) => d.URL !== 'about:blank'; // document.write() gives a blank document its writer's address
  const filled = (d) => written(d) || !!(d.body && d.body.childElementCount);
  const lendToFrame = (f, loaded) => {
    try { // another origin's window throws
      const w = f.contentWindow;
      if (challengePage(w) || w.document.querySelector('script[src*="/cdn-cgi/challenge-platform/"]')) return;
      if (filled(w.document)) lendPrint(w); else if (loaded) lendWhile(w, filled);
    } catch (e) {}
  };
  const lendToPopup = (w) => {
    try {
      const d = w.document;
      if (written(d)) return;
      lendWhile(w, written);
      new MutationObserver(() => { try { if (w.document === d && written(d)) lendPrint(w); } catch (e) {} }).observe(d, { childList: true });
    } catch (e) {}
  };
  onUse.push(() => {
    if (!isTop) lendPrint(window);
    else if (typeof window.print === 'function') {
      // The page's own print(text) goes on; one that takes nothing most likely wraps the browser's.
      window.print = new Proxy(window.print, { apply: (t, self, args) => {
        if (args.length && pagesOwn(t)) return Reflect.apply(t, self, args);
        try { B.print(); } catch (e) {}
      } });
    }
    hideGlobal('__BRIDGE__used', true);
    const frame = /^i?frame$/;
    document.querySelectorAll('iframe, frame').forEach((f) => lendToFrame(f, false));
    document.addEventListener('load', (e) => { if (e.target && frame.test(e.target.localName)) lendToFrame(e.target, true); }, true);
    window.open = new Proxy(window.open, {
      apply: (t, self, args) => {
        const w = Reflect.apply(t, self, args);
        if (w && /^(about:blank)?$/i.test(args[0] === undefined ? '' : String(args[0]))) lendToPopup(w);
        return w;
      },
    });
  });
  // A frame that prints itself while it loads does so before the page above it hears of its load.
  if (!isTop) {
    let parentUsed = false;
    try { parentUsed = !!window.parent['__BRIDGE__used']; } catch (e) {}
    if (parentUsed && location.href === 'about:srcdoc') lendPrint(window);
    else if (parentUsed && /^https?:/i.test(location.href)) document.addEventListener('DOMContentLoaded', () => { if (!challengePage()) lendPrint(window); }, true);
  }
  // A document as it looks now, as HTML. It is printed with scripts off, so what only lives in memory
  // (canvases, blob images, form fields, constructed style sheets) is written out, and <noscript> goes.
  function printout(d) {
    const still = document.implementation.createHTMLDocument('');
    const copy = still.importNode(d.documentElement, true);
    const live = 'canvas, img, input, textarea, select, style';
    const copies = copy.querySelectorAll(live);
    const rules = (sheet) => Array.from(sheet.cssRules, (r) => r.cssText).join('\n');
    const picture = (el, w, h) => {
      const c = d.createElement('canvas');
      c.width = w; c.height = h;
      c.getContext('2d').drawImage(el, 0, 0);
      return c.toDataURL();
    };
    d.documentElement.querySelectorAll(live).forEach((el, i) => {
      const to = copies[i];
      try {
        if (el.localName === 'canvas') {
          const img = still.createElement('img');
          for (const a of el.attributes) img.setAttribute(a.name, a.value);
          img.src = el.toDataURL();
          to.replaceWith(img);
        } else if (el.localName === 'img') {
          to.removeAttribute('loading');
          if (/^blob:/.test(el.currentSrc)) { to.removeAttribute('srcset'); to.src = picture(el, el.naturalWidth, el.naturalHeight); }
        } else if (el.localName === 'textarea') {
          to.textContent = el.value;
        } else if (el.localName === 'select') {
          Array.from(to.options).forEach((o, n) => o.toggleAttribute('selected', el.options[n].selected));
        } else if (el.localName === 'style') {
          if (el.sheet && !el.textContent.trim()) to.textContent = rules(el.sheet);
        } else if (el.type === 'checkbox' || el.type === 'radio') {
          to.toggleAttribute('checked', el.checked);
        } else if (el.type !== 'password' && el.type !== 'file') {
          to.setAttribute('value', el.value);
        }
      } catch (e) {}
    });
    copy.querySelectorAll('script, noscript, base, meta[http-equiv]').forEach((n) => n.remove());
    const head = copy.querySelector('head') || copy;
    const base = still.createElement('base');
    base.href = d.baseURI;
    head.prepend(base);
    for (const sheet of d.adoptedStyleSheets || []) {
      try { const st = still.createElement('style'); st.textContent = rules(sheet); head.append(st); } catch (e) {}
    }
    return (d.doctype ? '<!DOCTYPE html>' : '') + copy.outerHTML;
  }

  // The elements an event went through, innermost first. For one from inside a web component
  // e.target is only the component itself. Empty once the event is over.
  const pathOf = (e) => e.composedPath().filter((n) => n.nodeType === 1);
  const inPath = (e, sel) => pathOf(e).find((n) => n.matches(sel)) || null;

  // ---- Blob downloads --------------------------------------------------------------------------
  // WebView reports a blob: download after the click, and the browser reads the blob then: pages
  // that revoke the URL right after clicking (a.click(); URL.revokeObjectURL(u)) keep it readable
  // for a minute. The file name the page gave (<a download>) is kept for the browser too, and so are
  // the blobs themselves: a page whose security policy doesn't allow connecting to blob: can't fetch them.
  try {
    const names = new Map();
    const blobs = new Map();
    const remember = (a) => {
      try {
        if (!a || !a.hasAttribute || !a.hasAttribute('download')) return;
        const u = a.href, name = String(a.download || '').slice(0, 200);
        if (/^blob:/.test(u)) {
          names.set(u, name);
          if (names.size > 50) names.delete(names.keys().next().value);
        } else if (name && (/^data:/.test(u) || a.origin === location.origin)) {
          // Told to the browser now; another site's link can't name the file. (A data: address can be
          // megabytes long: its length and ends are enough. JsBridge.downloadNameFor does the same.)
          B.downloadName(u.length > 500 ? u.length + u.slice(0, 250) + u.slice(-250) : u, name);
        }
      } catch (e) {}
    };
    onUse.push(() => {
      const create = URL.createObjectURL;
      URL.createObjectURL = new Proxy(create, { apply: (t, self, args) => {
        const u = Reflect.apply(t, self, args);
        if (args[0] instanceof Blob) {
          blobs.set(u, args[0]);
          if (blobs.size > 50) blobs.delete(blobs.keys().next().value);
        }
        return u;
      } });
      const revoke = URL.revokeObjectURL;
      URL.revokeObjectURL = new Proxy(revoke, { apply: (t, self, args) => { setTimeout(() => { try { Reflect.apply(t, self, args); blobs.delete(String(args[0])); } catch (e) {} }, 60000); } });
      // click() lives on HTMLElement.prototype: replaced there, so nothing new appears on anchors.
      // An anchor that was never added to the page (a.click() on a new element) reaches no listener.
      const click = HTMLElement.prototype.click;
      HTMLElement.prototype.click = new Proxy(click, { apply: (t, self, args) => { if (self instanceof HTMLAnchorElement) remember(self); return Reflect.apply(t, self, args); } });
    });
    document.addEventListener('click', (e) => { remember(inPath(e, 'a[download]')); }, true);
    Object.defineProperty(window, '__BRIDGE__dlname', { value: (u) => names.get(u) || '' });
    Object.defineProperty(window, '__BRIDGE__blobof', { value: (u) => blobs.get(u) || null });
  } catch (e) {}

  // ---- Right click (mouse / two-finger trackpad click) ---------------------------------------
  // The page gets the contextmenu event first; if it doesn't handle it, the browser's menu opens.
  document.addEventListener('contextmenu', (e) => {
    if (!e.isTrusted) return;
    const t = pathOf(e)[0] || null;
    const a = inPath(e, 'a[href]');
    const img = inPath(e, 'img');
    setTimeout(() => {
      if (e.defaultPrevented) return;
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

  // ---- Typed text -------------------------------------------------------------------------------
  // The browser reloads a page when its window changes between phone and wide size: never one the
  // user has filled something in on (a comment, a form). A search box doesn't count.
  let edited = false;
  const report = () => { edited = true; try { B.edited(); } catch (e) {} };
  document.addEventListener('input', (e) => {
    if (edited || !e.isTrusted) return;
    const t = e.composedPath()[0];
    if (!t || !t.closest || /^(search|range)$/.test(t.type) || t.closest('search,[role=search],[role=searchbox],[role=combobox]')) return;
    report();
  }, true);
  // Back on a page kept in memory: what was typed is still in it.
  window.addEventListener('pageshow', (e) => { if (e.persisted && edited) report(); }, true);

  // ---- Modifier clicks on links (mouse) ---------------------------------------------------------
  const linkOf = (e) => {
    const a = inPath(e, 'a[href]');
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
    el.textContent = css;
    whenRoot(() => root().appendChild(el));
    return el;
  }

  // Cosmetic rules go into constructed style sheets adopted by the document: not in the DOM (no
  // marker for pages to find or remove, no mutations to wake observers) and not subject to a
  // page's style-src CSP. One rule per selector: an invalid one only drops itself.
  const adopted = [];
  const adopt = () => {
    try {
      const list = document.adoptedStyleSheets;
      const missing = adopted.filter((sh) => !list.includes(sh));
      if (missing.length) document.adoptedStyleSheets = [...list, ...missing];
    } catch (e) {}
  };
  function hideSheet() {
    if (typeof CSSStyleSheet === 'function' && 'adoptedStyleSheets' in document) {
      try {
        const sheet = new CSSStyleSheet();
        adopted.push(sheet);
        adopt();
        return {
          set: (rules) => { try { sheet.replaceSync(rules.join('\n')); } catch (e) {} },
          add: (rules) => { for (const r of rules) { try { sheet.insertRule(r, sheet.cssRules.length); } catch (e) {} } },
        };
      } catch (e) {}
    }
    // Older WebViews: a plain style element.
    let el = null;
    const all = [];
    const write = () => { if (!el) el = addStyle(all.join('\n')); else el.textContent = all.join('\n'); };
    return { set: (rules) => { all.length = 0; all.push(...rules); write(); }, add: (rules) => { all.push(...rules); write(); } };
  }
  const hideRule = (sel) => (sel.indexOf('{') < 0 && sel.indexOf('}') < 0 ? sel + '{display:none!important}' : null);
  // A page that replaces document.adoptedStyleSheets drops ours: put them back.
  document.addEventListener('DOMContentLoaded', adopt);
  window.addEventListener('load', adopt);

  function sameOriginAsTop() {
    if (isTop) return true;
    try { return window.top.location.origin === location.origin; } catch (e) { return false; }
  }

  // ---- Cosmetic filtering ---------------------------------------------------------------------
  // Whether blocking is on is decided by the top-level page (its per-site switch), as for the
  // page's network requests; the rules themselves are the frame's own.
  const topUrl = isTop ? location.href
    : (location.ancestorOrigins && location.ancestorOrigins.length ? location.ancestorOrigins[location.ancestorOrigins.length - 1] + '/' : '');
  // about:blank and srcdoc frames (ads written into friendly frames, editors, mail bodies) have no
  // address of their own: they get the rules, exceptions and generichide of the page that made them.
  const pageUrl = (() => {
    if (/^https?:/i.test(location.href)) return location.href;
    try {
      for (let w = window; w !== w.parent;) { w = w.parent; if (/^https?:/i.test(w.location.href)) return w.location.href; }
    } catch (e) {}
    return location.ancestorOrigins && location.ancestorOrigins.length ? location.ancestorOrigins[0] + '/' : location.href;
  })();
  // uBO lists nest operators in :has() and :not() ("li:has(> span:has-text(Sponsored))"). The
  // engine only splits top-level ones, so these arrive as one selector no browser parses. They are
  // compiled into chains here: the operators become steps, and a :has(...) or :not(...) holding
  // one becomes a test that runs its own chain from each node ("if" / "if-not", as in uBO).
  const PROC = /:(has-text|upward|matches-css(-before|-after)?|matches-attr|matches-path|min-text-length|xpath)\(/;
  const PROC_OPS = new Set(['has-text', 'upward', 'matches-css', 'matches-css-before', 'matches-css-after', 'matches-attr', 'matches-path', 'min-text-length', 'xpath']);
  // The index of the quote that ends the string starting at i, or -1.
  const endOfString = (s, i) => {
    for (let j = i + 1; j < s.length; j++) {
      if (s[j] === '\\') j++;
      else if (s[j] === s[i]) return j;
    }
    return -1;
  };
  // The index of the ")" that ends an argument starting at i, or -1.
  const endOfArg = (s, i) => {
    const open = [')'];
    for (; i < s.length; i++) {
      const c = s[i];
      if (c === '\\') i++;
      else if (c === '"' || c === "'") { i = endOfString(s, i); if (i < 0) return -1; }
      else if (c === '(' || c === '[' || c === '{') open.push(c === '(' ? ')' : c === '[' ? ']' : '}');
      else if (c === open[open.length - 1]) { open.pop(); if (!open.length) return i; }
    }
    return -1;
  };
  const PSEUDO = /:([\w-]+)\(/y;
  function compile(sel) {
    const ops = [];
    let css = '';
    for (let i = 0; i < sel.length;) {
      const c = sel[i];
      if (c === '\\') { css += sel.slice(i, i + 2); i += 2; continue; }
      if (c === '"' || c === "'") {
        const j = endOfString(sel, i);
        if (j < 0) return null;
        css += sel.slice(i, j + 1);
        i = j + 1;
        continue;
      }
      if (c === ',') return null; // a selector list: not a chain
      PSEUDO.lastIndex = i;
      const m = c === ':' ? PSEUDO.exec(sel) : null;
      if (!m) { css += c; i++; continue; }
      const start = i + m[0].length;
      const end = endOfArg(sel, start);
      if (end < 0) return null;
      const name = m[1], arg = sel.slice(start, end);
      let op = null;
      if (PROC_OPS.has(name)) {
        op = { type: name, arg };
      } else if ((name === 'has' || name === 'not') && PROC.test(arg)) {
        const sub = compile(arg);
        if (!sub || !sub.length) return null;
        if (name === 'not') {
          // :not() is about the node itself.
          if (sub[0].type === 'css-selector') sub[0] = { type: 'self', arg: sub[0].arg };
        } else if (sub[0].type !== 'css-selector') {
          sub.unshift({ type: 'css-selector', arg: ' *' });
        } else if (!/^\s*[>+~]/.test(sub[0].arg)) {
          sub[0] = { type: 'css-selector', arg: ' ' + sub[0].arg }; // :has(a) means a descendant
        }
        op = { type: name === 'has' ? 'if' : 'if-not', sub };
      }
      if (op) {
        if (/[\s>+~]$/.test(css)) css += '*'; // "div > :has-text(x)"
        if (css) ops.push({ type: 'css-selector', arg: css });
        css = '';
        ops.push(op);
      } else {
        css += sel.slice(i, end + 1);
      }
      i = end + 1;
    }
    if (css) ops.push({ type: 'css-selector', arg: css });
    return ops;
  }
  // A rule's operator list with nested operators compiled, or null if one can't be.
  function expand(selector) {
    const out = [];
    for (const op of selector) {
      if (op.type !== 'css-selector' || !PROC.test(op.arg)) { out.push(op); continue; }
      const ops = compile(op.arg);
      if (!ops) return null;
      out.push(...ops);
    }
    if (out.length && (out[0].type === 'if' || out[0].type === 'if-not')) out.unshift({ type: 'css-selector', arg: '*' });
    return out;
  }

  let res = null;
  try {
    const raw = B.cosmetic(pageUrl, topUrl);
    if (raw) res = JSON.parse(raw);
  } catch (e) { res = null; }

  if (res) {
    const nested = [];
    const hide = (res.hide || []).filter((sel) => {
      if (!PROC.test(sel)) return true;
      const ops = expand([{ type: 'css-selector', arg: sel }]);
      if (!ops || (ops.length === 1 && ops[0].type === 'css-selector')) return true;
      nested.push({ selector: ops });
      return false;
    });
    if (hide.length) {
      // One rule per selector: the CSS parser drops an invalid rule on its own, whereas one
      // unsupported selector in a grouped list voids every selector in that group.
      hideSheet().set(hide.map(hideRule).filter(Boolean));
    }
    // The top frame (and same-origin frames) get scriptlets from the native per-navigation
    // injection, which is not subject to the page's CSP. Cross-origin frames run them here. One
    // whose origin also has a native registration (an embed of a site visited earlier) gets both:
    // whichever copy runs first sets the flag (TabEngine.runOnce wraps the native one the same way).
    if (res.script && !sameOriginAsTop()) {
      const once = "(function(){if(window['__BRIDGE__sl'])return;Object.defineProperty(window,'__BRIDGE__sl',{value:1});var scriptletGlobals={};\n" + res.script + '\n})();';
      try { (0, Function)(once)(); } catch (e) {
        try {
          const s = document.createElement('script');
          s.textContent = once;
          whenRoot(() => { root().appendChild(s); s.remove(); });
        } catch (e2) {}
      }
    }
    if ((res.procedural && res.procedural.length) || nested.length) procedural(res.procedural || [], nested);
    if (!res.generichide) generic(res.exceptions || []);
  }

  function procedural(list, nested) {
    const rules = nested.slice();
    for (const raw of list) {
      try {
        const rule = JSON.parse(raw);
        const selector = Array.isArray(rule.selector) ? expand(rule.selector) : null;
        if (selector) { rule.selector = selector; rules.push(rule); }
      } catch (e) {}
    }
    if (!rules.length) return;

    // A feed item's textContent is costly: computed once per pass, however many rules look at it.
    let texts = new Map();
    const textOf = (n) => {
      let t = texts.get(n);
      if (t === undefined) { t = n.textContent || ''; texts.set(n, t); }
      return t;
    };

    const textMatcher = (arg) => {
      if (arg.length > 2 && arg.startsWith('/') && arg.lastIndexOf('/') > 0) {
        const end = arg.lastIndexOf('/');
        try { const re = new RegExp(arg.slice(1, end), arg.slice(end + 1)); return (t) => re.test(t); } catch (e) {}
      }
      return (t) => t.includes(arg);
    };
    // A literal must match whole (uBO's :matches-attr), a /regex/ anywhere.
    const exactMatcher = (arg) => {
      const unquoted = arg.length >= 2 && (arg[0] === '"' || arg[0] === "'") && arg[arg.length - 1] === arg[0] ? arg.slice(1, -1) : arg;
      if (unquoted.length > 2 && unquoted.startsWith('/') && unquoted.lastIndexOf('/') > 0) return textMatcher(unquoted);
      return (t) => t === unquoted;
    };
    // :matches-attr(name="value"): either side a literal or a /regex/, the value optional.
    const attrMatcher = (arg) => {
      const s = String(arg).trim();
      let i = 0;
      if (s[0] === '/') {
        for (i = 1; i < s.length && !(s[i] === '/' && s[i - 1] !== '\\'); i++);
        for (i++; i < s.length && /[a-z]/i.test(s[i]); i++);
      } else if (s[0] === '"' || s[0] === "'") {
        i = s.indexOf(s[0], 1) + 1 || s.length;
      } else {
        i = s.indexOf('=') < 0 ? s.length : s.indexOf('=');
      }
      const name = exactMatcher(s.slice(0, i).trim());
      const rest = s.slice(i).trim();
      const value = rest.startsWith('=') ? exactMatcher(rest.slice(1).trim()) : null;
      return (n) => {
        for (const a of n.attributes) if (name(a.name) && (!value || value(a.value))) return true;
        return false;
      };
    };

    // The first compound selector of a relative one (" + ul li" -> "+", "ul", " li").
    const splitRelative = (sel) => {
      let i = 0;
      while (i < sel.length && /\s/.test(sel[i])) i++;
      let comb = i > 0 ? ' ' : '';
      if (sel[i] === '>' || sel[i] === '+' || sel[i] === '~') {
        comb = sel[i++];
        while (i < sel.length && /\s/.test(sel[i])) i++;
      }
      const start = i;
      let depth = 0, quote = '';
      for (; i < sel.length; i++) {
        const c = sel[i];
        if (c === '\\') { i++; continue; }
        if (quote) { if (c === quote) quote = ''; continue; }
        if (c === '"' || c === "'") quote = c;
        else if (c === '(' || c === '[') depth++;
        else if (c === ')' || c === ']') depth--;
        else if (depth === 0 && (/\s/.test(c) || c === '>' || c === '+' || c === '~')) break;
      }
      return { comb, compound: sel.slice(start, i), rest: sel.slice(i) };
    };
    // A CSS segment after a procedural operator continues from the nodes matched so far
    // ("A:has-text(x) + B", "A:has-text(x) > B", "A:has-text(x):not(.b)"), as in uBO and Brave.
    const relative = (n, sel) => {
      const t = sel.trimStart();
      if (t[0] === '>' || (t !== sel && t[0] !== '+' && t[0] !== '~')) return Array.from(n.querySelectorAll(':scope ' + t));
      const { comb, compound, rest } = splitRelative(sel);
      if (!compound) return [];
      let found = [];
      if (comb === '+') {
        const x = n.nextElementSibling;
        if (x && x.matches(compound)) found.push(x);
      } else if (comb === '~') {
        for (let x = n.nextElementSibling; x; x = x.nextElementSibling) if (x.matches(compound)) found.push(x);
      } else if (n.matches(compound)) {
        found.push(n);
      }
      return rest.trim() ? found.flatMap((f) => relative(f, rest)) : found;
    };

    const step = (nodes, op) => {
      const out = new Set();
      switch (op.type) {
        case 'css-selector':
          if (nodes === null) {
            try { document.querySelectorAll(op.arg).forEach((n) => out.add(n)); } catch (e) {}
          } else {
            for (const n of nodes) {
              try { relative(n, op.arg).forEach((c) => out.add(c)); } catch (e) {}
            }
          }
          break;
        case 'matches-path': {
          // Checked on every pass, so single-page apps changing route are followed.
          if (textMatcher(op.arg)(location.pathname + location.search)) {
            for (const n of nodes || [document.documentElement]) out.add(n);
          }
          break;
        }
        case 'matches-attr': {
          const m = attrMatcher(op.arg);
          for (const n of nodes || []) if (m(n)) out.add(n);
          break;
        }
        case 'has-text': {
          const m = textMatcher(op.arg);
          for (const n of nodes || []) if (m(textOf(n))) out.add(n);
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
          for (const n of nodes || []) if (textOf(n).length >= k) out.add(n);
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
        case 'if': case 'if-not': {
          // A :has(...) or :not(...) holding operators: its chain, run from each node.
          for (const n of nodes || []) {
            const found = run(op.sub, new Set([n]));
            if (found === null) return null;
            if ((found.size > 0) === (op.type === 'if')) out.add(n);
          }
          break;
        }
        case 'self':
          for (const n of nodes || []) {
            try { if (n.matches(op.arg)) out.add(n); } catch (e) {}
          }
          break;
        default:
          return null; // unsupported operator: skip the rule
      }
      return out;
    };
    // The nodes a chain selects (from the document, or from the given nodes), or null if it has
    // an unsupported operator.
    const run = (ops, nodes = null) => {
      for (const op of ops) {
        nodes = step(nodes, op);
        if (nodes === null || nodes.size === 0) break;
      }
      return nodes;
    };

    // A rule that is one plain CSS selector (with a :style() or nothing) goes into the style sheet,
    // from document start. The others mark the nodes they match with random per-page attributes
    // that the sheet styles. Each pass recomputes every rule's matches and unmarks the nodes that
    // stopped matching (a recycled feed cell); a page writing an element's style can't undo a mark.
    const token = () => { let t = ''; for (let i = 0; i < 10; i++) t += String.fromCharCode(97 + Math.floor(Math.random() * 26)); return t; };
    // :not() of two different ids excludes no element: it only raises the rule's specificity, so
    // the page's own rules don't outrank it (the inline styles used before outranked them too).
    const strong = ':not(#' + token() + '#' + token() + ')';
    const ruleOf = (sel, decl) => (/[{}]/.test(sel + decl) ? null : sel + '{' + decl + '}');
    const hideAttr = token();
    const css = [ruleOf('[' + hideAttr + ']' + strong, 'display:none!important')];
    const styleAttrs = new Map();
    const dynamic = [];
    for (const rule of rules) {
      const a = rule.action;
      const only = rule.selector.length === 1 && rule.selector[0].type === 'css-selector' ? rule.selector[0].arg : null;
      if (only !== null && (!a || a.type === 'style')) {
        const decl = a ? a.arg : 'display:none!important';
        css.push(ruleOf(only, decl));
        if (only.indexOf('::') < 0) css.push(ruleOf(':is(' + only + ')' + strong, decl));
        continue;
      }
      if (a && a.type === 'style') {
        const at = token();
        const r = ruleOf('[' + at + ']' + strong, a.arg);
        if (!r) continue;
        css.push(r);
        styleAttrs.set(rule, at);
      }
      dynamic.push(rule);
    }
    hideSheet().add(css.filter(Boolean));
    if (!dynamic.length) return;

    let hidden = new Set();
    const styled = new Map();
    const stripped = new WeakMap(); // node -> the :remove-attr() / :remove-class() actions it got
    const mark = (n, at) => { if (!n.hasAttribute(at)) n.setAttribute(at, ''); };
    const strip = (n, a) => {
      try {
        if (a.type === 'remove-attr') { if (n.hasAttribute(a.arg)) n.removeAttribute(a.arg); }
        else if (n.classList.contains(a.arg)) n.classList.remove(a.arg);
      } catch (e) {}
    };
    const apply = () => {
      texts = new Map();
      const hiding = new Set();
      for (const rule of dynamic) {
        const nodes = run(rule.selector) || new Set();
        const a = rule.action;
        if (!a) {
          nodes.forEach((n) => hiding.add(n));
        } else if (a.type === 'style') {
          const at = styleAttrs.get(rule);
          for (const n of nodes) mark(n, at);
          for (const n of styled.get(rule) || []) if (!nodes.has(n)) n.removeAttribute(at);
          styled.set(rule, nodes);
        } else if (a.type === 'remove') {
          for (const n of nodes) n.remove();
        } else if (a.type === 'remove-attr' || a.type === 'remove-class') {
          for (const n of nodes) {
            const got = stripped.get(n) || [];
            if (!got.includes(a)) { got.push(a); stripped.set(n, got); }
            strip(n, a);
          }
        }
      }
      for (const n of hiding) mark(n, hideAttr);
      for (const n of hidden) if (!hiding.has(n)) n.removeAttribute(hideAttr);
      hidden = hiding;
      texts = new Map();
    };
    const watched = new Set();
    for (const rule of dynamic) {
      const a = rule.action;
      if (a && a.type === 'remove-attr') watched.add(a.arg);
      else if (a && a.type === 'remove-class') watched.add('class');
    }

    // Passes are spaced by what the last one cost (at least 120 ms), so a page that builds itself
    // in many small steps while it loads isn't slowed down by them.
    let queued = false;
    let cost = 0;
    const look = () => {
      const t = performance.now();
      apply();
      cost = performance.now() - t;
    };
    const schedule = () => {
      adopt();
      if (queued) return;
      queued = true;
      setTimeout(() => { queued = false; look(); }, Math.max(120, cost * 4));
    };
    const start = () => {
      look();
      // Only additions can bring new matches; removals include our own :remove() actions.
      new MutationObserver((records) => { if (records.some((r) => r.addedNodes.length)) schedule(); })
        .observe(document.documentElement, { childList: true, subtree: true });
      // A page putting a removed attribute or class back (a paywall blur re-added on scroll)
      // loses it again at once.
      if (watched.size) {
        try {
          new MutationObserver((records) => {
            for (const r of records) for (const a of stripped.get(r.target) || []) strip(r.target, a);
          }).observe(document.documentElement, { attributes: true, subtree: true, attributeFilter: [...watched] });
        } catch (e) {}
      }
    };
    // Watched from the moment the document has a root, so what a page adds while it is still
    // parsing is hidden as it comes, not once parsing ends. A last pass when the DOM is complete
    // and when the page has loaded catches what the observer doesn't see (text written into
    // nodes that were already there). content.js can also run after parsing (the
    // evaluateJavascript fallback of old WebViews): then whenRoot starts at once.
    whenRoot(start);
    if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', schedule, { once: true });
    if (document.readyState !== 'complete') window.addEventListener('load', schedule, { once: true });
  }

  function generic(exceptions) {
    const seenClasses = new Set();
    const seenIds = new Set();
    let pendingClasses = [];
    let pendingIds = [];
    const exc = exceptions.join('\n');
    let timer = 0;
    let sheet = null;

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
      if (!sheet) sheet = hideSheet();
      sheet.add(out.split('\n').map(hideRule).filter(Boolean));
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
        adopt();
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
  const isOutside = (m) => m.getRootNode() !== document;
  document.addEventListener('play', (e) => {
    const m = e.target;
    if (!isMedia(m) || played.has(m)) return;
    played.add(m);
    for (const ev of ['pause', 'ended', 'emptied', 'volumechange']) {
      m.addEventListener(ev, () => { if (isOutside(m)) for (const fn of onPlayedElementEvent) fn(m); });
    }
  }, true);
  // Players the document never hears: made with new Audio() and not added to the page, or inside a
  // web component (media events don't leave it). They are met when the page calls play(), and count
  // once they have played for two seconds or are long: a chat's ping or a click sound doesn't.
  const outside = new Set();
  const met = new WeakSet();
  const meet = (m) => {
    if (met.has(m)) return;
    met.add(m);
    let timer = 0;
    const tell = () => { for (const fn of onPlayedElementEvent) fn(m); };
    const count = () => { if (isOutside(m) && audible(m)) { outside.add(m); tell(); } };
    const onChange = () => {
      clearTimeout(timer);
      if (outside.has(m)) tell();
      else if (m.duration > 30) count();
      else if (audible(m)) timer = setTimeout(count, 2000);
    };
    for (const ev of ['play', 'playing', 'pause', 'ended', 'emptied', 'volumechange']) m.addEventListener(ev, onChange);
  };
  onUse.push(() => {
    HTMLMediaElement.prototype.play = new Proxy(HTMLMediaElement.prototype.play, {
      apply: (t, self, args) => { try { if (isOutside(self)) meet(self); } catch (e) {} return Reflect.apply(t, self, args); },
    });
  });
  const mediaElements = () => {
    const out = Array.from(document.querySelectorAll('video, audio'));
    for (const m of played) {
      if (!isOutside(m)) continue;
      if (m.paused) played.delete(m); else out.push(m);
    }
    for (const m of outside) {
      if (!isOutside(m) || out.includes(m)) continue;
      // One that is nowhere in the page stays while Play can resume it (not ended, not emptied by the page).
      if (m.paused && !m.isConnected && (m.ended || !m.networkState || m !== lastAudible)) outside.delete(m); else out.push(m);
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
      const D = Document.prototype;
      const real = {};
      const spoof = (prop, value) => {
        const d = Object.getOwnPropertyDescriptor(D, prop);
        if (!d || !d.get) return;
        real[prop] = d.get;
        // A Proxy keeps the getter's name and length (not how it prints: see "Looking like Chrome").
        const get = new Proxy(d.get, { apply: (target, self, args) => (playing ? value : Reflect.apply(target, self, args)) });
        Object.defineProperty(D, prop, { get, set: d.set, enumerable: d.enumerable, configurable: true });
      };
      // The getters are replaced when media with sound first plays, not while bot checks look at a new page.
      let spoofed = false;
      const markPlaying = () => {
        playing = true;
        if (spoofed) return;
        spoofed = true;
        spoof('hidden', false);
        spoof('visibilityState', 'visible');
        spoof('webkitHidden', false);
        spoof('webkitVisibilityState', 'visible');
      };
      const recompute = () => {
        playing = false;
        for (const m of mediaElements()) if (audible(m)) { markPlaying(); break; }
      };
      onPlayedElementEvent.push(recompute);
      document.addEventListener('playing', (e) => { if (isMedia(e.target) && audible(e.target)) markPlaying(); }, true);
      document.addEventListener('play', (e) => { if (isMedia(e.target) && audible(e.target)) markPlaying(); }, true);
      ['pause', 'ended', 'emptied', 'volumechange'].forEach((ev) => document.addEventListener(ev, (e) => { if (isMedia(e.target)) recompute(); }, true));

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
  onPlayedElementEvent.push((m) => {
    if (audible(m)) lastAudible = m;
    if (!mediaTimer) mediaTimer = setTimeout(reportMedia, 150);
  });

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
  hideGlobal('__BRIDGE__media', function (cmd, target) { command(String(cmd), typeof target === 'string' ? target : ''); });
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
  const hoverRoots = new WeakSet();
  const onHover = (e) => {
    if (e.pointerType !== 'mouse') return;
    // Moves within a web component never reach the document: its own root is listened to as well.
    for (const n of e.composedPath()) {
      if (n instanceof ShadowRoot && !hoverRoots.has(n)) { hoverRoots.add(n); n.addEventListener('pointerover', onHover, true); }
    }
    const a = inPath(e, 'a[href]');
    const href = a ? a.href : null;
    if (href !== lastHover) { lastHover = href; try { B.hover(href || ''); } catch (err) {} }
  };
  document.addEventListener('pointerover', onHover, true);
  document.addEventListener('pointerleave', () => {
    if (lastHover) { lastHover = null; try { B.hover(''); } catch (err) {} }
  }, true);

  // ---- Page zoom --------------------------------------------------------------------------
  // Zooming in gives the page a smaller viewport, as a browser's zoom does: the viewport meta gets
  // the page's width divided by the zoom, shown at that scale. (CSS zoom enlarges vh and vw with
  // everything else and leaves media queries alone: the bottom of an app laid out at 100vh went below
  // the screen, out of reach.) Zooming out stays with CSS zoom, as a page laid out wider than the
  // window gets double-tap zoom, which delays every tap; so does a page where the meta has no effect.
  let zoom = 1;
  let zoomSheet = null;
  const cssZoom = (z) => {
    if (!zoomSheet) {
      if (z === 1) return;
      zoomSheet = hideSheet();
      // A page can drop it after it has loaded as well, and with blocking off nothing else looks.
      new MutationObserver(adopt).observe(document, { childList: true, subtree: true });
      window.addEventListener('resize', adopt);
    }
    zoomSheet.set(z === 1 ? [] : ['html{zoom:' + z + '!important}']);
  };
  const metas = new Map(); // the page's viewport metas we changed -> { own: its content, ours: what we wrote }
  let addedMeta = null; // ours, on a page without one (removing it would change nothing: it stays, at 100% too)
  let metaZoom = false;
  let rewrites = 0;
  let rewritesSince = 0;
  let windowWidth = 0;
  const viewportFor = (content, z) => {
    // The window's own width: unlike innerWidth, the visible width times its scale doesn't depend on
    // the zoom (or a pinch). A page that isn't on screen yet has none.
    const v = window.visualViewport;
    const w = (v && v.width * v.scale) || window.outerWidth || screen.width;
    if (Math.abs(w - windowWidth) >= 1) windowWidth = Math.round(w);
    const own = {};
    for (const m of content.matchAll(/([\w-]+)\s*=\s*([^\s,;]+)/g)) own[m[1].toLowerCase()] = m[2];
    const scale = parseFloat(own['initial-scale']) || 0;
    const byScale = scale ? windowWidth / scale : 0;
    const layout = Math.max(own.width ? parseFloat(own.width) || windowWidth : byScale || Math.max(980, windowWidth), byScale);
    const width = Math.max(1, Math.floor(layout / z));
    const at = windowWidth / width;
    const out = ['width=' + width, 'initial-scale=' + at, 'minimum-scale=' + at];
    const max = parseFloat(own['maximum-scale']);
    if (max) out.push('maximum-scale=' + Math.max(at, max * at / (scale || windowWidth / layout)));
    for (const k of ['user-scalable', 'viewport-fit', 'interactive-widget']) if (own[k]) out.push(k + '=' + own[k]);
    return { content: out.join(','), width };
  };
  const write = (m, content) => { if (m.content !== content) m.content = content; }; // writing wakes the observer below
  // The viewport of a page without a meta.
  const plainViewport = () => 'width=' + Math.max(980, windowWidth);
  // A page that names no scale opened showing its whole width, even one wider than the viewport: back to
  // that, as taking our scale away doesn't move the page's.
  const restore = (m, own) => {
    write(m, own);
    if (/initial-scale\s*=/i.test(own)) return;
    const de = document.documentElement;
    const fit = windowWidth / Math.max(de.scrollWidth, de.clientWidth, 1);
    write(m, (own ? own + ',' : '') + 'initial-scale=' + Math.min(fit, 1));
    write(m, own);
  };
  const restoreMetas = () => {
    metaZoom = false;
    for (const [m, was] of metas) if (m.content === was.ours) restore(m, was.own);
    metas.clear();
    if (addedMeta) restore(addedMeta, plainViewport());
  };
  // [changed]: the zoom or the window's size did, not just the document (measuring costs a layout).
  const placeZoom = (changed) => {
    const page = Array.from(document.querySelectorAll('meta[name="viewport" i]')).filter((m) => m !== addedMeta);
    if (!metaZoom) {
      if (addedMeta && !page.length) { viewportFor('', 1); write(addedMeta, plainViewport()); } // (measures the window)
      return;
    }
    let meta = page[page.length - 1]; // the last one counts
    if (!meta) {
      if (!document.body) return; // still to come
      if (addedMeta && addedMeta.isConnected && !changed) return;
      if (!addedMeta) { addedMeta = document.createElement('meta'); addedMeta.name = 'viewport'; }
      if (!addedMeta.isConnected) (document.head || root()).appendChild(addedMeta);
      meta = addedMeta;
    } else if (meta.content !== (metas.get(meta) || {}).ours) {
      metas.set(meta, { own: meta.content }); // new, or the page wrote its own again
      if (performance.now() - rewritesSince > 1000) { rewritesSince = performance.now(); rewrites = 0; }
      rewrites++;
    } else if (!changed) return;
    const next = viewportFor(meta === addedMeta ? '' : metas.get(meta).own, zoom);
    if (meta !== addedMeta) metas.get(meta).ours = next.content;
    write(meta, next.content);
    // Not taken (very narrow widths are not), or a page that keeps putting its own back.
    const taken = !window.visualViewport || !visualViewport.width || document.fullscreenElement || matchMedia('(max-width:' + (next.width + 2) + 'px)').matches;
    if (!taken || rewrites > 30) { restoreMetas(); cssZoom(zoom); }
  };
  let zoomWatched = false;
  const watchZoom = () => {
    if (zoomWatched) return;
    zoomWatched = true;
    window.addEventListener('resize', () => placeZoom(true));
    const mo = new MutationObserver(() => placeZoom(false));
    const what = { childList: true, subtree: true, attributes: true, attributeFilter: ['content', 'name'] };
    const parsed = () => { mo.disconnect(); placeZoom(false); if (document.head) mo.observe(document.head, what); };
    if (document.readyState === 'loading') { mo.observe(document, what); document.addEventListener('DOMContentLoaded', parsed, { once: true }); } else parsed();
  };
  const setZoom = (percent) => {
    zoom = percent / 100;
    if (zoom > 1) { cssZoom(1); metaZoom = true; placeZoom(true); watchZoom(); } else { restoreMetas(); cssZoom(zoom); }
  };
  try {
    const z = B.zoom(location.href);
    if (z && z !== 100) setZoom(z);
  } catch (e) {}
  hideGlobal('__BRIDGE__setZoom', setZoom);

  // ---- Page info: theme color and best icon ---------------------------------------------
  const pageInfo = () => {
    const meta = document.querySelector('meta[name="theme-color"]:not([media]), meta[name="theme-color"]');
    let best = null, bestSize = -1;
    for (const l of document.querySelectorAll('link[rel~="icon"], link[rel="apple-touch-icon"], link[rel="apple-touch-icon-precomposed"], link[rel="shortcut icon"]')) {
      // Android can't draw an SVG: the next best icon, or the one WebView reports.
      if (!l.href || l.type === 'image/svg+xml' || /\.svg([?#]|$)/i.test(l.href)) continue;
      let size = l.rel.includes('apple-touch') ? 180 : 16;
      const s = (l.getAttribute('sizes') || '').split(/\s+/)[0];
      if (s === 'any') size = 512; else if (/^\d+x\d+$/i.test(s)) size = parseInt(s, 10);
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
