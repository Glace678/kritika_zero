// 【职责】提供零依赖本地同源只读网关，托管 warroom 静态资产并物理拦截跨源/DNS Rebinding、写请求与敏感视图。
// 【上下游】上游连接 AdminControlPlane（http/https）；下游向同源浏览器提供白名单静态文件与只读 API。
// 【不变量】仅放行同源白名单 Host/Origin、GET/HEAD、/api/session（剥离 csrf）|/api/events|/api/view（8 视图白名单）；
//          静态文件经 fs.realpath 校验防 symlink 穿越且仅允许白名单扩展名；仅合并透传 P9 Cookie。
// 【验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证全部安全边界与回归用例。

import http from 'node:http';
import https from 'node:https';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export const ALLOWED_API_PATHS = Object.freeze(new Set([
  '/api/session',
  '/api/events',
  '/api/view',
]));

export const ALLOWED_VIEWS = Object.freeze(new Set([
  'live',
  'world',
  'tuning',
  'patches',
  'zenith',
  'fairplay',
  'bans',
  'telemetry',
]));

export const ALLOWED_STATIC_EXTENSIONS = Object.freeze(new Set([
  '.html',
  '.js',
  '.css',
  '.json',
  '.svg',
  '.png',
  '.ico',
]));

export const MAX_STATIC_FILE_BYTES = 16 * 1024 * 1024;
const MAX_SESSION_BODY_BYTES = 1024 * 1024;

const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1']);

const MIME_TYPES = Object.freeze({
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.css': 'text/css; charset=utf-8',
  '.json': 'application/json; charset=utf-8',
  '.svg': 'image/svg+xml',
  '.png': 'image/png',
  '.ico': 'image/x-icon',
});

export const SECURITY_HEADERS = Object.freeze({
  'Cache-Control': 'private, no-store',
  'X-Content-Type-Options': 'nosniff',
  'X-Frame-Options': 'DENY',
  'Referrer-Policy': 'no-referrer',
  'Content-Security-Policy':
    "default-src 'self'; frame-ancestors 'none'; base-uri 'none'; object-src 'none'; form-action 'self'",
});

export function formatHostForUrl(host) {
  const clean = String(host || '').trim();
  if (clean.includes(':') && !clean.startsWith('[')) {
    return `[${clean}]`;
  }
  return clean;
}

function stripIpv6Brackets(host) {
  const clean = String(host || '').trim();
  if (clean.startsWith('[') && clean.endsWith(']')) {
    return clean.slice(1, -1);
  }
  return clean;
}

export function parseUpstream(raw, upstreamHostOverride = '') {
  const input = (raw || '127.0.0.1:8080').trim();
  const hasScheme = /^https?:\/\//i.test(input);
  const normalized = hasScheme ? input : 'http://' + input;
  const parsed = new URL(normalized);
  if (parsed.protocol !== 'http:' && parsed.protocol !== 'https:') {
    throw new Error('Unsupported upstream protocol: ' + parsed.protocol);
  }
  const defaultPort = parsed.protocol === 'https:' ? 443 : 80;
  const port = parsed.port ? Number(parsed.port) : defaultPort;
  const hostname = stripIpv6Brackets(parsed.hostname);
  const defaultHostHeader = `${formatHostForUrl(hostname)}:${port}`;
  const hostHeader = upstreamHostOverride && String(upstreamHostOverride).trim()
    ? String(upstreamHostOverride).trim()
    : defaultHostHeader;
  return {
    protocol: parsed.protocol,
    hostname,
    port,
    hostHeader,
  };
}

function normalizeCookieHeader(raw) {
  const trimmed = (raw || '').trim();
  if (!trimmed) {
    return '';
  }
  return trimmed.includes('=') ? trimmed : 'P9=' + trimmed;
}

