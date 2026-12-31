#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';

const CACHE_DIR = path.join(os.homedir(), '.cache', 'ggp');
const SHA1_CACHE_FILE = path.join(CACHE_DIR, 'file-sha1-cache.json');

function parseArgs(argv) {
  const args = { version: 'v2-java21', dryRun: false };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--service') args.service = argv[++i];
    else if (a === '--project') args.project = argv[++i];
    else if (a === '--app-yaml') args.appYaml = argv[++i];
    else if (a === '--runtime-dir') args.runtimeDir = argv[++i];
    else if (a === '--ui-dist') args.uiDist = argv[++i];
    else if (a === '--version') args.version = argv[++i];
    else if (a === '--dry-run') args.dryRun = true;
    else if (a === '--help' || a === '-h') args.help = true;
    else throw new Error(`Unknown argument: ${a}`);
  }
  return args;
}

function readJsonSafe(filePath, fallback) {
  try {
    return JSON.parse(fs.readFileSync(filePath, 'utf8'));
  } catch {
    return fallback;
  }
}

function writeJsonAtomic(filePath, data) {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  const tmp = `${filePath}.${process.pid}.tmp`;
  fs.writeFileSync(tmp, JSON.stringify(data));
  fs.renameSync(tmp, filePath);
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function fmtBytes(bytes) {
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${bytes} B`;
}

function unquote(val) {
  const trimmed = val.trim();
  if ((trimmed.startsWith('"') && trimmed.endsWith('"')) || (trimmed.startsWith("'") && trimmed.endsWith("'"))) {
    return trimmed.slice(1, -1);
  }
  return trimmed;
}

function parseAppYaml(text) {
  const parsed = {
    service: 'default',
    runtime: 'java21',
    instanceClass: 'F1',
    serviceAccount: '',
    entrypoint: '',
    minInstances: 0,
    maxInstances: 3,
    maxConcurrentRequests: null,
    maxIdleInstances: null,
    minPendingLatency: '',
    targetCpuUtilization: null,
    targetThroughputUtilization: null,
    envVariables: {}
  };
  let section = '';
  for (const rawLine of text.split(/\r?\n/)) {
    const trimmed = rawLine.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const indent = rawLine.length - rawLine.trimStart().length;
    if (indent === 0) {
      section = '';
      const idx = trimmed.indexOf(':');
      if (idx === -1) continue;
      const key = trimmed.slice(0, idx).trim();
      const val = trimmed.slice(idx + 1).trim();
      if (key === 'service') parsed.service = unquote(val) || 'default';
      else if (key === 'runtime') parsed.runtime = unquote(val);
      else if (key === 'instance_class') parsed.instanceClass = unquote(val);
      else if (key === 'service_account') parsed.serviceAccount = unquote(val);
      else if (key === 'entrypoint') parsed.entrypoint = unquote(val);
      else if (key === 'automatic_scaling') section = 'automatic_scaling';
      else if (key === 'env_variables') section = 'env_variables';
      else if (key === 'handlers') section = 'handlers';
    } else if (section === 'automatic_scaling') {
      const idx = trimmed.indexOf(':');
      if (idx === -1) continue;
      const key = trimmed.slice(0, idx).trim();
      const val = unquote(trimmed.slice(idx + 1));
      if (key === 'min_instances') parsed.minInstances = Number.parseInt(val, 10) || 0;
      else if (key === 'max_instances') parsed.maxInstances = Number.parseInt(val, 10) || 3;
      else if (key === 'max_concurrent_requests') parsed.maxConcurrentRequests = Number.parseInt(val, 10);
      else if (key === 'max_idle_instances') parsed.maxIdleInstances = Number.parseInt(val, 10);
      else if (key === 'min_pending_latency') parsed.minPendingLatency = val;
      else if (key === 'target_cpu_utilization') parsed.targetCpuUtilization = Number.parseFloat(val);
      else if (key === 'target_throughput_utilization') parsed.targetThroughputUtilization = Number.parseFloat(val);
    } else if (section === 'env_variables') {
      const idx = trimmed.indexOf(':');
      if (idx === -1) continue;
      const key = trimmed.slice(0, idx).trim();
      const val = unquote(trimmed.slice(idx + 1));
      parsed.envVariables[key] = val;
    }
  }
  return parsed;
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

async function apiJson(url, { method = 'GET', token, tokenRef, project, body, allow404 = false } = {}) {
  let attempt = 0;
  while (true) {
    attempt++;
    const activeToken = tokenRef ? tokenRef.value : token;
    const headers = {
      Authorization: `Bearer ${activeToken}`,
      'X-Goog-User-Project': project
    };
    const init = { method, headers };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }
    const res = await fetch(url, init);
    if (allow404 && res.status === 404) {
      return null;
    }
    const text = await res.text();
    if (!res.ok) {
      if ((res.status === 401 || res.status === 403) && attempt === 1 && tokenRef) {
        tokenRef.value = getAccessToken();
        continue;
      }
      throw new Error(`${method} ${url} failed (HTTP ${res.status}): ${text}`);
    }
    return text ? JSON.parse(text) : {};
  }
}

function collectFiles(rootDir, deployPrefix, map, currentDir = rootDir) {
  for (const entry of fs.readdirSync(currentDir, { withFileTypes: true })) {
    if (entry.name.startsWith('.')) continue;
    const full = path.join(currentDir, entry.name);
    if (entry.isDirectory()) {
      collectFiles(rootDir, deployPrefix, map, full);
    } else if (entry.isFile()) {
      const rel = path.relative(rootDir, full).split(path.sep).join('/');
      map.set(`${deployPrefix}/${rel}`, full);
    }
  }
}

async function listStagedSha1s(bucket, token, project) {
  const set = new Set();
  let pageToken = '';
  do {
    const tokenQ = pageToken ? `&pageToken=${encodeURIComponent(pageToken)}` : '';
    const url = `https://storage.googleapis.com/storage/v1/b/${encodeURIComponent(bucket)}/o?fields=items(name),nextPageToken&maxResults=1000${tokenQ}`;
    const data = await apiJson(url, { token, project });
    for (const item of data.items || []) {
      if (/^[0-9a-f]{40}$/.test(item.name)) {
        set.add(item.name);
      }
    }
    pageToken = data.nextPageToken || '';
  } while (pageToken);
  return set;
}

