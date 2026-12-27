'use strict';

const STATIC_RE = /\.(js|css|png|jpe?g|gif|webp|svg|woff2?|ttf|otf|ico|json|html?|xml|txt|vtt|srt)$/i;
const SEG_RE = /\.(ts|m4s|m4a|cmfv|cmfa|aac|mp3)$/i;
const AD_HOST_RE = /(doubleclick\.net|googlesyndication\.com|googleadservices\.com|adservice\.google|cpro\.baidu\.com|pos\.baidu\.com|miaozhen\.com|admaster\.com)/i;
const MEDIA_PATH_RE = /\.(m3u8|mpd|mp4|flv|mkv|webm)$/i;
const MEDIA_HINT_RE = /(\/m3u8\/|\.m3u8|format=m3u8|type=m3u8|playlist\.m3u8|index\.m3u8|manifest\.mpd)/i;

const pages = new Map();
let binding = null;

function documentUrl(url) {
  return (url || '').split('#')[0].replace(/\/+$/, '');
}

function urlsMatch(a, b) {
  if (!a || !b) return false;
  if (a === b) return true;
  const na = documentUrl(a).replace(/^https?:\/\//i, '');
  const nb = documentUrl(b).replace(/^https?:\/\//i, '');
  return na === nb;
}

function keyForTab(tabId) {
  return typeof tabId === 'number' && tabId >= 0 ? tabId : -1;
}

function latestPage() {
  let last = null;
  for (const p of pages.values()) last = p;
  return last;
}

function newPage(details) {
  if (details.frameId !== 0) return;
  const key = keyForTab(details.tabId);
  pages.delete(key);
  pages.set(key, {url: documentUrl(details.url), port: null, epoch: null, streams: [], recent: new Map()});
}

if (browser.webNavigation && browser.webNavigation.onBeforeNavigate) {
  browser.webNavigation.onBeforeNavigate.addListener(details => {
    if (details.frameId !== 0) return;
    const key = keyForTab(details.tabId);
    const previous = pages.get(key);
    if (previous && binding && previous.epoch === binding.epoch) binding = null;
    newPage(details);
  });
}
if (browser.webNavigation && browser.webNavigation.onCommitted) {
  browser.webNavigation.onCommitted.addListener(details => {
    if (details.frameId !== 0) return;
    const key = keyForTab(details.tabId);
    const page = pages.get(key);
    const url = documentUrl(details.url);
    if (!page || !urlsMatch(page.url, url)) newPage(details);
  });
}

if (browser.tabs && browser.tabs.onRemoved) {
  browser.tabs.onRemoved.addListener(tabId => pages.delete(tabId));
}

function bind(page, force) {
  if (!binding) return;
  if (!force && !urlsMatch(page.url, binding.url)) return;
  page.epoch = binding.epoch;
  if (page.port) {
    try { page.port.postMessage({cmd: 'detect'}); } catch (_) {}
  }
  for (const stream of page.streams.splice(0)) sendToNative({...stream, epoch: page.epoch});
}
let nativePort = null;
const filteredSites = new Set();
let blockedHosts = [];

browser.webRequest.onBeforeRequest.addListener((details) => {
  if (filteredSites.size === 0 || details.type === 'main_frame') return {};
  try {
    const page = pages.get(keyForTab(details.tabId));
    const documentHost = new URL(page ? page.url : details.documentUrl || details.originUrl || '').hostname;
    if (!filteredSites.has(documentHost)) return {};
    const host = new URL(details.url).hostname;
    return {cancel: blockedHosts.some(suffix => host === suffix || host.endsWith('.' + suffix))};
  } catch (_) { return {}; }
}, {urls: ['<all_urls>']}, ['blocking']);

function dispatchToContent(msg) {
  if (!msg || !msg.cmd) return;
  if (msg.cmd === 'siteFilter') {
    if (msg.enabled && msg.site) filteredSites.add(msg.site);
    else filteredSites.delete(msg.site);
    if (Array.isArray(msg.hosts)) blockedHosts = msg.hosts;
    return;
  }
  if (msg.cmd === 'bindPage') {
    binding = {url: documentUrl(msg.url), epoch: msg.epoch};
    const all = Array.from(pages.values()).reverse();
    const matched = all.find(page => urlsMatch(page.url, binding.url));
    if (matched) bind(matched, false);
    else if (all.length === 1) bind(all[0], true);
    return;
  }
  for (const page of pages.values()) {
    if (!page.port || page.epoch === null || page.epoch !== msg.epoch) continue;
    try { page.port.postMessage(msg); } catch (_) {}
  }
}

function sendToNative(payload) {
  ensureNativePort();
  if (nativePort) {
    try { nativePort.postMessage(payload); return; } catch (_) { nativePort = null; }
  }
  browser.runtime.sendNativeMessage('tvbridgeSniffer', payload).catch(() => {});
}

function ensureNativePort() {
  if (nativePort) return;
  try {
    const p = browser.runtime.connectNative('tvbridgeSniffer');
    nativePort = p;
    p.onMessage.addListener(dispatchToContent);
    p.onDisconnect.addListener(() => {
      if (nativePort === p) nativePort = null;
    });
  } catch (_) {
    nativePort = null;
  }
}

browser.runtime.onConnect.addListener(cp => {
  if (cp.name !== 'oneContent' || !cp.sender || cp.sender.frameId !== 0) {
    try { cp.disconnect(); } catch (_) {}
    return;
  }
  const key = keyForTab(cp.sender.tab ? cp.sender.tab.id : -1);
  const url = documentUrl(cp.sender.url);
  if (!pages.has(key)) newPage({tabId: key, url, frameId: 0});
  const page = pages.get(key);
  if (!urlsMatch(page.url, url)) {
    try { cp.disconnect(); } catch (_) {}
    return;
  }
  page.port = cp;
  cp.onMessage.addListener(msg => {
    if (pages.get(key) !== page || page.port !== cp || !msg) return;
    if (page.epoch === null && binding) bind(page, urlsMatch(page.url, binding.url));
    if (page.epoch === null) return;
    if (['dom', 'playlist', 'playlistResult', 'fullscreenResult'].includes(msg.type)) {
      sendToNative({...msg, epoch: page.epoch});
    }
  });
  cp.onDisconnect.addListener(() => { if (page.port === cp) page.port = null; });
  ensureNativePort();
  bind(page, false);
});

browser.runtime.onMessage.addListener((msg, sender) => {
  if (!msg || !['dom', 'playlist', 'playlistResult', 'fullscreenResult'].includes(msg.type)) return;
  const key = keyForTab(sender && sender.tab ? sender.tab.id : -1);
  const page = pages.get(key) || latestPage();
  if (page && page.epoch !== null) {
    sendToNative({...msg, epoch: page.epoch});
  }
});

ensureNativePort();

function isMediaRequest(url, headers) {
  if (!url || (!url.startsWith('http://') && !url.startsWith('https://'))) return false;
  let u;
  try { u = new URL(url); } catch (_) { return false; }
  if (AD_HOST_RE.test(u.hostname)) return false;
  const path = u.pathname.toLowerCase();
  if (STATIC_RE.test(path) || SEG_RE.test(path)) return false;
  if (MEDIA_PATH_RE.test(path) || MEDIA_HINT_RE.test(url)) return true;
  if (Array.isArray(headers)) {
    for (const h of headers) {
      const name = (h.name || '').toLowerCase();
      const val = (h.value || '').toLowerCase();
      if (name === 'accept' && (val.includes('mpegurl') || val.includes('dash+xml'))) return true;
      if (name === 'sec-fetch-dest' && val === 'video') return true;
    }
  }
  return false;
}

browser.webRequest.onBeforeSendHeaders.addListener(
  (details) => {
    const url = details.url;
    const headers = details.requestHeaders || [];
    if (!isMediaRequest(url, headers) && !/^https?:\/\/[^?#]+\.(?:vtt|srt)(?:[?#]|$)/i.test(url)) return;
    const key = keyForTab(details.tabId);
    let page = pages.get(key) || latestPage();
    if (!page) {
      newPage({tabId: key, url: details.documentUrl || details.originUrl || '', frameId: 0});
      page = pages.get(key);
    }
    if (!page) return;
    const now = Date.now();
    const prev = page.recent.get(url) || 0;
    if (now - prev < 8000) return;
    page.recent.delete(url);
    page.recent.set(url, now);
    if (page.recent.size > 64) page.recent.delete(page.recent.keys().next().value);
    let referer = '', origin = '', ua = '';
    for (const h of headers) {
      const n = (h.name || '').toLowerCase();
      if (n === 'referer') referer = h.value || '';
      else if (n === 'origin') origin = h.value || '';
      else if (n === 'user-agent') ua = h.value || '';
    }
    const stream = {type: 'stream', url, referer, origin, ua};
    if (page.epoch === null) {
      if (page.streams.length < 16) page.streams.push(stream);
    } else sendToNative({...stream, epoch: page.epoch});
  },
  { urls: ['<all_urls>'] },
  ['requestHeaders']
);
