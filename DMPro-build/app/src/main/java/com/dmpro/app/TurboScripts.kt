package com.dmpro.app

/**
 * Verbatim TurboDM gate + adblock JS stack (TURBODM_GATE_AND_ADBLOCK_HANDOFF.md).
 * Injection order is load-bearing — see TabManager onPageStarted/onPageFinished.
 * Only the two Kotlin template interpolations were resolved (gate-guard CSS +
 * selector list); behavior is byte-for-byte the measured TurboDM scripts.
 */
object TurboScripts {

    /** Phase B media probe (v0.21): DOM anchors + video/source elements +
     *  fetch/XHR hooks, filtered to media extensions before crossing the bridge.
     *  No template literals, no backslashes — safe as a Kotlin raw string. */
    val MEDIA_JS = """
(function () {
  if (window.__dmMediaProbe) return;
  window.__dmMediaProbe = 1;
  var EXT = /[.](mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|m3u8|mpd)([^a-z0-9]|$)/i;
  var SEG = /[.]((ts|m4s|cmfv|cmfa))(?=$|[?#])/i;
  var JUNK = /(^|[\/_.-])(init|fragment|frag|chunk|segment|seg|part|sequence|seq|filesequence|media)(?:[-_]?[a-z]*[0-9]+)*([._-]|$)|(^|\/)[0-9]{3,}[.](ts|m4s|cmfv|cmfa)([\/?#]|$)|(^|[\/_.-])(preview|sprite|thumbnail|heatmap|_tpl_|template)([._-]|$)|([?&](range|seq|sequence|start|end|byte|part|segment)=)/i;
  var TEXT_TYPE = /json|xml|text|mpegurl|dash\+xml|javascript|ecmascript/i;
  function clean(u, base) {
    try {
      if (!u) return '';
      u = (u + '').trim().replace(/&amp;/g, '&').replace(/\\\//g, '/');
      if (!u || u.indexOf('blob:') === 0 || u.indexOf('data:') === 0 || u.indexOf('javascript:') === 0) return '';
      if (u.indexOf('//') === 0) u = 'https:' + u;
      u = new URL(u, base || location.href).href;
      return u.indexOf('http') === 0 && u.length <= 4096 ? u : '';
    } catch (e) { return ''; }
  }
  function send(u, hint, force, mime, dur) {
    try {
      u = clean(u, location.href);
      if (!u) return;
      if (JUNK.test(u)) return;
      if (!force && (!EXT.test(u) || SEG.test(u))) return;
      if (force && SEG.test(u)) return;
      var d = (typeof dur === 'number' && isFinite(dur) && dur > 0) ? Math.round(dur) : -1;
      if (window.DMProMedia.onMediaRich) {
        window.DMProMedia.onMediaRich(u, hint, force ? 1 : 0, mime || '', document.title || '', d);
      } else {
        window.DMProMedia.onMedia(u, hint, force ? 1 : 0, mime || '');
      }
    } catch (e) {}
  }
  function scanText(raw, hint) {
    try {
      if (!raw) return;
      raw = (raw + '').replace(/\\u002F/gi, '/').replace(/\\u0026/gi, '&').replace(/\\u003D/gi, '=');
      if (raw.length > 2000000) raw = raw.slice(0, 2000000);
      var values = [];
      var absolute = /https?:\/\/[^\s"'<>\\]+/gi;
      var encoded = /https?(?:%3A|:)(?:%2F|\/){2}[^\s"'<>\\]+/gi;
      var relative = /["']([^"']+\.(?:mp4|mkv|webm|avi|mov|m4v|flv|wmv|ogv|3gp|mp3|m4a|aac|flac|wav|ogg|opus|m3u8|mpd)(?:\?[^"']*)?)["']/gi;
      var keyed = /(?:file|src|source|url|play[_-]?url|video[_-]?url|stream[_-]?url|playlist|manifest|hls|dash|m3u8|mpd|download|link|embed|stream|streams|sources|tracks)["']?\s*[:=]\s*["']([^"']+)["']/gi;
      var m;
      while ((m = absolute.exec(raw))) values.push(m[0]);
      while ((m = encoded.exec(raw))) {
        try { values.push(decodeURIComponent(m[0])); } catch (e) {}
      }
      while ((m = relative.exec(raw))) values.push(m[1]);
      while ((m = keyed.exec(raw))) values.push(m[1]);
      if (raw.indexOf('#EXTM3U') >= 0) {
        var lines = raw.split(/\r?\n/);
        for (var li = 0; li < lines.length; li++) {
          var line = lines[li].trim();
          if (line && line.charAt(0) !== '#') values.push(line);
          var um = line.match(/URI="([^"]+)"/i);
          if (um) values.push(um[1]);
        }
      }
      for (var i = 0; i < values.length; i++) {
        var u = clean(values[i], location.href);
        if (u && (EXT.test(u) || /(?:m3u8|mpd|mpegurl|videoplayback|googlevideo|\/stream|\/source|\/playlist|\/manifest|\/download|\/episode|\/file)/i.test(u)) && !SEG.test(u) && !JUNK.test(u)) send(u, hint, 0, '');
      }
    } catch (e) {}
  }
  function ytScan() {
    try {
      var pr = window.ytInitialPlayerResponse;
      if (!pr || !pr.streamingData) return;
      var fs = (pr.streamingData.formats || []).concat(pr.streamingData.adaptiveFormats || []);
      var dur = parseInt((pr.videoDetails && pr.videoDetails.lengthSeconds) || '0', 10) || -1;
      for (var i = 0; i < fs.length; i++) {
        var f = fs[i];
        if (f && f.url) send(f.url, 'yt', true, '', dur);
      }
    } catch (e) {}
  }
  function scan() {
    try {
      var as = document.querySelectorAll('a[href]');
      var max = as.length > 2500 ? 2500 : as.length;
      for (var i = 0; i < max; i++) send(as[i].href, 'link');
      var media = document.querySelectorAll('video,audio,source,track');
      for (var j = 0; j < media.length; j++) {
        var dur = -1;
        try { if (isFinite(media[j].duration) && media[j].duration > 0) dur = media[j].duration; } catch (e) {}
        send(media[j].src, 'media', true, '', dur);
        send(media[j].currentSrc, 'media', true, '', dur);
        send(media[j].getAttribute('data-src'), 'media', true, '', dur);
        send(media[j].getAttribute('data-file'), 'media', true, '', dur);
      }
      var frames = document.querySelectorAll('iframe[src]');
      for (var fi = 0; fi < frames.length; fi++) send(frames[fi].src, 'frame');
      var es = performance.getEntriesByType('resource');
      for (var k = 0; k < es.length; k++) {
        var e = es[k];
        var large = e.transferSize > 250000 || e.decodedBodySize > 250000;
        if (e.initiatorType === 'video' || e.initiatorType === 'audio' ||
            e.name.indexOf('googlevideo.com') >= 0 ||
            e.name.indexOf('videoplayback') >= 0 ||
            /[.](m3u8|mpd)([?#]|$)/i.test(e.name) ||
            (large && (e.initiatorType === 'other' || e.initiatorType === 'xmlhttprequest' || e.initiatorType === 'fetch'))) {
          send(e.name, 'perf', true);
        }
      }
      try { scanText(document.documentElement.innerHTML, 'dom'); } catch (e) {}
      ytScan();
    } catch (e) {}
  }
  scan();
  setTimeout(scan, 700);
  setTimeout(scan, 1800);
  setTimeout(scan, 4000);
  setTimeout(scan, 9000);
  var scanCount = 0;
  var scanTimer = setInterval(function () {
    scan();
    scanCount += 1;
    if (scanCount > 15) clearInterval(scanTimer);
  }, 4000);
  try {
    document.addEventListener('play', function () { setTimeout(scan, 250); setTimeout(scan, 1600); }, true);
    document.addEventListener('loadedmetadata', function () { setTimeout(scan, 250); }, true);
    document.addEventListener('loadeddata', function () { setTimeout(scan, 250); }, true);
    document.addEventListener('canplay', function () { setTimeout(scan, 250); }, true);
    document.addEventListener('yt-navigate-finish', function () { setTimeout(scan, 700); }, true);
  } catch (e) {}
  try {
    var pending = 0;
    new MutationObserver(function () {
      if (pending) return;
      pending = 1;
      setTimeout(function () { pending = 0; scan(); }, 450);
    }).observe(document.documentElement, { childList: true, subtree: true });
  } catch (e) {}
  try {
    var of = window.fetch;
    if (of) {
      window.fetch = function (input) {
        var p = of.apply(this, arguments);
        try {
          var u = input && input.url ? input.url : input;
          p.then(function (r) {
            var ct = r && r.headers ? r.headers.get('content-type') || '' : '';
            if (/video|audio|mpegurl|mp2t|dash\+xml/i.test(ct)) send(r.url || u, 'fetch', true, ct);
            if (TEXT_TYPE.test(ct)) {
              r.clone().text().then(function (t) { scanText(t, 'fetch'); }).catch(function () {});
            }
          }).catch(function () {});
          send(u, 'fetch');
        } catch (e) {}
        return p;
      };
    }
  } catch (e) {}
  try {
    var ox = XMLHttpRequest.prototype.open;
    XMLHttpRequest.prototype.open = function (m, u) {
      send(u, 'xhr');
      var xhr = this;
      xhr.addEventListener('load', function () {
        try {
          var ct = xhr.getResponseHeader('content-type') || '';
          var ru = xhr.responseURL || u;
          if (/video|audio|mpegurl|mp2t|dash\+xml/i.test(ct)) send(ru, 'xhr', true, ct);
          if (TEXT_TYPE.test(ct) && typeof xhr.responseText === 'string') scanText(xhr.responseText, 'xhr');
        } catch (e) {}
      });
      return ox.apply(this, arguments);
    };
  } catch (e) {}
  try {
    var OldWS = window.WebSocket;
    if (OldWS) {
      window.WebSocket = new Proxy(OldWS, {
        construct: function (target, args) {
          var ws = Reflect.construct(target, args);
          ws.addEventListener('message', function (ev) { scanText(ev.data, 'websocket'); });
          return ws;
        }
      });
    }
  } catch (e) {}
  try {
    var OldES = window.EventSource;
    if (OldES) {
      window.EventSource = new Proxy(OldES, {
        construct: function (target, args) {
          var es2 = Reflect.construct(target, args);
          es2.addEventListener('message', function (ev) { scanText(ev.data, 'eventstream'); });
          return es2;
        }
      });
    }
  } catch (e) {}
  window.__dmMediaRescan = scan;
})();
    """.trimIndent()

