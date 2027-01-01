// 【职责】提供零依赖本地同源只读网关，托管 admin-console/warroom 静态资产并物理拦截全部写请求与敏感端点。
// 【上下游】上游连接 AdminControlPlane（127.0.0.1:<port>）；下游向同源浏览器提供静态文件与只读 API。
// 【线程/不变量】仅放行 GET/HEAD 及 /api/session|/api/events|/api/view；下游断开 SSE 即时销毁上游请求；不记录 Cookie。
// 【修改验证入口】执行 node --test admin-console/warroom/test_warroom.mjs 验证 405 阻断、SSE 槽位释放与静态安全头。

import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export const ALLOWED_API_PATHS = Object.freeze(new Set([
  '/api/session',
  '/api/events',
  '/api/view',
]));

const LOOPBACK_HOSTS = new Set(['127.0.0.1', 'localhost', '::1']);

const MIME_TYPES = Object.freeze({
  '.html': 'text/html; charset=utf-8',
  '.js': 'application/javascript; charset=utf-8',
  '.mjs': 'application/javascript; charset=utf-8',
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

export function parseUpstream(raw) {
  const input = (raw || '127.0.0.1:8080').trim();
  const normalized = input.startsWith('http://') ? input : 'http://' + input;
  const parsed = new URL(normalized);
  const port = parsed.port ? Number(parsed.port) : 80;
  return {
    hostname: parsed.hostname,
    port,
    hostHeader: parsed.hostname + ':' + port,
  };
}

function normalizeCookieHeader(raw) {
  const trimmed = (raw || '').trim();
  if (!trimmed) {
    return '';
  }
  return trimmed.includes('=') ? trimmed : 'P9=' + trimmed;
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

function resolveStaticPath(staticRoot, rawPathname) {
  let decoded;
  try {
    decoded = decodeURIComponent(rawPathname);
  } catch (_err) {
    return null;
  }
  if (decoded.includes('\0')) {
    return null;
  }
  let rel = decoded;
  if (rel === '/' || rel === '/warroom' || rel === '/warroom/') {
    rel = '/index.html';
  } else if (rel.startsWith('/warroom/')) {
    rel = rel.slice('/warroom'.length);
  }
  const rootResolved = path.resolve(staticRoot);
  const candidate = path.resolve(rootResolved, '.' + rel);
  if (candidate !== rootResolved && !candidate.startsWith(rootResolved + path.sep)) {
    return null;
  }
  return candidate;
}

function serveStaticFile(req, res, staticRoot, pathname) {
  const target = resolveStaticPath(staticRoot, pathname);
  if (!target) {
    sendJson(res, 403, { error: 'path_forbidden' });
    return;
  }
  fs.stat(target, (statErr, stats) => {
    if (statErr || !stats.isFile()) {
      sendJson(res, 404, { error: 'not_found' });
      return;
    }
    const ext = path.extname(target).toLowerCase();
    const mime = MIME_TYPES[ext] || 'application/octet-stream';
    applySecurityHeaders(res);
    res.writeHead(200, {
      'Content-Type': mime,
      'Content-Length': String(stats.size),
    });
    if (req.method === 'HEAD') {
      res.end();
      return;
    }
    const stream = fs.createReadStream(target);
    stream.on('error', () => {
      if (!res.headersSent) {
        sendJson(res, 500, { error: 'read_failed' });
      } else {
        res.destroy();
      }
    });
    stream.pipe(res);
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
  const browserCookie = typeof req.headers.cookie === 'string' ? req.headers.cookie.trim() : '';
  const finalCookie = browserCookie || injectedCookie;
  if (finalCookie) {
    headers.cookie = finalCookie;
  }
  return headers;
}

function proxyReadonlyApi(req, res, upstream, injectedCookie, targetPath) {
  const isSse = targetPath === '/api/events';
  const upstreamReq = http.request({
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
    applySecurityHeaders(res);
    const outHeaders = {};
    if (upstreamRes.headers['content-type']) {
      outHeaders['Content-Type'] = upstreamRes.headers['content-type'];
    }
    if (isSse) {
      outHeaders['X-Accel-Buffering'] = 'no';
      outHeaders['Connection'] = 'keep-alive';
    }
    res.writeHead(upstreamRes.statusCode || 502, outHeaders);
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
  const upstream = parseUpstream(options.upstream);
  const staticRoot = path.resolve(options.staticRoot || __dirname);
  const injectedCookie = loadInjectedCookie(options);

  const server = http.createServer((req, res) => {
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
    const parsed = new URL(req.url || '/', 'http://' + bindHost);
    const pathname = parsed.pathname;
    if (pathname.startsWith('/api/')) {
      if (!ALLOWED_API_PATHS.has(pathname) || req.method !== 'GET') {
        sendJson(res, 405, { error: 'endpoint_blocked', readonly: true });
        return;
      }
      const forwardPath = pathname === '/api/view' ? pathname + parsed.search : pathname;
      proxyReadonlyApi(req, res, upstream, injectedCookie, forwardPath);
      return;
    }
    serveStaticFile(req, res, staticRoot, pathname);
  });

  return { server, upstream, bindHost, staticRoot };
}

function parseCliArgs(argv) {
  const args = { upstream: '127.0.0.1:8080', port: 8787, host: '127.0.0.1', allowNonLoopback: false };
  for (let i = 0; i < argv.length; i += 1) {
    const flag = argv[i];
    if (flag === '--upstream' && argv[i + 1]) {
      args.upstream = argv[++i];
    } else if (flag === '--port' && argv[i + 1]) {
      args.port = Number(argv[++i]);
    } else if (flag === '--host' && argv[i + 1]) {
      args.host = argv[++i];
    } else if (flag === '--cookie-file' && argv[i + 1]) {
      args.cookieFile = argv[++i];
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
      `[warroom-readonly-proxy] listening on http://${bindHost}:${cli.port} -> upstream http://${upstream.hostHeader}\n`,
    );
  });
}
