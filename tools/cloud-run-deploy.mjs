#!/usr/bin/env node
import { execFileSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import zlib from 'node:zlib';

const RUNTIME_BASE_IMAGE = 'eclipse-temurin:21-jre-noble';
const CACHE_DIR = path.join(os.homedir(), '.cache', 'ggp');
const DEPS_CACHE_FILE = path.join(CACHE_DIR, 'ar-deps-tags.json');

function parseArgs(argv) {
  const args = {
    region: 'us-central1',
    buildProject: 'ggp-database',
    tag: '2.0.0',
    buildOnly: false,
    dryRun: false
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--service') args.service = argv[++i];
    else if (a === '--project') args.project = argv[++i];
    else if (a === '--runtime-dir') args.runtimeDir = argv[++i];
    else if (a === '--static-dir') args.staticDir = argv[++i];
    else if (a === '--main-class') args.mainClass = argv[++i];
    else if (a === '--region') args.region = argv[++i];
    else if (a === '--build-project') args.buildProject = argv[++i];
    else if (a === '--tag') args.tag = argv[++i];
    else if (a === '--build-only') args.buildOnly = true;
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
  fs.writeFileSync(tmp, JSON.stringify(data, null, 2));
  fs.renameSync(tmp, filePath);
}

function sha256Hex(buf) {
  return createHash('sha256').update(buf).digest('hex');
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

function fmtBytes(bytes) {
  if (bytes >= 1024 * 1024) return `${(bytes / (1024 * 1024)).toFixed(2)} MiB`;
  if (bytes >= 1024) return `${(bytes / 1024).toFixed(1)} KiB`;
  return `${bytes} B`;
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

async function apiJson(url, { method = 'GET', token, project, body, allow404 = false } = {}) {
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
  if (allow404 && res.status === 404) {
    return null;
  }
  const text = await res.text();
  if (!res.ok) {
    throw new Error(`${method} ${url} failed (HTTP ${res.status}): ${text}`);
  }
  return text ? JSON.parse(text) : {};
}

async function uploadToGcs(bucket, objectName, dataBuffer, contentType, token, project) {
  const url = `https://storage.googleapis.com/upload/storage/v1/b/${encodeURIComponent(bucket)}/o?uploadType=media&name=${encodeURIComponent(objectName)}`;
  const res = await fetch(url, {
    method: 'POST',
    headers: {
      Authorization: `Bearer ${token}`,
      'X-Goog-User-Project': project,
      'Content-Type': contentType
    },
    body: dataBuffer
  });
  if (!res.ok) {
    const text = await res.text();
    throw new Error(`GCS upload gs://${bucket}/${objectName} failed (HTTP ${res.status}): ${text}`);
  }
  return res.json();
}

function splitTarPath(entryPath) {
  const normalized = entryPath.replace(/^\/+/, '');
  if (Buffer.byteLength(normalized, 'utf8') <= 100) {
    return { name: normalized, prefix: '' };
  }
  const maxTotal = 255;
  if (Buffer.byteLength(normalized, 'utf8') > maxTotal) {
    throw new Error(`Tar entry path exceeds USTAR limit (255 bytes): ${normalized}`);
  }
  // Split at the rightmost '/' where prefix <= 155 bytes and name <= 100 bytes.
  let splitIdx = -1;
  for (let i = 0; i < normalized.length; i++) {
    if (normalized[i] === '/') {
      const prefixBytes = Buffer.byteLength(normalized.slice(0, i), 'utf8');
      const nameBytes = Buffer.byteLength(normalized.slice(i + 1), 'utf8');
      if (prefixBytes <= 155 && nameBytes <= 100 && nameBytes > 0) {
        splitIdx = i;
      }
    }
  }
  if (splitIdx === -1) {
    throw new Error(`Cannot split tar path into USTAR prefix/name: ${normalized}`);
  }
  return {
    prefix: normalized.slice(0, splitIdx),
    name: normalized.slice(splitIdx + 1)
  };
}

function writeOctal(buf, offset, length, value) {
  const str = value.toString(8).padStart(length - 1, '0');
  buf.write(str, offset, length - 1, 'ascii');
  buf[offset + length - 1] = 0;
}

function createUstarHeader(entryPath, size, typeFlag, mode) {
  const header = Buffer.alloc(512, 0);
  const { name, prefix } = splitTarPath(entryPath);
  header.write(name, 0, 100, 'utf8');
  writeOctal(header, 100, 8, mode);
  writeOctal(header, 108, 8, 0); // uid
  writeOctal(header, 116, 8, 0); // gid
  writeOctal(header, 124, 12, size);
  writeOctal(header, 136, 12, 0); // deterministic mtime = 0
  header.fill(0x20, 148, 156); // checksum placeholder spaces
  header[156] = typeFlag.charCodeAt(0);
  header.write('ustar\0', 257, 6, 'ascii');
  header.write('00', 263, 2, 'ascii');
  header.write('root', 265, 32, 'ascii');
  header.write('root', 297, 32, 'ascii');
  if (prefix) {
    header.write(prefix, 345, 155, 'utf8');
  }
  let sum = 0;
  for (let i = 0; i < 512; i++) {
    sum += header[i];
  }
  const chksum = sum.toString(8).padStart(6, '0');
  header.write(chksum, 148, 6, 'ascii');
  header[154] = 0;
  header[155] = 0x20;
  return header;
}

function buildTarGz(entries) {
  // entries: Array<{ path: string, content?: Buffer, isDir?: boolean, mode?: number }>
  const sorted = [...entries].sort((a, b) => (a.path < b.path ? -1 : a.path > b.path ? 1 : 0));
  const chunks = [];
  for (const entry of sorted) {
    if (entry.isDir) {
      const dirPath = entry.path.endsWith('/') ? entry.path : `${entry.path}/`;
      chunks.push(createUstarHeader(dirPath, 0, '5', entry.mode ?? 0o755));
    } else {
      const data = entry.content || Buffer.alloc(0);
      chunks.push(createUstarHeader(entry.path, data.length, '0', entry.mode ?? 0o644));
      chunks.push(data);
      const rem = data.length % 512;
      if (rem !== 0) {
        chunks.push(Buffer.alloc(512 - rem, 0));
      }
    }
  }
  chunks.push(Buffer.alloc(1024, 0)); // EOF blocks
  return zlib.gzipSync(Buffer.concat(chunks), { level: 6 });
}

function collectFilesRecursive(dirPath, basePrefix, outDirs, outFiles, currentDir = dirPath) {
  outDirs.add(basePrefix);
  for (const entry of fs.readdirSync(currentDir, { withFileTypes: true })) {
    if (entry.name.startsWith('.')) continue;
    const full = path.join(currentDir, entry.name);
    const rel = path.relative(dirPath, full).split(path.sep).join('/');
    const tarPath = `${basePrefix}/${rel}`;
    if (entry.isDirectory()) {
      collectFilesRecursive(dirPath, basePrefix, outDirs, outFiles, full);
    } else if (entry.isFile()) {
      const parts = tarPath.split('/');
      for (let i = 1; i < parts.length; i++) {
        outDirs.add(parts.slice(0, i).join('/'));
      }
      outFiles.push({ path: tarPath, content: fs.readFileSync(full), mode: 0o644 });
    }
  }
}

function buildThinAppLayer(runtimeDir, firstPartyJars, staticDir) {
  const dirs = new Set(['app', 'app/app-libs']);
  const files = [
    { path: 'app/app.jar', content: fs.readFileSync(path.join(runtimeDir, 'app.jar')), mode: 0o644 }
  ];
  for (const jarName of firstPartyJars) {
    files.push({
      path: `app/app-libs/${jarName}`,
      content: fs.readFileSync(path.join(runtimeDir, 'libs', jarName)),
      mode: 0o644
    });
  }
  if (staticDir) {
    collectFilesRecursive(staticDir, 'app/static', dirs, files);
  }
  const entries = [
    ...[...dirs].map((d) => ({ path: d, isDir: true, mode: 0o755 })),
    ...files
  ];
  return { layerGz: buildTarGz(entries), fileCount: files.length };
}

function isFirstPartyJar(name) {
  return name.startsWith('ggp-cloud-common-') && name.endsWith('.jar');
}

function computeDepsHash(libsDir, thirdPartyJars, mainClass, hasStaticDir) {
  const h = createHash('sha256');
  h.update(`BASE_IMAGE=${RUNTIME_BASE_IMAGE}\n`);
  h.update(`MAIN_CLASS=${mainClass}\n`);
  h.update(`HAS_STATIC=${hasStaticDir ? '1' : '0'}\n`);
  h.update('JVM_FLAGS=v2-ram50-cc32\n');
  for (const jar of thirdPartyJars) {
    h.update(`${jar}:${sha256Hex(fs.readFileSync(path.join(libsDir, jar)))}\n`);
  }
  return h.digest('hex').slice(0, 12);
}

async function pollCloudBuild(buildProject, buildId, token, pollMs) {
  const url = `https://cloudbuild.googleapis.com/v1/projects/${buildProject}/builds/${buildId}`;
  while (true) {
    const build = await apiJson(url, { token, project: buildProject });
    if (build.status === 'SUCCESS') {
      return build;
    }
    if (build.status === 'FAILURE' || build.status === 'INTERNAL_ERROR' || build.status === 'TIMEOUT' || build.status === 'CANCELLED') {
      const logUrl = build.logUrl ? ` (logs: ${build.logUrl})` : '';
      throw new Error(`Cloud Build ${buildId} ended with status ${build.status}${logUrl}`);
    }
    await sleep(pollMs);
  }
}

async function buildDepsBaseImage(args, depsImage, depsHash, libsDir, thirdPartyJars, token) {
  const entries = [
    { path: 'libs', isDir: true, mode: 0o755 },
    ...thirdPartyJars.map((jar) => ({
      path: `libs/${jar}`,
      content: fs.readFileSync(path.join(libsDir, jar)),
      mode: 0o644
    }))
  ];
  const staticMkdir = args.staticDir ? ' /app/static' : '';
  const staticEnv = args.staticDir ? 'ENV GGP_STATIC_DIR=/app/static\n' : '';
  const dockerfile = `FROM ${RUNTIME_BASE_IMAGE}
WORKDIR /app
RUN groupadd -r ggp && useradd -r -g ggp ggp && mkdir -p /app/app-libs${staticMkdir} && chown -R ggp:ggp /app
COPY libs/ /app/libs/
ENV PORT=8080
${staticEnv}EXPOSE 8080
USER ggp
ENTRYPOINT ["java", "-Djava.awt.headless=true", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=50.0", "-XX:ReservedCodeCacheSize=32m", "-cp", "/app/app.jar:/app/app-libs/*:/app/libs/*", "${args.mainClass}"]
`;
  entries.push({ path: 'Dockerfile', content: Buffer.from(dockerfile, 'utf8'), mode: 0o644 });

  const t0 = Date.now();
  const sourceGz = buildTarGz(entries);
  const bucket = `${args.buildProject}_cloudbuild`;
  const objName = `source/deps-${args.service}-${depsHash}.tgz`;
  console.log(`==> Uploading deps build context (${fmtBytes(sourceGz.length)}) to gs://${bucket}/${objName}`);
  await uploadToGcs(bucket, objName, sourceGz, 'application/gzip', token, args.buildProject);

  const created = await apiJson(
    `https://cloudbuild.googleapis.com/v1/projects/${args.buildProject}/builds`,
    {
      method: 'POST',
      token,
      project: args.buildProject,
      body: {
        source: { storageSource: { bucket, object: objName } },
        steps: [
          { name: 'gcr.io/cloud-builders/docker', args: ['build', '-t', depsImage, '.'] }
        ],
        images: [depsImage],
        options: { logging: 'CLOUD_LOGGING_ONLY' }
      }
    }
  );
  const buildId = created.metadata?.build?.id || created.name?.split('/').pop();
  console.log(`==> Building cached deps base image ${depsImage} (build ${buildId})...`);
  await pollCloudBuild(args.buildProject, buildId, token, 1000);
  console.log(`  Built ${depsImage} in ${((Date.now() - t0) / 1000).toFixed(1)}s`);
}

async function tryDirectRegistryAppend(imageHost, repoPath, service, depsTag, appTag, layerGz, token) {
  const scope = `repository:${repoPath}/${service}-deps:pull repository:${repoPath}/${service}:pull,push`;
  const basic = Buffer.from(`oauth2accesstoken:${token}`).toString('base64');
  let tokRes;
  try {
    tokRes = await fetch(`https://${imageHost}/v2/token?service=${imageHost}&scope=${encodeURIComponent(scope)}`, {
      headers: { Authorization: `Basic ${basic}` }
    });
  } catch {
    return null;
  }
  if (!tokRes.ok) {
    return null;
  }
  const tokData = await tokRes.json();
  const regJwt = tokData.token || tokData.access_token;
  if (!regJwt) return null;

  const accept = [
    'application/vnd.oci.image.manifest.v1+json',
    'application/vnd.docker.distribution.manifest.v2+json'
  ].join(', ');
  const manifestRes = await fetch(`https://${imageHost}/v2/${repoPath}/${service}-deps/manifests/${depsTag}`, {
    headers: { Authorization: `Bearer ${regJwt}`, Accept: accept }
  });
  if (!manifestRes.ok) {
    return null;
  }
  const baseManifest = await manifestRes.json();
  if (!baseManifest.config?.digest || !Array.isArray(baseManifest.layers)) {
    return null;
  }

  const cfgRes = await fetch(`https://${imageHost}/v2/${repoPath}/${service}-deps/blobs/${baseManifest.config.digest}`, {
    headers: { Authorization: `Bearer ${regJwt}` }
  });
  if (!cfgRes.ok) return null;
  const baseConfig = await cfgRes.json();

  const layerRaw = zlib.gunzipSync(layerGz);
  const diffId = `sha256:${sha256Hex(layerRaw)}`;
  const layerDigest = `sha256:${sha256Hex(layerGz)}`;

  const newConfig = {
    ...baseConfig,
    created: new Date(0).toISOString(),
    rootfs: {
      ...baseConfig.rootfs,
      diff_ids: [...(baseConfig.rootfs?.diff_ids || []), diffId]
    },
    history: [
      ...(baseConfig.history || []),
      { created: new Date(0).toISOString(), created_by: 'ggp fast layer append' }
    ]
  };
  const newConfigBuf = Buffer.from(JSON.stringify(newConfig), 'utf8');
  const newConfigDigest = `sha256:${sha256Hex(newConfigBuf)}`;

  const uploadBlob = async (digest, buf, mountFrom = null) => {
    const head = await fetch(`https://${imageHost}/v2/${repoPath}/${service}/blobs/${digest}`, {
      method: 'HEAD',
      headers: { Authorization: `Bearer ${regJwt}` }
    });
    if (head.ok) return;
    const mountQ = mountFrom ? `?mount=${encodeURIComponent(digest)}&from=${encodeURIComponent(mountFrom)}` : '';
    const init = await fetch(`https://${imageHost}/v2/${repoPath}/${service}/blobs/uploads/${mountQ}`, {
      method: 'POST',
      headers: { Authorization: `Bearer ${regJwt}` }
    });
    if (init.status === 201) return;
    if (!init.ok) {
      throw new Error(`Registry upload init failed (HTTP ${init.status})`);
    }
    let uploadUrl = init.headers.get('location');
    if (uploadUrl.startsWith('/')) {
      uploadUrl = `https://${imageHost}${uploadUrl}`;
    }
    const sep = uploadUrl.includes('?') ? '&' : '?';
    const put = await fetch(`${uploadUrl}${sep}digest=${encodeURIComponent(digest)}`, {
      method: 'PUT',
      headers: {
        Authorization: `Bearer ${regJwt}`,
        'Content-Type': 'application/octet-stream'
      },
      body: buf
    });
    if (!put.ok) {
      throw new Error(`Registry blob PUT ${digest} failed (HTTP ${put.status})`);
    }
  };

  // Cross-repo mount base layers & upload new layer + config
  await Promise.all([
    ...baseManifest.layers.map((l) => uploadBlob(l.digest, null, `${repoPath}/${service}-deps`)),
    uploadBlob(layerDigest, layerGz),
    uploadBlob(newConfigDigest, newConfigBuf)
  ]);

  const newManifest = {
    schemaVersion: 2,
    mediaType: baseManifest.mediaType || 'application/vnd.docker.distribution.manifest.v2+json',
    config: {
      mediaType: baseManifest.config.mediaType,
      size: newConfigBuf.length,
      digest: newConfigDigest
    },
    layers: [
      ...baseManifest.layers,
      {
        mediaType: 'application/vnd.docker.image.rootfs.diff.tar.gzip',
        size: layerGz.length,
        digest: layerDigest
      }
    ]
  };
  const newManifestBuf = Buffer.from(JSON.stringify(newManifest), 'utf8');
  const putManifest = await fetch(`https://${imageHost}/v2/${repoPath}/${service}/manifests/${appTag}`, {
    method: 'PUT',
    headers: {
      Authorization: `Bearer ${regJwt}`,
      'Content-Type': newManifest.mediaType
    },
    body: newManifestBuf
  });
  if (!putManifest.ok) {
    throw new Error(`Registry manifest PUT failed (HTTP ${putManifest.status})`);
  }
  return putManifest.headers.get('docker-content-digest') || `sha256:${sha256Hex(newManifestBuf)}`;
}

async function appendViaCraneCloudBuild(args, depsImage, appImage, layerGz, token) {
  const layerSha = sha256Hex(layerGz).slice(0, 12);
  const sourceGz = buildTarGz([
    { path: 'layer.tar.gz', content: layerGz, mode: 0o644 }
  ]);
  const bucket = `${args.buildProject}_cloudbuild`;
  const objName = `fast-layers/${args.service}-${layerSha}.tgz`;
  const t0 = Date.now();
  await uploadToGcs(bucket, objName, sourceGz, 'application/gzip', token, args.buildProject);

  const created = await apiJson(
    `https://cloudbuild.googleapis.com/v1/projects/${args.buildProject}/builds`,
    {
      method: 'POST',
      token,
      project: args.buildProject,
      body: {
        source: { storageSource: { bucket, object: objName } },
        steps: [
          {
            name: 'gcr.io/go-containerregistry/crane',
            args: ['append', '-b', depsImage, '-f', 'layer.tar.gz', '-t', appImage]
          }
        ],
        options: { logging: 'CLOUD_LOGGING_ONLY' }
      }
    }
  );
  const buildId = created.metadata?.build?.id || created.name?.split('/').pop();
  console.log(`==> Appending thin layer via crane in Cloud Build (${buildId})...`);
  await pollCloudBuild(args.buildProject, buildId, token, 500);
  console.log(`  crane append finished in ${((Date.now() - t0) / 1000).toFixed(1)}s`);
}

async function fetchImageDigest(args, token) {
  const url = `https://artifactregistry.googleapis.com/v1/projects/${args.buildProject}/locations/${args.region}/repositories/ggp-images/packages/${encodeURIComponent(args.service)}/tags/${encodeURIComponent(args.tag)}`;
  const tagInfo = await apiJson(url, { token, project: args.buildProject });
  const match = /\/versions\/(sha256:[0-9a-f]{64})$/.exec(tagInfo.version || '');
  if (!match) {
    throw new Error(`Could not extract sha256 digest from Artifact Registry tag response: ${JSON.stringify(tagInfo)}`);
  }
  return match[1];
}

async function deployCloudRunRevision(args, imageByDigest, token) {
  const svcUrl = `https://run.googleapis.com/v2/projects/${args.project}/locations/${args.region}/services/${encodeURIComponent(args.service)}`;
  const svc = await apiJson(svcUrl, { token, project: args.project });
  const template = structuredClone(svc.template || {});
  delete template.revision;
  if (!Array.isArray(template.containers) || template.containers.length === 0) {
    throw new Error(`Service ${args.service} has no template.containers`);
  }
  template.containers[0].image = imageByDigest;

  const t0 = Date.now();
  const op = await apiJson(`${svcUrl}?updateMask=template`, {
    method: 'PATCH',
    token,
    project: args.project,
    body: { template }
  });
  const opUrl = `https://run.googleapis.com/v2/${op.name}`;
  while (true) {
    const state = await apiJson(opUrl, { token, project: args.project });
    if (state.done) {
      if (state.error) {
        throw new Error(`Cloud Run deploy failed: ${JSON.stringify(state.error)}`);
      }
      break;
    }
    await sleep(500);
  }
  console.log(`  Cloud Run revision ready in ${((Date.now() - t0) / 1000).toFixed(1)}s`);
}

async function main() {
  const args = parseArgs(process.argv.slice(2));
  if (args.help || !args.service || !args.project || !args.runtimeDir || !args.mainClass) {
    console.error(
      'Usage: cloud-run-deploy.mjs --service <svc> --project <proj> --runtime-dir <dir> [--static-dir <dir>] --main-class <fqcn> [--region us-central1] [--build-project ggp-database] [--tag 2.0.0] [--build-only] [--dry-run]'
    );
    process.exit(args.help ? 0 : 1);
  }

  const startedAt = Date.now();
  const runtimeDir = path.resolve(args.runtimeDir);
  const libsDir = path.join(runtimeDir, 'libs');
  const staticDir = args.staticDir ? path.resolve(args.staticDir) : null;
  if (!fs.existsSync(path.join(runtimeDir, 'app.jar')) || !fs.existsSync(libsDir)) {
    throw new Error(`Missing app.jar or libs/ in ${runtimeDir}`);
  }
  if (staticDir && !fs.existsSync(staticDir)) {
    throw new Error(`Static directory does not exist: ${staticDir}`);
  }

  const allJars = fs.readdirSync(libsDir).filter((f) => f.endsWith('.jar')).sort();
  const firstPartyJars = allJars.filter(isFirstPartyJar);
  const thirdPartyJars = allJars.filter((f) => !isFirstPartyJar(f));

  const depsHash = computeDepsHash(libsDir, thirdPartyJars, args.mainClass, Boolean(staticDir));
  const imageHost = `${args.region}-docker.pkg.dev`;
  const repoPath = `${args.buildProject}/ggp-images`;
  const imageRepo = `${imageHost}/${repoPath}`;
  const depsImage = `${imageRepo}/${args.service}-deps:${depsHash}`;
  const appImage = `${imageRepo}/${args.service}:${args.tag}`;

  const { layerGz, fileCount } = buildThinAppLayer(runtimeDir, firstPartyJars, staticDir);
  const token = getAccessToken();

  const depsCacheKey = `${args.service}:${depsHash}`;
  const depsCache = readJsonSafe(DEPS_CACHE_FILE, {});
  let depsHit = Boolean(depsCache[depsCacheKey]);
  if (!depsHit) {
    const tagUrl = `https://artifactregistry.googleapis.com/v1/projects/${args.buildProject}/locations/${args.region}/repositories/ggp-images/packages/${encodeURIComponent(`${args.service}-deps`)}/tags/${encodeURIComponent(depsHash)}`;
    const existing = await apiJson(tagUrl, { token, project: args.buildProject, allow404: true });
    if (existing) {
      depsHit = true;
      depsCache[depsCacheKey] = new Date().toISOString();
      writeJsonAtomic(DEPS_CACHE_FILE, depsCache);
    }
  }

  if (args.dryRun) {
    const elapsed = ((Date.now() - startedAt) / 1000).toFixed(1);
    console.log(
      `[DRY-RUN] ${args.service}: depsHash=${depsHash} (${depsHit ? 'CACHE HIT' : 'MISS - would build'}), thirdParty=${thirdPartyJars.length} jars, thinLayer=${fmtBytes(layerGz.length)} (${fileCount} files), target=${appImage} (${elapsed}s)`
    );
    return;
  }

  if (!depsHit) {
    await buildDepsBaseImage(args, depsImage, depsHash, libsDir, thirdPartyJars, token);
    depsCache[depsCacheKey] = new Date().toISOString();
    writeJsonAtomic(DEPS_CACHE_FILE, depsCache);
  } else {
    console.log(`==> Reusing cached deps image ${depsImage}`);
  }

  console.log(`==> Thin app layer ready: ${fmtBytes(layerGz.length)} (${fileCount} files)`);
  let digest = await tryDirectRegistryAppend(imageHost, repoPath, args.service, depsHash, args.tag, layerGz, token);
  if (digest) {
    console.log(`  Direct Registry v2 append succeeded (${digest})`);
  } else {
    await appendViaCraneCloudBuild(args, depsImage, appImage, layerGz, token);
    digest = await fetchImageDigest(args, token);
  }

  const imageByDigest = `${imageRepo}/${args.service}@${digest}`;
  if (args.buildOnly) {
    console.log(`Built ${imageByDigest} in ${((Date.now() - startedAt) / 1000).toFixed(1)}s`);
    return;
  }

  console.log(`==> Deploying ${args.service} (${args.project}/${args.region}) -> ${imageByDigest}`);
  await deployCloudRunRevision(args, imageByDigest, token);
  console.log(`${args.service} deploy total: ${((Date.now() - startedAt) / 1000).toFixed(1)}s`);
}

main().catch((err) => {
  console.error(err.message || err);
  process.exit(1);
});