export function extractP9Cookie(rawCookieHeader) {
  if (typeof rawCookieHeader !== 'string' || !rawCookieHeader.trim()) {
    return '';
  }
  const parts = rawCookieHeader.split(';');
  for (const part of parts) {
    const eqIdx = part.indexOf('=');
    if (eqIdx <= 0) {
      continue;
    }
    const name = part.slice(0, eqIdx).trim();
    if (name === 'P9') {
      const value = part.slice(eqIdx + 1).trim();
      if (value) {
        return 'P9=' + value;
      }
    }
  }
  return '';
}

export function mergeP9Cookie(browserCookieHeader, injectedCookie) {
  const browserP9 = extractP9Cookie(browserCookieHeader);
  if (browserP9) {
    return browserP9;
  }
  const injectedP9 = extractP9Cookie(injectedCookie);
  return injectedP9 || '';
}

export function loadInjectedCookie(options = {}) {
  if (options.cookie) {
    return normalizeCookieHeader(options.cookie);
  }
  if (options.cookieFile) {
    const content = fs.readFileSync(options.cookieFile, 'utf8');
    return normalizeCookieHeader(content);
  }
  if (process.env.WARROOM_READONLY_COOKIE) {
    return normalizeCookieHeader(process.env.WARROOM_READONLY_COOKIE);
  }
  return '';
}

function buildAllowedHostSet(bindHost, listenPort, extraAllowedHosts) {
  const allowed = new Set();
  const addHost = (h) => {
    const formatted = formatHostForUrl(h).toLowerCase();
    if (listenPort) {
      allowed.add(`${formatted}:${listenPort}`);
      if (listenPort === 80) {
        allowed.add(formatted);
      }
    } else {
      allowed.add(formatted);
    }
  };
  if (LOOPBACK_HOSTS.has(bindHost)) {
    addHost('127.0.0.1');
    addHost('localhost');
    addHost('::1');
  } else {
    addHost(bindHost);
  }
  if (Array.isArray(extraAllowedHosts)) {
    for (const item of extraAllowedHosts) {
      const clean = String(item || '').trim().toLowerCase();
      if (clean) {
        allowed.add(clean);
      }
    }
  }
  return allowed;
}

export function validateInboundOriginAndHost(req, bindHost, listenPort, extraAllowedHosts = []) {
  const rawHost = typeof req.headers.host === 'string' ? req.headers.host.trim() : '';
  if (!rawHost || /\s|@|\/|\\/.test(rawHost)) {
    return { ok: false, reason: 'missing_or_invalid_host' };
  }
  const normalizedHost = rawHost.toLowerCase();
  const allowedHosts = buildAllowedHostSet(bindHost, listenPort, extraAllowedHosts);
  if (!allowedHosts.has(normalizedHost)) {
    return { ok: false, reason: 'host_not_allowed' };
  }

  if (req.headers.origin !== undefined) {
    const rawOrigin = String(req.headers.origin).trim();
    const expectedOrigin = `http://${normalizedHost}`;
    if (!rawOrigin || rawOrigin.toLowerCase() !== expectedOrigin) {
      return { ok: false, reason: 'origin_not_allowed' };
    }
  }

  if (req.headers['sec-fetch-site'] !== undefined) {
    const sfs = String(req.headers['sec-fetch-site']).trim().toLowerCase();
    if (sfs !== 'same-origin' && sfs !== 'none') {
      return { ok: false, reason: 'sec_fetch_site_not_allowed' };
    }
  }

  return { ok: true, normalizedHost };
}

function applySecurityHeaders(res) {
  for (const [key, value] of Object.entries(SECURITY_HEADERS)) {
    res.setHeader(key, value);
  }
}

function sendJson(res, statusCode, payload) {
  const body = Buffer.from(JSON.stringify(payload), 'utf8');
  applySecurityHeaders(res);
  res.writeHead(statusCode, {
    'Content-Type': 'application/json; charset=utf-8',
    'Content-Length': String(body.length),
  });
  res.end(body);
}

