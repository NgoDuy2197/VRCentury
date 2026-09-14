/* Shared helpers for the in-headset UI. Everything here is clicked by the gaze cursor. */

var VRX = (function () {

  // Resolved on every call, not once at load: the native bridge is attached by
  // the host and latching "missing" at parse time would disable the whole UI.
  function call(name) {
    var args = Array.prototype.slice.call(arguments, 1);
    var bridge = (typeof VR !== 'undefined') ? VR : null;
    if (!bridge || typeof bridge[name] !== 'function') {
      console.log('bridge missing: ' + name, args);
      return null;
    }
    try { return bridge[name].apply(bridge, args); }
    catch (e) { console.log('bridge error ' + name + ': ' + e); return null; }
  }

  function $(sel, root) { return (root || document).querySelector(sel); }
  function $$(sel, root) { return Array.prototype.slice.call((root || document).querySelectorAll(sel)); }

  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }

  /* ---- fitting a page onto its panel ------------------------------------
     A WebView's CSS viewport is its pixel size divided by the phone's pixel
     ratio: the 1280x900 texture the control board is drawn into is a 427x300
     viewport on a 3x screen. The pages used to declare "width=1280,
     initial-scale=1", so the browser laid out 1280 px of page and showed the
     left third of it - every screenshot of the headset was a page cut off
     mid-button, with the rest unreachable because the pages also declare
     overflow:hidden.

     So: pages declare width=device-width (layout viewport == visible viewport,
     nothing can be cut off by the browser) and call fit() with the logical
     width they are drawn for. Everything goes into one canvas of exactly that
     width, scaled by however much the real viewport differs. The canvas height
     follows the panel's real aspect ratio, so the page always covers the panel
     exactly - no letterbox, no overhang, and nothing that needs scrolling. */

  var LOGICAL_W = 900;
  var fitWrap = null, fitBase = LOGICAL_W, fitZoom = 1;
  var canvasW = LOGICAL_W, canvasH = LOGICAL_W;

  function applyFit() {
    if (!fitWrap) return;
    var w = Math.round(fitBase * fitZoom);
    var s = window.innerWidth / w;
    if (!isFinite(s) || s <= 0) return;
    // Floored and a pixel short, not rounded: half a pixel of overhang is
    // still a document that can be scrolled, and a page that can be scrolled
    // can be left showing blank space.
    var h = Math.max(80, Math.floor(window.innerHeight / s) - 1);
    canvasW = w; canvasH = h;
    fitWrap.style.width = w + 'px';
    fitWrap.style.height = h + 'px';
    fitWrap.style.transform = 'scale(' + s + ')';
    var root = document.documentElement.style;
    root.setProperty('--cw', w + 'px');
    root.setProperty('--ch', h + 'px');

    /* Last line of defence: if the content still does not fit - a label that
       wrapped to three lines, a list longer than expected - zoom the whole page
       out a step and measure again instead of clipping it. Bounded, so a page
       that can never fit ends up small rather than looping. */
    if (fitZoom < 1.8) {
      var over = Math.max(fitWrap.scrollWidth / w, fitWrap.scrollHeight / h);
      if (over > 1.015) {
        fitZoom = Math.min(1.8, fitZoom * Math.min(1.25, over));
        applyFit();
      }
    }
  }

  function refit() { fitZoom = 1; applyFit(); }

  function fit(logicalWidth) {
    fitBase = logicalWidth || LOGICAL_W;
    if (!fitWrap) {
      fitWrap = el('div');
      fitWrap.id = 'vrfit';
      // Everything but the <script> tags: a script element is moved with its
      // "already started" flag set so it would not run twice, but leaving the
      // running script where it is costs nothing and needs no such argument.
      Array.prototype.slice.call(document.body.childNodes).forEach(function (n) {
        if (n.nodeType === 1 && n.tagName === 'SCRIPT') return;
        fitWrap.appendChild(n);
      });
      document.body.appendChild(fitWrap);
      window.addEventListener('resize', refit);
      // Pages grow and shrink as albums, tab lists and histories load, so the
      // measurement repeats instead of being taken once at startup.
      setInterval(refit, 1200);
      window.__vrFitted = true;
    }
    refit();
  }

  /* Canvas size in logical px. Anything that used window.innerWidth/Height for
     layout maths has to ask here instead: those report the unscaled viewport,
     which is a different unit from the one the page is laid out in. */
  function vw() { return canvasW; }
  function vh() { return canvasH; }

  /* ---- virtual keyboard -------------------------------------------------
     Typing with a gaze cursor is slow, so while the keyboard is open we
     temporarily shorten the dwell time and restore it on close. */
  var kbTarget = null, savedDwell = null, shift = false;

  var ROWS = [
    '1234567890'.split(''),
    'qwertyuiop'.split(''),
    'asdfghjkl'.split(''),
    'zxcvbnm.-'.split('')
  ];

  function buildKeyboard(container, onEnter) {
    container.innerHTML = '';
    ROWS.forEach(function (row) {
      var r = el('div', 'kbrow');
      row.forEach(function (ch) {
        var b = el('button', 'key', ch);
        b.addEventListener('click', function () { insert(shift ? ch.toUpperCase() : ch); });
        r.appendChild(b);
      });
      container.appendChild(r);
    });

    var r2 = el('div', 'kbrow');
    var caps = el('button', 'key wide', 'Shift');
    caps.addEventListener('click', function () {
      shift = !shift;
      caps.classList.toggle('act', shift);
      redrawCase(container);
    });
    var space = el('button', 'key xwide', 'Space');
    space.addEventListener('click', function () { insert(' '); });
    var slash = el('button', 'key', '/');
    slash.addEventListener('click', function () { insert('/'); });
    var dot = el('button', 'key', '.');
    dot.addEventListener('click', function () { insert('.'); });
    var back = el('button', 'key wide', 'Xóa');
    back.addEventListener('click', backspace);
    var close = el('button', 'key wide', 'Đóng');
    close.addEventListener('click', function () { closeKeyboard(container); });
    var go = el('button', 'key wide act', 'Go');
    go.addEventListener('click', function () { if (onEnter) onEnter(kbTarget ? kbTarget.value : ''); });

    [caps, slash, space, dot, back, close, go].forEach(function (b) { r2.appendChild(b); });
    container.appendChild(r2);
  }

  function redrawCase(container) {
    $$('.key', container).forEach(function (b) {
      var t = b.textContent;
      if (t.length === 1 && /[a-zA-Z]/.test(t)) b.textContent = shift ? t.toUpperCase() : t.toLowerCase();
    });
  }

  function insert(ch) {
    if (!kbTarget) return;
    var s = kbTarget.selectionStart;
    if (s === null || s === undefined) s = kbTarget.value.length;
    kbTarget.value = kbTarget.value.slice(0, s) + ch + kbTarget.value.slice(kbTarget.selectionEnd || s);
    try { kbTarget.setSelectionRange(s + ch.length, s + ch.length); } catch (e) {}
  }

  function backspace() {
    if (!kbTarget) return;
    var s = kbTarget.selectionStart;
    if (s === null || s === undefined) s = kbTarget.value.length;
    if (s <= 0) return;
    kbTarget.value = kbTarget.value.slice(0, s - 1) + kbTarget.value.slice(kbTarget.selectionEnd || s);
    try { kbTarget.setSelectionRange(s - 1, s - 1); } catch (e) {}
  }

  function openKeyboard(input, container) {
    if (!container) return;
    kbTarget = input;
    container.classList.add('on');
    if (savedDwell === null) {
      savedDwell = call('getSetting', 'dwell') || '2000';
      call('setSetting', 'dwell', '450');
    }
  }

  function closeKeyboard(container) {
    if (container) container.classList.remove('on');
    kbTarget = null;
    if (savedDwell !== null) {
      call('setSetting', 'dwell', savedDwell);
      savedDwell = null;
    }
  }

  /**
   * Wires every text field on the page to the on-screen keyboard.
   *
   * The gaze cursor arrives as a touch event, and a touch on an input inside an
   * off-screen WebView raises no system keyboard at all - so the field has to
   * open ours. All three events are hooked because which one survives depends on
   * whether the page handled the touch itself first.
   */
  function bindInputs(container, onGo) {
    buildKeyboard(container, onGo);
    $$('input[type=text], input[type=number]').forEach(function (inp) {
      ['click', 'focus', 'touchend'].forEach(function (ev) {
        inp.addEventListener(ev, function () { openKeyboard(inp, container); });
      });
    });
  }

  /* ---- list picker -------------------------------------------------------
     One button showing the current choice; looking at it opens a short list.
     Beats a strip of twenty buttons: the strip either overflows the panel or
     shrinks every label down to an unreadable stub. */

  function closeAllPickers(except) {
    $$('.sel.open').forEach(function (s) { if (s !== except) s.classList.remove('open'); });
  }

  /**
   * opts: {label, items:[{id, name, color}], value, cols, onPick(id)}
   *
   * Returns a handle with setValue(id), so a caller can repaint in place rather
   * than rebuilding its container - rebuilding is what used to throw the page
   * back to the top after every choice.
   */
  function makeSelect(parent, opts) {
    var wrap = el('div', 'sel');
    var lab = el('div', 'sel-lab', opts.label || '');
    var btn = el('button', 'sel-btn');
    var cur = el('span', 'cur', '');
    var car = el('span', 'car', '▾');
    btn.appendChild(cur);
    btn.appendChild(car);
    var pop = el('div', 'sel-pop');

    var items = opts.items || [];
    // Long lists go wide rather than tall: a popup taller than the panel is a
    // popup whose last entries cannot be reached.
    var cols = opts.cols || (items.length > 14 ? 3 : (items.length > 6 ? 2 : 1));
    pop.style.gridTemplateColumns = 'repeat(' + cols + ', minmax(150px, 1fr))';

    var value = opts.value;
    var optButtons = [];

    function paint() {
      var found = null;
      items.forEach(function (it) { if (String(it.id) === String(value)) found = it; });
      cur.textContent = found ? found.name : (items.length ? items[0].name : '-');
      optButtons.forEach(function (b, i) {
        b.classList.toggle('on', String(items[i].id) === String(value));
      });
    }

    items.forEach(function (it) {
      var b = el('button', 'opt', it.name);
      if (it.color) b.style.borderLeft = '10px solid ' + it.color;
      b.addEventListener('click', function () {
        value = it.id;
        wrap.classList.remove('open');
        paint();
        if (opts.onPick) opts.onPick(it.id);
      });
      pop.appendChild(b);
      optButtons.push(b);
    });

    btn.addEventListener('click', function () {
      var open = wrap.classList.contains('open');
      closeAllPickers(wrap);
      if (open) { wrap.classList.remove('open'); return; }
      // Flip the list above the button when there is no room below: a list that
      // runs off the bottom of the panel cannot be looked at, let alone clicked.
      var r = btn.getBoundingClientRect();
      var rows = Math.ceil(items.length / cols);
      var need = rows * 50 + 16;
      wrap.classList.toggle('up', r.bottom + need > vh() - 4);
      wrap.classList.add('open');
    });

    wrap.appendChild(lab);
    wrap.appendChild(btn);
    wrap.appendChild(pop);
    parent.appendChild(wrap);
    paint();
    return {
      root: wrap,
      setValue: function (v) { value = v; paint(); },
      value: function () { return value; }
    };
  }

  /* ---- settings stepper -------------------------------------------------- */

  function makeSlider(parent, opts) {
    // opts: {key, label, min, max, step, fmt, def, onChange}
    var wrap = el('div', 'step');
    var lab = el('div', 'lab', opts.label);
    var ctl = el('div', 'ctl');
    var minus = el('button', null, '−');
    var val = el('div', 'val');
    var plus = el('button', null, '+');

    var raw = parseFloat(call('getSetting', opts.key));
    if (isNaN(raw)) raw = opts.def !== undefined ? opts.def : opts.min;

    function show() {
      val.textContent = opts.fmt ? opts.fmt(raw) : String(Math.round(raw * 100) / 100);
    }
    function apply(delta) {
      raw = Math.min(opts.max, Math.max(opts.min, raw + delta));
      raw = Math.round(raw * 1000) / 1000;
      call('setSetting', opts.key, String(raw));
      show();
      if (opts.onChange) opts.onChange(raw);
    }
    minus.addEventListener('click', function () { apply(-opts.step); });
    plus.addEventListener('click', function () { apply(opts.step); });

    show();
    ctl.appendChild(minus); ctl.appendChild(val); ctl.appendChild(plus);
    wrap.appendChild(lab); wrap.appendChild(ctl);
    parent.appendChild(wrap);
    return { root: wrap, refresh: show };
  }

  /**
   * Icon over a caption. Long Vietnamese labels do not fit one grid cell on a
   * single line, and clipping them to an ellipsis loses the word that mattered.
   */
  function iconButton(parent, icon, label, fn, cls) {
    var b = el('button', 'stack' + (cls ? ' ' + cls : ''));
    b.appendChild(el('span', 'bi', icon));
    b.appendChild(el('span', 'bl', label));
    if (fn) b.addEventListener('click', fn);
    parent.appendChild(b);
    return b;
  }

  /** Replaces the caption of an icon button built by {@link iconButton}. */
  function setLabel(b, label) {
    var l = b.querySelector('.bl');
    if (l) l.textContent = label;
  }

  /**
   * A switch row: the label on the left, its state as a pill on the right.
   * One line of text that says "... : TAT" gets cut at the panel edge exactly
   * where the answer is, so the state is a separate element that cannot be.
   */
  function makeSwitch(parent, label, read, write) {
    var b = el('button', 'tgl');
    var text = el('span', 'tl', label);
    var pill = el('span', 'sw', '');
    b.appendChild(text);
    b.appendChild(pill);

    function render() {
      var on = read() === true;
      pill.textContent = on ? 'BẬT' : 'TẮT';
      b.className = on ? 'tgl on' : 'tgl';
    }
    b.addEventListener('click', function () { write(read() !== true); render(); });
    render();
    parent.appendChild(b);
    b.refresh = render;
    return b;
  }

  /** A button that flips a boolean setting and repaints only itself. */
  function makeToggle(parent, key, label) {
    return makeSwitch(parent, label,
        function () { return String(call('getSetting', key)) === 'true'; },
        function (on) { call('setSetting', key, on ? 'true' : 'false'); });
  }

  /** Same, for the mirror/flip flags, which live behind flag/toggleFlag. */
  function makeFlagToggle(parent, key, label) {
    return makeSwitch(parent, label,
        function () { return call('flag', key) === true; },
        function () { call('toggleFlag', key); });
  }

  /* ---- browsing history --------------------------------------------------
     One line per page, "url \t title". The title half is optional: a page is
     recorded the moment the window arrives at it and names itself a callback
     later, and entries left over from when only TYPED addresses were kept have
     no tab at all. Both readers of the history parse it through here so they
     cannot disagree about the format. */

  /** An address with the part nobody reads taken off the front. */
  function bareUrl(url) {
    return String(url || '').replace(/^https?:\/\//, '').replace(/^www\./, '');
  }

  /** Shortened in the MIDDLE: the end of an address is the part that identifies it. */
  function shortMid(s, max) {
    s = String(s || '');
    if (s.length <= max) return s;
    return s.slice(0, Math.max(6, max - 13)) + '…' + s.slice(-12);
  }

  function historyList(limit) {
    var out = [];
    String(call('history') || '').split('\n').forEach(function (line) {
      var s = line.trim();
      if (!s || (limit && out.length >= limit)) return;
      var i = s.indexOf('\t');
      var url = (i < 0 ? s : s.slice(0, i)).trim();
      if (!url) return;
      var title = i < 0 ? '' : s.slice(i + 1).trim();
      out.push({url: url, title: title, addr: bareUrl(url)});
    });
    return out;
  }

  /**
   * One history entry as a button: its title over its address, or just the
   * address for a page that never told us its name.
   */
  function historyButton(parent, entry, onPick) {
    var b = el('button', 'hist');
    if (entry.title) {
      b.appendChild(el('span', 'ht', shortMid(entry.title, 40)));
      b.appendChild(el('span', 'hu', shortMid(entry.addr, 38)));
    } else {
      b.appendChild(el('span', 'ht', shortMid(entry.addr, 42)));
    }
    b.title = entry.url;
    b.addEventListener('click', function () { onPick(entry.url); });
    parent.appendChild(b);
    return b;
  }

  /* ---- theme -------------------------------------------------------------
     The palette lives in Java so the buttons and the VR space around them can
     never drift apart; here we just paint it onto the CSS variables. */

  var themeCache = null;

  function themes() {
    // Never cache an empty answer: if the bridge is not ready on the first call
    // a cached [] would be truthy and the theme would stay unapplied forever.
    if (themeCache && themeCache.length) return themeCache;
    var list;
    try { list = JSON.parse(call('themes') || '[]'); }
    catch (e) { list = []; }
    if (list.length) themeCache = list;
    return list;
  }

  function applyTheme() {
    var id = call('theme') || 'paper';
    var list = themes();
    var t = null;
    for (var i = 0; i < list.length; i++) if (list[i].id === id) t = list[i];
    if (!t) t = list[0];
    if (!t) return;
    var s = document.documentElement.style;
    s.setProperty('--bg', t.bg);
    s.setProperty('--panel', t.panel);
    s.setProperty('--panel2', t.panel2);
    s.setProperty('--line', t.line);
    s.setProperty('--text', t.text);
    s.setProperty('--dim', t.dim);
    s.setProperty('--accent', t.accent);
    s.setProperty('--accent2', t.accent2);
    s.setProperty('--danger', t.danger);

    // Button fills are the accent blended into the panel colour, so a theme
    // only has to declare its accents and every state colour follows.
    s.setProperty('--primaryBg', mix(t.accent, t.panel2, 0.28));
    s.setProperty('--goodBg', mix(t.accent2, t.panel2, 0.24));
    s.setProperty('--dangerBg', mix(t.danger, t.panel2, 0.26));
  }

  function hex2rgb(h) {
    h = String(h || '').replace('#', '');
    if (h.length !== 6) return [0, 0, 0];
    return [parseInt(h.slice(0, 2), 16), parseInt(h.slice(2, 4), 16), parseInt(h.slice(4, 6), 16)];
  }

  /** amount = how much of colour a to blend into b. */
  function mix(a, b, amount) {
    var ca = hex2rgb(a), cb = hex2rgb(b), out = '#';
    for (var i = 0; i < 3; i++) {
      var v = Math.round(ca[i] * amount + cb[i] * (1 - amount));
      out += ('0' + Math.max(0, Math.min(255, v)).toString(16)).slice(-2);
    }
    return out;
  }

  function setTheme(id) {
    call('setTheme', id);
    applyTheme();
  }

  return {
    call: call, $: $, $$: $$, el: el,
    fit: fit, refit: refit, vw: vw, vh: vh,
    themes: themes, applyTheme: applyTheme, setTheme: setTheme,
    historyList: historyList, historyButton: historyButton,
    bareUrl: bareUrl, shortMid: shortMid,
    buildKeyboard: buildKeyboard,
    bindInputs: bindInputs,
    openKeyboard: openKeyboard,
    closeKeyboard: closeKeyboard,
    closeAllPickers: closeAllPickers,
    makeSelect: makeSelect,
    iconButton: iconButton,
    setLabel: setLabel,
    makeSlider: makeSlider,
    makeToggle: makeToggle,
    makeFlagToggle: makeFlagToggle,
    makeSwitch: makeSwitch
  };
})();
