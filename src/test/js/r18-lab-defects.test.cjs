// r18 8대 랩 시험에서 나온 결함(R2·R4, V02~V11)의 화면 쪽 회귀.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const read = rel => fs.readFileSync(path.resolve(__dirname, '../../main/resources', rel), 'utf8');
const css = read('static/css/styles.css');
const logsSource = read('static/js/logs.js');
const statusSource = read('static/js/server-status.js');
const appSource = read('static/js/app.js');
const logsTemplate = read('templates/pages/logs.html');
const integration = read('templates/pages/integration.html');
const projects = read('templates/pages/projects.html');
const detail = read('templates/pages/project-detail.html');
const requestDetail = read('templates/pages/request-detail.html');

class Node {
  constructor(tag) { this.tagName = String(tag).toUpperCase(); this.children = []; this._text = ''; this.dataset = {}; this.listeners = {}; this.value = ''; this.checked = true; this.disabled = false; this.hidden = false; this.attrs = {}; this.className = ''; this.parent = null; }
  get textContent() { return this.children.length ? this.children.map(c => c.textContent).join('') : this._text; }
  set textContent(v) { this.children = []; this._text = String(v); }
  set innerHTML(v) { throw new Error('innerHTML is forbidden'); }
  get isConnected() { return true; }
  append(...items) { items.forEach(item => { const node = typeof item === 'string' ? Object.assign(new Node('#text'), { _text: item }) : item; node.parent = this; this.children.push(node); }); }
  appendChild(item) { this.append(item); }
  replaceChildren(...items) { this.children = []; this._text = ''; this.append(...items); }
  removeChild(item) { this.children.splice(this.children.indexOf(item), 1); }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  removeEventListener() {}
  setAttribute(k, v) { this.attrs[k] = v; }
  all() { return this.children.flatMap(child => [child, ...child.all()]); }
  matches(selector) { const match = selector.match(/^\[data-([a-z-]+)\]$/); return !!match && Object.hasOwn(this.dataset, match[1].replace(/-([a-z])/g, (_, c) => c.toUpperCase())); }
  querySelectorAll(selector) { return this.all().filter(node => node.matches(selector)); }
  querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
  closest(selector) { let node = this; while (node && !node.matches(selector)) node = node.parent; return node; }
}
const flush = () => new Promise(resolve => setImmediate(resolve));

async function logsPage(streams) {
  const nodes = {};
  for (const id of ['logs-page', 'logs-project', 'logs-environment', 'logs-server', 'logs-source', 'logs-container', 'logs-from', 'logs-to', 'logs-q',
    'logs-ignore-case', 'logs-rows', 'logs-message', 'logs-status', 'logs-search', 'logs-download', 'logs-live']) nodes[id] = new Node('div');
  // The template ships the container option only.
  nodes['logs-source'].append(Object.assign(new Node('option'), { value: 'CONTAINER', _text: '컨테이너' }));
  nodes['logs-source'].value = 'CONTAINER';
  const window = { addEventListener() {}, removeEventListener() {}, location: {} };
  const context = vm.createContext({
    window, URLSearchParams, Date, Math, Number, String, Array, Object, setTimeout, clearTimeout,
    document: { getElementById: id => nodes[id] || null, createElement: tag => new Node(tag) },
    fetch: async () => ({ ok: true, json: async () => ({ success: true, data: streams }) })
  });
  vm.runInContext(logsSource, context);
  await flush(); await flush();
  return nodes;
}

test('V05: nginx host log sources are offered to operators only, never shown-and-refused to developers', async () => {
  assert.doesNotMatch(logsTemplate, /NGINX_ACCESS|NGINX_ERROR|로그\(운영자\)/);
  assert.equal((logsTemplate.match(/<option value="CONTAINER">컨테이너<\/option>/g) || []).length, 1);
  const developer = await logsPage({ servers: [], projects: [{ id: 1, name: 'shop' }], containers: [], operator: false, retentionDays: 90 });
  assert.deepEqual(developer['logs-source'].children.map(node => node.value), ['CONTAINER']);
  const operator = await logsPage({ servers: [], projects: [], containers: [], operator: true, retentionDays: 90 });
  assert.deepEqual(operator['logs-source'].children.map(node => node.value), ['CONTAINER', 'NGINX_ACCESS', 'NGINX_ERROR']);
  assert.deepEqual(operator['logs-source'].children.map(node => node.textContent), ['컨테이너', 'Nginx 접근 로그', 'Nginx 오류 로그']);
  assert.doesNotMatch(logsSource, /node\.disabled = !data\.operator/);
});