    /**
     * REFINED v2.7 — YouTube clean player. The mute chip, top bar, bottom
     * bar and centre transport controls are YouTube's own; on some WebViews
     * they never fade while a video plays. This restores the normal rule:
     * while playing, all of that chrome fades away; a tap (or a pause)
     * brings it back. Controls are never removed for good - deleting the
     * centre controls would leave the video uncontrollable.
     */
    val YT_CLEAN_JS = """
        (function () {
          if (window.__dmYtClean) return;
          window.__dmYtClean = 1;
          var SEL = '.ytp-chrome-top,.ytp-chrome-bottom,.ytp-gradient-top,.ytp-gradient-bottom,.ytp-chrome-controls,.ytp-unmute,[class*="player-controls-background"],[class*="player-controls-content"]';
          var lastTouch = 0;
          function vid() { return document.querySelector('video'); }
          function els() {
            try { return document.querySelectorAll(SEL); } catch (e) { return []; }
          }
          function show() {
            var l = els();
            for (var i = 0; i < l.length; i++) {
              l[i].style.removeProperty('opacity');
              l[i].style.removeProperty('visibility');
              l[i].style.removeProperty('pointer-events');
            }
          }
          function hide() {
            var l = els();
            for (var i = 0; i < l.length; i++) {
              l[i].style.setProperty('opacity', '0', 'important');
              l[i].style.setProperty('visibility', 'hidden', 'important');
              l[i].style.setProperty('pointer-events', 'none', 'important');
            }
          }
          document.addEventListener('touchstart', function () { lastTouch = Date.now(); show(); }, true);
          document.addEventListener('click', function () { lastTouch = Date.now(); show(); }, true);
          setInterval(function () {
            try {
              var v = vid();
              if (!v) return;
              if (!v.paused && !v.ended && !v.seeking && Date.now() - lastTouch >= 3200) hide();
              else if (v.paused || v.ended) show();
            } catch (e) {}
          }, 700);
        })();
    """.trimIndent()