function hasHiddenPathSegment(relPath) {
  const segments = relPath.split('/');
  for (const seg of segments) {
    if (seg.startsWith('.')) {
      return true;
    }
  }
  return false;
}

function resolveStaticPath(staticRoot, rawPathname) {
  let decoded;
  try {
    decoded = decodeURIComponent(rawPathname);
  } catch (_err) {
    return null;
  }
  if (decoded.includes('\0') || decoded.includes('\\')) {
    return null;
  }
  let rel = decoded;
  if (rel === '/' || rel === '/warroom' || rel === '/warroom/') {
    rel = '/index.html';
  } else if (rel.startsWith('/warroom/')) {
    rel = rel.slice('/warroom'.length);
  }
  if (hasHiddenPathSegment(rel)) {
    return null;
  }
  const rootResolved = path.resolve(staticRoot);
  const candidate = path.resolve(rootResolved, '.' + rel);
  if (candidate !== rootResolved && !candidate.startsWith(rootResolved + path.sep)) {
    return null;
  }
  return candidate;
}

function serveStaticFile(req, res, staticRoot, pathname, maxStaticBytes) {
  const target = resolveStaticPath(staticRoot, pathname);
  if (!target) {
    sendJson(res, 403, { error: 'path_forbidden' });
    return;
  }
  const requestedExt = path.extname(target).toLowerCase();
  if (!ALLOWED_STATIC_EXTENSIONS.has(requestedExt)) {
    sendJson(res, 403, { error: 'file_type_forbidden' });
    return;
  }

  fs.realpath(staticRoot, (rootErr, realRoot) => {
    if (rootErr) {
      sendJson(res, 500, { error: 'static_root_unavailable' });
      return;
    }
    fs.realpath(target, (targetErr, realTarget) => {
      if (targetErr) {
        if (targetErr.code === 'ENOENT') {
          sendJson(res, 404, { error: 'not_found' });
        } else {
          sendJson(res, 403, { error: 'path_forbidden' });
        }
        return;
      }
      if (realTarget !== realRoot && !realTarget.startsWith(realRoot + path.sep)) {
        sendJson(res, 403, { error: 'path_forbidden' });
        return;
      }
      const realExt = path.extname(realTarget).toLowerCase();
      if (!ALLOWED_STATIC_EXTENSIONS.has(realExt)) {
        sendJson(res, 403, { error: 'file_type_forbidden' });
        return;
      }
      fs.stat(realTarget, (statErr, stats) => {
        if (statErr || !stats.isFile()) {
          sendJson(res, 404, { error: 'not_found' });
          return;
        }
        if (stats.size > maxStaticBytes) {
          sendJson(res, 413, { error: 'file_too_large' });
          return;
        }
        const mime = MIME_TYPES[realExt] || 'application/octet-stream';
        applySecurityHeaders(res);
        res.writeHead(200, {
          'Content-Type': mime,
          'Content-Length': String(stats.size),
        });
        if (req.method === 'HEAD') {
          res.end();
          return;
        }
        const stream = fs.createReadStream(realTarget);
        const destroyStream = () => {
          if (!stream.destroyed) {
            stream.destroy();
          }
        };
        res.on('close', destroyStream);
        req.on('close', destroyStream);
        stream.on('error', () => {
          if (!res.headersSent) {
            sendJson(res, 500, { error: 'read_failed' });
          } else {
            res.destroy();
          }
        });
        stream.pipe(res);
      });
    });
  });
}

function buildUpstreamHeaders(req, upstream, injectedCookie) {
  const headers = {
    host: upstream.hostHeader,
    accept: req.headers.accept || '*/*',
  };
  if (req.headers['cache-control']) {
    headers['cache-control'] = req.headers['cache-control'];
  }
  if (req.headers['last-event-id']) {
    headers['last-event-id'] = req.headers['last-event-id'];
  }
  const finalCookie = mergeP9Cookie(req.headers.cookie, injectedCookie);
  if (finalCookie) {
    headers.cookie = finalCookie;
  }
  return headers;
}

