const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const source = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/server-status.js'), 'utf8');
const template = fs.readFileSync(path.resolve(__dirname, '../../main/resources/templates/pages/server-status.html'), 'utf8');
const layout = fs.readFileSync(path.resolve(__dirname, '../../main/resources/templates/layout/main.html'), 'utf8');
const security = fs.readFileSync(path.resolve(__dirname, '../../main/java/com/portfolio/deployops/config/SecurityConfig.java'), 'utf8');

class FakeNode {
  constructor(tag) { this.tagName = tag.toUpperCase(); this.children = []; this.dataset = {}; this.attributes = {}; this.style = {}; this._text = ''; this.hidden = false; this.parent = null; this.listeners = {}; this.value = ''; this.checked = false; }
  get textContent() { return this.children.length ? this.children.map(child => child.textContent).join('') : this._text; }
  set textContent(value) { this.children = []; this._text = String(value); }
  set innerHTML(value) { throw new Error('innerHTML must not be used: ' + value); }
  get isConnected() { return true; }
  append(...nodes) { for (let node of nodes) { if (typeof node === 'string') { const text = new FakeNode('#text'); text._text = node; node = text; } node.parent = this; this.children.push(node); } }
  replaceChildren(...nodes) { this.children = []; this._text = ''; this.append(...nodes); }
  addEventListener(type, listener) { (this.listeners[type] ||= []).push(listener); }
  removeEventListener() {}
  setAttribute(name, value) { this.attributes[name] = value; }
  dispatch(type) { (this.listeners[type] || []).forEach(listener => listener({ target: this })); }
  all() { return this.children.flatMap(child => [child, ...child.all()]); }
  matches(selector) { const match = selector.match(/^\[data-([a-z-]+)\]$/); return !!match && Object.hasOwn(this.dataset, match[1].replace(/-([a-z])/g, (_, c) => c.toUpperCase())); }
  querySelectorAll(selector) { return this.all().filter(node => node.matches(selector)); }
  querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
  closest(selector) { let node = this; while (node && !node.matches(selector)) node = node.parent; return node; }
}

function board(rows, headers) {
  const nodes = {};
  for (const id of ['server-status-list', 'server-status-message', 'server-status-environment', 'server-status-role', 'server-status-auto', 'server-status-refresh'])
    nodes[id] = new FakeNode(id.endsWith('list') ? 'div' : 'input');
  nodes['server-status-auto'].checked = true;
  const timers = [], calls = [], windowListeners = {};
  const document = { hidden: false, getElementById: id => nodes[id] || null, createElement: tag => new FakeNode(tag), addEventListener() {}, removeEventListener() {} };
  const context = vm.createContext({
    document, AbortController,
    window: { addEventListener: (type, listener) => (windowListeners[type] ||= []).push(listener), removeEventListener() {} },
    setTimeout: (fn, ms) => { timers.push({ fn, ms }); return timers.length; }, clearTimeout() {},
    Date, Math, String, Array, Map, encodeURIComponent,
    fetch: async (url) => { calls.push(url); return { ok: true, headers: { get: name => (headers || {})[name] || null }, json: async () => ({ success: true, data: url.includes('container-log') ? { text: '<b>log</b>' } : rows }) }; }
  });
  vm.runInContext(source, context);
  return { nodes, timers, calls, windowListeners };
}

const flush = () => new Promise(resolve => setImmediate(resolve));
const hostile = '<img src=x onerror=alert(1)>';
const rows = [
  { serverId: 3, name: hostile, serverType: 'WEB', environment: 'PROD', groupName: 'PRD-WEB', ipAddress: '10.0.0.3',
    registrationState: 'ACTIVE', connectionState: 'CONNECTED', lastSeenAt: '2026-11-23T10:00:01.123', agentVersion: '1.17.0', ready: true,
    observedAt: '2026-11-23T10:00:00', stale: false,
    snapshot: { dockerAvailable: true, nginxActive: true, nginxConfigOk: true, webGuardOk: false, truncated: false,
      disks: [{ mount: '/', usedPercent: 41, totalMiB: 40960, availableMiB: 20480 }], listeners: [{ address: '127.0.0.1', port: 18080 }, { address: '::', port: 80 }],
      containers: [{ projectId: 6, name: 'portal', imageId: 'sha256:' + 'a'.repeat(64), state: 'running', restartCount: 2, cpuPercent: 1.5, memory: '28MiB / 256MiB',
        ports: [{ hostAddress: '127.0.0.1', hostPort: 18080, containerPort: 8080, protocol: 'tcp' }] }] } },
  { serverId: 4, name: 'was1', serverType: 'WAS', environment: 'TEST', registrationState: 'SSH', connectionState: 'SSH', stale: true, snapshot: null }
];

