// r18 재확인 3차: N5(미확정 작업을 등록 해제 없이 확정)와 N3'(WEB 상태 확인 경로 경고)의 화면 회귀.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../../main/resources');
const read = rel => fs.readFileSync(path.join(root, rel), 'utf8');
const agent = read('static/js/server-agent.js');
const statusSource = read('static/js/server-status.js');
const requestDetail = read('templates/pages/request-detail.html');
const statusTemplate = read('templates/pages/server-status.html');
const detail = read('templates/pages/project-detail.html');
const projects = read('templates/pages/projects.html');
const css = read('static/css/styles.css');

function settleFixture(reason, acknowledged, busyTask) {
  const state = { id: 7, data: { busyTask } };
  const calls = [];
  let callback;
  const settled = { hidden: true, items: [], replaceChildren() { this.items = []; }, append(...items) { this.items.push(...items); } };
  const context = { state, active: state, Number, encodeURIComponent,
    document: { createElement: tag => ({ tagName: tag }) },
    host: { querySelector: selector => selector.includes('settled') ? settled : selector.includes('reason') ? { value: reason } : { checked: acknowledged } },
    bind: (_, fn) => { callback = fn; }, endpoint: (_, suffix) => '/api/v1/servers/7/agent' + suffix,
    api: async (...args) => calls.push(args), refresh: async () => { calls.push(['refresh']); } };
  const start = agent.indexOf("    bind('[data-agent-settle-button]'");
  const end = agent.indexOf('    refresh(state).catch', start);
  assert.ok(start > 0 && end > start);
  vm.runInNewContext(agent.slice(start, end), context);
  return { callback, calls, settled };
}