test('R4: a full central store is a distinct badge with cause and action, not "지연 n초"', async () => {
  const detailText = '저장소 가득 참 — 사용률 91%가 고수위 85% 이상이라 로그 수집을 멈췄습니다. 보관 기간을 줄이거나 디스크를 늘려 주세요.';
  const full = { state: 'STORE_FULL', label: '저장소 가득 참', detail: detailText, warnings: [] };
  const nodes = await logsPage({ operator: true, projects: [], containers: [], retentionDays: 90,
    servers: [{ serverId: 1, serverName: 'test-was-01', serverType: 'WAS', environment: 'TEST', collection: full },
      { serverId: 2, serverName: 'test-web-01', serverType: 'WEB', environment: 'TEST', collection: full }] });
  const status = nodes['logs-status'];
  const notices = status.all().filter(node => node.className === 'logs-store-full');
  assert.equal(notices.length, 1, 'the cause is stated once, not once per server');
  assert.equal(notices[0].textContent, detailText);
  const badges = status.all().filter(node => node.className === 'status-badge failed');
  assert.deepEqual(badges.map(node => node.textContent), ['저장소 가득 참', '저장소 가득 참']);
  assert.ok(!status.textContent.includes('지연'));
  assert.match(css, /\.logs-status \.logs-store-full \{[^}]*border: 1px solid/);
  // "로그 보관" card
  assert.match(integration, /<p class="notice-box danger" id="log-store-full" role="alert" hidden><\/p>/);
  assert.match(integration, /full\.hidden = !data\.storeFull;/);
  assert.match(integration, /data\.storeFullMessage \|\| '저장소 가득 참 — 보관 기간을 줄이거나 디스크를 늘려 주세요\.'/);
  assert.match(css, /#log-store-full\[hidden\] \{ display: none; \}/);
});

function statusBoard(rows) {
  const nodes = {};
  for (const id of ['server-status-list', 'server-status-message', 'server-status-environment', 'server-status-role', 'server-status-auto', 'server-status-refresh'])
    nodes[id] = new Node(id.endsWith('list') ? 'div' : 'input');
  const document = { hidden: false, getElementById: id => nodes[id] || null, createElement: tag => new Node(tag), addEventListener() {}, removeEventListener() {} };
  const context = vm.createContext({
    document, AbortController, window: { addEventListener() {}, removeEventListener() {} },
    setTimeout: () => 1, clearTimeout() {}, Date, Math, String, Array, Map, encodeURIComponent,
    fetch: async () => ({ ok: true, headers: { get: () => '2026-11-23T21:37:13' }, json: async () => ({ success: true, data: rows }) })
  });
  vm.runInContext(statusSource, context);
  return nodes;
}

test('R4 + R2 + V06: status board log column shows the full store, nginx log rotation and KST', async () => {
  const snapshot = { dockerAvailable: true, nginxActive: true, nginxConfigOk: true, webGuardOk: true, truncated: false, containers: [], disks: [], listeners: [],
    nginxLogRotationOk: false };
  const rows = [{ serverId: 3, name: 'test-web-01', serverType: 'WEB', environment: 'TEST', registrationState: 'ACTIVE', connectionState: 'CONNECTED',
    lastSeenAt: '2026-11-23T21:37:10', observedAt: '2026-11-23T21:37:05', stale: false, snapshot,
    logCollection: { state: 'STORE_FULL', label: '저장소 가득 참', detail: '저장소 가득 참 — 사용률 91%가 고수위 85% 이상이라 로그 수집을 멈췄습니다. 보관 기간을 줄이거나 디스크를 늘려 주세요.', warnings: [] } }];
  const nodes = statusBoard(rows);
  await flush(); await flush();
  const list = nodes['server-status-list'];
  assert.ok(list.all().some(node => node.className === 'status-badge failed' && node.textContent === '저장소 가득 참'));
  assert.ok(list.textContent.includes('보관 기간을 줄이거나 디스크를 늘려 주세요'));
  assert.ok(list.textContent.includes('Nginx 로그 회전'));
  assert.ok(list.textContent.includes('동작하지 않음 — logrotate'));
  assert.equal(nodes['server-status-message'].textContent, '마지막 조회 2026-11-23 21:37:13 · 서버 1대 · 시각은 모두 한국 시각(KST)');

  const healthy = statusBoard([{ ...rows[0], snapshot: { ...snapshot, nginxLogRotationOk: true }, logCollection: { state: 'OK', label: '정상', warnings: [] } }]);
  await flush(); await flush();
  assert.ok(healthy['server-status-list'].textContent.includes('매일 회전 · 7일 보존'));
  assert.ok(!healthy['server-status-list'].textContent.includes('동작하지 않음'));
  assert.ok(!healthy['server-status-list'].textContent.includes('마지막 실행'), 'no run yet (or an older agent): no last-run text');
  // r18 타이머 방식: 마지막 logrotate 실행 경과를 함께 보여 준다. 이틀 넘게 실행이 없으면 알려 준다.
  const ran = statusBoard([{ ...rows[0], snapshot: { ...snapshot, nginxLogRotationOk: true, nginxLogRotationLastRunAgeSec: 3 * 3600 + 5 }, logCollection: { state: 'OK', label: '정상', warnings: [] } }]);
  await flush(); await flush();
  assert.ok(ran['server-status-list'].textContent.includes('매일 회전 · 7일 보존 · 마지막 실행 3시간 전'));
  const late = statusBoard([{ ...rows[0], snapshot: { ...snapshot, nginxLogRotationOk: true, nginxLogRotationLastRunAgeSec: 3 * 86400 }, logCollection: { state: 'OK', label: '정상', warnings: [] } }]);
  await flush(); await flush();
  assert.ok(late['server-status-list'].textContent.includes('마지막 실행 3일 전 (이틀 넘게 실행 안 됨)'));
  assert.ok(list.textContent.includes('deploy-nginx-logrotate.timer'), 'the failure text names the timer');
  assert.ok(!list.textContent.includes('cronie'), 'cron is no longer the advice');
  const older = statusBoard([{ ...rows[0], snapshot: { ...snapshot, nginxLogRotationOk: undefined }, logCollection: { state: 'OK', label: '정상', warnings: [] } }]);
  await flush(); await flush();
  assert.ok(!older['server-status-list'].textContent.includes('Nginx 로그 회전'), 'older agents do not report it');
});

test('V02 + V03: time inputs keep room for the full value and the action buttons match the 38px controls', () => {
  assert.match(css, /\.logs-filters \.form-group:has\(input\[type="datetime-local"\]\) \{ flex: 0 0 240px; min-width: 240px; \}/);
  assert.match(css, /\.logs-filters input\[type="datetime-local"\] \{ min-width: 230px; height: 38px;/);
  assert.match(css, /\.logs-actions \.btn \{ min-height: 38px;/);
  assert.match(css, /\.logs-filters \{[^}]*align-items: flex-end/);
  assert.match(css, /\.logs-filters \+ \.form-hint \{ margin-top: 10px; \}/);
});

test('V08: an empty withdrawal reason asks for a reason; the button is separated from the textarea', () => {
  assert.match(requestDetail, /if \(!reason\) \{\s*showToast\('철회 사유를 입력해 주세요\.', 'error'\);/);
  assert.match(requestDetail, /if \(reason\.length > 400\) \{\s*showToast\('철회 사유를 400자 이하로 입력해 주세요\.', 'error'\);/);
  assert.match(requestDetail, /<div class="field-actions" style="margin-top:12px">\s*<button class="btn btn-danger" type="button" id="btn-withdraw-request"/);
  assert.match(requestDetail, /<label class="form-label" for="withdrawal-reason">철회 사유<\/label>/);
});

test('V10: wizard step 3 has one warning box listing servers and labelled deploy unit inputs', () => {
  const start = appSource.indexOf('function renderMemoryCapacity(');
  assert.ok(start > 0);
  const context = vm.createContext({ document: { createElement: tag => new Node(tag) }, Array, window: {} });
  vm.runInContext(appSource.slice(start) + '\nthis.renderMemoryCapacity = renderMemoryCapacity;', context);
  const box = new Node('div');
  const row = (name, extra) => ({ serverName: name, hostMemoryKnown: true, hostMemoryMiB: 4096, committedMiB: 2048, requestedMiB: 2048, totalMiB: 4096, warning: true, message: 'x', ...extra });
  context.renderMemoryCapacity(box, [row('devwas1'), row('prdwas1'), row('prdwas2'), row('devweb1'), row('prdweb1'), row('prdweb2'),
    row('spare', { warning: false, totalMiB: 1024, committedMiB: 0, requestedMiB: 1024 }), { serverName: 'old-agent', hostMemoryKnown: false, warning: false }], '기존');
  const boxes = box.all().filter(node => node.className === 'wiz-memory-warn');
  assert.equal(boxes.length, 1, 'six servers over the limit are one box, not six');
  assert.equal(boxes[0].all().filter(node => node.tagName === 'LI').length, 6);
  assert.match(boxes[0].textContent, /넘는 서버 6대/);
  assert.match(boxes[0].textContent, /devwas1: 호스트 4096 MiB · 기존 2048 MiB \+ 이 프로젝트 2048 MiB = 4096 MiB/);
  assert.match(box.textContent, /여유 있음: spare\(1024 \/ 4096 MiB\)/);
  assert.match(box.textContent, /호스트 메모리를 알 수 없는 서버\(에이전트 r18 필요\): old-agent/);
  context.renderMemoryCapacity(box, [], '기존');
  assert.equal(box.children.length, 0);
  assert.match(projects, /renderMemoryCapacity\(box, res\.data\.servers \|\| \[\], '기존'\)/);
  assert.match(detail, /renderMemoryCapacity\(box, res\.data\.servers \|\| \[\], '다른 프로젝트'\)/);

  // Every deploy unit input has a visible label bound by id; placeholders are short examples only.
  const units = projects.slice(projects.indexOf('id="wiz-units"'), projects.indexOf('배포 대상 서버 그룹'));
  const inputs = units.match(/<input class="form-input[^>]*>/g) || [];
  assert.equal(inputs.length, 10);
  for (const input of inputs) {
    const id = (input.match(/ id="([^"]+)"/) || [])[1];
    assert.ok(id, 'input without id: ' + input);
    assert.match(units, new RegExp('<label class="form-label" for="' + id + '">[^<]+</label>'));
    const placeholder = (input.match(/placeholder="([^"]*)"/) || [])[1];
    assert.ok(placeholder.length <= 12, 'placeholder must fit the narrow cell: ' + placeholder);
    assert.doesNotMatch(input, /aria-label=/);
  }
  assert.match(css, /\.wiz-unit-fields \.form-input::placeholder, #wiz-container-memory::placeholder \{ font-style: normal; font-family: 'Pretendard Variable'/);
  assert.match(css, /\.wiz-memory-capacity \.wiz-memory-warn \{[^}]*border: 1px solid #fde68a/);
});

test('V11: the server agent card separates its button from the sentence like the other cards', () => {
  assert.match(integration, /<h3 class="section-title">서버 에이전트<\/h3>\s*<p style="margin:0">[^<]+<\/p>\s*<div class="field-actions" style="margin-top:12px">\s*<button class="btn btn-primary" type="button" onclick="navigate\('servers'\)">서버 관리 열기<\/button>/);
});