test('board renders agent values as text, never as markup, and polls every 5 seconds', async () => {
  const screen = board(rows);
  await flush(); await flush();
  const list = screen.nodes['server-status-list'];
  const text = list.textContent;
  assert.ok(text.includes(hostile), 'hostile name is shown literally');
  assert.equal(list.all().some(node => node.tagName === 'IMG'), false);
  for (const expected of ['에이전트 연결됨', '127.0.0.1:18080 → 8080/tcp', '재시작', '2회', '1.5% / 28MiB / 256MiB', '/ 41% 사용', '[::]:80', 'OS Nginx', 'WEB 컨테이너 외부 노출 차단', '빠짐', 'SSH 관리 서버']) {
    assert.ok(text.includes(expected), expected);
  }
  assert.deepEqual(screen.calls, ['/api/v1/server-status']);
  assert.equal(screen.timers.at(-1).ms, 5000);
  screen.timers.at(-1).fn();
  await flush(); await flush();
  assert.equal(screen.calls.length, 2);
});

test('filters by environment and role and fetches a log only on demand', async () => {
  const screen = board(rows);
  await flush(); await flush();
  const list = screen.nodes['server-status-list'];
  screen.nodes['server-status-role'].value = 'WAS';
  screen.nodes['server-status-role'].dispatch('change');
  assert.equal(list.querySelectorAll('[data-server-card]').length, 1);
  assert.ok(!list.textContent.includes(hostile));
  screen.nodes['server-status-role'].value = '';
  screen.nodes['server-status-environment'].value = 'PROD';
  screen.nodes['server-status-environment'].dispatch('change');
  const button = list.all().find(node => node.tagName === 'BUTTON' && node.textContent === '최근 로그');
  assert.ok(button);
  button.dispatch('click');
  await flush(); await flush();
  assert.equal(screen.calls.at(-1), '/api/v1/operator/servers/3/container-log?projectId=6&lines=100');
  assert.equal(list.querySelector('[data-server-log]').textContent, '<b>log</b>');
});

test('last refresh uses the deploy server clock and format, not the browser clock (r17 U01)', async () => {
  const screen = board(rows, { 'X-Deploy-Server-Time': '2026-11-23T03:27:14' });
  await flush(); await flush();
  const text = screen.nodes['server-status-message'].textContent;
  assert.match(text, /^마지막 조회 2026-11-23 03:27:14 · 서버 2대/);
  // r18 V06: the board and the logs page use one rule - Korean time (KST), labelled. The server converts the values.
  assert.match(text, /시각은 모두 한국 시각\(KST\)$/);
  assert.doesNotMatch(source, /서버 기준/);
  assert.match(template, /시각은 모두 한국 시각\(KST\)입니다/);
  assert.doesNotMatch(source, /toLocaleTimeString/);
});

test('inspect failure is shown as a collection failure, SELinux proxy state is visible (r17 D9/D2)', async () => {
  const failed = [{ ...rows[0], snapshot: { ...rows[0].snapshot, containers: [], containerQueryFailed: true, truncated: false,
    selinux: { mode: 'Enforcing', proxyAllowed: false } } }];
  const screen = board(failed);
  await flush(); await flush();
  const text = screen.nodes['server-status-list'].textContent;
  assert.ok(text.includes('컨테이너 상태 수집에 실패했습니다'));
  assert.ok(text.includes('컨테이너 상태 수집 실패'));
  assert.ok(!text.includes('컨테이너가 많아 일부만'));
  assert.ok(text.includes('httpd_can_network_connect 꺼짐'));
});

test('leaving the page stops polling', async () => {
  const screen = board(rows);
  await flush(); await flush();
  screen.windowListeners['deploy:page-leave'].forEach(listener => listener());
  const before = screen.calls.length;
  screen.timers.at(-1).fn();
  await flush();
  assert.equal(screen.calls.length, before);
});

test('menu, page and API are limited to operators and super administrators', () => {
  assert.match(layout, /data-page="server-status"[^>]*sec:authorize="hasAnyRole\('OPERATOR','SUPER_ADMIN'\)"/);
  assert.match(security, /"\/deploy\/server-status", "\/api\/v1\/server-status\/\*\*"\)\.hasAnyRole\("OPERATOR", "SUPER_ADMIN"\)/);
  assert.match(template, /server-status\.js/);
  assert.doesNotMatch(source, /innerHTML/);
});

test('an agent older than the minimum version shows "에이전트 갱신 필요" (r19 version pairing)', async () => {
  const old = [Object.assign({}, rows[0], { name: 'web-old', agentVersion: '1.0.0', agentUpdateRequired: true, minAgentVersion: '1.1.0' }),
    Object.assign({}, rows[0], { serverId: 5, name: 'web-new', agentVersion: '1.2.0', agentUpdateRequired: false, minAgentVersion: '1.1.0' })];
  const screen = board(old);
  await flush(); await flush();
  const cards = screen.nodes['server-status-list'].querySelectorAll('[data-server-card]');
  assert.equal(cards.length, 2);
  assert.ok(cards[0].textContent.includes('에이전트 갱신 필요'));
  assert.ok(cards[0].textContent.includes('최소 1.1.0'));
  assert.ok(!cards[1].textContent.includes('에이전트 갱신 필요'));
  // an older Deploy (no key) or an unknown version shows nothing extra
  const legacy = board([Object.assign({}, rows[0], { agentVersion: '1.0.0' })]);
  await flush(); await flush();
  assert.ok(!legacy.nodes['server-status-list'].textContent.includes('에이전트 갱신 필요'));
});
