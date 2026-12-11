import { createHash, createHmac, timingSafeEqual } from 'node:crypto';
import { mkdirSync } from 'node:fs';
import { createServer } from 'node:http';
import { resolve } from 'node:path';
import { isIP } from 'node:net';
import { DatabaseSync } from 'node:sqlite';

const { INGEST_TOKEN, RATE_KEY, ADMIN_USER, ADMIN_PASSWORD } = process.env;
if ((INGEST_TOKEN?.length ?? 0) < 32 || (RATE_KEY?.length ?? 0) < 32 ||
    !ADMIN_USER || ADMIN_USER.includes(':') || (ADMIN_PASSWORD?.length ?? 0) < 10) {
    throw new Error('Set INGEST_TOKEN, RATE_KEY, ADMIN_USER and ADMIN_PASSWORD before starting.');
}

const labels = new Map(Object.entries({
    crash: '未捕获异常',
    'desktop.default_home': '已设为系统桌面',
    'desktop.guard': '兼容接管已连接',
    'desktop.pending': '桌面守护待连接',
    'desktop.guard_unbound': '桌面守护等待后仍未绑定',
    'desktop.accessibility_incomplete': '无障碍授权未完成',
    'desktop.background_permission_incomplete': '后台弹窗授权未完成',
    'desktop.home_role_incomplete': '默认桌面设置未完成',
    'desktop.usage_access_incomplete': '使用情况授权未完成',
    'desktop.handover_error': '桌面交接失败',
    'desktop.restore_incomplete': '桌面还原未完成',
    'cast.playback_error': '投屏播放错误',
    'browser.webview_load_error': 'WebView 主页面加载失败',
    'browser.webview_tls_error': 'WebView 证书失败',
    'browser.webview_http_error': 'WebView HTTP 错误',
    'browser.webview_renderer_exit': 'WebView 网页进程退出',
    'browser.gecko_recovery_failed': 'Gecko 网页进程恢复失败',
    'browser.playback_error': '浏览器视频播放失败',
    'live.playback_error': '直播线路全部失败',
    'weather.fetch_error': '天气拉取失败',
    'boot.launch_retry': '开机启动项拉起失败，进入重试',
    'boot.launch_failed': '开机启动项重试后仍未打开',
}));
const coded = new Set(['cast.playback_error', 'live.playback_error', 'browser.playback_error', 'browser.webview_load_error', 'browser.webview_tls_error', 'browser.webview_http_error']);
const routine = new Set(['desktop.default_home', 'desktop.guard', 'desktop.pending', 'desktop.accessibility_incomplete',
    'desktop.background_permission_incomplete', 'desktop.home_role_incomplete', 'desktop.usage_access_incomplete', 'boot.launch_retry']);
const diagnosticFields = /^(?:[A-Za-z][A-Za-z0-9_]*=[A-Za-z0-9_-]+)(?: [A-Za-z][A-Za-z0-9_]*=[A-Za-z0-9_-]+)*$/u;
const maxBytes = 24576;
const retention = 10 * 86400;
const maxEvents = 100000;
const dir = resolve(process.env.DATA_DIR || 'data');
mkdirSync(dir, { recursive: true, mode: 0o700 });
const db = new DatabaseSync(resolve(dir, 'events.sqlite'));
db.exec(`PRAGMA busy_timeout = 3000; PRAGMA journal_mode = WAL;
CREATE TABLE IF NOT EXISTS events (
    id TEXT PRIMARY KEY, received INTEGER NOT NULL, kind TEXT NOT NULL,
    manufacturer TEXT NOT NULL, model TEXT NOT NULL, api INTEGER NOT NULL,
    version TEXT NOT NULL, build INTEGER NOT NULL, variant TEXT NOT NULL, details TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS events_received ON events(received);
CREATE TABLE IF NOT EXISTS rate (
    minute INTEGER NOT NULL, bucket TEXT NOT NULL, hits INTEGER NOT NULL, PRIMARY KEY (minute, bucket)
);
CREATE TABLE IF NOT EXISTS maintenance (day INTEGER PRIMARY KEY);`);
const insertRate = db.prepare('INSERT OR IGNORE INTO rate VALUES (?, ?, 0)');
const incrementRate = db.prepare('UPDATE rate SET hits = hits + 1 WHERE minute = ? AND bucket = ? AND hits < ?');
const save = db.prepare('INSERT OR IGNORE INTO events VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)');
const pruneRate = db.prepare('DELETE FROM rate WHERE minute < ?');
const startMaintenance = db.prepare('INSERT OR IGNORE INTO maintenance VALUES (?)');
const pruneEvents = db.prepare('DELETE FROM events WHERE received < ?');
const pruneOverflow = db.prepare('DELETE FROM events WHERE rowid IN (SELECT rowid FROM events ORDER BY received DESC, rowid DESC LIMIT -1 OFFSET ?)');
const pruneMaintenance = db.prepare('DELETE FROM maintenance WHERE day < ?');
const noiseFilter = "kind NOT IN (" + [...routine].map(kind => "'" + kind + "'").join(",") + ")";
const recent = db.prepare(`SELECT * FROM events WHERE received >= ? AND ${noiseFilter} ORDER BY received DESC LIMIT ? OFFSET ?`);
const models = db.prepare(`SELECT manufacturer, model, api, COUNT(*) AS total, SUM(kind = 'crash') AS crashes
    FROM events WHERE received >= ? AND ${noiseFilter} GROUP BY manufacturer, model, api ORDER BY total DESC LIMIT ? OFFSET ?`);
