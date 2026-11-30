// Runs in every top-level page. Receives commands from the app over a native port,
// reads the page and acts on it. Never reads or fills password fields.
"use strict";
(() => {
  let els = [];
  const isTop = window === window.top;
  // Frames: skip tiny ones (trackers, ad pixels), and sandboxed / opaque-origin or non-web frames
  // (connecting from those crashed the engine on MDN's sandboxed examples).
  if (!isTop) {
    if (window.innerWidth < 60 || window.innerHeight < 30) return;
    if (!/^https?:$/.test(location.protocol)) return;
    try { if (window.origin === "null" || self.origin === "null") return; } catch (_) { return; }
  }
  const port = browser.runtime.connectNative("browser");

  const INTERACTIVE = 'a[href],button,input:not([type=hidden]),select,textarea,summary,' +
    '[role=button],[role=link],[role=checkbox],[role=radio],[role=tab],[role=menuitem],' +
    '[role=menuitemcheckbox],[role=option],[role=switch],[role=combobox],[role=textbox],' +
    '[role=treeitem],[onclick],[contenteditable=""],[contenteditable=true],[tabindex]:not([tabindex="-1"])';

  function collect(root, out) {
    root.querySelectorAll(INTERACTIVE).forEach(e => out.push(e));
    root.querySelectorAll('*').forEach(e => { if (e.shadowRoot) collect(e.shadowRoot, out); });
    return out;
  }

  function visible(e) {
    const r = e.getBoundingClientRect();
    if (r.width < 2 || r.height < 2) return false;
    const s = getComputedStyle(e);
    return s.visibility !== "hidden" && s.display !== "none" && parseFloat(s.opacity || "1") > 0.05;
  }

  const clean = t => (t || "").replace(/\s+/g, " ").trim();
  const cut = (t, n) => t.length > n ? t.slice(0, n) + "…" : t;

  function label(e) {
    const aria = e.getAttribute("aria-label");
    let lbl = "";
    if (e.labels && e.labels.length) lbl = clean(e.labels[0].innerText);
    const txt = clean(e.innerText || e.textContent);
    return cut(clean(aria || lbl || txt || e.getAttribute("placeholder") || e.getAttribute("title") ||
      e.getAttribute("alt") || e.getAttribute("name") || (e.tagName === "A" ? e.getAttribute("href") : "") || ""), 80);
  }

  function describe(e, i) {
    const tag = e.tagName.toLowerCase();
    const role = e.getAttribute("role");
    let kind = role || tag;
    let extra = "";
    if (tag === "input") {
      const type = (e.type || "text").toLowerCase();
      kind = "input:" + type;
      if (type === "password") extra = " [password - user types it]";
      else if (type === "checkbox" || type === "radio") extra = e.checked ? " [checked]" : " [unchecked]";
      else if (e.value) extra = ' value="' + cut(e.value, 60) + '"';
    } else if (tag === "textarea" && e.value) extra = ' value="' + cut(e.value, 60) + '"';
    else if (tag === "select") {
      const o = e.options[e.selectedIndex];
      extra = ' selected="' + cut(clean(o ? o.text : ""), 40) + '" options=' +
        cut(Array.from(e.options).map(x => clean(x.text)).join("|"), 200);
    }
    if (e.getAttribute("aria-checked")) extra += " [aria-checked=" + e.getAttribute("aria-checked") + "]";
    if (e.getAttribute("aria-expanded")) extra += " [expanded=" + e.getAttribute("aria-expanded") + "]";
    if (e.disabled || e.getAttribute("aria-disabled") === "true") extra += " [disabled]";
    const r = e.getBoundingClientRect();
    const off = (r.bottom < 0 || r.top > innerHeight) ? " (offscreen)" : "";
    return "[" + i + "] " + kind + ' "' + label(e) + '"' + extra + off;
  }

  function read(maxText) {
    els = collect(document, []).filter(visible);
    const seen = new Set();
    els = els.filter(e => { if (seen.has(e)) return false; seen.add(e); return true; });
    const lines = els.map(describe);
    const text = clean(document.body ? document.body.innerText : "");
    return {
      url: location.href, title: document.title,
      scroll: { y: Math.round(scrollY), height: document.documentElement.scrollHeight, viewport: innerHeight },
      elements: lines.join("\n"),
      fileInputs: allFileInputs(document, []).length,
      text: cut(text, maxText || 6000)
    };
  }

  function el(i) {
    const e = els[i];
    if (!e || !e.isConnected) throw new Error("element " + i + " not found - run read again");
    return e;
  }

  const sleep = ms => new Promise(r => setTimeout(r, ms));

  async function locate(i) {
    const e = el(i);
    e.scrollIntoView({ block: "center", inline: "center" });
    await sleep(250);
    const r = e.getBoundingClientRect();
    const vv = window.visualViewport;
    const scale = vv ? vv.scale : 1, ox = vv ? vv.offsetLeft : 0, oy = vv ? vv.offsetTop : 0;
    const dpr = window.devicePixelRatio || 1;
    return {
      x: (r.left + r.width / 2 - ox) * scale * dpr,
      y: (r.top + r.height / 2 - oy) * scale * dpr,
      cssX: r.left + r.width / 2, cssY: r.top + r.height / 2,
      label: label(e), tag: e.tagName.toLowerCase(), type: (e.type || "").toLowerCase()
    };
  }

  function jsClick(i) {
    const e = el(i);
    e.scrollIntoView({ block: "center" });
    const opts = { bubbles: true, cancelable: true, view: window };
    ["pointerdown", "mousedown", "pointerup", "mouseup"].forEach(t =>
      e.dispatchEvent(t.startsWith("pointer") ? new PointerEvent(t, opts) : new MouseEvent(t, opts)));
    e.click();
    return { clicked: label(e) };
  }

  function setValue(e, value) {
    const proto = e instanceof HTMLTextAreaElement ? HTMLTextAreaElement.prototype :
      e instanceof HTMLSelectElement ? HTMLSelectElement.prototype : HTMLInputElement.prototype;
    const d = Object.getOwnPropertyDescriptor(proto, "value");
    if (d && d.set) d.set.call(e, value); else e.value = value;
    e.dispatchEvent(new Event("input", { bubbles: true }));
    e.dispatchEvent(new Event("change", { bubbles: true }));
  }

  function type(i, text, append) {
    const e = el(i);
    if ((e.type || "").toLowerCase() === "password")
      throw new Error("password field - the user types passwords on the phone");
    e.scrollIntoView({ block: "center" });
    e.focus();
    if (e.isContentEditable) {
      if (!append) document.execCommand("selectAll", false, null);
      document.execCommand("insertText", false, text);
    } else {
      setValue(e, append ? (e.value || "") + text : text);
    }
    return { typed: text.length, into: label(e) };
  }

  function select(i, option) {
    const e = el(i);
    if (e.tagName !== "SELECT") throw new Error("element " + i + " is not a <select> - click it instead");
    const want = clean(option).toLowerCase();
    const o = Array.from(e.options).find(x => clean(x.text).toLowerCase() === want || x.value === option) ||
      Array.from(e.options).find(x => clean(x.text).toLowerCase().includes(want));
    if (!o) throw new Error("option not found: " + option);
    setValue(e, o.value);
    return { selected: clean(o.text) };
  }

  function allFileInputs(root, out) {
    root.querySelectorAll('input[type=file]').forEach(e => out.push(e));
    root.querySelectorAll('*').forEach(e => { if (e.shadowRoot) allFileInputs(e.shadowRoot, out); });
    return out;
  }

  function findFileInput(i) {
    if (i === undefined || i === null) return allFileInputs(document, [])[0];
    const e = el(i);
    if (e.matches('input[type=file]')) return e;
    return e.querySelector('input[type=file]') ||
      (e.closest('form') || e.parentElement || document).querySelector('input[type=file]') ||
      allFileInputs(document, [])[0];
  }

  // Puts a file into an <input type=file> directly (no picker), like a drag-and-drop would.
  function setFile(m) {
    const input = findFileInput(m.index);
    if (!input) throw new Error("no file input found on the page");
    const bin = atob(m.data);
    const bytes = new Uint8Array(bin.length);
    for (let k = 0; k < bin.length; k++) bytes[k] = bin.charCodeAt(k);
    const file = new File([bytes], m.name, { type: m.mime || "application/octet-stream" });
    const dt = new DataTransfer();
    dt.items.add(file);
    input.files = dt.files;
    if (!input.files || input.files.length === 0) throw new Error("the page did not accept the file");
    input.dispatchEvent(new Event("input", { bubbles: true }));
    input.dispatchEvent(new Event("change", { bubbles: true }));
    return { set: m.name, size: bytes.length, accept: input.accept || "" };
  }

  function frameRects() {
    const vv = window.visualViewport;
    return {
      scale: vv ? vv.scale : 1, ox: vv ? vv.offsetLeft : 0, oy: vv ? vv.offsetTop : 0,
      dpr: window.devicePixelRatio || 1,
      frames: [...document.querySelectorAll("iframe, frame")].map(f => {
        const r = f.getBoundingClientRect();
        return { src: f.src || "", name: f.name || "", left: r.left + f.clientLeft, top: r.top + f.clientTop,
          w: f.clientWidth, h: f.clientHeight };
      }).filter(f => f.w > 0 && f.h > 0)
    };
  }

  function scroll(dir, i) {
    const amount = Math.round(innerHeight * 0.8) * (dir === "up" ? -1 : 1);
    if (i !== undefined && i !== null) el(i).scrollBy(0, amount);
    else if (dir === "top") scrollTo(0, 0);
    else if (dir === "bottom") scrollTo(0, document.documentElement.scrollHeight);
    else scrollBy(0, amount);
    return { y: Math.round(scrollY), height: document.documentElement.scrollHeight };
  }

  function find(q) {
    const want = clean(q).toLowerCase();
    read();
    const hits = [];
    els.forEach((e, i) => { if (label(e).toLowerCase().includes(want)) hits.push(describe(e, i)); });
    return { matches: hits.join("\n") || "(no interactive element matches)" };
  }

  // ---- Hide ads (only when the owner asks: menu "הסתר פרסומות בדף") ----
  // Ad networks: always ads, whatever they contain.
  const AD_STRONG = [
    "ins.adsbygoogle", "[id^='div-gpt-ad']", "[id^='google_ads']", "[id^='gpt-']", "[data-google-query-id]",
    "iframe[src*='doubleclick.net']", "iframe[src*='googlesyndication']", "iframe[id^='google_ads_iframe']",
    "iframe[src*='amazon-adsystem']", "iframe[src*='criteo']", "iframe[src*='teads']", "iframe[src*='adnxs']",
    "[id*='taboola' i]", "[class*='taboola' i]", "[class*='trc_related_container']", "[class*='trc_rbox']",
    "[id*='outbrain' i]", "[class*='outbrain' i]", "[data-widget-id][class*='ob-']", "a[href*='trc.taboola.com']",
    "a[href*='paid.outbrain.com']", "[id^='browsi_']", "[class*='teads' i]"
  ];
  // Names that usually mean an ad: skipped when the element holds a lot of text (an article that has "ad" in a class).
  const AD_WEAK = [
    "[class~='ad']", "[class~='ads']", "[class~='advert']", "[class~='advertisement']", "[class~='banner-ad']",
    "[class*='ad-container' i]", "[class*='ad-slot' i]", "[class*='adslot' i]", "[class*='adunit' i]",
    "[class*='adBox']", "[class*='AdBox']", "[class*='-ad-wrap']", "[id^='ad-']", "[id^='ad_']", "[id^='ads-']",
    "[id^='ads_']", "[id='ads']", "[aria-label='advertisement' i]", "[aria-label='פרסומת']", "[data-ad]", "[data-ad-slot]",
    "[data-testid*='ad-slot' i]", "[id*='dfp' i]", "[class*='dfp' i]", "[id*='commercial' i]", "[class*='commercial' i]",
    "[class*='sponsored' i]", "[id*='sponsored' i]"
  ];
  const AD_LABEL = /^(פרסומת|פרסום|ממומן|advertisement|ad|ads|sponsored|תוכן שיווקי|תוכן ממומן)$/i;
  let adsHidden = 0, adsObserver = null;
  // Parts of the page that are never ads: the site header, menus, headings, comments.
  const NOT_AD = "header, nav, h1, [role=banner], [role=navigation], [class*=header i], [class*=talkback i], [class*=comment i], [id*=talkback i], [id*=comment i]";
  function adContainer(e) {
    // Hide the empty box around the ad too (the space the site keeps for it): no text and no pictures besides the ad.
    let top = e;
    for (let p = e.parentElement; p && p !== document.body && p !== document.documentElement; p = p.parentElement) {
      if (p.matches(NOT_AD)) break;
      const t = (p.innerText || "").trim();
      if (t && !AD_LABEL.test(t)) break;
      if (p.getBoundingClientRect().height > innerHeight * 0.9) break;
      // A picture or video next to the ad (a logo, an article photo) means the box holds real content.
      if ([...p.querySelectorAll("img, svg, video, canvas, picture")].some(m => !top.contains(m))) break;
      top = p;
    }
    return top;
  }
  const NOT_AD_INSIDE = "header, nav, h1, [role=banner], [role=navigation]";
  function hideAdsNow() {
    let n = 0;
    const run = (sels, strong) => {
      for (const sel of sels) {
        let list;
        try { list = document.querySelectorAll(sel); } catch (_) { continue; }
        for (const e of list) {
          if (e.dataset.vplusAd || e === document.body || e.closest("[data-vplus-ad]")) continue;
          if (/^(STYLE|SCRIPT|LINK|META|NOSCRIPT)$/.test(e.tagName)) continue;
          if (e.matches(NOT_AD) || e.querySelector(NOT_AD_INSIDE)) continue;
          if (!strong) {
            // Skip big content blocks that merely have "ad" in a class name (articles, page wrappers).
            const t = (e.innerText || "").trim();
            if (e.tagName !== "IFRAME" && e.tagName !== "INS" && t.length > 400) continue;
          }
          // A link to an ad network: hide its card, not just the link.
          const target = e.tagName === "A" ? (e.closest("[class*='videoCube'], [class*='ob-dynamic-rec'], li, article") || e) : e;
          const box = adContainer(target);
          box.dataset.vplusAd = "1";
          box.style.setProperty("display", "none", "important");
          n++;
        }
      }
    };
    run(AD_STRONG, true);
    run(AD_WEAK, false);
    adsHidden += n;
    return n;
  }
  // Ads before and inside videos play in the site's own player (YouTube, ynet's Flowplayer with Google IMA, video.js,
  // JW Player): mute them, jump to their end and press "Skip", so the real video starts.
  const AD_VIDEO = "flowplayer-ad-ui video, .fp-ad-ui video, .ad-showing video, .ad-interrupting video, .vjs-ad-playing video, " +
    ".jw-flag-ads video, [class*='ima-ad' i] video, [id*='ima-ad' i] video, [class*='ad-container' i] video, [class*='adContainer'] video";
  const AD_SKIP = ".ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, .ytm-skip-ad-button, [id^='skip-button'] button, " +
    ".fp-ad-skip, .videoAdUiSkipButton, .vjs-ad-skip, .jw-skip, [class*='skip-ad' i], [class*='ad-skip' i]";
  let videoAdTimer = null;
  function skipVideoAds() {
    if (videoAdTimer) return;
    videoAdTimer = setInterval(() => {
      for (const v of document.querySelectorAll(AD_VIDEO)) {
        if (v.classList.contains("fp-engine")) continue; // Flowplayer's own video (the real content)
        v.muted = true;
        if (isFinite(v.duration) && v.duration > 0 && v.currentTime < v.duration - 0.3) {
          try { v.currentTime = v.duration - 0.1; } catch (_) {}
        }
      }
      for (const b of document.querySelectorAll(AD_SKIP)) {
        try { b.click(); } catch (_) {}
      }
    }, 400);
  }

  function hideAds() {
    skipVideoAds();
    const n = hideAdsNow();
    // Ads keep loading while scrolling: keep hiding new ones on this page.
    if (!adsObserver) {
      let queued = false;
      adsObserver = new MutationObserver(() => {
        if (queued) return;
        queued = true;
        setTimeout(() => { queued = false; hideAdsNow(); }, 500);
      });
      adsObserver.observe(document.documentElement, { childList: true, subtree: true });
    }
    return { hidden: n, total: adsHidden };
  }
  function showAds() {
    if (videoAdTimer) { clearInterval(videoAdTimer); videoAdTimer = null; }
    if (adsObserver) { adsObserver.disconnect(); adsObserver = null; }
    const list = document.querySelectorAll("[data-vplus-ad]");
    for (const e of list) { e.style.removeProperty("display"); delete e.dataset.vplusAd; }
    adsHidden = 0;
    return { shown: list.length };
  }

  async function handle(m) {
    switch (m.op) {
      case "read": return read(m.maxText);
      case "locate": return await locate(m.index);
      case "jsclick": return jsClick(m.index);
      case "type": return type(m.index, String(m.text || ""), !!m.append);
      case "select": return select(m.index, String(m.option || ""));
      case "scroll": return scroll(m.dir || "down", m.index);
      case "find": return find(String(m.query || ""));
      case "setfile": return setFile(m);
      case "frames": return frameRects();
      case "size": return { w: window.innerWidth, h: window.innerHeight, href: location.href };
      case "viewport": return { scale: window.visualViewport ? window.visualViewport.scale : 1, width: innerWidth };
      case "focus": el(m.index).focus(); return { focused: label(el(m.index)) };
      case "js": {
        const r = await (0, eval)(m.code);
        return { value: r === undefined ? null : JSON.parse(JSON.stringify(r)) };
      }
      case "hideads": return hideAds();
      case "showads": return showAds();
      case "ping": return { url: location.href };
      default: throw new Error("unknown op " + m.op);
    }
  }

  // Facebook's sticky "open the app" banner: hide it (the owner browses Facebook here, not in the app).
  // The text size changes the CSS pixel size (devicePixelRatio) and so the page width. Some sites (Facebook)
  // keep their old width when that happens: tell the page it was resized, a few times while the engine settles.
  if (isTop) {
    const watchDpr = () => {
      const mq = window.matchMedia("(resolution: " + window.devicePixelRatio + "dppx)");
      mq.addEventListener("change", () => {
        [50, 400, 1200].forEach(t => setTimeout(() => window.dispatchEvent(new Event("resize")), t));
        watchDpr();
      }, { once: true });
    };
    watchDpr();
  }

  if (isTop && /(^|\.)facebook\.com$/.test(location.hostname)) {
    let queued = false;
    const hideUpsell = () => {
      if (queued) return;
      queued = true;
      requestAnimationFrame(() => {
        queued = false;
        // The banner is a fixed bar at the bottom with a button "פתיחת האפליקציה" / "Open app" (no link).
        const re = /^(פתיחת האפליקציה|Open app|Open the app|Use (the )?Facebook app|Open Facebook app)$/i;
        document.querySelectorAll('button, a, div[role=button], span').forEach(e => {
          if (!re.test((e.textContent || "").trim()) && !/\/mobile\/android\/upsell/.test(e.getAttribute("href") || "")) return;
          for (let box = e, k = 0; k < 8 && box; k++, box = box.parentElement) {
            const pos = getComputedStyle(box).position;
            if (pos === "fixed" || pos === "sticky") { box.style.setProperty("display", "none", "important"); break; }
          }
        });
      });
    };
    hideUpsell();
    new MutationObserver(hideUpsell).observe(document.documentElement, { childList: true, subtree: true });
  }

  // claude.ai/code in the Claude panel: the suggested reply is only a grey hint (the box stays empty, so the
  // send arrow is hidden on the phone web page). Show a button that puts the suggestion in the box and sends it.
  if (isTop && /(^|\.)claude\.ai$/.test(location.hostname)) {
    // With a larger text size the panel is narrower than the site's 320px minimum: let it fit the width.
    const fit = document.createElement("style");
    fit.id = "vplus-fit";
    fit.textContent = ".tiles-shell{min-width:0 !important}html,body{min-width:0 !important;overflow-x:hidden !important}";
    (document.head || document.documentElement).appendChild(fit);
    let box = null, preview = null;
    let queuedS = false;
    const insertSuggestion = (send) => {
      const g = document.querySelector("[data-prompt-suggestion-ghost]");
      const ed = document.querySelector('[data-testid="code-prompt-input"]');
      const t = g ? (g.textContent || "").trim() : "";
      if (!t || !ed) return;
      ed.focus();
      document.execCommand("insertText", false, t);
      if (send) setTimeout(() => {
        const sendBtn = [...document.querySelectorAll('button[aria-label="Send"]')].find(b => !b.disabled);
        if (sendBtn) sendBtn.click();
      }, 150);
    };
    const mkBtn = (label, bg, send) => {
      const b = document.createElement("button");
      b.type = "button";
      b.textContent = label;
      b.setAttribute("style", "background:" + bg + ";color:#fff;border:0;border-radius:16px;padding:6px 14px;" +
        "font:600 14px sans-serif;white-space:nowrap;box-shadow:0 2px 6px rgba(0,0,0,.35);margin-inline-start:6px");
      b.addEventListener("click", ev => { ev.preventDefault(); ev.stopPropagation(); insertSuggestion(send); });
      return b;
    };
    const update = () => {
      if (queuedS) return;
      queuedS = true;
      requestAnimationFrame(() => {
        queuedS = false;
        const ghost = document.querySelector("[data-prompt-suggestion-ghost]");
        const editor = document.querySelector('[data-testid="code-prompt-input"]');
        const text = ghost ? (ghost.textContent || "").trim() : "";
        const empty = editor && editor.getAttribute("data-doc-empty") === "true";
        const card = editor && editor.closest('[data-cds-part="composer-card"]');
        if (!text || !empty || !card) { if (box) box.style.display = "none"; return; }
        if (!box || !box.isConnected) {
          box = document.createElement("div");
          box.setAttribute("style", "position:fixed;z-index:2147483647;display:flex;flex-direction:column;align-items:flex-end;gap:6px");
          preview = document.createElement("div");
          preview.setAttribute("style", "background:#2b2b2b;color:#eee;border:1px solid #E8743B;border-radius:12px;" +
            "padding:8px 10px;font:14px/1.4 sans-serif;max-height:6.5em;overflow-y:auto;white-space:pre-wrap;direction:auto");
          const row = document.createElement("div");
          row.setAttribute("style", "display:flex");
          row.appendChild(mkBtn("✎ ערוך", "#555", false));
          row.appendChild(mkBtn("שלח ↑", "#E8743B", true));
          box.appendChild(preview);
          box.appendChild(row);
          document.body.appendChild(box);
        }
        // Long suggestions are cut off by the site: show the whole text above the buttons.
        const cut = ghost.scrollWidth > ghost.clientWidth + 2 || text.length > 40;
        preview.textContent = text;
        preview.style.display = cut ? "block" : "none";
        const r = card.getBoundingClientRect();
        const w = Math.min(window.innerWidth - 12, 420);
        box.style.display = "flex";
        box.style.width = w + "px";
        box.style.left = Math.max(6, Math.min(r.right, window.innerWidth) - w - 6) + "px";
        box.style.top = Math.max(4, r.top - box.offsetHeight - 6) + "px";
      });
    };
    update();
    window.addEventListener("resize", update);
    window.addEventListener("scroll", update, true);
    new MutationObserver(update).observe(document.documentElement,
      { childList: true, subtree: true, characterData: true, attributes: true, attributeFilter: ["data-doc-empty"] });
  }

  port.onMessage.addListener(async m => {
    try {
      port.postMessage({ id: m.id, ok: true, result: await handle(m) });
    } catch (e) {
      port.postMessage({ id: m.id, ok: false, error: String((e && e.message) || e) });
    }
  });
  port.postMessage({ hello: location.href });
})();
