// 【职责】过渡兼容薄重导出：指向统一加固版 ../l121_readonly_proxy.mjs。
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import {
  ALLOWED_API_PATHS,
  ALLOWED_VIEWS,
  ALLOWED_STATIC_EXTENSIONS,
  MAX_STATIC_FILE_BYTES,
  SECURITY_HEADERS,
  formatHostForUrl,
  parseUpstream,
  extractP9Cookie,
  mergeP9Cookie,
  loadInjectedCookie,
  validateInboundOriginAndHost,
  createReadonlyProxy as createUnifiedReadonlyProxy,
  parseCliArgs,
} from '../l121_readonly_proxy.mjs';

const __dirname = path.dirname(fileURLToPath(import.meta.url));

export {
  ALLOWED_API_PATHS,
  ALLOWED_VIEWS,
  ALLOWED_STATIC_EXTENSIONS,
  MAX_STATIC_FILE_BYTES,
  SECURITY_HEADERS,
  formatHostForUrl,
  parseUpstream,
  extractP9Cookie,
  mergeP9Cookie,
  loadInjectedCookie,
  validateInboundOriginAndHost,
  parseCliArgs,
};

export function createReadonlyProxy(options = {}) {
  return createUnifiedReadonlyProxy({
    staticRoot: __dirname,
    ...options,
  });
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