const totalEvents = db.prepare(`SELECT COUNT(*) AS n FROM events WHERE received >= ? AND ${noiseFilter}`);
const crashEvents = db.prepare("SELECT COUNT(*) AS n FROM events WHERE received >= ? AND kind = 'crash'");
const modelCount = db.prepare(`SELECT COUNT(*) AS n FROM (SELECT 1 FROM events WHERE received >= ? AND ${noiseFilter} GROUP BY manufacturer, model, api)`);

const hash = value => createHash('sha256').update(value).digest();
const ingestHash = hash(INGEST_TOKEN);
const adminHash = hash(`${ADMIN_USER}:${ADMIN_PASSWORD}`);
const validText = (value, max) => typeof value === 'string' &&
    Buffer.byteLength(value) <= max && !/[\x00-\x1f\x7f]/u.test(value);
const validInt = (value, min, max) => Number.isSafeInteger(value) && value >= min && value <= max;

function validate(event) {
    if (!event || typeof event.id !== 'string' || event.id.length !== 36 ||
        !/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/u.test(event.id) || !labels.has(event.type) ||
        !validText(event.manufacturer, 256) || !validText(event.model, 384) ||
        !validText(event.version, 128) || !['kitkat', 'modern-armv7', 'standard'].includes(event.variant) ||
        !validInt(event.api, 19, 200) || !validInt(event.build, 1, 2147483647)) return null;
    const causes = event.causes ?? [];
    const code = event.code ?? null;
    const detail = event.detail ?? null;
    if (!Array.isArray(causes) || causes.length > 3 || ((event.type === 'crash') !== (causes.length > 0)) ||
        (code !== null && (!coded.has(event.type) || !validInt(code, -10000, 10000))) ||
        (detail !== null && !validText(detail, 1024))) return null;
    for (const cause of causes) {
        if (!cause || !validText(cause.type, 640) || (cause.message != null && !validText(cause.message, 1024)) ||
            !Array.isArray(cause.frames) ||
            cause.frames.length > 24 || !cause.frames.every(frame => validText(frame, 880))) return null;
    }
    const occurred = validInt(event.occurred, 1_577_836_800, Math.floor(Date.now() / 1000) + 300) ? event.occurred : null;
    return {
        causes: causes.map(({ type, frames }) => ({ type, frames })),
        code, detail: detail && diagnosticFields.test(detail) ? detail : null, occurred,
        revision: typeof event.revision === 'string' && /^[a-f0-9]{40}$/u.test(event.revision) ? event.revision : null,
    };
}

function clientIp(request) {
    const ip = request.headers['x-real-ip'];
    return process.env.TRUST_PROXY === '1' && typeof ip === 'string' && isIP(ip)
        ? ip : request.socket.remoteAddress ?? 'unknown';
}

