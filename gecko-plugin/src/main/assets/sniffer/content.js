'use strict';

let fsActive = false;
let fsVideo = null;
let fsRetry = null;
let fsPoll = null;
let fsNodes = [];
let fsStyles = [];
let fsWindows = [];
let fsLayout = null;
let fsObserver = null;
let lastDomSent = 0;

function cancelFullscreenRetry() {
  if (fsRetry !== null) clearInterval(fsRetry);
  fsRetry = null;
}

function stopStatePoll() {
  if (fsPoll !== null) clearInterval(fsPoll);
  fsPoll = null;
}

function collectVideos(doc, depth, out) {
  if (!doc || depth > 3) return;
  try {
    const list = doc.querySelectorAll('video');
    for (let i = 0; i < list.length; i++) out.push(list[i]);
    const frames = doc.querySelectorAll('iframe');
    for (let j = 0; j < frames.length; j++) {
      try { collectVideos(frames[j].contentDocument, depth + 1, out); } catch (_) {}
    }
  } catch (_) {}
}

function videoSrc(v) {
  let u = v.currentSrc || v.src || '';
  if (!u) {
    try {
      const s = v.querySelector('source[src]');
      if (s) u = s.src || '';
    } catch (_) {}
  }
  return u;
}

function pickVideo() {
  if (fsVideo && fsVideo.ownerDocument && fsVideo.ownerDocument.documentElement &&
      fsVideo.ownerDocument.documentElement.contains(fsVideo)) {
    return fsVideo;
  }
  const fe = document.fullscreenElement || document.webkitFullscreenElement;
  if (fe && fe.tagName === 'VIDEO') return fe;
  const vids = [];
  collectVideos(document, 0, vids);
  if (!vids.length) return null;
  let playing = null;
  let playingArea = -1;
  let largest = vids[0];
  let largestArea = -1;
  for (const v of vids) {
    const r = v.getBoundingClientRect ? v.getBoundingClientRect() : { width: 0, height: 0 };
    const area = (r.width || 0) * (r.height || 0);
    if (area > largestArea) { largestArea = area; largest = v; }
    if (!v.paused && !v.ended && v.readyState >= 2 && area >= playingArea) {
      playingArea = area;
      playing = v;
    }
  }
  return playing || largest;
}

function scanDom() {
  const vids = [];
  collectVideos(document, 0, vids);
  let activeUrl = '';
  let activeArea = -1;
  let hasBlob = false;
  let playingLarge = false;
  for (const v of vids) {
    const r = v.getBoundingClientRect ? v.getBoundingClientRect() : { width: 0, height: 0 };
    const area = (r.width || 0) * (r.height || 0);
    const isPlaying = !v.paused && !v.ended && v.readyState >= 2;
    if (isPlaying && (r.width >= 200 || v.videoWidth >= 320)) playingLarge = true;
    const u = videoSrc(v);
    if (/^blob:/i.test(u)) { hasBlob = true; continue; }
    if (/^https?:\/\//i.test(u) && isPlaying && area >= activeArea) {
      activeUrl = u;
      activeArea = area;
    }
  }
  const v = pickVideo();
  const dur = v && isFinite(v.duration) && v.duration > 0 ? Math.round(v.duration * 1000) : 0;
  const pos = v && isFinite(v.currentTime) && v.currentTime >= 0 ? Math.round(v.currentTime * 1000) : 0;
  return {
    type: 'dom',
    hasVideo: vids.length > 0,
    hasBlob,
    playingLarge,
    activeUrl,
    expanded: fsActive,
    paused: v ? !!v.paused : true,
    positionMs: pos,
    durationMs: dur,
    rate: v ? (v.playbackRate || 1) : 1,
    loop: v ? !!v.loop : false
  };
}

let contentPort = null;
let portRetries = 0;
let pollRequested = false;