async function uploadMissingBlobs(bucket, items, token, project, concurrency = 8) {
  let idx = 0;
  async function worker() {
    while (idx < items.length) {
      const current = idx++;
      const { sha1, fullPath } = items[current];
      const url = `https://storage.googleapis.com/upload/storage/v1/b/${encodeURIComponent(bucket)}/o?uploadType=media&name=${encodeURIComponent(sha1)}`;
      const res = await fetch(url, {
        method: 'POST',
        headers: {
          Authorization: `Bearer ${token}`,
          'X-Goog-User-Project': project,
          'Content-Type': 'application/octet-stream'
        },
        body: fs.readFileSync(fullPath)
      });
      if (!res.ok) {
        const text = await res.text();
        throw new Error(`Upload gs://${bucket}/${sha1} failed (HTTP ${res.status}): ${text}`);
      }
    }
  }
  await Promise.all(Array.from({ length: Math.min(concurrency, items.length) }, () => worker()));
}

async function pollAppEngineOpWithRefresh(opName, tokenRef, project) {
  const url = `https://appengine.googleapis.com/v1/${opName}`;
  while (true) {
    const state = await apiJson(url, { tokenRef, project });
    if (state.done) {
      if (state.error) {
        throw new Error(`App Engine operation ${opName} failed: ${JSON.stringify(state.error)}`);
      }
      return state;
    }
    await sleep(800);
  }
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help || !args.service || !args.project || !args.appYaml || !args.runtimeDir) {
    console.error(
      'Usage: appengine-deploy.mjs --service <svc> --project <proj> --app-yaml <path> --runtime-dir <dir> [--ui-dist <dir>] [--version v2-java21] [--dry-run]'
    );
    process.exit(args.help ? 0 : 1);
  }

  const startedAt = Date.now();
  const appYamlPath = path.resolve(args.appYaml);
  const runtimeDir = path.resolve(args.runtimeDir);
  const uiDist = args.uiDist ? path.resolve(args.uiDist) : null;

  const parsed = parseAppYaml(fs.readFileSync(appYamlPath, 'utf8'));
  const fileMap = new Map();
  fileMap.set('app.yaml', appYamlPath);
  const appJarPath = path.join(runtimeDir, 'app.jar');
  const libsDir = path.join(runtimeDir, 'libs');
  if (!fs.existsSync(appJarPath) || !fs.existsSync(libsDir)) {
    throw new Error(`Missing app.jar or libs/ in ${runtimeDir}`);
  }
  fileMap.set('app.jar', appJarPath);
  for (const name of fs.readdirSync(libsDir).sort()) {
    if (name.endsWith('.jar')) {
      fileMap.set(`libs/${name}`, path.join(libsDir, name));
    }
  }
  const warRootZip = path.join(runtimeDir, 'war-root.zip');
  if (fs.existsSync(warRootZip)) {
    fileMap.set('war-root.zip', warRootZip);
  }
  if (uiDist) {
    if (!fs.existsSync(uiDist)) {
      throw new Error(`UI dist directory does not exist: ${uiDist}`);
    }
    collectFiles(uiDist, 'ui/dist', fileMap);
  }

  // SHA-1 hashing with persistent (size, mtimeMs) cache
  const sha1Cache = readJsonSafe(SHA1_CACHE_FILE, {});
  const sha1ToEntry = new Map();
  const deploymentFiles = {};
  const bucket = `staging.${args.project}.appspot.com`;
  let hashHits = 0;

  for (const [deployPath, fullPath] of [...fileMap.entries()].sort((a, b) => (a[0] < b[0] ? -1 : 1))) {
    const stat = fs.statSync(fullPath);
    const cached = sha1Cache[fullPath];
    let sha1;
    if (cached && cached.size === stat.size && cached.mtimeMs === stat.mtimeMs && /^[0-9a-f]{40}$/.test(cached.sha1)) {
      sha1 = cached.sha1;
      hashHits++;
    } else {
      sha1 = createHash('sha1').update(fs.readFileSync(fullPath)).digest('hex');
      sha1Cache[fullPath] = { size: stat.size, mtimeMs: stat.mtimeMs, sha1 };
    }
    deploymentFiles[deployPath] = {
      sourceUrl: `https://storage.googleapis.com/${bucket}/${sha1}`,
      sha1Sum: sha1
    };
    if (!sha1ToEntry.has(sha1)) {
      sha1ToEntry.set(sha1, { sha1, fullPath, size: stat.size });
    }
  }
  writeJsonAtomic(SHA1_CACHE_FILE, sha1Cache);

  const tokenRef = { value: getAccessToken() };
  const aeService = parsed.service || 'default';
  const stagedCacheFile = path.join(CACHE_DIR, `gae-staged-${args.project}.json`);
  let stagedSet = new Set(readJsonSafe(stagedCacheFile, []));
  let missing = [...sha1ToEntry.values()].filter((e) => !stagedSet.has(e.sha1));

  if (missing.length > 0) {
    const remoteSet = await listStagedSha1s(bucket, tokenRef.value, args.project);
    stagedSet = new Set([...stagedSet, ...remoteSet]);
    writeJsonAtomic(stagedCacheFile, [...stagedSet]);
    missing = [...sha1ToEntry.values()].filter((e) => !stagedSet.has(e.sha1));
  }

  const missingBytes = missing.reduce((sum, e) => sum + e.size, 0);
  if (args.dryRun) {
    const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);
    console.log(
      `[DRY-RUN] ${args.service} (${args.project}/${aeService}/${args.version}): ${fileMap.size} files (${hashHits} sha1 cache hits, ${sha1ToEntry.size - missing.length}/${sha1ToEntry.size} blobs already in GCS), ${missing.length} to upload (${fmtBytes(missingBytes)}) (${elapsed}s)`
    );
    return;
  }

  if (missing.length > 0) {
    console.log(`==> Uploading ${missing.length} new blob(s) (${fmtBytes(missingBytes)}) to gs://${bucket}`);
    await uploadMissingBlobs(bucket, missing, tokenRef.value, args.project, 8);
    for (const e of missing) {
      stagedSet.add(e.sha1);
    }
    writeJsonAtomic(stagedCacheFile, [...stagedSet]);
  } else {
    console.log(`==> All ${sha1ToEntry.size} blob(s) already cached in gs://${bucket}`);
  }

  const schedulerSettings = {
    minInstances: parsed.minInstances,
    maxInstances: parsed.maxInstances
  };
  if (parsed.targetCpuUtilization !== null && !Number.isNaN(parsed.targetCpuUtilization)) {
    schedulerSettings.targetCpuUtilization = parsed.targetCpuUtilization;
  }
  if (parsed.targetThroughputUtilization !== null && !Number.isNaN(parsed.targetThroughputUtilization)) {
    schedulerSettings.targetThroughputUtilization = parsed.targetThroughputUtilization;
  }
  const automaticScaling = {
    standardSchedulerSettings: schedulerSettings
  };
  if (parsed.maxConcurrentRequests !== null && !Number.isNaN(parsed.maxConcurrentRequests)) {
    automaticScaling.maxConcurrentRequests = parsed.maxConcurrentRequests;
  }
  if (parsed.maxIdleInstances !== null && !Number.isNaN(parsed.maxIdleInstances)) {
    automaticScaling.maxIdleInstances = parsed.maxIdleInstances;
  }
  if (parsed.minPendingLatency) {
    automaticScaling.minPendingLatency = parsed.minPendingLatency;
  }

  const versionPayload = {
    id: args.version,
    runtime: parsed.runtime,
    instanceClass: parsed.instanceClass,
    threadsafe: true,
    entrypoint: { shell: parsed.entrypoint },
    automaticScaling,
    handlers: [
      {
        urlRegex: '/.*',
        script: { scriptPath: 'auto' },
        securityLevel: 'SECURE_OPTIONAL',
        login: 'LOGIN_OPTIONAL',
        authFailAction: 'AUTH_FAIL_ACTION_REDIRECT'
      }
    ],
    envVariables: parsed.envVariables,
    deployment: { files: deploymentFiles }
  };
  if (parsed.serviceAccount) {
    versionPayload.serviceAccount = parsed.serviceAccount;
  }

  console.log(`==> Creating App Engine version ${args.project}/${aeService}/${args.version} (${fileMap.size} files)...`);
  const createStart = Date.now();
  const [serviceJsonRaw, createOp] = await Promise.all([
    apiJson(`https://appengine.googleapis.com/v1/apps/${args.project}/services/${aeService}`, {
      tokenRef,
      project: args.project,
      allow404: true
    }),
    apiJson(`https://appengine.googleapis.com/v1/apps/${args.project}/services/${aeService}/versions`, {
      method: 'POST',
      tokenRef,
      project: args.project,
      body: versionPayload
    })
  ]);
  const serviceJson = serviceJsonRaw || {};

  await pollAppEngineOpWithRefresh(createOp.name, tokenRef, args.project);
  console.log(`  Version created in ${((Date.now() - createStart) / 1000).toFixed(1)}s`);

  const currentAlloc = serviceJson.split?.allocations?.[args.version];
  if (currentAlloc !== 1) {
    console.log(`==> Promoting traffic to ${aeService}/${args.version}...`);
    const patchOp = await apiJson(
      `https://appengine.googleapis.com/v1/apps/${args.project}/services/${aeService}?updateMask=split`,
      {
        method: 'PATCH',
        tokenRef,
        project: args.project,
        body: { split: { allocations: { [args.version]: 1.0 } } }
      }
    );
    await pollAppEngineOpWithRefresh(patchOp.name, tokenRef, args.project);
  } else {
    console.log(`  ${aeService}/${args.version} already serves 100% traffic; skipped redundant promote call.`);
  }

  console.log(`${args.service} deploy total: ${((Date.now() - startedAt) / 1000).toFixed(1)}s`);
}

main().catch((err) => {
  console.error(err.message || err);
  process.exit(1);
});
