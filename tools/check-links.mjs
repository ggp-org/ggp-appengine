#!/usr/bin/env node
import fs from 'node:fs';
import http from 'node:http';
import https from 'node:https';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const GGP_ROOT = path.resolve(__dirname, '../..');

const CHECK_EXTERNAL = process.argv.includes('--external');

const ALLOWED_HTTP_URLS = new Set([
  'http://www.general-game-playing.de/'
]);

const TILTYARD_TABS = new Set(['overview', 'play', 'players', 'tournaments', 'admin']);

const SKIP_EXTERNAL_HOSTS = new Set([
  'example.com',
  'my-bot.example.com'
]);

const HTML_FILES = [
  { dir: 'ggp-website/web/src/docs/content', publicDir: 'ggp-website/web/public', isDir: true },
  { file: 'ggp-website/web/index.html', publicDir: 'ggp-website/web/public' },
  { file: 'ggp-website/web/public/404.html', publicDir: 'ggp-website/web/public' },
  { file: 'ggp-repository/ui/index.html', publicDir: 'ggp-repository/ui/public' },
  { file: 'ggp-tiltyard/ui/index.html', publicDir: 'ggp-tiltyard/ui/public' }
];

const CODE_FILES = [
  'ggp-website/web/src/docs/docsRegistry.ts',
  'ggp-website/packages/ggp-ui/src/search/siteIndex.ts',
  'ggp-website/packages/ggp-ui/src/components/AppShell.tsx',
  'ggp-website/packages/ggp-ui/src/components/HeaderAuthMenu.tsx',
  'ggp-website/web/src/pages/HomePage.tsx',
  'ggp-website/web/src/App.tsx',
  'ggp-tiltyard/ui/src/App.tsx',
  'ggp-repository/ui/src/App.tsx',
  'ggp-repository/ui/src/GameDetailView.tsx'
];

const EXTERNAL_CODE_FILES = new Set([
  'ggp-website/packages/ggp-ui/src/components/AppShell.tsx',
  'ggp-tiltyard/ui/src/App.tsx'
]);

function lineNumberAt(text, index) {
  let line = 1;
  for (let i = 0; i < index; i++) {
    if (text.charCodeAt(i) === 10) line++;
  }
  return line;
}

function readRel(relPath) {
  return fs.readFileSync(path.join(GGP_ROOT, relPath), 'utf8');
}

function listDocPaths() {
  const src = readRel('ggp-website/web/src/docs/docsRegistry.ts');
  const docPaths = new Set();
  const re = /\bpath:\s*'([^']+)'/g;
  let m;
  while ((m = re.exec(src)) !== null) {
    docPaths.add(m[1]);
  }
  return docPaths;
}

function listKnownHosts() {
  const src = readRel('ggp-website/web/src/config.ts');
  const hosts = new Set(['all']);
  const re = /\bslug:\s*'([^']+)'/g;
  let m;
  while ((m = re.exec(src)) !== null) {
    hosts.add(m[1]);
  }
  return hosts;
}