function sendToBg(payload) {
  if (!contentPort) connectContentPort();
  try {
    if (contentPort) {
      contentPort.postMessage(payload);
      return;
    }
  } catch (_) {
    contentPort = null;
  }
  try { browser.runtime.sendMessage(payload).catch(() => {}); } catch (_) {}
}

function reportDom(force) {
  const now = Date.now();
  if (!force && now - lastDomSent < 400) return;
  lastDomSent = now;
  sendToBg(scanDom());
}

function isNativeFullscreen() {
  return !!(document.fullscreenElement || document.webkitFullscreenElement);
}

function startStatePoll() {
  stopStatePoll();
  fsPoll = setInterval(() => {
    if (!fsActive && !pollRequested && !isNativeFullscreen()) { stopStatePoll(); return; }
    reportDom(true);
  }, pollRequested ? 500 : 1000);
}

function enterWebFullscreen() {
  const v = pickVideo();
  if (!v) return false;
  if (!fsActive) {
    fsVideo = v;
    try { v.muted = false; const p = v.play(); if (p && p.catch) p.catch(() => {}); } catch (_) {}
    const nodes = [v];
    try {
      const player = v.closest && v.closest('.video-js');
      if (player) nodes.push(player);
    } catch (_) {}
    try {
      let frame = v.ownerDocument.defaultView && v.ownerDocument.defaultView.frameElement;
      while (frame) {
        nodes.push(frame);
        frame = frame.ownerDocument.defaultView && frame.ownerDocument.defaultView.frameElement;
      }
    } catch (_) {}
    if (fittedStyle) fittedStyle.disabled = true;
    fsNodes = nodes;
    fsStyles = nodes.map((n) => [n, n.getAttribute('style')]);
    nodes.forEach((n) => {
      n.style.cssText += ';position:fixed!important;max-width:none!important;max-height:none!important;z-index:2147483647!important;background:#000!important;object-fit:contain!important;transform:none!important;margin:0!important;padding:0!important;box-sizing:border-box!important;';
    });
    const windows = [];
    nodes.forEach((n) => {
      const w = n.ownerDocument && n.ownerDocument.defaultView;
      if (w && windows.indexOf(w) < 0) windows.push(w);
    });
    const layout = () => {
      nodes.forEach((n) => {
        const w = n.ownerDocument && n.ownerDocument.defaultView;
        if (!w) return;
        const q = w.visualViewport;
        const props = {
          left: (q ? q.offsetLeft : 0) + 'px',
          top: (q ? q.offsetTop : 0) + 'px',
          width: (q ? q.width : w.innerWidth) + 'px',
          height: (q ? q.height : w.innerHeight) + 'px',
          right: 'auto',
          bottom: 'auto'
        };
        Object.keys(props).forEach((k) => {
          const old = n.style.getPropertyValue(k);
          const same = old === props[k] || (/px$/.test(props[k]) && Math.abs(parseFloat(old) - parseFloat(props[k])) < 0.02);
          if (!same || n.style.getPropertyPriority(k) !== 'important') {
            n.style.setProperty(k, props[k], 'important');
          }
        });
      });
    };
    fsWindows = windows;
    fsLayout = layout;
    if (window.MutationObserver) {
      fsObserver = new MutationObserver(layout);
      nodes.forEach((n) => {
        try { fsObserver.observe(n, { attributes: true, attributeFilter: ['style'] }); } catch (_) {}
      });
    }
    windows.forEach((w) => {
      w.addEventListener('resize', layout);
      if (w.visualViewport) {
        w.visualViewport.addEventListener('resize', layout);
        w.visualViewport.addEventListener('scroll', layout);
      }
    });
    layout();
    fsActive = true;
    startStatePoll();
  }
  reportDom(true);
  return true;
}