function proxySessionSanitized(upstreamRes, res) {
  const chunks = [];
  let totalBytes = 0;
  let overflowed = false;

  upstreamRes.on('data', (chunk) => {
    totalBytes += chunk.length;
    if (totalBytes > MAX_SESSION_BODY_BYTES) {
      overflowed = true;
      upstreamRes.destroy();
      if (!res.headersSent) {
        sendJson(res, 502, { error: 'session_payload_too_large' });
      }
      return;
    }
    chunks.push(chunk);
  });

  upstreamRes.on('end', () => {
    if (overflowed || res.writableEnded) {
      return;
    }
    const rawText = Buffer.concat(chunks).toString('utf8');
    let parsed;
    try {
      parsed = JSON.parse(rawText);
    } catch (_err) {
      sendJson(res, 502, { error: 'invalid_upstream_session' });
      return;
    }
    if (parsed && typeof parsed === 'object' && !Array.isArray(parsed)) {
      delete parsed.csrf;
    }
    sendJson(res, 200, parsed);
  });

  upstreamRes.on('error', () => {
    if (!res.headersSent) {
      sendJson(res, 502, { error: 'upstream_unavailable' });
    } else if (!res.writableEnded) {
      res.end();
    }
  });
}

function proxyReadonlyApi(req, res, upstream, injectedCookie, targetPath, pathname) {
  const isSse = pathname === '/api/events';
  const isSession = pathname === '/api/session';
  const transport = upstream.protocol === 'https:' ? https : http;
  const upstreamReq = transport.request({
    hostname: upstream.hostname,
    port: upstream.port,
    path: targetPath,
    method: 'GET',
    headers: buildUpstreamHeaders(req, upstream, injectedCookie),
  });

  let upstreamResRef = null;
  const abortUpstream = () => {
    if (upstreamResRef && !upstreamResRef.destroyed) {
      upstreamResRef.destroy();
    }
    if (!upstreamReq.destroyed) {
      upstreamReq.destroy();
    }
  };

  req.on('close', abortUpstream);
  res.on('close', abortUpstream);

  upstreamReq.on('response', (upstreamRes) => {
    upstreamResRef = upstreamRes;
    const statusCode = upstreamRes.statusCode || 502;
    if (isSession && statusCode === 200) {
      proxySessionSanitized(upstreamRes, res);
      return;
    }
    applySecurityHeaders(res);
    const outHeaders = {};
    if (upstreamRes.headers['content-type']) {
      outHeaders['Content-Type'] = upstreamRes.headers['content-type'];
    }
    if (isSse) {
      outHeaders['X-Accel-Buffering'] = 'no';
      outHeaders['Connection'] = 'keep-alive';
    }
    res.writeHead(statusCode, outHeaders);
    if (isSse && typeof res.flushHeaders === 'function') {
      res.flushHeaders();
    }
    upstreamRes.pipe(res);
  });

  upstreamReq.on('error', () => {
    if (!res.headersSent) {
      sendJson(res, 502, { error: 'upstream_unavailable' });
    } else if (!res.writableEnded) {
      res.end();
    }
  });

  upstreamReq.end();
}

