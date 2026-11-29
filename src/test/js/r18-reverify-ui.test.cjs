// r18 재확인(2차)에서 남은 화면 항목 W1~W8 과 N3 화면 기본값의 회귀.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../../main/resources');
const read = rel => fs.readFileSync(path.join(root, rel), 'utf8');
const css = read('static/css/styles.css');
const app = read('static/js/app.js');
const layout = read('templates/layout/main.html');
const agent = read('static/js/server-agent.js');
const groups = read('templates/pages/server-groups.html');
const detail = read('templates/pages/project-detail.html');
const projects = read('templates/pages/projects.html');
const runtime = read('templates/fragments/project-runtime.html');

function deployTime(serverOffsetMinutes) {
  const start = app.indexOf('window.DeployTime = (function () {');
  assert.ok(start > 0, 'shared formatter exists in app.js');
  const window = {};
  const document = { querySelector: selector => selector === 'meta[name="deploy-server-offset-minutes"]' && serverOffsetMinutes !== undefined
    ? { content: String(serverOffsetMinutes) } : null };
  vm.runInContext(app.slice(start), vm.createContext({ window, document, Date, Number, String }));
  return window.DeployTime;
}

test('W1: one shared formatter turns server time strings into Korean time, whatever the server zone is', () => {
  const utcServer = deployTime(0);
  assert.equal(utcServer.kst('2026-11-23T18:11:03'), '2026-11-24 03:11:03');
  assert.equal(utcServer.kst('2026-11-23T18:11:03.123456'), '2026-11-24 03:11:03');
  assert.equal(utcServer.kst('2026-11-23 18:09:53', { seconds: false }), '2026-11-24 03:09');
  assert.equal(utcServer.kstDate('2026-11-23T18:11:03'), '2026-11-24');
  // A value that carries its own zone is converted from that zone, not from the server zone.
  assert.equal(utcServer.kst('2026-11-23T18:11:03Z'), '2026-11-24 03:11:03');
  assert.equal(utcServer.kst('2026-11-24T03:11:03+09:00'), '2026-11-24 03:11:03');
  assert.equal(utcServer.kst('2026-11-23T13:11:03-05:00'), '2026-11-24 03:11:03');
  // A server already running in KST shows the same value (no double shift).
  const kstServer = deployTime(540);
  assert.equal(kstServer.kst('2026-11-24T03:11:03'), '2026-11-24 03:11:03');
  assert.equal(kstServer.kst('2026-12-31T23:59:59'), '2026-12-31 23:59:59');
  // Without the meta tag the server is assumed to be KST; unreadable and empty values are not invented.
  assert.equal(deployTime(undefined).kst('2026-11-24T03:11:03'), '2026-11-24 03:11:03');
  assert.equal(utcServer.kst(''), '-');
  assert.equal(utcServer.kst(null), '-');
  assert.equal(utcServer.kst('확인 불가'), '확인 불가');
  assert.match(utcServer.now(), /^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}$/);
});

test('W1: every page is labelled once and server-rendered times go through the same rule', () => {
  assert.match(layout, /<meta name="deploy-server-offset-minutes" th:content="\$\{T\(com\.portfolio\.deployops\.view\.KstTime\)\.serverOffsetMinutes\(\)\}"\/>/);
  assert.match(layout, /<span class="time-zone-note"[^>]*>시각 기준: 한국 시각\(KST\)<\/span>/);
  const pages = fs.readdirSync(path.join(root, 'templates/pages')).filter(name => name.endsWith('.html'));
  const leftovers = [];
  let converted = 0;
  for (const name of pages) {
    const text = read('templates/pages/' + name);
    converted += (text.match(/T\(com\.portfolio\.deployops\.view\.KstTime\)\.format\(/g) || []).length;
    for (const match of text.matchAll(/#temporals\.format\(([^,]+),/g)) {
      // Date-only values that are not instants (today's date in a filter, a certificate's expiry date) stay as they are.
      if (!/createNow|certificateNotAfter/.test(match[1])) leftovers.push(name + ': ' + match[1]);
    }
  }
  assert.deepEqual(leftovers, []);
  assert.equal(converted, 16);
  for (const [file, pattern] of [
    ['static/js/server-agent.js', /window\.DeployTime\) return window\.DeployTime\.kst\(value\)/],
    ['static/js/infrastructure.js', /window\.DeployTime\) return window\.DeployTime\.kst\(value\)/],
    ['static/js/nexus-dependency-imports.js', /window\.DeployTime\.kst\(view\.createdAt\)/],
    ['static/js/nexus-dependency-catalog.js', /window\.DeployTime\.kst\(page\.observedAt\)/],
    ['static/js/nexus-npm-build.js', /window\.DeployTime\.kst\(data\.observedAt\)/],
    ['static/js/project-runtime.js', /window\.DeployTime\.kst\(r\.createdAt\)/],
    ['templates/pages/server-map.html', /DeployTime\.kst\(r\.createdAt\)/],
    ['templates/pages/request-create.html', /DeployTime\.kst\(d\.toISOString\(\), \{ seconds: false \}\)/],
    ['templates/pages/project-detail.html', /DeployTime\.kst\(c\.committedDate, \{ seconds: false \}\)/],
  ]) assert.match(read(file), pattern, file);
  assert.doesNotMatch(read('templates/pages/server-map.html'), /toLocaleTimeString/);
  assert.match(agent, /\['마지막 응답\(KST\)', when\(data\.lastSeenAt\)\]/);
});

