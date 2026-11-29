'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const util = require('node:util');
const path = require('node:path');

function registryUrl(value) {
  const url = new URL(value);
  if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash
      || !/^\/repository\/[A-Za-z0-9._-]+\/?$/.test(url.pathname)) {
    throw new Error('프로젝트에 등록된 내부 npm 저장소 주소가 올바르지 않습니다.');
  }
  return url.href.endsWith('/') ? url.href : `${url.href}/`;
}

function internalTarball(value, registry) {
  const source = new URL(value);
  const alreadyInternal = source.href.startsWith(registry);
  const archivePath = alreadyInternal ? source.pathname.slice(new URL(registry).pathname.length - 1) : source.pathname;
  if (source.username || source.password || source.search || !/^\/(?:@[^/]+\/)?[^/]+\/-\/[^/]+\.tgz$/.test(archivePath)
      || /%(?:00|2e|2f|5c)/i.test(archivePath)) {
    throw new Error('lock 파일에 지원하지 않는 패키지 주소가 있습니다.');
  }
  if (alreadyInternal) return value;
  if (!['https://registry.npmjs.org', 'https://registry.yarnpkg.com'].includes(source.origin)) {
    throw new Error('lock 파일에 승인된 npm 저장소 이외의 주소가 있습니다.');
  }
  return `${registry}${source.pathname.slice(1)}${source.hash}`;
}

function hasIntegrity(value) {
  const lengths = {sha1: 20, sha256: 32, sha384: 48, sha512: 64};
  return value.trim().split(/\s+/).some((part) => {
    const match = /^(sha(?:1|256|384|512))-([A-Za-z0-9+/]+={0,2})$/.exec(part);
    if (!match) return false;
    const bytes = Buffer.from(match[2], 'base64');
    return bytes.length === lengths[match[1]] && bytes.toString('base64') === match[2];
  });
}

function mapNpmLock(raw, registry, pairs = []) {
  const lock = JSON.parse(raw);
  if (![2, 3].includes(lock.lockfileVersion) || !lock.packages) throw new Error('npm lock 형식 2 또는 3이 필요합니다.');
  const validate = (entry, label) => {
    if (entry.link) throw new Error('npm 로컬·workspace 링크는 별도 빌드 설정이 필요합니다.');
    if (entry.inBundle) return;
    if (!entry.resolved || !hasIntegrity(entry.integrity || '')) {
      throw new Error(`npm lock에 원본 주소·무결성 정보가 없습니다 (${label}).`);
    }
    const mapped = internalTarball(entry.resolved, registry);
    if (mapped !== entry.resolved) pairs.push([entry.resolved, mapped]);
    entry.resolved = mapped;
  };
  for (const [key, entry] of Object.entries(lock.packages)) if (key) validate(entry, key);
  function mapLegacy(entries) {
    for (const [name, entry] of Object.entries(entries || {})) {
      if (entry.resolved || !entry.bundled) validate(entry, name);
      mapLegacy(entry.dependencies);
    }
  }
  mapLegacy(lock.dependencies);
  // 바꿀 주소가 없으면 원문 그대로 둔다(형식 재작성으로 hash 가 바뀌지 않게).
  return pairs.length ? JSON.stringify(lock, null, 2) + '\n' : raw;
}

function mapYarnLock(raw, registry, pairs = []) {
  if (!/^# yarn lockfile v1\s*$/m.test(raw)) throw new Error('Yarn Classic lock 형식이 필요합니다.');
  let entry;
  function checkEntry() {
    if (entry && (!entry.resolved || (!hasIntegrity(entry.integrity || '') && !/#[0-9a-f]{40}$/i.test(entry.resolved)))) {
      throw new Error(`Yarn lock에 원본 주소·무결성 정보가 없습니다 (${entry.name}).`);
    }
  }
  const lines = raw.split(/(\r?\n)/).map((line) => {
    if (!line.trim() || line.startsWith('#')) return line;
    if (/^\S/.test(line)) {
      checkEntry();
      if (!line.endsWith(':') || /@(?:file|link|workspace|portal|git(?:\+[^:]*)?|https?):/i.test(line)) {
        throw new Error('Yarn 로컬·외부 소스 링크는 별도 빌드 설정이 필요합니다.');
      }
      entry = {name: line.slice(0, -1)};
      return line;
    }
    const field = /^  (resolved|integrity) ("(?:[^"\\]|\\.)*"|[^"].*?)\s*$/.exec(line);
    if (!field) return line;
    const [, key, quoted] = field;
    if (!entry || Object.hasOwn(entry, key)) throw new Error('Yarn lock 패키지 항목 형식이 올바르지 않습니다.');
    const value = quoted.startsWith('"') ? JSON.parse(quoted) : quoted;
    entry[key] = value;
    if (key !== 'resolved') return line;
    const mapped = internalTarball(value, registry);
    if (mapped === value) return line;
    pairs.push([value, mapped]);
    return `  resolved ${JSON.stringify(mapped)}`;
  });
  checkEntry();
  return lines.join('');
}

const NORMALIZATION_REVISION = 'node-lock-map-v1';
const sha256 = (value) => crypto.createHash('sha256').update(value).digest('hex');