function staticFileExists(publicDirRel, urlPath) {
  const clean = urlPath.split(/[?#]/)[0];
  if (!clean.startsWith('/')) return false;
  const rel = clean.replace(/^\/+/, '');
  if (!rel) return false;
  const candidate = path.join(GGP_ROOT, publicDirRel, rel);
  return fs.existsSync(candidate) && fs.statSync(candidate).isFile();
}

function isValidWwwRoute(rawUrl, docPaths, knownHosts, publicDirRel) {
  let pathname = rawUrl;
  if (rawUrl.startsWith('https://www.ggp.org') || rawUrl.startsWith('http://www.ggp.org')) {
    try {
      pathname = new URL(rawUrl).pathname;
    } catch {
      return false;
    }
  } else {
    pathname = rawUrl.split(/[?#]/)[0];
  }

  if (pathname === '/' || pathname === '/kiosk/' || pathname === '/kiosk') return true;
  if (docPaths.has(pathname)) return true;

  // Also allow section roots that DocsPage redirects/handles
  if (/^\/(docs|developers|researchers|formats|services|cs227b)\/?$/.test(pathname)) return true;

  const viewMatch = pathname.match(/^\/view\/([^/]+)\/(.+)$/);
  if (viewMatch) {
    const host = viewMatch[1];
    const rest = viewMatch[2];
    if (!knownHosts.has(host)) return false;
    if (/^(matches|players|games|reports|live)\/?$/.test(rest)) return true;
    if (/^matches\/live\/?$/.test(rest)) return true;
    if (/^matches\/[^/]+\/?$/.test(rest)) return true;
    if (/^players\/[^/]+\/?$/.test(rest)) return true;
    if (/^games\/[^/]+\/[^/]+\/[^/]+\/?$/.test(rest)) return true;
    return false;
  }

  if (staticFileExists(publicDirRel, pathname)) return true;
  return false;
}

function isValidTiltyardHashUrl(rawUrl) {
  try {
    const parsed = new URL(rawUrl);
    if (parsed.hostname !== 'tiltyard.ggp.org') return true;
    const rawHash = parsed.hash.replace(/^#/, '');
    if (!rawHash) return true;
    const tab = rawHash.split('&')[0];
    return TILTYARD_TABS.has(tab);
  } catch {
    return false;
  }
}

function collectHtmlIds(html) {
  const ids = new Set();
  const re = /\b(?:id|name)\s*=\s*["']([^"']+)["']/gi;
  let m;
  while ((m = re.exec(html)) !== null) {
    ids.add(m[1]);
  }
  return ids;
}

function collectHtmlEntries() {
  const entries = [];
  for (const spec of HTML_FILES) {
    if (spec.isDir) {
      const fullDir = path.join(GGP_ROOT, spec.dir);
      const files = fs.readdirSync(fullDir).filter((f) => f.endsWith('.html')).sort();
      for (const f of files) {
        entries.push({
          relPath: path.posix.join(spec.dir, f),
          publicDir: spec.publicDir
        });
      }
    } else {
      entries.push({ relPath: spec.file, publicDir: spec.publicDir });
    }
  }
  return entries;
}

function normalizeBaseHost(hostname) {
  return hostname.toLowerCase().replace(/^www\./, '');
}

function httpGetWithRedirects(url, timeoutMs, maxRedirects = 8) {
  return new Promise((resolve, reject) => {
    let redirects = 0;
    const doRequest = (currentUrl) => {
      let parsed;
      try {
        parsed = new URL(currentUrl);
      } catch (err) {
        reject(err);
        return;
      }
      const mod = parsed.protocol === 'https:' ? https : http;
      const req = mod.get(
        currentUrl,
        {
          timeout: timeoutMs,
          headers: {
            'User-Agent': 'Mozilla/5.0 (compatible; GGP-LinkAudit/1.0; +https://www.ggp.org/)',
            'Accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8'
          }
        },
        (res) => {
          const status = res.statusCode || 0;
          const loc = res.headers.location;
          if (status >= 300 && status < 400 && loc) {
            res.resume();
            if (++redirects > maxRedirects) {
              reject(new Error(`too many redirects (> ${maxRedirects})`));
              return;
            }
            const nextUrl = new URL(loc, currentUrl).toString();
            doRequest(nextUrl);
            return;
          }

          const ct = String(res.headers['content-type'] || '').toLowerCase();
          const retryAfter = String(res.headers['retry-after'] || '0');
          if (!ct.includes('text/html') && !ct.includes('xhtml')) {
            res.resume();
            resolve({ status, finalUrl: currentUrl, snippet: '', retryAfter });
            return;
          }

          const chunks = [];
          let totalBytes = 0;
          let finished = false;
          const finish = () => {
            if (finished) return;
            finished = true;
            resolve({
              status,
              finalUrl: currentUrl,
              snippet: Buffer.concat(chunks).toString('utf8'),
              retryAfter
            });
          };
          res.on('data', (chunk) => {
            chunks.push(chunk);
            totalBytes += chunk.length;
            if (totalBytes >= 16384) {
              res.destroy();
              finish();
            }
          });
          res.on('end', finish);
          res.on('close', finish);
          res.on('error', () => finish());
        }
      );
      req.on('timeout', () => {
        req.destroy(new Error('timeout'));
      });
      req.on('error', reject);
    };
    doRequest(url);
  });
}

async function probeExternalUrl(url) {
  const isWayback = url.includes('web.archive.org');
  const maxAttempts = isWayback ? 2 : 1;
  const timeoutMs = isWayback ? 20000 : 15000;

  let lastErr = null;
  for (let attempt = 1; attempt <= maxAttempts; attempt++) {
    try {
      const { status, finalUrl, snippet, retryAfter: retryAfterRaw } = await httpGetWithRedirects(
        url,
        timeoutMs
      );

      if (status >= 400) {
        if (isWayback && attempt < maxAttempts && (status === 429 || status >= 500)) {
          const retryAfter = Number(retryAfterRaw || '0');
          const waitMs = retryAfter > 0 ? Math.min(retryAfter * 1000, 10000) : 3000 * attempt;
          await new Promise((r) => setTimeout(r, waitMs));
          continue;
        }
        return { ok: false, url, status, finalUrl, reason: `HTTP ${status}` };
      }

      const origParsed = new URL(url);
      const finalParsed = new URL(finalUrl);

      // GitHub new-issue links redirect unauthenticated users to /login — expected.
      const isGithubIssueLogin =
        origParsed.hostname === 'github.com' &&
        origParsed.pathname.includes('/issues/new') &&
        finalParsed.hostname === 'github.com' &&
        finalParsed.pathname === '/login';

      if (!isGithubIssueLogin) {
        if (normalizeBaseHost(origParsed.hostname) !== normalizeBaseHost(finalParsed.hostname)) {
          return {
            ok: false,
            url,
            status,
            finalUrl,
            reason: `cross-domain redirect (${origParsed.hostname} -> ${finalParsed.hostname})`
          };
        }
        if (finalParsed.pathname.includes('access-error')) {
          return {
            ok: false,
            url,
            status,
            finalUrl,
            reason: `redirected to access-error (${finalUrl})`
          };
        }
        if (!isWayback && snippet) {
          if (/<meta[^>]+http-equiv\s*=\s*["']?refresh["']?/i.test(snippet)) {
            return { ok: false, url, status, finalUrl, reason: 'HTML meta-refresh soft redirect' };
          }
          const titleMatch = snippet.match(/<title[^>]*>([\s\S]*?)<\/title>/i);
          if (titleMatch && /^\s*redirecting\b/i.test(titleMatch[1].replace(/\s+/g, ' '))) {
            return {
              ok: false,
              url,
              status,
              finalUrl,
              reason: `soft redirect title: "${titleMatch[1].trim().slice(0, 60)}"`
            };
          }
        }
      }

      return { ok: true, url, status, finalUrl };
    } catch (err) {
      lastErr = err;
      if (isWayback && attempt < maxAttempts) {
        await new Promise((r) => setTimeout(r, 1500));
        continue;
      }
    }
  }

  return {
    ok: false,
    url,
    status: 0,
    finalUrl: url,
    reason: lastErr?.name === 'AbortError' ? 'timeout' : String(lastErr?.message || lastErr)
  };
}

async function runWithConcurrency(items, limit, worker) {
  const results = new Array(items.length);
  let nextIdx = 0;
  async function runWorker() {
    while (nextIdx < items.length) {
      const idx = nextIdx++;
      results[idx] = await worker(items[idx]);
    }
  }
  const workers = Array.from({ length: Math.min(limit, items.length) }, () => runWorker());
  await Promise.all(workers);
  return results;
}

async function main() {
  const docPaths = listDocPaths();
  const knownHosts = listKnownHosts();
  const errors = [];

  let internalChecked = 0;
  let assetsChecked = 0;
  const externalUrls = new Map(); // url -> array of "file:line"

  const addExternal = (url, loc) => {
    try {
      const parsed = new URL(url);
      if (SKIP_EXTERNAL_HOSTS.has(parsed.hostname.toLowerCase())) return;
    } catch {
      return;
    }
    if (!externalUrls.has(url)) externalUrls.set(url, []);
    externalUrls.get(url).push(loc);
  };

  // 1. Scan HTML files
  for (const entry of collectHtmlEntries()) {
    const text = readRel(entry.relPath);
    const ids = collectHtmlIds(text);
    const tagRe = /<(a|img|script|link)\b([^>]*)>/gi;
    let tagMatch;
    while ((tagMatch = tagRe.exec(text)) !== null) {
      const tag = tagMatch[1].toLowerCase();
      const attrs = tagMatch[2];
      const line = lineNumberAt(text, tagMatch.index);
      const loc = `${entry.relPath}:${line}`;

      const attrRe = /\b(href|src)\s*=\s*(?:"([^"]*)"|'([^']*)')/gi;
      let attrMatch;
      const attrMap = {};
      while ((attrMatch = attrRe.exec(attrs)) !== null) {
        attrMap[attrMatch[1].toLowerCase()] = (attrMatch[2] ?? attrMatch[3] ?? '').trim();
      }
      const relMatch = attrs.match(/\brel\s*=\s*(?:"([^"]*)"|'([^']*)')/i);
      const relVal = (relMatch ? (relMatch[1] ?? relMatch[2] ?? '') : '').toLowerCase();

      // Asset checks (img src, script src, link icon href)
      if (tag === 'img' && attrMap.src) {
        const src = attrMap.src;
        if (src.startsWith('/')) {
          assetsChecked++;
          if (!staticFileExists(entry.publicDir, src)) {
            errors.push(`${loc}: missing image asset "${src}" in ${entry.publicDir}`);
          }
        } else if (src.startsWith('http://') || src.startsWith('https://')) {
          addExternal(src, loc);
        }
      } else if (tag === 'script' && attrMap.src) {
        const src = attrMap.src;
        if (src.startsWith('/') && src !== '/src/main.tsx') {
          assetsChecked++;
          if (!staticFileExists(entry.publicDir, src)) {
            errors.push(`${loc}: missing script asset "${src}" in ${entry.publicDir}`);
          }
        }
      } else if (tag === 'link' && attrMap.href && relVal.includes('icon')) {
        const href = attrMap.href;
        if (href.startsWith('/')) {
          assetsChecked++;
          if (!staticFileExists(entry.publicDir, href)) {
            errors.push(`${loc}: missing icon asset "${href}" in ${entry.publicDir}`);
          }
        }
      } else if (tag === 'a' && attrMap.href) {
        const href = attrMap.href;
        if (href.startsWith('mailto:')) {
          continue;
        }
        if (href.startsWith('#')) {
          internalChecked++;
          const frag = href.slice(1);
          if (frag && !ids.has(frag)) {
            errors.push(`${loc}: broken anchor fragment "${href}" (no matching id/name)`);
          }
        } else if (href.startsWith('/')) {
          internalChecked++;
          if (!isValidWwwRoute(href, docPaths, knownHosts, entry.publicDir)) {
            errors.push(`${loc}: unknown internal route/asset "${href}"`);
          }
        } else if (href.startsWith('http://') || href.startsWith('https://')) {
          if (href.startsWith('http://') && !ALLOWED_HTTP_URLS.has(href)) {
            errors.push(`${loc}: insecure http:// link "${href}" (upgrade to https:// or allowlist)`);
          }
          if (href.startsWith('https://www.ggp.org') || href.startsWith('http://www.ggp.org')) {
            internalChecked++;
            if (!isValidWwwRoute(href, docPaths, knownHosts, 'ggp-website/web/public')) {
              errors.push(`${loc}: unknown www.ggp.org route "${href}"`);
            }
          }
          if (href.startsWith('https://tiltyard.ggp.org/#')) {
            internalChecked++;
            if (!isValidTiltyardHashUrl(href)) {
              errors.push(`${loc}: invalid Tiltyard hash tab "${href}"`);
            }
          }
          addExternal(href, loc);
        }
      }
    }
  }

  // 2. Scan static code files for internal routes, www.ggp.org URLs, and tiltyard hash links
  for (const relPath of CODE_FILES) {
    const text = readRel(relPath);
    const lines = text.split('\n');
    for (let i = 0; i < lines.length; i++) {
      const line = lines[i];
      const loc = `${relPath}:${i + 1}`;
      const trimmed = line.trim();
      if (trimmed.startsWith('//') || trimmed.startsWith('*')) continue;

      // Skip template expressions containing ${
      const attrRe = /\b(?:href|to)\s*[:=]\s*(?:["']([^"']+)["']|\{\s*["']([^"']+)["']\s*\})/g;
      let m;
      while ((m = attrRe.exec(line)) !== null) {
        const val = (m[1] ?? m[2] ?? '').trim();
        if (!val || val.includes('${')) continue;

        if (val.startsWith('#')) {
          internalChecked++;
          if (val === '#main-content' && relPath.endsWith('AppShell.tsx')) continue;
          if (relPath.startsWith('ggp-tiltyard/')) {
            const tab = val.slice(1).split('&')[0];
            if (!TILTYARD_TABS.has(tab)) {
              errors.push(`${loc}: invalid Tiltyard hash "#${tab}"`);
            }
          }
        } else if (val.startsWith('/')) {
          internalChecked++;
          if (val === '/favicon.png') {
            assetsChecked++;
            if (!staticFileExists('ggp-website/web/public', val)) {
              errors.push(`${loc}: missing static asset "${val}"`);
            }
            continue;
          }
          if (!isValidWwwRoute(val, docPaths, knownHosts, 'ggp-website/web/public')) {
            errors.push(`${loc}: unknown internal route "${val}"`);
          }
        } else if (val.startsWith('https://www.ggp.org') || val.startsWith('http://www.ggp.org')) {
          internalChecked++;
          if (!isValidWwwRoute(val, docPaths, knownHosts, 'ggp-website/web/public')) {
            errors.push(`${loc}: unknown www.ggp.org route "${val}"`);
          }
        } else if (val.startsWith('https://tiltyard.ggp.org/#')) {
          internalChecked++;
          if (!isValidTiltyardHashUrl(val)) {
            errors.push(`${loc}: invalid Tiltyard hash tab "${val}"`);
          }
        } else if (
          EXTERNAL_CODE_FILES.has(relPath) &&
          (val.startsWith('http://') || val.startsWith('https://'))
        ) {
          addExternal(val, loc);
        }
      }
    }
  }

  if (errors.length > 0) {
    console.error(`Link audit failed with ${errors.length} offline issue(s):`);
    for (const err of errors) {
      console.error(`  - ${err}`);
    }
    process.exit(1);
  }

  if (!CHECK_EXTERNAL) {
    console.log(
      `Link audit clean: ${internalChecked} internal links, ${assetsChecked} static assets, ${externalUrls.size} external links checked (offline)`
    );
    return;
  }

  // 3. On-demand live external link check
  const urls = Array.from(externalUrls.keys()).sort();
  const regularUrls = urls.filter((u) => !u.includes('web.archive.org'));
  const waybackUrls = urls.filter((u) => u.includes('web.archive.org'));
  console.log(`Checking ${urls.length} unique external link(s)...`);
  const results = await runWithConcurrency(regularUrls, 6, probeExternalUrl);
  for (let i = 0; i < waybackUrls.length; i++) {
    if (i > 0) await new Promise((r) => setTimeout(r, 1500));
    results.push(await probeExternalUrl(waybackUrls[i]));
  }
  const extErrors = [];
  for (const r of results) {
    if (!r.ok) {
      const locs = externalUrls.get(r.url).join(', ');
      extErrors.push(`${r.url} — ${r.reason} (in ${locs})`);
    }
  }

  if (extErrors.length > 0) {
    console.error(`External link audit failed with ${extErrors.length} issue(s):`);
    for (const err of extErrors) {
      console.error(`  - ${err}`);
    }
    process.exit(1);
  }

  console.log(
    `Link audit clean: ${internalChecked} internal links, ${assetsChecked} static assets, ${urls.length} external links verified live`
  );
}

main().catch((err) => {
  console.error('Link audit crashed:', err);
  process.exit(1);
});
