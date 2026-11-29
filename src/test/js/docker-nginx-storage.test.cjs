const assert = require('node:assert/strict');
const test = require('node:test');
const { existsSync, mkdtempSync, writeFileSync, unlinkSync, rmdirSync } = require('node:fs');
const { spawnSync } = require('node:child_process');
const { resolve, join } = require('node:path');
const { tmpdir } = require('node:os');
const root = resolve(__dirname, '../../..');
const uploadPath = '/home/deployops/.deployops/nginx-uploads';

// The public copy ships no Compose files, so this check runs only where one exists.
const withoutCompose = !existsSync(join(root, 'docker-compose.yml')) && 'docker-compose.yml is not part of the public copy';

test('actual Compose config uses a persistent upload volume and preserves existing database and socket mounts', { skip: withoutCompose }, () => {
  const fixture = mkdtempSync(join(tmpdir(), 'deployops-compose-storage-'));
  const envFile = join(fixture, 'qa.env');
  const placeholders = Object.fromEntries(['DB_PASS', 'SECRET_ENCRYPTION_KEY', 'SSO_SHARED_SECRET', 'MARIADB_PASSWORD', 'MARIADB_ROOT_PASSWORD']
    .map(name => [name, 'qa-placeholder']));
  writeFileSync(envFile, Object.entries(placeholders).map(([name, value]) => name + '=' + value).join('\n') + '\n');
  try {
    const result = spawnSync('docker', ['compose', '--env-file', envFile, '-f', join(root, 'docker-compose.yml'), 'config', '--format', 'json'],
      { cwd: root, encoding: 'utf8', env: { ...process.env, ...placeholders } });
    assert.equal(result.status, 0, 'Compose must parse the full product configuration');
    const config = JSON.parse(result.stdout);
    const app = config.services['deploy-ops'];
    assert.equal(app.environment.NGINX_UPLOAD_DIR, uploadPath);
    const upload = app.volumes.find(volume => volume.target === uploadPath);
    assert.equal(upload.type, 'volume'); assert.equal(upload.source, 'nginx-uploads');
    assert.ok(config.volumes['nginx-uploads']);
    assert.equal(app.build.dockerfile, 'Dockerfile');
    assert.equal(app.volumes.find(volume => volume.target === '/var/run/docker.sock').type, 'bind');
    assert.equal(config.services.mariadb.volumes.find(volume => volume.target === '/var/lib/mysql').source, 'mariadb-data');
    assert.equal(app.depends_on.mariadb.condition, 'service_healthy');
  } finally { unlinkSync(envFile); rmdirSync(fixture); }
});
