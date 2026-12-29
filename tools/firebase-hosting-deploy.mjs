#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import zlib from 'node:zlib';

const API_BASE = 'https://firebasehosting.googleapis.com/v1beta1';

function parseArgs(argv) {
  const args = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--project') args.project = argv[++i];
    else if (a === '--site') args.site = argv[++i];
    else if (a === '--dir') args.dir = argv[++i];
    else if (a === '--message') args.message = argv[++i];
    else if (a === '--help' || a === '-h') args.help = true;
    else throw new Error(`Unknown argument: ${a}`);
  }
  return args;
}

function walkFiles(rootDir, currentDir = rootDir, out = []) {
  for (const entry of fs.readdirSync(currentDir, { withFileTypes: true })) {
    if (entry.name.startsWith('.') || entry.name === 'node_modules' || entry.name === 'firebase.json') {
      continue;
    }
    const fullPath = path.join(currentDir, entry.name);
    if (entry.isDirectory()) {
      walkFiles(rootDir, fullPath, out);
    } else if (entry.isFile()) {
      const rel = path.relative(rootDir, fullPath).split(path.sep).join('/');
      out.push({ urlPath: `/${rel}`, fullPath });
    }
  }
  return out;
}

function mapConfig(hosting) {
  const config = {};
  if (typeof hosting.cleanUrls === 'boolean') {
    config.cleanUrls = hosting.cleanUrls;
  }
  if (hosting.trailingSlashBehavior) {
    config.trailingSlashBehavior = hosting.trailingSlashBehavior;
  }
  if (Array.isArray(hosting.headers) && hosting.headers.length > 0) {
    config.headers = hosting.headers.map((rule) => {
      const out = rule.regex ? { regex: rule.regex } : { glob: rule.source };
      out.headers = Object.fromEntries((rule.headers || []).map((h) => [h.key, h.value]));
      return out;
    });
  }
  if (Array.isArray(hosting.redirects) && hosting.redirects.length > 0) {
    config.redirects = hosting.redirects.map((rule) => {
      const out = rule.regex ? { regex: rule.regex } : { glob: rule.source };
      out.location = rule.destination;
      out.statusCode = rule.type || 301;
      return out;
    });
  }
  if (Array.isArray(hosting.rewrites) && hosting.rewrites.length > 0) {
    config.rewrites = hosting.rewrites.map((rule) => {
      const out = rule.regex ? { regex: rule.regex } : { glob: rule.source };
      if (rule.destination) out.path = rule.destination;
      if (rule.run) out.run = rule.run;
      return out;
    });
  }
  return config;
}

async function apiJson(url, { method = 'GET', token, project, body } = {}) {
  const headers = {
    Authorization: `Bearer ${token}`,
    'X-Goog-User-Project': project
  };
  const init = { method, headers };
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
    init.body = JSON.stringify(body);
  }
  const res = await fetch(url, init);
  const text = await res.text();
  if (!res.ok) {
    throw new Error(`${method} ${url} failed (HTTP ${res.status}): ${text}`);
  }
  return text ? JSON.parse(text) : {};
}

async function uploadWithConcurrency(hashes, hashToGzip, uploadUrl, token, concurrency = 8) {
  let idx = 0;
  async function worker() {
    while (idx < hashes.length) {
      const current = idx++;
      const hash = hashes[current];
      const payload = hashToGzip.get(hash);
      const res = await fetch(`${uploadUrl}/${hash}`, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${token}`,
          'Content-Type': 'application/octet-stream'
        },
        body: payload
      });
      if (!res.ok) {
        const body = await res.text();
        throw new Error(`Upload ${hash} failed (HTTP ${res.status}): ${body}`);
      }
    }
  }
  const workers = Array.from({ length: Math.min(concurrency, hashes.length) }, () => worker());
  await Promise.all(workers);
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help || !args.project || !args.dir) {
    console.error('Usage: firebase-hosting-deploy.mjs --project <projectId> [--site <siteId>] --dir <repoDir> [--message <msg>]');
    process.exit(args.help ? 0 : 1);
  }

  const startedAt = Date.now();
  const project = args.project;
  const site = args.site || project;
  const repoDir = path.resolve(args.dir);
  const firebaseJsonPath = path.join(repoDir, 'firebase.json');
  const firebaseJson = JSON.parse(fs.readFileSync(firebaseJsonPath, 'utf8'));
  const hosting = Array.isArray(firebaseJson.hosting)
    ? firebaseJson.hosting.find((h) => h.site === site) || firebaseJson.hosting[0]
    : firebaseJson.hosting;

  if (!hosting || !hosting.public) {
    throw new Error(`No hosting.public configured in ${firebaseJsonPath}`);
  }

  const publicDir = path.resolve(repoDir, hosting.public);
  if (!fs.existsSync(publicDir)) {
    throw new Error(`Hosting public directory does not exist: ${publicDir}`);
  }

  const entries = walkFiles(publicDir);
  const files = {};
  const hashToGzip = new Map();
  for (const { urlPath, fullPath } of entries) {
    const raw = fs.readFileSync(fullPath);
    const gz = zlib.gzipSync(raw, { level: 6 });
    const hash = createHash('sha256').update(gz).digest('hex');
    files[urlPath] = hash;
    if (!hashToGzip.has(hash)) {
      hashToGzip.set(hash, gz);
    }
  }

  const token = execFileSync('gcloud', ['auth', 'print-access-token', '--quiet'], {
    encoding: 'utf8'
  }).trim();
  if (!token) {
    throw new Error('Failed to obtain access token via gcloud auth print-access-token');
  }

  const config = mapConfig(hosting);
  const version = await apiJson(`${API_BASE}/sites/${encodeURIComponent(site)}/versions`, {
    method: 'POST',
    token,
    project,
    body: { config }
  });

  const populated = await apiJson(`${API_BASE}/${version.name}:populateFiles`, {
    method: 'POST',
    token,
    project,
    body: { files }
  });

  const requiredHashes = populated.uploadRequiredHashes || [];
  if (requiredHashes.length > 0) {
    await uploadWithConcurrency(requiredHashes, hashToGzip, populated.uploadUrl, token, 8);
  }

  await apiJson(`${API_BASE}/${version.name}?update_mask=status`, {
    method: 'PATCH',
    token,
    project,
    body: { status: 'FINALIZED' }
  });

  const message = args.message || `Fast REST deploy (${new Date().toISOString()})`;
  await apiJson(
    `${API_BASE}/sites/${encodeURIComponent(site)}/releases?versionName=${encodeURIComponent(version.name)}`,
    {
      method: 'POST',
      token,
      project,
      body: { message }
    }
  );

  const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);
  console.log(`Deployed ${site}: uploaded ${requiredHashes.length}/${entries.length} files in ${elapsed}s`);
}

main().catch((err) => {
  console.error(err.message || err);
  process.exit(1);
});
