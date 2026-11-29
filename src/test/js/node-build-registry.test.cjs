'use strict';
const {test} = require('node:test');
const assert = require('node:assert/strict');
const node = require('../../main/resources/ci/node/prepare-node.cjs');

const registry = 'https://nexus.example/repository/npm-read/';
const integrity = 'sha512-' + Buffer.alloc(64, 42).toString('base64');
test('npm lock keeps versions and integrity while mapping package tarballs', () => {
  const entry = {version: '1.2.3', integrity, resolved: 'https://registry.npmjs.org/@team/pkg/-/pkg-1.2.3.tgz'};
  const lock = JSON.parse(node.mapNpmLock(JSON.stringify({lockfileVersion: 3, packages: {'': {}, 'node_modules/@team/pkg': entry}}), registry));
  assert.deepEqual(lock.packages['node_modules/@team/pkg'], {...entry, resolved: `${registry}@team/pkg/-/pkg-1.2.3.tgz`});
});

test('Yarn Classic lock keeps integrity and redirects absolute registry URLs', () => {
  const lock = `# yarn lockfile v1\n\npkg@^1:\n  version "1.2.3"\n  resolved "https://registry.yarnpkg.com/pkg/-/pkg-1.2.3.tgz"\n  integrity ${integrity}\n`;
  assert.equal(node.mapYarnLock(lock, registry), lock.replace('https://registry.yarnpkg.com/', registry));
});

test('Yarn verifies each entry, even after a valid entry', () => {
  const lock = `# yarn lockfile v1\n\npkg@^1:\n  version "1.2.3"\n  resolved "https://registry.yarnpkg.com/pkg/-/pkg-1.2.3.tgz#${'a'.repeat(40)}"\n`;
  assert.equal(node.mapYarnLock(lock, registry), lock.replace('https://registry.yarnpkg.com/', registry));
  assert.throws(() => node.mapYarnLock(lock + '\n"other@file:./other":\n  version "1.1.0"\n', registry), /로컬·외부/);
  assert.throws(() => node.mapYarnLock(lock + '\nother@^1:\n  version "1.1.0"\n', registry), /무결성/);
});

test('a git or arbitrary public registry is refused rather than contacted', () => {
  const lock = (url) => JSON.stringify({lockfileVersion: 3, packages: {'node_modules/pkg': {resolved:url, integrity}}});
  assert.throws(() => node.mapNpmLock(lock('https://unapproved.test/pkg/-/pkg-1.2.3.tgz'), registry), /승인된 npm 저장소/);
  assert.throws(() => node.mapNpmLock(lock('git+https://unapproved.test/pkg'), registry));
});

// --- Task 10 보완(2026-11-22): normalization provenance ---
const crypto = require('node:crypto');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const sha = (value) => crypto.createHash('sha256').update(value).digest('hex');

test('normalization evidence binds original, prepared and mapping hashes with a fixed revision', () => {
  const raw = `# yarn lockfile v1\n\n"@team/pkg@^1":\n  version "1.2.3"\n  resolved "https://registry.yarnpkg.com/@team/pkg/-/pkg-1.2.3.tgz"\n  integrity ${integrity}\n`;
  const result = node.normalize(Buffer.from(raw), 'yarn', registry);
  assert.equal(result.prepared, node.mapYarnLock(raw, registry));
  assert.deepEqual(result.evidence, {
    NODE_LOCK_NORMALIZATION: 'node-lock-map-v1',
    NODE_LOCK_ORIGINAL_SHA256: sha(raw),
    NODE_LOCK_PREPARED_SHA256: sha(result.prepared),
    NODE_LOCK_MAPPING_SHA256: sha(`https://registry.yarnpkg.com/@team/pkg/-/pkg-1.2.3.tgz\t${registry}@team/pkg/-/pkg-1.2.3.tgz\n`),
    NODE_LOCK_MAPPED: '1',
  });
});

test('an already internal lock maps nothing and keeps identical bytes', () => {
  const raw = JSON.stringify({lockfileVersion: 3, packages: {'': {}, 'node_modules/pkg': {version: '1.0.0', integrity, resolved: `${registry}pkg/-/pkg-1.0.0.tgz`}}}, null, 2) + '\n';
  const result = node.normalize(Buffer.from(raw), 'npm', registry);
  assert.equal(result.evidence.NODE_LOCK_MAPPED, '0');
  assert.equal(result.evidence.NODE_LOCK_ORIGINAL_SHA256, result.evidence.NODE_LOCK_PREPARED_SHA256);
  assert.equal(result.evidence.NODE_LOCK_MAPPING_SHA256, sha(''));
});

test('the self-check refuses a prepared lock whose version or integrity differs from the original', () => {
  const original = JSON.stringify({lockfileVersion: 3, packages: {'node_modules/pkg': {version: '1.0.0', integrity, resolved: 'https://registry.npmjs.org/pkg/-/pkg-1.0.0.tgz'}}});
  const forged = JSON.stringify({lockfileVersion: 3, packages: {'node_modules/pkg': {version: '1.0.1', integrity, resolved: `${registry}pkg/-/pkg-1.0.1.tgz`}}});
  assert.throws(() => node.assertOnlyResolvedChanged(original, forged, 'npm'), /버전·무결성/);
  const yarn = `# yarn lockfile v1\n\npkg@^1:\n  version "1.0.0"\n  resolved "https://registry.yarnpkg.com/pkg/-/pkg-1.0.0.tgz"\n  integrity ${integrity}\n`;
  assert.throws(() => node.assertOnlyResolvedChanged(yarn, yarn.replace('"1.0.0"', '"1.0.1"'), 'yarn'), /버전·무결성/);
  node.assertOnlyResolvedChanged(yarn, node.mapYarnLock(yarn, registry), 'yarn');
});

test('prepare writes the dotenv evidence file and never writes a token value', () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'node-prep-'));
  try {
    fs.writeFileSync(path.join(root, 'package.json'), '{"name":"app"}');
    const raw = `# yarn lockfile v1\n\npkg@^1:\n  version "1.0.0"\n  resolved "https://registry.yarnpkg.com/pkg/-/pkg-1.0.0.tgz"\n  integrity ${integrity}\n`;
    fs.writeFileSync(path.join(root, 'yarn.lock'), raw);
    const config = path.join(root, 'npmrc'), evidence = path.join(root, 'evidence.env');
    process.env.DEPLOYOPS_NPM_TOKEN = 'secret-token-value';
    try { assert.equal(node.prepare(root, registry, 'yarn', config, evidence), 'yarn'); }
    finally { delete process.env.DEPLOYOPS_NPM_TOKEN; }
    const lines = fs.readFileSync(evidence, 'utf8');
    assert.match(lines, new RegExp(`^NODE_LOCK_ORIGINAL_SHA256=${sha(raw)}$`, 'm'));
    assert.match(lines, /^NODE_LOCK_NORMALIZATION=node-lock-map-v1$/m);
    assert.match(lines, /^NODE_LOCK_MAPPED=1$/m);
    assert.doesNotMatch(lines + fs.readFileSync(config, 'utf8'), /secret-token-value/);
  } finally { fs.rmSync(root, {recursive: true, force: true}); }
});