test('N5: settling needs a reason, the confirmation and a task the server says can be settled', async () => {
  const allowed = { id: 'task7', state: 'UNKNOWN', settleAllowed: true };
  for (const [reason, ack, busy] of [['', true, allowed], ['확인함', false, allowed], ['확인함', true, { ...allowed, settleAllowed: false }], ['확인함', true, null]]) {
    const fixture = settleFixture(reason, ack, busy);
    await assert.rejects(() => fixture.callback({}));
    assert.equal(fixture.calls.length, 0);
  }
  const fixture = settleFixture('  직전 버전 서비스 확인  ', true, allowed), output = {};
  await fixture.callback(output);
  assert.equal(JSON.stringify(fixture.calls[0]), JSON.stringify(['/api/v1/servers/7/agent/tasks/task7/settle', 'POST', { reason: '직전 버전 서비스 확인', acknowledged: true }]));
  assert.equal(JSON.stringify(fixture.calls[1]), JSON.stringify(['refresh']));
  // r18 N6: 확정 뒤의 순서(트래픽 복구 → 새 배포)를 알리고, 실패한 요청으로 가는 링크를 남긴다.
  assert.match(output.textContent, /^미확정 작업을 확정했습니다\. 다음 순서로 진행하세요: ① 실패한 배포 요청 상세에서 \[트래픽 복구\] ② 그다음 새 배포 요청\./);
  assert.equal(fixture.settled.hidden, false);
  assert.match(fixture.settled.items[0], /\[트래픽 복구\]를 먼저 실행한 뒤 새 배포 요청/);
  assert.equal(fixture.settled.items.length, 1, 'no link when the failed request is not known');
  const linked = settleFixture('확인', true, { ...allowed, request: { id: 46, reqNo: 'REQ-20261124-017' } });
  await linked.callback({});
  assert.equal(linked.settled.items[1].href, '/deploy/request-detail?id=46');
  assert.equal(linked.settled.items[1].textContent, '실패한 요청 REQ-20261124-017 열기');
  assert.doesNotMatch(agent.slice(agent.indexOf("bind('[data-agent-settle-button]'"), agent.indexOf('    refresh(state).catch')), /\/revoke|\/resolve`/);
});

test('N5: the agent dialog explains what happened and what to do, in order, without revoking', () => {
  const start = agent.indexOf('<div class="agent-settle" data-agent-settle hidden>');
  const section = agent.slice(start, agent.indexOf('<div data-agent-resolve hidden>', start));
  assert.ok(start > 0);
  assert.match(section, /<h4>미확정 작업 확정<\/h4>/);
  assert.equal((section.match(/<li>/g) || []).length, 5);
  assert.match(section, /<ol class="agent-steps">\s*<li>먼저 1~2분 기다립니다\./);
  assert.match(section, /등록 해제나 재등록은 필요 없습니다\./);
  // r18 N6: 확정 → 실패한 요청에서 트래픽 복구 → 새 배포. 순서가 바뀌면 교착된다.
  const order = ['[미확정 작업 확정]을 누릅니다', '실패한 배포 요청 상세에서 [트래픽 복구]를 실행합니다', '트래픽 복구가 끝난 다음에 새 배포 요청을 만듭니다'].map(text => section.indexOf(text));
  assert.ok(order[0] > 0 && order[0] < order[1] && order[1] < order[2], JSON.stringify(order));
  assert.match(section, /"미복귀 롤링"으로 거절됩니다/);
  assert.match(section, /<a data-agent-settle-request hidden><\/a>/);
  assert.match(agent, /const failed = unknown && busy\.request && Number\.isInteger\(busy\.request\.id\) \? busy\.request : null;\s*requestLink\.hidden = !failed;/);
  assert.match(section, /data-agent-settle-ack>서버의 실제 상태를 확인했고, 이 작업을 성공으로 처리하지 않는다는 것을 이해했습니다\./);
  assert.match(section, /에이전트 신원이 의심스러우면[^<]*\[등록 해제\]/);
  // Shown only for an approved registration with an unknown task; otherwise the reason replaces the form.
  assert.match(agent, /const unknown = !!busy && \['UNKNOWN','UNCERTAIN'\]\.includes\(busy\.state\) && data\.registrationState === 'ACTIVE' && busy\.readOnlyQueryRecoverable !== true;/);
  assert.match(agent, /const allowed = state\.admin && busy\.settleAllowed === true;/);
  assert.match(agent, /busy\.settleBlockedReason \|\| '지금은 확정할 수 없습니다\./);
  assert.match(agent, /settle\.querySelector\('\[data-agent-settle-form\]'\)\.hidden = !allowed;/);
  // The revoke path stays for a suspect identity.
  assert.match(agent, /data-agent-resolve hidden>/);
  assert.match(css, /\.agent-modal \.agent-settle \{[^}]*border: 1px solid #fde68a/);
  assert.doesNotMatch(css.slice(css.indexOf('.agent-steps')), /border-left/);
});

class Node {
  constructor(tag) { this.tagName = String(tag).toUpperCase(); this.children = []; this._text = ''; this.dataset = {}; this.listeners = {}; this.value = ''; this.checked = true; this.className = ''; this.parent = null; }
  get textContent() { return this.children.length ? this.children.map(c => c.textContent).join('') : this._text; }
  set textContent(v) { this.children = []; this._text = String(v); }
  set innerHTML(v) { throw new Error('innerHTML is forbidden'); }
  get isConnected() { return true; }
  append(...items) { items.forEach(item => { const node = typeof item === 'string' ? Object.assign(new Node('#text'), { _text: item }) : item; node.parent = this; this.children.push(node); }); }
  replaceChildren(...items) { this.children = []; this._text = ''; this.append(...items); }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  removeEventListener() {}
  setAttribute() {}
  all() { return this.children.flatMap(child => [child, ...child.all()]); }
  matches() { return false; }
  querySelectorAll() { return []; }
  querySelector() { return null; }
  closest() { return null; }
}
const flush = () => new Promise(resolve => setImmediate(resolve));

async function board(rows, admin, withAgent = true) {
  const nodes = {};
  for (const id of ['server-status-list', 'server-status-message', 'server-status-environment', 'server-status-role', 'server-status-auto', 'server-status-refresh'])
    nodes[id] = new Node(id.endsWith('list') ? 'div' : 'input');
  nodes['server-status-list'].dataset.agentAdmin = admin ? 'true' : 'false';
  const opened = [];
  const document = { hidden: false, getElementById: id => nodes[id] || null, createElement: tag => new Node(tag), addEventListener() {}, removeEventListener() {} };
  const window = { addEventListener() {}, removeEventListener() {} };
  if (withAgent) window.DeployAgent = { open: button => opened.push({ ...button.dataset }) };
  vm.runInContext(statusSource, vm.createContext({ document, AbortController, window, setTimeout: () => 1, clearTimeout() {}, Date, Math, String, Array, Map, encodeURIComponent,
    fetch: async () => ({ ok: true, headers: { get: () => '2026-11-24T10:00:00' }, json: async () => ({ success: true, data: rows }) }) }));
  await flush(); await flush();
  return { list: nodes['server-status-list'], opened };
}

test('N5: the status board says the server cannot be deployed to and opens the agent dialog', async () => {
  const row = { serverId: 2, name: 'test-web-01', serverType: 'WEB', environment: 'TEST', registrationState: 'ACTIVE', connectionState: 'CONNECTED',
    lastSeenAt: '2026-11-24T10:00:00', observedAt: '2026-11-24T10:00:00', stale: false, snapshot: null,
    busyTask: { id: 'c0e0d080', state: 'UNKNOWN', settleAllowed: false, settleBlockedReason: '에이전트가 아직 작업을 실행 중이라고 보고합니다.' } };
  const screen = await board([row], true);
  const text = screen.list.textContent;
  assert.ok(screen.list.all().some(node => node.className === 'status-badge failed' && node.textContent === '미확정 작업'));
  assert.ok(text.includes('배포 가능 여부'));
  assert.ok(text.includes('정리될 때까지 이 서버로는 배포하지 않습니다'));
  assert.ok(text.includes('[미확정 작업 확정]'));
  assert.ok(text.includes('① 에이전트 창의 [미확정 작업 확정] ② 실패한 배포 요청 상세의 [트래픽 복구] ③ 새 배포 요청.'));
  assert.ok(text.includes('에이전트가 아직 작업을 실행 중이라고 보고합니다.'));
  assert.ok(!screen.list.all().some(node => node.tagName === 'A'), 'no request link when the failed request is not known');
  const withRequest = await board([{ ...row, busyTask: { ...row.busyTask, request: { id: 46, reqNo: 'REQ-20261124-017' } } }], true);
  const link = withRequest.list.all().find(node => node.tagName === 'A');
  assert.equal(link.href, '/deploy/request-detail?id=46');
  assert.equal(link.textContent, '실패한 요청 REQ-20261124-017 열기');
  const button = screen.list.all().find(node => node.tagName === 'BUTTON' && node.textContent === '에이전트 창 열기');
  assert.ok(button);
  button.listeners.click[0]();
  assert.deepEqual(screen.opened, [{ agentServer: '2', agentName: 'test-web-01', agentAdmin: 'true', agentTestAllowed: 'true' }]);
  // An operator who is not the administrator can open the dialog but is not offered the admin form.
  const operator = await board([row], false);
  operator.list.all().find(node => node.tagName === 'BUTTON' && node.textContent === '에이전트 창 열기').listeners.click[0]();
  assert.equal(operator.opened[0].agentAdmin, 'false');
  // A server without an unknown task shows none of this.
  const clean = await board([{ ...row, busyTask: null }], true);
  assert.ok(!clean.list.textContent.includes('미확정 작업'));
  assert.match(statusTemplate, /id="server-status-list"[^>]*\s+th:attr="data-agent-admin=\$\{currentUser != null and currentUser\.role == 'SUPER_ADMIN'\}"/);
});

test('N5: a request that failed on an unknown agent result shows ordered steps and links', () => {
  const start = requestDetail.indexOf('id="request-unknown-task-guide"');
  assert.ok(start > 0);
  const guide = requestDetail.slice(start, requestDetail.indexOf('id="request-unrestored-rollout-guide"', start));
  assert.match(requestDetail.slice(start - 200, start + 700), /#strings\.contains\(request\.failureReason, '결과를 확인 중입니다'\) or #strings\.contains\(request\.failureReason, '에이전트가 재시작되어'\)/);
  assert.equal((guide.match(/<li>/g) || []).length, 4);
  assert.match(guide, /\[에이전트 관리\]/);
  assert.match(guide, /\[미확정 작업 확정\]을 누릅니다\(최고 관리자\)/);
  const order = ['[미확정 작업 확정]을 누릅니다', '이 화면의 [트래픽 복구]</b>를 실행합니다', '<b>다음에</b> 새 배포 요청을 만듭니다'].map(text => guide.indexOf(text));
  assert.ok(order[0] > 0 && order[0] < order[1] && order[1] < order[2], JSON.stringify(order));
  // r18 5차: 트래픽을 뺀 것이 다른 요청이면 그 요청 번호·링크를, 알 수 없으면 일반 문구를 쓴다. "이 화면"은 자기 작업이 미확정일 때만.
  assert.match(guide, /th:if="\$\{trafficHolderRequest != null\}"><b>트래픽을 빼 둔 요청\s*<a th:href="@\{\/deploy\/request-detail\(id=\$\{trafficHolderRequest\.id\}\)\}" th:text="\$\{trafficHolderRequest\.reqNo\}">REQ<\/a>\s*상세의 \[트래픽 복구\]<\/b>/);
  assert.match(guide, /th:if="\$\{trafficHolderRequest == null and #strings\.contains\(request\.failureReason, '서버의 이전 작업 결과를 확인 중'\)\}"><b>트래픽을 빼 둔 요청\(이전에 실패한 배포 요청\) 상세의 \[트래픽 복구\]<\/b>/);
  assert.match(guide, /th:if="\$\{trafficHolderRequest == null and !#strings\.contains\(request\.failureReason, '서버의 이전 작업 결과를 확인 중'\)\}"><b>이 화면의 \[트래픽 복구\]<\/b>/);
  assert.match(guide, /"미복귀 롤링"으로 거절됩니다/);
  assert.match(guide, /th:href="@\{\/deploy\/server-groups\}" data-page="server-groups">서버 그룹 열기<\/a>/);
});

test('N6: a request refused for an unrestored rolling points at the request that holds the traffic', () => {
  const start = requestDetail.indexOf('id="request-unrestored-rollout-guide"');
  assert.ok(start > 0);
  const box = requestDetail.slice(start, requestDetail.indexOf('<section class="section-card" aria-label="승인된 컨테이너 종료 유예">', start));
  assert.match(box, /#strings\.contains\(request\.failureReason, '미복귀 롤링'\)/);
  assert.match(box, /request\.status\.name\(\) == 'TEST_FAILED' or request\.status\.name\(\) == 'PROD_FAILED'/);
  assert.equal((box.match(/<li>/g) || []).length, 2);
  assert.ok(box.indexOf('[트래픽 복구]를 실행합니다') < box.indexOf('새 배포 요청을 만듭니다'));
  assert.match(box, /th:if="\$\{blockingRolloutRequestId != null\}"\s+th:href="@\{\/deploy\/request-detail\(id=\$\{blockingRolloutRequestId\}\)\}">트래픽을 빼 둔 요청 열기<\/a>/);
  assert.doesNotMatch(box, /border-left|gradient/);
});

function switchWarning(values, original, editing) {
  const start = detail.indexOf('function updateHealthPathWarning()');
  const body = detail.slice(start, detail.indexOf('\n  }\n', start) + 4);
  const warn = { hidden: true }, switching = { hidden: true };
  const document = { getElementById: id => id === 'cmp-hpath-switch-warn' ? switching : id.endsWith('-warn') ? warn
    : id === 'cmp-id' ? { value: editing ? '12' : '' }
    : { value: values[id] === undefined ? '' : values[id] } };
  vm.runInNewContext(body + '\nupdateHealthPathWarning();', { document, cmpOriginalHealthPath: original });
  return switching.hidden;
}

test('N9: changing an existing WEB unit path to /healthz explains the order, and never blocks', () => {
  const web = { 'cmp-role': 'WEB', 'cmp-type': 'CONTAINER', 'cmp-hmode': 'SSH_LOCAL_CURL', 'cmp-hpath': '/healthz' };
  assert.equal(switchWarning(web, '/', true), false, 'existing unit: / -> /healthz is explained');
  assert.equal(switchWarning(web, '/status', true), false);
  assert.equal(switchWarning(web, '/healthz', true), true, 'unchanged');
  assert.equal(switchWarning(web, '', true), true, 'no earlier path');
  assert.equal(switchWarning(web, '/', false), true, 'a new unit has no serving container');
  assert.equal(switchWarning({ ...web, 'cmp-hpath': '/' }, '/', true), true);
  assert.equal(switchWarning({ ...web, 'cmp-role': 'WAS' }, '/', true), true);
  const at = detail.indexOf('id="cmp-hpath-switch-warn"');
  const text = detail.slice(at, detail.indexOf('</p>', at));
  assert.match(text, /role="status" hidden>이미 배포된 WEB 단위의 경로를 \/healthz 로 바꾸고 있습니다\./);
  assert.match(text, /\/healthz 를 제공하는 이미지를 먼저 배포한 뒤 경로를 바꾸는 순서를 권장합니다\./);
  assert.match(text, /현재 컨테이너의 가용 판정은 그 컨테이너가 배포될 때의 경로로 계속합니다\./);
  assert.match(detail, /cmpOriginalHealthPath = d\.hpath \|\| '';/);
  assert.match(detail, /v\('cmp-order', '10'\);\s*cmpOriginalHealthPath = '';/);
});

function healthWarning(source, name, values) {
  const start = source.indexOf('function ' + name + '()');
  assert.ok(start > 0, name);
  const body = source.slice(start, source.indexOf('\n  }\n', start) + 4);
  const warn = { hidden: true };
  const document = { getElementById: id => id === 'cmp-hpath-switch-warn' ? { hidden: true } : id.endsWith('-warn') ? warn : { value: values[id] === undefined ? '' : values[id] } };
  vm.runInNewContext(body + '\n' + name + '();', { document });
  return warn.hidden;
}

test("N3': a WEB container health path other than /healthz is warned about, never blocked", () => {
  const web = { 'cmp-role': 'WEB', 'cmp-type': 'CONTAINER', 'cmp-hmode': 'SSH_LOCAL_CURL' };
  assert.equal(healthWarning(detail, 'updateHealthPathWarning', { ...web, 'cmp-hpath': '/healthz' }), true);
  assert.equal(healthWarning(detail, 'updateHealthPathWarning', { ...web, 'cmp-hpath': '' }), true);
  assert.equal(healthWarning(detail, 'updateHealthPathWarning', { ...web, 'cmp-hpath': '/' }), false, 'existing units using "/" get a warning');
  assert.equal(healthWarning(detail, 'updateHealthPathWarning', { ...web, 'cmp-hpath': ' /status ' }), false);
  assert.equal(healthWarning(detail, 'updateHealthPathWarning', { ...web, 'cmp-role': 'WAS', 'cmp-hpath': '/actuator/health' }), true);
  assert.equal(healthWarning(detail, 'updateHealthPathWarning', { ...web, 'cmp-type': 'STATIC_BUNDLE', 'cmp-hpath': '/' }), true);
  assert.equal(healthWarning(projects, 'wizHealthPathWarning', { 'wiz-unit-web-health': '' }), true);
  assert.equal(healthWarning(projects, 'wizHealthPathWarning', { 'wiz-unit-web-health': '/healthz' }), true);
  assert.equal(healthWarning(projects, 'wizHealthPathWarning', { 'wiz-unit-web-health': '/health' }), false);
  for (const [source, id] of [[detail, 'cmp-hpath-warn'], [projects, 'wiz-unit-web-health-warn']]) {
    const text = source.slice(source.indexOf('id="' + id + '"'), source.indexOf('</p>', source.indexOf('id="' + id + '"')));
    assert.match(text, /role="status" hidden>WEB 컨테이너 상태 확인 경로가 \/healthz 가 아닙니다\./);
    assert.match(text, /SPA 는 없는 경로에도 200 을 돌려주므로/);
    assert.match(text, /(저장|등록)은 할 수 있습니다\./);
  }
  // The save path has no client-side refusal tied to the health path.
  assert.doesNotMatch(detail, /healthz[^\n]{0,80}return ['"]/);
  assert.match(css, /\.health-path-warn\[hidden\] \{ display: none; \}/);
});