export function createReadonlyProxy(options = {}) {
  const bindHost = options.host || '127.0.0.1';
  if (!LOOPBACK_HOSTS.has(bindHost) && !options.allowNonLoopback) {
    throw new Error('Refusing non-loopback listen address without explicit allowNonLoopback: ' + bindHost);
  }
  const upstream = parseUpstream(options.upstream, options.upstreamHost);
  const staticRoot = path.resolve(options.staticRoot || __dirname);
  const injectedCookie = loadInjectedCookie(options);
  const allowedHosts = Array.isArray(options.allowedHosts) ? options.allowedHosts : [];
  const maxStaticBytes = Number.isFinite(options.maxStaticBytes) && options.maxStaticBytes > 0
    ? options.maxStaticBytes
    : MAX_STATIC_FILE_BYTES;

  const server = http.createServer((req, res) => {
    const addr = server.address();
    const listenPort = addr && typeof addr === 'object' ? addr.port : options.port;
    const inboundCheck = validateInboundOriginAndHost(req, bindHost, listenPort, allowedHosts);
    if (!inboundCheck.ok) {
      sendJson(res, 403, { error: 'origin_or_host_forbidden', reason: inboundCheck.reason });
      return;
    }

    if (req.method !== 'GET' && req.method !== 'HEAD') {
      sendJson(res, 405, { error: 'method_not_allowed', readonly: true });
      return;
    }

    const rawPathOnly = (req.url || '/').split('?')[0];
    let decodedRaw = rawPathOnly;
    try {
      decodedRaw = decodeURIComponent(rawPathOnly);
    } catch (_err) {
      sendJson(res, 403, { error: 'path_forbidden' });
      return;
    }
    if (decodedRaw.includes('..') || decodedRaw.includes('\0') || decodedRaw.includes('\\')) {
      sendJson(res, 403, { error: 'path_forbidden' });
      return;
    }

    const baseUrl = `http://${formatHostForUrl(bindHost)}${listenPort ? ':' + listenPort : ''}`;
    const parsed = new URL(req.url || '/', baseUrl);
    const pathname = parsed.pathname;

    if (pathname.startsWith('/api/')) {
      if (!ALLOWED_API_PATHS.has(pathname) || req.method !== 'GET') {
        sendJson(res, 405, { error: 'endpoint_blocked', readonly: true });
        return;
      }
      if (pathname === '/api/view') {
        const allViews = parsed.searchParams.getAll('view');
        const view = allViews.length === 1 ? allViews[0] : '';
        if (!view || !ALLOWED_VIEWS.has(view)) {
          sendJson(res, 403, { error: 'view_not_allowed', view: view || null });
          return;
        }
      }
      const forwardPath = pathname === '/api/view' ? pathname + parsed.search : pathname;
      proxyReadonlyApi(req, res, upstream, injectedCookie, forwardPath, pathname);
      return;
    }

    serveStaticFile(req, res, staticRoot, pathname, maxStaticBytes);
  });

  return { server, upstream, bindHost, staticRoot };
}

export function parseCliArgs(argv) {
  const args = {
    upstream: '127.0.0.1:8080',
    upstreamHost: '',
    port: 8787,
    host: '127.0.0.1',
    allowNonLoopback: false,
    allowedHosts: [],
  };
  for (let i = 0; i < argv.length; i += 1) {
    const flag = argv[i];
    if (flag === '--upstream' && argv[i + 1]) {
      args.upstream = argv[++i];
    } else if (flag === '--upstream-host' && argv[i + 1]) {
      args.upstreamHost = argv[++i];
    } else if (flag === '--port' && argv[i + 1]) {
      args.port = Number(argv[++i]);
    } else if (flag === '--host' && argv[i + 1]) {
      args.host = argv[++i];
    } else if (flag === '--cookie-file' && argv[i + 1]) {
      args.cookieFile = argv[++i];
    } else if (flag === '--allow-host' && argv[i + 1]) {
      args.allowedHosts.push(argv[++i]);
    } else if (flag === '--allow-non-loopback') {
      args.allowNonLoopback = true;
    }
  }
  return args;
}

const isMain = process.argv[1] && path.resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
  const cli = parseCliArgs(process.argv.slice(2));
  const { server, upstream, bindHost } = createReadonlyProxy(cli);
  server.listen(cli.port, bindHost, () => {
    process.stdout.write(
      `[warroom-readonly-proxy] listening on http://${formatHostForUrl(bindHost)}:${cli.port} -> upstream ${upstream.protocol}//${upstream.hostHeader}\n`,
    );
  });
}