    /** §2 — fast clock. Speeds the site's own countdown timers; never deletes
     *  them (the countdown creates a one-time download token). Inject onPageStarted. */
    val FAST_CLOCK_JS = """
        (function() {
            if (window.__turboFastClock) return;
            window.__turboFastClock = true;
            var FACTOR = 0.05, LO = 800, HI = 30000;
            var _setTimeout = window.setTimeout, _setInterval = window.setInterval;
            function scale(ms) {
                ms = Number(ms) || 0;
                return (ms >= LO && ms <= HI) ? Math.max(1, Math.round(ms * FACTOR)) : ms;
            }
            window.setTimeout = function(fn, ms) {
                var extra = Array.prototype.slice.call(arguments, 2);
                return _setTimeout.apply(window, [fn, scale(ms)].concat(extra));
            };
            window.setInterval = function(fn, ms) {
                var extra = Array.prototype.slice.call(arguments, 2);
                return _setInterval.apply(window, [fn, scale(ms)].concat(extra));
            };
        })();
    """.trimIndent()

    /** §3 — gate guard. Un-hides gate elements the cosmetic ad sheet may have
     *  hidden, and un-masks overlays covering gate buttons. */
    val GATE_GUARD_JS = """
        (function() {
            if (window.__turboGateGuard) return;
            window.__turboGateGuard = true;

            function addCss() {
                var s = document.getElementById('__turbo_gate_guard');
                if (!s) {
                    s = document.createElement('style');
                    s.id = '__turbo_gate_guard';
                    s.textContent = '[data-gate], #download, #downloads, #dl, .download, .downloads, .countdown, #countdown, .timer, #timer, .wait, #wait, .gate, #gate, .link, #link, .links, #links, form, button, a[href*="download"], a[href*="/dl"], a[class*="download"] { display: revert !important; visibility: visible !important; height: auto !important; max-height: none !important; opacity: 1 !important; pointer-events: auto !important; }';
                    (document.head || document.documentElement).appendChild(s);
                }
            }
            addCss();

            function rescueGates() {
                var sel = '[data-gate], #download, #downloads, #dl, .download, .downloads, .countdown, #countdown, .timer, #timer, .wait, #wait, .gate, #gate, .link, #link, .links, #links, form, button, a[href*="download"], a[href*="/dl"], a[class*="download"]';
                for (var i = 0; i < sel.length; i++) {
                    try {
                        var el = document.querySelector(sel[i]);
                        if (!el) continue;
                        var cs = getComputedStyle(el);
                        if (cs.display === 'none' || cs.visibility === 'hidden' || parseFloat(cs.opacity) === 0) {
                            el.style.setProperty('display', 'revert', 'important');
                            el.style.setProperty('visibility', 'visible', 'important');
                            el.style.setProperty('opacity', '1', 'important');
                            el.style.setProperty('pointer-events', 'auto', 'important');
                        }
                    } catch (e) {}
                }
            }

            function unmaskGate() {
                try {
                    var btns = document.querySelectorAll('[data-gate] a, [data-gate] button, #download a, #download button, a[href*="download"], button[class*="download"]');
                    for (var i = 0; i < btns.length && i < 12; i++) {
                        var b = btns[i];
                        var r = b.getBoundingClientRect();
                        if (r.width < 4 || r.height < 4) continue;
                        var top = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
                        if (top && top !== b && !b.contains(top) && !top.contains(b)) {
                            if (top.style) top.style.setProperty('pointer-events', 'none', 'important');
                        }
                    }
                } catch (e) {}
            }

            var passes = 0;
            var iv = setInterval(function() {
                passes++;
                rescueGates();
                unmaskGate();
                if (passes > 40) clearInterval(iv);
            }, 250);
        })();
    """.trimIndent()