function exitWebFullscreen() {
  cancelFullscreenRetry();
  stopStatePoll();
  if (fsObserver) {
    try { fsObserver.disconnect(); } catch (_) {}
    fsObserver = null;
  }
  if (fsLayout) {
    fsWindows.forEach((w) => {
      try {
        w.removeEventListener('resize', fsLayout);
        if (w.visualViewport) {
          w.visualViewport.removeEventListener('resize', fsLayout);
          w.visualViewport.removeEventListener('scroll', fsLayout);
        }
      } catch (_) {}
    });
    fsLayout = null;
  }
  fsStyles.forEach((pair) => {
    try {
      if (pair[1] === null) pair[0].removeAttribute('style');
      else pair[0].setAttribute('style', pair[1]);
    } catch (_) {}
  });
  fsNodes = [];
  fsStyles = [];
  fsWindows = [];
  fsActive = false;
  fsVideo = null;
  if (fittedStyle) fittedStyle.disabled = false;
  reportDom(true);
}

let fittedStyle = null;
function setFitWidth(enabled) {
  const root = document.documentElement;
  if (fittedStyle) {
    fittedStyle.remove();
    fittedStyle = null;
  }
  if (!enabled || !root) return;
  const width = root.scrollWidth;
  const visibleWidth = window.innerWidth;
  if (width <= visibleWidth || visibleWidth <= 0) return;
  fittedStyle = document.createElement('style');
  fittedStyle.textContent = 'html{transform-origin:top left!important;transform:scale(' +
    (visibleWidth / width) + ')!important}';
  (document.head || root).appendChild(fittedStyle);
  fittedStyle.disabled = fsActive;
}

function moveFocus(key) {
  const active = document.activeElement;
  if (key === 23 || key === 66) {
    if (active && active !== document.body && typeof active.click === 'function') active.click();
    return;
  }
  const items = Array.from(document.querySelectorAll('a[href],button,input,select,textarea,[tabindex]'))
    .filter(el => !el.disabled && el.tabIndex >= 0 && el.getClientRects().length);
  if (!items.length) return;
  const rect = active && active !== document.body ? active.getBoundingClientRect() : null;
  if (!rect) { items[0].focus(); return; }
  const x = (rect.left + rect.right) / 2, y = (rect.top + rect.bottom) / 2;
  let best = null, score = Infinity;
  for (const el of items) {
    if (el === active) continue;
    const r = el.getBoundingClientRect();
    const dx = (r.left + r.right) / 2 - x, dy = (r.top + r.bottom) / 2 - y;
    const along = key === 19 ? -dy : key === 20 ? dy : key === 21 ? -dx : dx;
    if (along <= 0) continue;
    const across = Math.abs(key === 19 || key === 20 ? dx : dy);
    const distance = along + 2 * across;
    if (distance < score) { score = distance; best = el; }
  }
  if (best) best.focus();
  else window.scrollBy(key === 21 ? -80 : key === 22 ? 80 : 0, key === 19 ? -80 : key === 20 ? 80 : 0);
}

