// r17 랩 UI 결함(UI-DEFECTS U01~U14) 회귀: 화면 문구·공용 CSS 규칙이 다시 빠지지 않게 한다.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../../main/resources');
const read = rel => fs.readFileSync(path.join(root, rel), 'utf8');
const css = read('static/css/styles.css');

function files(dir, out = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) files(full, out);
    else if (/\.(html|js)$/.test(entry.name)) out.push(full);
  }
  return out;
}

test('image path example uses a generic address (U08)', () => {
  assert.match(read('templates/pages/project-detail.html'), /id="cmp-image" placeholder="예: 192\.0\.2\.10:5000\/그룹\/이름"/);
});

test('unit modal fieldsets look like cards and inputs share one height (U06, U09)', () => {
  assert.match(css, /\.modal-body fieldset\.form-group \{[^}]*border: 1px solid var\(--border\)[^}]*border-radius: 8px/);
  assert.match(css, /#cmp-container-privileges \{ display: flex; flex-direction: column/);
  assert.match(css, /\.form-group \.form-input:not\(textarea\)[^{]*\.form-group \.cs > \.cs-btn \{ min-height: 38px/);
});

test('narrow tables scroll instead of breaking Korean words letter by letter (U03, U07, U10, U11, U13)', () => {
  assert.match(css, /\.grp \.rt thead th \{ white-space: nowrap; word-break: keep-all; \}/);
  assert.match(css, /\.srv-type \{ display: inline-block; white-space: nowrap; \}/);
  assert.match(css, /\.server-type-section\[data-server-type="WEB"\] \.server-members-scroll \.rt \{ min-width: 960px; \}/);
  assert.match(css, /#tab-components \.data-table \{ min-width: 900px; \}/);
  assert.match(css, /\.data-table td \{ word-break: keep-all; overflow-wrap: anywhere; \}/);
  assert.match(css, /\.server-status-facts dd \{ word-break: keep-all; overflow-wrap: anywhere; \}/);
  assert.match(css, /\.nx-dependency-section, \.table-wrap \{ min-width: 0; max-width: 100%; \}/);
  assert.match(read('templates/pages/nexus-operations.html'), /<div class="table-wrap"[^>]*><table class="data-table">[^]*?<tbody id="nxd-rows">/);
});

test('status board pairs labels with values and spaces the refresh line (U02)', () => {
  assert.match(css, /#server-status-message \{ margin-top: 10px; \}/);
  assert.match(css, /\.server-status-facts \{ grid-template-columns: 140px minmax\(0, 1fr\);/);
});

test('agent modal keeps enrollment buttons in one row and styles summaries as headings (U14)', () => {
  const agent = read('static/js/server-agent.js');
  assert.match(agent, /<div class="agent-actions"><button type="button" class="btn btn-ghost sm" data-agent-code>등록 코드 발급<\/button><button[^>]*data-agent-approve hidden>등록 승인<\/button><button[^>]*data-agent-revoke hidden>등록 해제<\/button><\/div>/);
  assert.match(css, /\.agent-modal details > summary \{ cursor: pointer; font-size: 14px; font-weight: 700;/);
});

test('permission tab explains that checks apply after saving (U05) and npm checksums name the provided algorithm (U12)', () => {
  const permissions = read('templates/fragments/project-permissions.html');
  assert.match(permissions, /권한 저장<\/strong> 뒤에 이 목록에 반영됩니다/);
  assert.match(permissions, /class="form-hint permission-policy-link"/);
  assert.match(read('static/js/project-permissions.js'), /체크한 권한은 저장한 뒤 여기에 표시됩니다/);
  const npm = read('static/js/nexus-npm-build.js');
  assert.match(npm, /Nexus 가 SHA-256 미제공/);
  assert.doesNotMatch(npm, /SHA-256 '\+\(asset\.checksum\?\.sha256\|\|'확인 불가'\)/);
});