    /** §5b — Brave-style shield: anti-adblock defusing, cosmetic CSS,
     *  popunder filter, YT ad skipper, sticky-banner/overlay sweeper.
     *  v0.15: every section is independently guarded + exception-proof so one
     *  early failure can never kill the rest (that bug let ads through). */
    val SHIELD_JS = """
        (function() {
                // 1. Defuse anti-adblock walls & notification spam (early, before site scripts)
                if (!window.__turboDefuse) {
                    window.__turboDefuse = true;
                    try {
                        window.canRunAds = true;
                        window.adblock = false;
                        window.isAdBlockActive = false;
                        window.adBlockDetected = false;
                        window.fuckAdBlock = { onDetected: function(){}, onNotDetected: function(cb){ try{cb();}catch(e){} }, check: function(){} };
                        window.blockAdBlock = window.fuckAdBlock;
                        if (window.Notification) {
                            window.Notification.requestPermission = function() { return Promise.resolve('denied'); };
                        }
                        Object.defineProperty(window, 'atOptions', { set: function() {}, get: function() { return undefined; }, configurable: true });
                    } catch (e) {}
                }

                // 2. Cosmetic CSS (idempotent — safe to run again once DOM exists)
                try {
                    if (!document.getElementById('__turbo_brave_cosmetic')) {
                        var css = [
                            'ins.adsbygoogle, .adsbygoogle, [id^="div-gpt-ad"], [id^="google_ads_iframe"],',
                            '.ad-banner, .ad-container, .ad-wrapper, .ads-container, .ad-slot, .ad-overlay, .adsbox,',
                            '.popup-ad, .popunder, .sticky-ad, .floating-ad, .bottom-ad, .footer-ad, .sponsored-content,',
                            '[class*="banner-ad"], [id*="banner-ad"], [class*="ad-sticky"], [id*="ad-sticky"],',
                            '[class*="offer-bar"], [class*="offer_bar"], [class*="adbar"], [class*="ad-bar"], [class*="promo-bar"], [class*="promo_bar"],',
                            '[class*="sponsor"], [data-ad-slot], [data-ad-unit], [id*="M7"], [id*="Composite"], [class*="mgbox"],',
                            'ytm-promoted-sparkles-web-renderer, ytm-promoted-video-renderer, ytm-companion-ad-renderer,',
                            'ytm-statement-banner-renderer, ytm-mealbar-promo-renderer, ytm-ad-slot-renderer,',
                            'ytd-ad-slot-renderer, ytd-promoted-sparkles-web-renderer, ytd-in-feed-ad-layout-renderer,',
                            'ytd-banner-promo-renderer, .video-ads, .ytp-ad-module, .ytp-ad-overlay-container,',
                            '#masthead-ad, #player-ads, .ad-interrupting .ytp-ad-player-overlay,',
                            'iframe[src*="doubleclick"], iframe[src*="googlesyndication"], iframe[src*="exoclick"],',
                            'iframe[src*="trafficjunky"], iframe[src*="juicyads"], iframe[src*="adsterra"],',
                            'iframe[src*="popads"], iframe[src*="propeller"], iframe[src*="highperformanceformat"],',
                            'iframe[src*="topcreativeformat"], iframe[src*="hilltopads"], iframe[src*="monetag"],',
                            'iframe[src*="mgid"], iframe[src*="adskeeper"], iframe[src*="bidgear"],',
                            'a[href*="1xbet"], a[href*="melbet"], a[href*="parimatch"], a[href*="mostbet"],',
                            'a[href*="4rabet"], a[href*="lotus365"], a[href*="betway"], a[href*="stake.com"],',
                            'a[href*="olympus"], a[href*="scatter"], a[href*="sweetbonanza"], a[href*="pragmaticplay"],',
                            'a[href*="tiranga"], a[href*="daman"], a[href*="91club"], a[href*="bigmumbai"], a[href*="goagames"],',
                            'a[href*="highcpm"], a[href*="profitablegate"], a[href*="effectivegate"],',
                            'a[href*="popads"], a[href*="exoclick"], a[href*="adsterra"], a[href*="monetag"]',
                            '{ display: none !important; visibility: hidden !important; height: 0 !important; max-height: 0 !important; pointer-events: none !important; opacity: 0 !important; }'
                        ].join(' ');
                        var style = document.createElement('style');
                        style.id = '__turbo_brave_cosmetic';
                        style.textContent = css;
                        var head = document.head || document.documentElement;
                        if (head) head.appendChild(style);
                    }
                } catch (e) {}

                // 3. Smart Anti-Popunder Shield (ad/betting/cam popups blocked; real new-tab links allowed)
                if (!window.__turboPopOpen) {
                    window.__turboPopOpen = true;
                    try {
                        var origOpen = window.open;
                        var adOpenRe = /1xbet|melbet|parimatch|mostbet|4rabet|lotus365|betway|aviator|casino|betting|satta|olympus|scatter|sweetbonanza|plinko|crazytime|jetx|luckyjet|tiranga|daman|91club|okwin|bigmumbai|goagames|fairplay|mahadev|reddybook|skyexchange|popads|popcash|exoclick|adsterra|monetag|hilltop|clickadu|highcpm|profitablegate|effectivegate|admaven|mgid|adskeeper|alwingulla|dolohen|propu\.sh|tzegilo|glizauvo|inpagepush|onclicka|galaksion|evadav|richads|stripchat|chaturbate|bongacams|livejasmin|jerkmate|camsoda|crakrevenue|trafficjunky|juicyads|tsyndicate|magsrv|realsrv|doubleclick/i;
                        window.open = function(u) {
                            try {
                                if (!u) return null;
                                var s = String(u);
                                if (adOpenRe.test(s)) return null;
                            } catch (e) {}
                            return origOpen ? origOpen.apply(this, arguments) : null;
                        };
                    } catch (e) {}
                }

                // 4. YouTube In-Stream Ad Auto-Skipper & Muter
                if (!window.__turboYt) {
                    window.__turboYt = true;
                    try {
                        var yhost = (location.hostname || '').toLowerCase();
                        if (yhost.indexOf('youtube.com') !== -1) {
                            setInterval(function() {
                                try {
                                    var skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, button[class*="skip-button"]');
                                    if (skipBtn) { skipBtn.click(); }
                                    var player = document.querySelector('.html5-video-player, #movie_player');
                                    var vid = document.querySelector('video');
                                    if (player && player.classList.contains('ad-showing') && vid) {
                                        vid.muted = true;
                                        if (isFinite(vid.duration) && vid.duration > 0) {
                                            vid.currentTime = vid.duration - 0.05;
                                        }
                                        vid.playbackRate = 16;
                                    }
                                    document.querySelectorAll('ytm-promoted-sparkles-web-renderer, ytm-ad-slot-renderer, ytm-companion-ad-renderer').forEach(function(el) {
                                        el.remove();
                                    });
                                } catch (e) {}
                            }, 350);
                        }
                    } catch (e) {}
                }

                // 5. Aggressive cleaner: invisible click-traps, floating promo bars, ad iframes
                if (!window.__turboSweep) {
                    window.__turboSweep = true;
                    try {
                        var adHrefRe = /1xbet|melbet|parimatch|mostbet|4rabet|lotus365|betway|aviator|casino|betting|satta|olympus|scatter|sweetbonanza|pragmaticplay|plinko|crazytime|jetx|luckyjet|tiranga|daman|91club|okwin|bigmumbai|goagames|fairplay|mahadev|reddybook|skyexchange|popads|popcash|exoclick|adsterra|monetag|hilltop|clickadu|highcpm|profitablegate|effectivegate|admaven|mgid|adskeeper|alwingulla|dolohen|propu\.sh|tzegilo|glizauvo|inpagepush|onclicka|galaksion|evadav|richads|stripchat|chaturbate|bongacams|livejasmin|jerkmate|camsoda|crakrevenue|trafficjunky|juicyads|tsyndicate|magsrv|realsrv|exosrv|adxpansion|clickadilla|twinrdsrv/i;
                        function sweepThirdPartyAds() {
                            try {
                                var vw = window.innerWidth || 400;
                                var vh = window.innerHeight || 700;
                                document.querySelectorAll('div, a, aside, section').forEach(function(el) {
                                    try {
                                        if (el.querySelector('video') || el.tagName === 'BODY' || el.tagName === 'HTML') return;
                                        var st = window.getComputedStyle(el);
                                        var z = parseInt(st.zIndex || '0', 10);
                                        var op = parseFloat(st.opacity || '1');
                                        if (st.position === 'fixed' || st.position === 'absolute') {
                                            // full-screen invisible click-trap
                                            if (z >= 999 && op <= 0.08 && el.offsetWidth > vw * 0.45 && el.offsetHeight > vh * 0.35) {
                                                el.remove();
                                                return;
                                            }
                                            // floating promo bar (any z): the gambling bottom-bar class
                                            if (el.offsetHeight > 0 && el.offsetHeight <= 170 && el.offsetWidth >= vw * 0.55 && !el.querySelector('nav, input, form, video')) {
                                                var links = el.querySelectorAll('a[href]');
                                                var i;
                                                for (i = 0; i < links.length; i++) {
                                                    if (adHrefRe.test(links[i].href || '')) { el.remove(); return; }
                                                }
                                                var hasExt = false;
                                                for (i = 0; i < links.length; i++) {
                                                    var h = links[i].href || '';
                                                    if (h.indexOf('http') === 0 && h.indexOf(location.host) === -1) { hasExt = true; break; }
                                                }
                                                if (hasExt || el.querySelector('iframe')) { el.remove(); return; }
                                            }
                                        }
                                    } catch (e) {}
                                });
                                document.querySelectorAll('iframe').forEach(function(fr) {
                                    try {
                                        var src = (fr.getAttribute('src') || '').toLowerCase();
                                        var w = fr.offsetWidth || 0;
                                        var h = fr.offsetHeight || 0;
                                        if (adHrefRe.test(src) || (w > 0 && h > 0 && ((h <= 110 && w >= 250) || (w <= 336 && h <= 280 && w >= 200 && h >= 180)))) {
                                            if (src.indexOf('youtube') === -1 && src.indexOf('vimeo') === -1 && src.indexOf('player') === -1 && src.indexOf('embed') === -1) {
                                                fr.remove();
                                            }
                                        }
                                    } catch (e) {}
                                });
                                document.querySelectorAll('a[href]').forEach(function(a) {
                                    try {
                                        if (adHrefRe.test(a.href || '')) {
                                            a.remove();
                                        }
                                    } catch (e) {}
                                });
                            } catch (e) {}
                        }
                        // v3.4: never sweep on video/streaming hosts - the
                        // 900ms remover deleted player wrappers/iframes and
                        // re-flowed the page, seen as flicker on touch.
                        var sweepHost = (location.hostname || '').toLowerCase();
                        var isPlayerHost = sweepHost.indexOf('youtube') !== -1 ||
                            sweepHost.indexOf('vimeo') !== -1 ||
                            sweepHost.indexOf('dailymotion') !== -1 ||
                            sweepHost.indexOf('twitch') !== -1 ||
                            sweepHost.indexOf('google.') !== -1;
                        if (!isPlayerHost) {
                            sweepThirdPartyAds();
                            setInterval(sweepThirdPartyAds, 2500);
                        }
                    } catch (e) {}
                }
            })();
    """.trimIndent()