function store(event, details, ip) {
    const now = Math.floor(Date.now() / 1000);
    const minute = Math.floor(now / 60);
    const day = Math.floor(now / 86400);
    const bucket = createHmac('sha256', RATE_KEY).update(`${minute}/${ip}`).digest('hex');
    db.exec('BEGIN IMMEDIATE');
    try {
        for (const [key, limit] of [[bucket, 40], ['all', 600]]) {
            insertRate.run(minute, key);
            if (incrementRate.run(minute, key, limit).changes !== 1) {
                db.exec('ROLLBACK');
                return false;
            }
        }
        save.run(event.id, now, event.type, event.manufacturer, event.model, event.api,
            event.version, event.build, event.variant, JSON.stringify(details));
        pruneRate.run(minute - 1);
        if (startMaintenance.run(day).changes === 1) {
            pruneEvents.run(now - retention);
            pruneOverflow.run(maxEvents);
            pruneMaintenance.run(day);
        }
        db.exec('COMMIT');
        return true;
    } catch (error) {
        db.exec('ROLLBACK');
        throw error;
    }
}

function reply(response, status, headers = {}) {
    response.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', ...headers });
    response.end(status === 204 ? undefined : JSON.stringify({ status }));
}

function readReport(request, response) {
    if (request.method !== 'POST') return reply(response, 405, { Allow: 'POST' });
    const token = request.headers['x-one-token'];
    if (typeof token !== 'string' || !timingSafeEqual(hash(token), ingestHash)) {
        return reply(response, 401, { Connection: 'close' });
    }
    if (Number(request.headers['content-length']) > maxBytes) {
        response.once('finish', () => request.destroy());
        return reply(response, 413, { Connection: 'close' });
    }
    const chunks = [];
    let size = 0;
    request.on('data', chunk => {
        size += chunk.length;
        if (size > maxBytes) {
            chunks.length = 0;
            if (!response.headersSent) {
                response.once('finish', () => request.destroy());
                reply(response, 413, { Connection: 'close' });
            }
        } else chunks.push(chunk);
    });
    request.on('error', () => response.destroy());
    request.on('end', () => {
        if (response.headersSent) return;
        let event;
        try {
            event = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        } catch {
            return reply(response, 400);
        }
        const details = validate(event);
        if (!details) return reply(response, 400);
        if (routine.has(event.type)) return reply(response, 204);
        try {
            if (!store(event, details, clientIp(request))) return reply(response, 429, { 'Retry-After': '60' });
            reply(response, 204);
        } catch (error) {
            console.error('OneTV diagnostics insert failed', error.code ?? error.name);
            reply(response, 503);
        }
    });
}

