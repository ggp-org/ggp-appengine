#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const PROJECT = 'ggp-database';
const REGION = 'us-central1';
const REPO = 'maven-central-cache';
const API_BASE = 'https://artifactregistry.googleapis.com/v1';
const CHECKSUM_EXTS = new Set(['md5', 'sha1', 'sha256', 'sha512']);
const CONCURRENCY = 32;

function parseArgs(argv) {
  const args = { force: false };
  for (const a of argv) {
    if (a === '--force') args.force = true;
    else if (a === '--help' || a === '-h') args.help = true;
    else throw new Error(`Unknown argument: ${a}`);
  }
  return args;
}

function getAccessToken() {
  const token = execFileSync('gcloud', ['auth', 'print-access-token', '--quiet'], {
    encoding: 'utf8'
  }).trim();
  if (!token) {
    throw new Error('Failed to obtain access token via gcloud auth print-access-token');
  }
  return token;
}

async function listAllFiles(token) {
  const items = [];
  let pageToken = '';
  do {
    const q = pageToken ? `&pageToken=${encodeURIComponent(pageToken)}` : '';
    const url = `${API_BASE}/projects/${PROJECT}/locations/${REGION}/repositories/${REPO}/files?pageSize=1000${q}`;
    const res = await fetch(url, {
      headers: {
        Authorization: `Bearer ${token}`,
        'X-Goog-User-Project': PROJECT
      }
    });
    if (!res.ok) {
      const text = await res.text();
      throw new Error(`Listing ${REPO} files failed (HTTP ${res.status}): ${text}`);
    }
    const data = await res.json();
    for (const f of data.files || []) {
      items.push(f);
    }
    pageToken = data.nextPageToken || '';
  } while (pageToken);
  return items;
}

async function downloadOne(item, token) {
  const url = `${API_BASE}/${item.name}:download?alt=media`;
  let lastErr = null;
  for (let attempt = 0; attempt < 3; attempt++) {
    try {
      const res = await fetch(url, {
        headers: {
          Authorization: `Bearer ${token}`,
          'X-Goog-User-Project': PROJECT
        }
      });
      if (!res.ok) {
        if (res.status >= 500 && attempt < 2) {
          await new Promise((r) => setTimeout(r, 200 * (attempt + 1)));
          continue;
        }
        throw new Error(`HTTP ${res.status} downloading ${item.relPath}`);
      }
      const buf = Buffer.from(await res.arrayBuffer());
      fs.mkdirSync(path.dirname(item.destPath), { recursive: true });
      const tmp = `${item.destPath}.${process.pid}.tmp`;
      fs.writeFileSync(tmp, buf);
      fs.renameSync(tmp, item.destPath);
      return buf.length;
    } catch (err) {
      lastErr = err;
      if (attempt < 2) {
        await new Promise((r) => setTimeout(r, 200 * (attempt + 1)));
      }
    }
  }
  throw lastErr;
}

function normalizeMavenPath(relPath) {
  const parts = relPath.split('/');
  if (parts.length < 3) return relPath;
  const file = parts[parts.length - 1];
  const version = parts[parts.length - 2];
  const vIdx = file.lastIndexOf(`-${version}`);
  if (vIdx <= 0) return relPath;
  const artifactId = file.slice(0, vIdx);
  if (!artifactId.includes('.')) return relPath;
  const artParts = artifactId.split('.');
  const dirStart = parts.length - 2 - artParts.length;
  if (dirStart < 1) return relPath;
  const actualSegs = parts.slice(dirStart, parts.length - 2);
  if (actualSegs.every((s, i) => s === artParts[i])) {
    return [...parts.slice(0, dirStart), artifactId, version, file].join('/');
  }
  return relPath;
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help) {
    console.log('Usage: sync-maven-cache.mjs [--force]');
    return;
  }

  const mirrorDir = process.env.GGP_AR_MIRROR_DIR || path.join(os.homedir(), '.cache', 'ggp', 'ar-m2-mirror');
  const stampFile = path.join(mirrorDir, '.synced-v1');
  if (!args.force && fs.existsSync(stampFile)) {
    console.log('[CACHED] maven:ar-mirror 0.0s');
    return;
  }

  const startedAt = Date.now();
  fs.mkdirSync(mirrorDir, { recursive: true });
  const token = getAccessToken();
  const files = await listAllFiles(token);

  const artifacts = [];
  const toDownload = [];
  for (const f of files) {
    const marker = '/files/';
    const idx = f.name.indexOf(marker);
    if (idx === -1) continue;
    const encodedRel = f.name.slice(idx + marker.length);
    const rawRelPath = decodeURIComponent(encodedRel);
    if (rawRelPath.includes('..') || rawRelPath.startsWith('/')) {
      throw new Error(`Refusing unsafe relative path from registry: ${rawRelPath}`);
    }
    const relPath = normalizeMavenPath(rawRelPath);
    const ext = path.extname(relPath).slice(1).toLowerCase();
    if (CHECKSUM_EXTS.has(ext)) continue;

    const destPath = path.join(mirrorDir, relPath);
    const resolved = path.resolve(destPath);
    if (!resolved.startsWith(path.resolve(mirrorDir) + path.sep)) {
      throw new Error(`Refusing path escaping mirror directory: ${relPath}`);
    }
    const expectedSize = Number(f.sizeBytes || 0);
    artifacts.push({ name: f.name, relPath, destPath: resolved, expectedSize });

    let upToDate = false;
    if (expectedSize > 0 && fs.existsSync(resolved)) {
      try {
        upToDate = fs.statSync(resolved).size === expectedSize;
      } catch {
        upToDate = false;
      }
    }
    if (!upToDate) {
      toDownload.push({ name: f.name, relPath, destPath: resolved, expectedSize });
    }
  }

  let nextIdx = 0;
  let downloadedBytes = 0;
  async function worker() {
    while (nextIdx < toDownload.length) {
      const current = nextIdx++;
      downloadedBytes += await downloadOne(toDownload[current], token);
    }
  }
  if (toDownload.length > 0) {
    await Promise.all(
      Array.from({ length: Math.min(CONCURRENCY, toDownload.length) }, () => worker())
    );
  }

  fs.writeFileSync(stampFile, `${new Date().toISOString()}\n${artifacts.length} files\n`);
  const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);
  const mib = (downloadedBytes / (1024 * 1024)).toFixed(2);
  console.log(
    `Synced maven-central-cache mirror: downloaded ${toDownload.length}/${artifacts.length} files (${mib} MiB) in ${elapsed}s`
  );
}

main().catch((err) => {
  console.error(err.message || err);
  process.exit(1);
});