/** 패키지 항목(version/integrity 를 가진 객체)의 resolved 만 뺀 사본. 다른 값은 그대로 비교한다. */
function withoutResolved(value) {
  if (Array.isArray(value)) return value.map(withoutResolved);
  if (!value || typeof value !== 'object') return value;
  const copy = {};
  const isEntry = typeof value.resolved === 'string' && ('version' in value || 'integrity' in value);
  for (const [key, item] of Object.entries(value)) if (!(isEntry && key === 'resolved')) copy[key] = withoutResolved(item);
  return copy;
}

/** 준비한 lock 은 원본과 resolved 주소만 달라야 한다(버전·무결성·의존 관계 불변). */
function assertOnlyResolvedChanged(original, prepared, manager) {
  const fail = () => { throw new Error('준비한 lock 의 버전·무결성이 원본과 다릅니다. 빌드를 중단합니다.'); };
  if (manager === 'npm') {
    if (!util.isDeepStrictEqual(withoutResolved(JSON.parse(original)), withoutResolved(JSON.parse(prepared)))) fail();
    return;
  }
  const before = original.split(/\r?\n/), after = prepared.split(/\r?\n/);
  if (before.length !== after.length) fail();
  before.forEach((line, index) => {
    if (line !== after[index] && !(/^  resolved /.test(line) && /^  resolved /.test(after[index]))) fail();
  });
}

/**
 * CI 작업 복사본용 lock 준비(normalization). 허용한 공개 registry 의 tarball 주소만 승인된 내부 저장소로 바꾸고
 * 원본 lock hash → 준비 lock hash → 주소 매핑 hash 를 증적으로 돌려준다. 원본 파일 자체는 저장소에서 바꾸지 않는다.
 */
function normalize(buffer, manager, registry) {
  const raw = buffer.toString('utf8');
  const pairs = [];
  const prepared = manager === 'npm' ? mapNpmLock(raw, registry, pairs) : mapYarnLock(raw, registry, pairs);
  assertOnlyResolvedChanged(raw, prepared, manager);
  const mapping = [...new Set(pairs.map(([from, to]) => `${from}\t${to}\n`))].sort().join('');
  const preparedBytes = prepared === raw ? buffer : Buffer.from(prepared, 'utf8');
  return {prepared, changed: prepared !== raw, evidence: {
    NODE_LOCK_NORMALIZATION: NORMALIZATION_REVISION,
    NODE_LOCK_ORIGINAL_SHA256: sha256(buffer),
    NODE_LOCK_PREPARED_SHA256: sha256(preparedBytes),
    NODE_LOCK_MAPPING_SHA256: sha256(mapping),
    NODE_LOCK_MAPPED: String(pairs.length),
  }};
}

function managerFor(root, configured) {
  const pkg = JSON.parse(fs.readFileSync(path.join(root, 'package.json'), 'utf8'));
  const declared = typeof pkg.packageManager === 'string' ? pkg.packageManager.match(/^(npm|yarn)@/)?.[1] : undefined;
  const npm = fs.existsSync(path.join(root, 'package-lock.json'));
  const yarn = fs.existsSync(path.join(root, 'yarn.lock'));
  const manager = configured || declared || (npm !== yarn ? (npm ? 'npm' : 'yarn') : undefined);
  if ((pkg.packageManager && !declared) || (declared && configured && declared !== configured)
      || !((manager === 'npm' && npm) || (manager === 'yarn' && yarn))) {
    throw new Error('프로젝트에서 사용할 npm 또는 Yarn과 해당 lock 파일을 지정해 주세요.');
  }
  return manager;
}

function prepare(root, url, configured, configPath, evidencePath) {
  const registry = registryUrl(url);
  const manager = managerFor(root, configured);
  const file = path.join(root, manager === 'npm' ? 'package-lock.json' : 'yarn.lock');
  if (!fs.lstatSync(file).isFile() || fs.statSync(file).size > 10 * 1024 * 1024) throw new Error('lock 파일 형식 또는 크기가 지원 범위를 벗어났습니다.');
  const result = normalize(fs.readFileSync(file), manager, registry);
  const projectConfig = path.join(root, '.npmrc');
  if (fs.existsSync(projectConfig)) {
    const existing = fs.readFileSync(projectConfig, 'utf8');
    if (/^[\t ]*(?:[^\r\n=]*:registry|registry)[\t ]*=/mi.test(existing)) {
      throw new Error('프로젝트 .npmrc 저장소 설정과 승인된 내부 npm 저장소 설정이 겹칩니다.');
    }
  }
  const tokenLine = process.env.DEPLOYOPS_NPM_TOKEN
    ? `//${new URL(registry).host}${new URL(registry).pathname}:_authToken=\${DEPLOYOPS_NPM_TOKEN}\nalways-auth=true\n` : '';
  fs.writeFileSync(configPath, `registry=${registry}\naudit=false\nfund=false\n${tokenLine}`, {mode: 0o600});
  if (result.changed) fs.writeFileSync(file, result.prepared, 'utf8');
  if (evidencePath) {
    fs.writeFileSync(evidencePath, Object.entries(result.evidence).map(([key, value]) => `${key}=${value}\n`).join(''), {mode: 0o600});
  }
  return manager;
}

if (require.main === module) {
  try {
    process.stdout.write(prepare(process.argv[2], process.argv[3], process.argv[4], process.argv[5], process.argv[6]));
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}

module.exports = {mapNpmLock, mapYarnLock, managerFor, registryUrl, prepare, normalize, assertOnlyResolvedChanged, NORMALIZATION_REVISION};