const escape = value => String(value).replace(/[&<>"']/gu, character =>
    ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[character]);
const date = new Intl.DateTimeFormat('zh-CN', {
    timeZone: 'Asia/Shanghai', month: 'numeric', day: 'numeric', hour: '2-digit', minute: '2-digit',
});

function renderDashboard(query) {
    const since = Math.floor(Date.now() / 1000) - retention;
    const now = Math.floor(Date.now() / 1000);
    const total = totalEvents.get(since).n;
    const crashes = crashEvents.get(since).n;
    const modelTotal = modelCount.get(since).n;
    const day = totalEvents.get(now - 86400).n;
    const parsePage = value => {
        const n = parseInt(value ?? '', 10);
        return Number.isSafeInteger(n) && n > 0 ? n : 1;
    };
    const eventsPages = Math.max(1, Math.ceil(total / 20));
    const eventsPage = Math.min(parsePage(query.get('ep')), eventsPages);
    const modelPages = Math.max(1, Math.ceil(modelTotal / 10));
    const modelsPage = Math.min(parsePage(query.get('mp')), modelPages);
    const pager = (kind, page, pages) => {
        const params = p => kind === 'ep' ? `ep=${p}&mp=${modelsPage}` : `ep=${eventsPage}&mp=${p}`;
        const prev = page > 1 ? `<a href="/?${params(page - 1)}">上一页</a>` : '<span class="off">上一页</span>';
        const next = page < pages ? `<a href="/?${params(page + 1)}">下一页</a>` : '<span class="off">下一页</span>';
        return `<div class="pager">${prev}<span>第 ${page} 页 / 共 ${pages} 页</span>${next}</div>`;
    };
    const modelRows = models.all(since, 10, (modelsPage - 1) * 10).map(row => `<tr><td>${escape(`${row.manufacturer} ${row.model}`)}</td>
        <td class="num">${row.api}</td><td class="num">${row.total}</td><td class="num">${row.crashes}</td></tr>`).join('');
    const entries = recent.all(since, 20, (eventsPage - 1) * 20).map(row => {
        const { causes = [], code, detail, occurred, revision } = JSON.parse(row.details);
        const stack = causes.map(cause => `<pre>${escape([cause.type, ...cause.frames].join('\n'))}</pre>`).join('');
        return `<details><summary><span class="${row.kind === 'crash' ? 'badge crash' : 'badge'}">${escape(labels.get(row.kind) ?? row.kind)}</span> ${escape(row.model)} ·
          <small>${date.format(row.received * 1000)}</small></summary><p class="meta">${escape(row.manufacturer)} · API ${row.api} ·
          One ${escape(row.version)} (${row.build}) · ${escape(row.variant)}${revision ? ` · ${escape(revision.slice(0, 12))}` : ''}</p>
          ${occurred ? `<p>发生时间 ${date.format(occurred * 1000)}</p>` : ''}
          ${code != null ? `<p>组件错误码 ${escape(code)}</p>` : ''}${detail && diagnosticFields.test(detail) ? `<p>详情：${escape(detail)}</p>` : ''}${stack}</details>`;
    }).join('');
    return `<!doctype html><html lang="zh-CN"><meta charset="utf-8">
    <meta name="viewport" content="width=device-width,initial-scale=1"><title>OneTV 诊断</title>
    <style>
    :root{color-scheme:dark}
    body{margin:0;background:radial-gradient(1100px 520px at 85% -10%,#1d2a45 0%,transparent 60%),linear-gradient(#0e1218,#121820);color:#e8ecf1;font:15px/1.6 system-ui,-apple-system,"Segoe UI",sans-serif;min-height:100vh}
    main{max-width:1060px;margin:auto;padding:20px 14px 28px}
    header{margin:4px 0 14px}h1{font-size:22px;margin:0;letter-spacing:.5px}
    .sub{color:#93a1b3;margin:4px 0 0}
    .stats{display:grid;grid-template-columns:repeat(4,1fr);gap:10px;margin:0 0 14px}
    @media(max-width:720px){.stats{grid-template-columns:repeat(2,1fr)}}
    .stat{background:rgba(255,255,255,.045);border:1px solid rgba(255,255,255,.09);border-radius:14px;padding:12px 14px}
    .stat b{display:block;font-size:26px;line-height:1.15;font-weight:650}
    .stat span{color:#93a1b3;font-size:13px}
    .stat .bad{color:#ff8a8a}
    section{background:rgba(255,255,255,.04);border:1px solid rgba(255,255,255,.09);border-radius:14px;padding:14px 16px;margin:14px 0}
    h2{font-size:17px;margin:2px 0 10px}
    table{width:100%;border-collapse:collapse;text-align:left;table-layout:fixed}
    th,td{padding:8px 10px;border-bottom:1px solid rgba(255,255,255,.08);overflow-wrap:break-word}
    th{color:#93a1b3;font-size:13px;font-weight:600}
    th.num,td.num{text-align:right;width:64px}td.num{font-variant-numeric:tabular-nums}
    tbody tr:hover{background:rgba(255,255,255,.03)}
    .badge{display:inline-block;padding:2px 10px;border-radius:999px;font-size:12.5px;background:rgba(91,140,255,.16);color:#9db9ff;border:1px solid rgba(91,140,255,.35)}
    .badge.crash{background:rgba(255,107,107,.14);color:#ff9d9d;border-color:rgba(255,107,107,.4)}
    details{padding:10px 0;border-top:1px solid rgba(255,255,255,.08)}
    details:first-of-type{border-top:0}
    summary{cursor:pointer;list-style:none;display:flex;gap:10px;align-items:baseline;flex-wrap:wrap}
    summary::-webkit-details-marker{display:none}
    summary small{color:#93a1b3;margin-left:auto}
    pre{padding:10px 12px;background:#0b0e13;border:1px solid rgba(255,255,255,.07);border-radius:10px;overflow:auto;font-size:13px;line-height:1.5}
    p.meta{color:#93a1b3}
    .msg{padding:8px 12px;background:rgba(255,197,66,.09);border:1px solid rgba(255,197,66,.28);border-radius:10px;font-size:13.5px;color:#ffd9a0;overflow-wrap:break-word}
    .pager{display:flex;gap:14px;align-items:center;justify-content:flex-end;margin-top:10px;font-size:13.5px;color:#93a1b3}
    .pager a{color:#9db9ff;text-decoration:none}
    .pager a:hover{text-decoration:underline}
    .pager .off{color:#5b6a7d}
    </style><main><header><h1>OneTV 诊断</h1><p class="sub">日志保留 10 天 · 到期自动清理</p></header>
    <div class="stats">
    <div class="stat"><b>${total}</b><span>近 10 天事件</span></div>
    <div class="stat"><b class="${crashes ? 'bad' : ''}">${crashes}</b><span>崩溃</span></div>
    <div class="stat"><b>${modelTotal}</b><span>涉及机型</span></div>
    <div class="stat"><b>${day}</b><span>近 24 小时事件</span></div>
    </div><section><h2>近 10 天机型分布（共 ${modelTotal} 个）</h2>
    ${modelRows ? `<table><thead><tr><th>机型</th><th class="num">系统 API</th><th class="num">事件</th><th class="num">崩溃</th></tr></thead>
      <tbody>${modelRows}</tbody></table>` : '<p>暂无诊断事件</p>'}
    ${modelPages > 1 ? pager('mp', modelsPage, modelPages) : ''}
    </section><section><h2>最近事件（共 ${total} 条）</h2>${entries || '<p>暂无诊断事件</p>'}
    ${eventsPages > 1 ? pager('ep', eventsPage, eventsPages) : ''}</section>
    </main></html>`;
}

const adminFailures = new Map();
let adminMinute = 0;

const server = createServer({ headersTimeout: 8000, requestTimeout: 12000 }, (request, response) => {
    response.setHeader('Cache-Control', 'no-store');
    response.setHeader('X-Content-Type-Options', 'nosniff');
    const path = request.url?.split('?', 1)[0];
    if (path === '/report.php' || path === '/report') return readReport(request, response);
    if (path !== '/') return reply(response, 404);
    if (request.method !== 'GET') return reply(response, 405, { Allow: 'GET' });
    const auth = request.headers.authorization ?? '';
    const basic = /^Basic ([a-z0-9+/]+=*)$/iu.exec(auth);
    if (!basic || !timingSafeEqual(hash(Buffer.from(basic[1], 'base64')), adminHash)) {
        const minute = Math.floor(Date.now() / 60000);
        if (minute !== adminMinute) {
            adminMinute = minute;
            adminFailures.clear();
        }
        const ip = clientIp(request);
        const hits = adminFailures.get(ip) ?? 0;
        if (hits >= 20 || (hits === 0 && adminFailures.size >= 4096)) {
            return reply(response, 429, { 'Retry-After': '60' });
        }
        adminFailures.set(ip, hits + 1);
        return reply(response, 401, { 'WWW-Authenticate': 'Basic realm="OneTV Diagnostics", charset="UTF-8"' });
    }
    try {
        const query = new URL(request.url ?? '/', 'http://127.0.0.1').searchParams;
        const page = renderDashboard(query);
        response.writeHead(200, {
            'Content-Type': 'text/html; charset=utf-8',
            'Content-Security-Policy': "default-src 'none'; style-src 'unsafe-inline'; base-uri 'none'; frame-ancestors 'none'",
        });
        response.end(page);
    } catch (error) {
        console.error('OneTV diagnostics dashboard failed', error.code ?? error.name);
        reply(response, 503);
    }
});


function shutdown() {
    server.close(() => {
        db.exec('PRAGMA wal_checkpoint(TRUNCATE)');
        db.close();
    });
    server.closeIdleConnections();
}
process.once('SIGTERM', shutdown);
process.once('SIGINT', shutdown);

server.listen(Number(process.env.PORT || 3000), process.env.HOST || '127.0.0.1', () => {
    console.log('OneTV diagnostics listening', server.address());
});