function handleCmd(msg) {
  if (!msg || !msg.cmd) return;
  if (msg.cmd === 'fitWidth' || msg.cmd === 'originalScale') {
    setFitWidth(msg.cmd === 'fitWidth');
  } else if (msg.cmd === 'focusKey') {
    moveFocus(msg.key);
  } else if (msg.cmd === 'detect') {
    reportDom(true);
  } else if (msg.cmd === 'fullscreen') {
    cancelFullscreenRetry();
    const report = ok => sendToBg({type: 'fullscreenResult', id: msg.id, ok});
    if (enterWebFullscreen()) report(true);
    else {
      let tries = 0;
      fsRetry = setInterval(() => {
        const ok = enterWebFullscreen();
        if (ok || ++tries >= 15) {
          cancelFullscreenRetry();
          report(ok);
        }
      }, 400);
    }
  } else if (msg.cmd === 'exitFullscreen') {
    exitWebFullscreen();
  } else if (msg.cmd === 'pause') {
    const v = pickVideo();
    if (v) v.pause();
  } else if (msg.cmd === 'togglePlay') {
    const v = pickVideo();
    if (v) {
      if (v.paused) { const p = v.play(); if (p && p.catch) p.catch(() => {}); }
      else v.pause();
      reportDom(true);
    }
  } else if (msg.cmd === 'seekBy') {
    const v = pickVideo();
    if (v && typeof msg.deltaMs === 'number') {
      const d = v.duration;
      let t = (v.currentTime || 0) + msg.deltaMs / 1000.0;
      if (isFinite(d) && d > 0) t = Math.max(0, Math.min(d, t));
      else t = Math.max(0, t);
      try { v.currentTime = t; } catch (_) {}
      reportDom(true);
    }
  } else if (msg.cmd === 'seekTo') {
    const v = pickVideo();
    if (v && typeof msg.positionMs === 'number') {
      const d = v.duration;
      let t = msg.positionMs / 1000.0;
      if (isFinite(d) && d > 0) t = Math.max(0, Math.min(d, t));
      else t = Math.max(0, t);
      try { v.currentTime = t; } catch (_) {}
      reportDom(true);
    }
  } else if (msg.cmd === 'setSpeed') {
    const v = pickVideo();
    if (v && typeof msg.rate === 'number') {
      try { v.playbackRate = msg.rate; } catch (_) {}
      reportDom(true);
    }
  } else if (msg.cmd === 'setLoop') {
    const v = pickVideo();
    if (v && typeof msg.loop === 'boolean') {
      try { v.loop = msg.loop; } catch (_) {}
      reportDom(true);
    }
  } else if (msg.cmd === 'scanPlaylist') {
    let groups = [];
    try {
      if (window.__onePageTools && typeof window.__onePageTools.scan === 'function') {
        const raw = window.__onePageTools.scan();
        const parsed = typeof raw === 'string' ? JSON.parse(raw) : raw;
        if (parsed && Array.isArray(parsed.groups)) groups = parsed.groups;
      }
    } catch (_) {}
    sendToBg({ type: 'playlist', groups });
  } else if (msg.cmd === 'startPoll') {
    pollRequested = true;
    startStatePoll();
    reportDom(true);
  } else if (msg.cmd === 'stopPoll') {
    pollRequested = false;
    if (!fsActive && !isNativeFullscreen()) stopStatePoll();
  } else if (msg.cmd === 'activatePlaylist') {
    let ok = false;
    try {
      if (window.__onePageTools && typeof window.__onePageTools.activate === 'function') {
        ok = !!window.__onePageTools.activate(msg.id, msg.label || '');
      }
    } catch (_) {}
    sendToBg({ type: 'playlistResult', ok });
  }
}

function connectContentPort() {
  if (contentPort) return;
  try {
    const cp = browser.runtime.connect({ name: 'oneContent' });
    contentPort = cp;
    portRetries = 0;
    cp.onMessage.addListener(handleCmd);
    cp.onDisconnect.addListener(() => {
      if (contentPort === cp) {
        contentPort = null;
        if (portRetries < 5) {
          portRetries++;
          setTimeout(connectContentPort, 800 * portRetries);
        }
      }
    });
  } catch (_) {
    contentPort = null;
  }
}
connectContentPort();

['fullscreenchange', 'webkitfullscreenchange'].forEach((ev) => {
  document.addEventListener(ev, () => {
    if (isNativeFullscreen()) {
      startStatePoll();
      reportDom(true);
    } else if (!fsActive && !pollRequested) {
      stopStatePoll();
    }
  }, true);
});

browser.runtime.onMessage.addListener((msg) => {
  handleCmd(msg);
  return Promise.resolve({ ok: true });
});

['play', 'loadeddata', 'playing'].forEach((ev) => {
  document.addEventListener(ev, (e) => {
    if (e && e.target && e.target.tagName === 'VIDEO') {
      reportDom(false);
    }
  }, true);
});