    /** §5c — anti-fingerprinting (cheap, optional; enabled per handoff). */
    val ANTI_FP_JS = """
        (function() {
                if (window.__turboAntiFpActive) return;
                window.__turboAntiFpActive = true;
                try {
                    Object.defineProperty(navigator, 'globalPrivacyControl', { get: function() { return true; } });
                    Object.defineProperty(navigator, 'doNotTrack', { get: function() { return '1'; } });
                    Object.defineProperty(navigator, 'hardwareConcurrency', { get: function() { return 4; } });
                    if ('deviceMemory' in navigator) {
                        Object.defineProperty(navigator, 'deviceMemory', { get: function() { return 4; } });
                    }
                    if (navigator.getBattery) {
                        navigator.getBattery = function() { return Promise.reject(new Error('Blocked by DMPro Privacy Shield')); };
                    }
                    var seed = Math.floor(Math.random() * 7) + 1;
                    var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
                    HTMLCanvasElement.prototype.toDataURL = function() {
                        try {
                            var ctx = this.getContext('2d');
                            if (ctx && this.width > 0 && this.height > 0 && this.width <= 400) {
                                var d = ctx.getImageData(0, 0, 1, 1);
                                d.data[0] = (d.data[0] + seed) % 256;
                                ctx.putImageData(d, 0, 0);
                            }
                        } catch (e) {}
                        return origToDataURL.apply(this, arguments);
                    };
                } catch (e) {}
            })();
    """.trimIndent()
}