test('W2 + W3: server group tables fit their card below 1280 and the add button is separated', () => {
  assert.match(css, /@media \(max-width: 1279px\) \{\s*\.server-members-scroll \.rt, \.server-type-section\[data-server-type="WEB"\] \.server-members-scroll \.rt \{ min-width: 0;/);
  assert.match(css, /\.grp \.rt tbody td:last-child \{ white-space: normal; \}/);
  assert.match(css, /\.grp \.rt tbody td:last-child > \.act-wrap \{ display: inline-flex; flex-wrap: wrap;/);
  assert.match(css, /\.grp-body > \.add-main-btn \{ margin-top: 12px; \}/);
  // NGINX column: last state the agent reported instead of a bare "미확인".
  assert.match(groups, /data-nginx-status=\$\{s\.id\}" aria-live="polite"\s+th:text="\$\{nginxLastKnown != null and nginxLastKnown\[s\.id\] != null \? nginxLastKnown\[s\.id\] : '미확인 · \[상태 확인\]을 눌러 주세요'\}"/);
});

test('W4: agent dialog explains the disabled code button, styles its fold headings and covers a full-page capture', () => {
  assert.match(agent, /codeNote\.hidden = data\.registrationState !== 'ACTIVE';/);
  assert.match(agent, /이미 등록이 승인된 서버라 새 등록 코드는 발급하지 않습니다\. 다시 등록하려면 먼저 \[등록 해제\]를 눌러 주세요\./);
  assert.match(agent, /<p class="form-hint" data-agent-code-note hidden><\/p>/);
  assert.match(css, /\.agent-modal details > summary \{ list-style: none;[^}]*font-size: 13px;/);
  assert.match(css, /\.agent-modal details > summary::-webkit-details-marker \{ display: none; \}/);
  assert.match(css, /html\[data-capture="full"\] \.modal-overlay, html\[data-capture="full"\] \.modal-backdrop \{ position: absolute; inset: 0; min-height: 100%;/);
});

test('W5: logs filters — wider server select, one-line time column, even grid below 1280', () => {
  assert.match(css, /\.logs-filters \.form-group:has\(#logs-server\) \{ flex: 0 1 260px; min-width: 240px; \}/);
  assert.match(css, /\.logs-table td\.logs-time \{ white-space: nowrap; \}/);
  assert.match(css, /@media \(max-width: 1279px\) \{\s*\.logs-filters \{ display: grid; grid-template-columns: repeat\(6, minmax\(0, 1fr\)\); align-items: end; \}/);
  assert.match(read('static/js/logs.js'), /el\('td', row\.time, 'mono logs-time'\)/);
});

test('W6: runtime tab — styled file input, separated labels, header buttons in one row below 1280', () => {
  assert.match(css, /#tab-runtime fieldset > \.form-group \{ margin-top: 14px; \}/);
  assert.match(css, /#tab-runtime input\[type="file"\]::file-selector-button \{/);
  assert.match(css, /\.page-header:has\(> \.page-actions > :nth-child\(4\)\) > \.page-actions \{ flex: 1 0 100%; justify-content: flex-end; flex-wrap: nowrap; \}/);
  assert.match(runtime, /<p class="notice-box info">저장한/);
});

test('W7 + W8: placeholders fit their inputs; the long explanation is a hint, not a placeholder', () => {
  assert.match(detail, /th:placeholder="\$\{project\?\.containerMemoryMiB != null\} \? \|프로젝트 기본 \$\{project\?\.containerMemoryMiB\}\| : '시스템 기본'"/);
  assert.match(detail, /id="cmp-memory-help"\s+th:text="\$\{project\?\.containerMemoryMiB != null\} \? \|비우면 프로젝트 기본 \$\{project\?\.containerMemoryMiB\} MiB 상속합니다\./);
  assert.match(detail, /id="shared-cache-prefix" maxlength="255" placeholder="host:5000\/dep-cache" aria-describedby="shared-cache-prefix-help">/);
  assert.match(detail, /<p class="form-hint" id="shared-cache-prefix-help">[^<]*nexus\.internal:5000\/deploy-dependency-cache/);
});

test('N3: new WEB container units default to the fixed /healthz endpoint in both dialogs', () => {
  assert.match(detail, /healthPath\.placeholder = web && container \? '\/healthz' : '\/actuator\/health';/);
  assert.match(detail, /if \(creating && web && container && !healthPath\.value\) healthPath\.value = '\/healthz';/);
  assert.match(projects, /id="wiz-unit-web-health" maxlength="200" placeholder="비우면 \/healthz" oninput="wizHealthPathWarning\(\)"/);
});
