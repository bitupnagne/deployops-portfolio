// r19 AI 로그 브리핑: 메뉴·화면 등록, 사건 카드 그리기(장애 강조·버튼·링크), 감시 상태 줄, 대시보드 카드, 로그 조회 미리 채움, 화면 규칙.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const resources = path.resolve(__dirname, '../../main/resources');
const java = path.resolve(__dirname, '../../main/java/com/portfolio/deployops');
const read = rel => fs.readFileSync(path.join(resources, rel), 'utf8');
const readJava = rel => fs.readFileSync(path.join(java, rel), 'utf8');
const briefingSource = read('static/js/log-briefing.js');
const cardSource = read('static/js/log-briefing-card.js');
const logsSource = read('static/js/logs.js');
const template = read('templates/pages/log-briefing.html');
const dashboard = read('templates/pages/dashboard.html');
const css = read('static/css/styles.css');

/** textContent·children 만 쓰는 작은 가짜 DOM. innerHTML 을 쓰면 실패한다. */
class Node {
  constructor(tag) {
    this.tagName = String(tag).toUpperCase(); this.children = []; this._text = ''; this.dataset = {}; this.listeners = {};
    this.attrs = {}; this.value = ''; this.checked = false; this.disabled = false; this.hidden = false; this.className = '';
    const self = this;
    this.classList = {
      toggle(name, on) { const set = new Set(self.className.split(/\s+/).filter(Boolean)); if (on === undefined ? !set.has(name) : on) set.add(name); else set.delete(name); self.className = [...set].join(' '); },
      contains(name) { return self.className.split(/\s+/).includes(name); },
      add(name) { this.toggle(name, true); }, remove(name) { this.toggle(name, false); }
    };
  }
  get textContent() { return this.children.length ? this.children.map(c => c.textContent).join('') : this._text; }
  set textContent(v) { this.children = []; this._text = String(v); }
  set innerHTML(v) { throw new Error('innerHTML is forbidden'); }
  append(...items) { items.forEach(item => this.children.push(typeof item === 'string' ? Object.assign(new Node('#text'), { _text: item }) : item)); }
  replaceChildren(...items) { this.children = []; this.append(...items); }
  addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
  setAttribute(k, v) { this.attrs[k] = String(v); }
  getAttribute(k) { return this.attrs[k]; }
  contains() { return true; }
  all() { return this.children.flatMap(c => [c, ...c.all()]); }
  querySelectorAll(selector) {
    const cls = selector.startsWith('.') ? selector.slice(1) : null;
    return this.all().filter(n => cls ? n.className.split(/\s+/).includes(cls) : n.tagName === selector.toUpperCase());
  }
  querySelector(selector) { return this.querySelectorAll(selector)[0] || null; }
  click() { (this.listeners.click || []).forEach(fn => fn({ preventDefault() {} })); }
}
const text = node => node.textContent;
const find = (node, predicate) => node.all().find(predicate);

function briefingPage(responses) {
  const nodes = {};
  for (const id of ['lb-page', 'lb-status', 'lb-list', 'lb-message', 'lb-more', 'lb-refresh', 'lb-project', 'lb-environment', 'lb-range', 'lb-state'])
    nodes[id] = new Node('div');
  nodes['lb-range'].value = '24h';
  for (const verdict of ['', 'OUTAGE', 'ERROR', 'TRANSIENT', 'IGNORE']) {
    const tab = new Node('button'); tab.className = 'lb-tab'; tab.dataset.verdict = verdict;
    const count = new Node('span'); count.className = 'lb-tab-count'; count.dataset.count = verdict || 'ALL';
    tab.append(count); nodes['lb-page'].append(tab);
  }
  const calls = [];
  const window = { addEventListener() {}, removeEventListener() {} };
  const context = vm.createContext({
    window, URLSearchParams, Math, Number, String, Array, Object, JSON, setTimeout: () => 1, clearTimeout() {}, encodeURIComponent,
    document: { getElementById: id => nodes[id] || null, createElement: tag => new Node(tag), querySelector: () => null, querySelectorAll: () => [], hidden: false },
    fetch: async (url, options) => { calls.push({ url, options }); return { ok: true, json: async () => ({ success: true, data: responses(url) }) }; }
  });
  vm.runInContext(briefingSource, context);
  return { nodes, calls, api: window.DeployLogBriefing };
}

const outage = {
  id: 9, verdict: 'OUTAGE', verdictLabel: '장애', severity: 5, status: 'NEW', statusLabel: '새 사건', projectName: '결제 API', environment: 'PROD',
  sourceLabel: '컨테이너 로그', servers: 'WAS1, WAS2', containers: 'deploy-pay-1', exceptionClass: 'java.sql.SQLException',
  firstSeen: '2026-11-26 09:00:00', lastSeen: '2026-11-26 10:29:00', count: 17, lastCycleCount: 3, excerpt: '10:29:00.000  ERROR <b>x</b>',
  reason: 'DB 연결 거부로 주문 조회가 실패합니다.\n같은 시각 3대에서 반복됩니다.', actions: ['DB 상태 확인', '연결 풀 확인'], judgeSource: 'AI',
  judgeLabel: 'AI 판단', model: 'qwen3-27b-awq', judgedAt: '2026-11-26 10:29:30', logsLink: '/deploy/logs?projectId=12&logQ=java.sql.SQLException', reopenedCount: 0
};

test('the briefing page is a menu item under 인프라 관리 for every signed-in user, with matching breadcrumb and title', () => {
  const layout = read('templates/layout/main.html');
  assert.match(layout, /data-page="log-briefing" th:href="@\{\/deploy\/log-briefing\}">[\s\S]*?<span>AI 로그 브리핑<\/span>/);
  const infra = layout.slice(layout.indexOf('인프라 관리</div>'), layout.indexOf('<!-- 시스템 -->'));
  assert.ok(infra.includes('data-page="log-briefing"'), 'menu lives in the 인프라 관리 group');
  const pages = readJava('controller/PageViewController.java');
  assert.match(pages, /"log-briefing",/);
  assert.match(pages, /Map\.entry\("log-briefing", "인프라 관리 > AI 로그 브리핑"\)/);
  assert.match(read('static/js/app.js'), /'log-briefing':\s+\{ label: '인프라 관리 > AI 로그 브리핑' \}/);
  assert.match(template, /<h1 class="page-title">AI 로그 브리핑<\/h1>/);
  assert.match(template, /id="lb-settings"[^>]*sec:authorize="hasRole\('SUPER_ADMIN'\)"/);
  for (const id of ['lb-status', 'lb-list', 'lb-project', 'lb-environment', 'lb-range', 'lb-state', 'lb-set-enabled', 'lb-set-ai', 'lb-set-include', 'lb-set-exclude', 'lb-rule-project'])
    assert.match(template, new RegExp('id="' + id + '"'));
  for (const label of ['장애', '오류', '일시 오류', '무시']) assert.match(template, new RegExp('data-verdict="[A-Z]+">' + label + ' '));
});

test('settings and run-now endpoints are super-admin only, viewing is filtered by project permission on the server', () => {
  const controller = readJava('controller/LogBriefingApiController.java');
  for (const mapping of ['@GetMapping("/api/v1/settings/log-watch")', '@PutMapping("/api/v1/settings/log-watch")',
    '@PutMapping("/api/v1/settings/log-watch/projects/{projectId}")', '@PostMapping("/api/v1/settings/log-watch/run-now")']) {
    const at = controller.indexOf(mapping);
    assert.ok(at > 0, mapping);
    assert.match(controller.slice(at, at + 200), /@PreAuthorize\("hasRole\('SUPER_ADMIN'\)"\)/, mapping);
  }
  assert.match(controller, /recordCurrentRequired\("LOG_WATCH_SETTINGS_UPDATE"/);
  assert.match(readJava('service/LogBriefingService.java'), /recordCurrentRequired\(ack \? "LOG_INCIDENT_ACK" : "LOG_INCIDENT_RESOLVE"/);
  assert.match(readJava('view/AuditActionLabel.java'), /"LOG_INCIDENT_ACK", "로그 사건 확인"/);
});

test('an outage card is highlighted with background and icon, shows AI reason, actions, excerpt as text, and the buttons that fit its status', async () => {
  const { api } = briefingPage(() => ({ items: [], counts: {}, total: 0, projects: [] }));
  const card = api.itemNode(outage);
  assert.match(card.className, /\blb-outage\b/);
  assert.equal(text(card.querySelector('.lb-verdict')), '⚠ 장애');
  assert.match(text(card), /심각도 5\/5/);
  assert.match(text(card), /마지막 2026-11-26 10:29:00 KST · 처음 2026-11-26 09:00:00 KST · 누적 17건\(마지막 주기 3건\)/);
  assert.equal(text(card.querySelector('.lb-reason')), outage.reason);
  assert.deepEqual(card.querySelector('.lb-actions').children.map(text), ['DB 상태 확인', '연결 풀 확인']);
  assert.match(text(card.querySelector('.lb-judge')), /^AI 판단 · 모델 qwen3-27b-awq · 10:29 KST$/);
  assert.equal(text(card.querySelector('pre')), outage.excerpt, 'excerpt is shown literally (no HTML)');
  const link = find(card, n => n.tagName === 'A');
  assert.equal(link.href, outage.logsLink);
  assert.equal(text(link), '로그 조회에서 보기');
  const buttons = card.querySelectorAll('button').map(text);
  assert.deepEqual(buttons, ['확인', '해결']);
  const acked = api.itemNode({ ...outage, status: 'ACK', statusLabel: '확인함', ackedBy: '홍길동(hong)', ackedAt: '2026-11-26 10:31:00' });
  assert.deepEqual(acked.querySelectorAll('button').map(text), ['해결']);
  assert.match(text(acked), /확인 홍길동\(hong\) 11-26 10:31/);
  const resolved = api.itemNode({ ...outage, status: 'RESOLVED', statusLabel: '해결됨' });
  assert.deepEqual(resolved.querySelectorAll('button').map(text), []);
  assert.match(resolved.className, /lb-resolved/);
  const ruleOnly = api.itemNode({ ...outage, verdict: 'ERROR', verdictLabel: '오류', judgeSource: 'RULE', judgeLabel: '규칙 판정 · AI 판단 없음', model: null, judgeNote: 'AI 판단 없음: 모델 응답 시간이 초과되었습니다.', logsLink: 'javascript:alert(1)' });
  assert.doesNotMatch(ruleOnly.className, /lb-outage/);
  assert.equal(text(ruleOnly.querySelector('.lb-verdict')), '오류');
  assert.match(text(ruleOnly.querySelector('.lb-judge')), /규칙 판정 · AI 판단 없음 · AI 판단 없음: 모델 응답 시간이 초과/);
  assert.equal(find(ruleOnly, n => n.tagName === 'A'), undefined, 'only /deploy/logs links are rendered');
});

test('the list asks the server with the chosen tab and filters, renders counts and puts the status line on top', async () => {
  const status = { enabled: true, intervalSec: 60, aiLabel: 'AI 연결 정상(마지막 판단 10:29 KST)', aiState: 'OK',
    lastRun: { startedAt: '2026-11-26 10:29:00', status: 'LAGGING', lagSec: 900, stale: false, ageSec: 30, message: '감시 지연: 30분보다 오래된 로그 3줄은 판단하지 않고 건너뛰었습니다' } };
  const page = briefingPage(() => ({ items: [outage], counts: { ALL: 4, OUTAGE: 1, ERROR: 3, TRANSIENT: 0, IGNORE: 0 }, total: 4,
    projects: [{ id: 12, name: '결제 API' }], status }));
  await new Promise(setImmediate);
  assert.match(page.calls[0].url, /^\/api\/v1\/log-briefing\/incidents\?range=24h&page=0$/);
  assert.equal(page.nodes['lb-list'].children.length, 1);
  assert.equal(page.nodes['lb-more'].hidden, false, 'more button when not all rows are shown');
  assert.match(text(page.nodes['lb-status']), /감시 켜짐 · 60초마다·마지막 실행 2026-11-26 10:29:00 KST\(지연\)·감시 지연 15분·감시 지연: 30분보다/);
  assert.match(page.nodes['lb-status'].className, /\bwarn\b/);
  const outageTab = page.nodes['lb-page'].children[1];
  assert.equal(text(outageTab.querySelector('.lb-tab-count')), '1');
  page.nodes['lb-project'].value = '12';
  outageTab.click();
  await new Promise(setImmediate);
  assert.match(page.calls[1].url, /verdict=OUTAGE&projectId=12&range=24h&page=0/);
  assert.deepEqual(JSON.parse(JSON.stringify(page.api.statusParts({ enabled: false, intervalSec: 60, aiLabel: 'AI 판단 꺼짐(규칙 판정만)' }))),
    ['감시 꺼짐 — 최고 관리자가 아래 [감시 설정]에서 켤 수 있습니다', '실행 기록 없음', 'AI 판단 꺼짐(규칙 판정만)']);
});

test('the dashboard card shows outage and error counts for the last hour and the latest outages, and hides when watching is off', () => {
  assert.match(dashboard, /id="dash-log-briefing" hidden/);
  assert.match(dashboard, /<script th:src="@\{\/js\/log-briefing-card\.js\}"><\/script>/);
  const nodes = {};
  for (const id of ['dash-log-briefing', 'dash-lb-counts', 'dash-lb-list', 'dash-lb-status']) nodes[id] = new Node('div');
  const window = {};
  const context = vm.createContext({ window, String, Number, Array,
    document: { getElementById: id => nodes[id] || null, createElement: tag => new Node(tag) },
    fetch: () => new Promise(() => {}) });
  vm.runInContext(cardSource, context);
  window.DeployLogBriefingCard.render({ enabled: false });
  assert.equal(nodes['dash-log-briefing'].hidden, true);
  window.DeployLogBriefingCard.render({ enabled: true, outageLastHour: 2, errorLastHour: 5,
    latestOutages: [{ projectName: '결제 API', environment: 'PROD', servers: 'WAS1', lastSeen: '2026-11-26 10:29:00', severity: 5, statusLabel: '새 사건', reason: 'DB 연결 거부' }],
    status: { lastRun: { startedAt: '2026-11-26 10:29:00' }, aiLabel: 'AI 연결 정상' } });
  assert.equal(nodes['dash-log-briefing'].hidden, false);
  assert.equal(text(nodes['dash-lb-counts']), '최근 1시간 장애 2건, 오류 5건');
  assert.match(nodes['dash-log-briefing'].className, /lb-card-alert/);
  assert.match(text(nodes['dash-lb-list']), /⚠ 결제 API · PROD · WAS1 · 11-26 10:29 KST · 심각도 5 · 새 사건DB 연결 거부/);
  assert.equal(nodes['dash-lb-list'].children[0].children[0].href, '/deploy/log-briefing?verdict=OUTAGE');
  assert.equal(text(nodes['dash-lb-status']), '마지막 감시 10:29 KST · AI 연결 정상');
  window.DeployLogBriefingCard.render({ enabled: true, outageLastHour: 0, errorLastHour: 0, latestOutages: [] });
  assert.match(text(nodes['dash-lb-list']), /처리하지 않은 장애가 없습니다/);
  assert.doesNotMatch(nodes['dash-log-briefing'].className, /lb-card-alert/);
});

test('"로그 조회에서 보기" fills the logs page from data-prefill-* and searches once', async () => {
  const logsTemplate = read('templates/pages/logs.html');
  for (const key of ['server', 'source', 'environment', 'from', 'to', 'q']) assert.match(logsTemplate, new RegExp('th:data-prefill-' + key + '="'));
  assert.match(readJava('controller/PageViewController.java'), /\{"logQ", "q", "\[\^\\\\p\{Cntrl\}\]\{1,200\}"\}/);
  const nodes = {};
  for (const id of ['logs-page', 'logs-project', 'logs-environment', 'logs-server', 'logs-source', 'logs-container', 'logs-from', 'logs-to', 'logs-q',
    'logs-ignore-case', 'logs-rows', 'logs-message', 'logs-status', 'logs-search', 'logs-download', 'logs-live']) nodes[id] = new Node('div');
  Object.assign(nodes['logs-page'].dataset, { prefillServer: '7', prefillSource: 'CONTAINER', prefillEnvironment: 'PROD',
    prefillFrom: '2026-11-26T10:24', prefillTo: '2026-11-26T10:30', prefillQ: 'java.sql.SQLException' });
  nodes['logs-environment'].append(Object.assign(new Node('option'), { value: 'PROD' }));
  const calls = [];
  const window = { addEventListener() {}, removeEventListener() {}, location: {} };
  const context = vm.createContext({ window, URLSearchParams, Date, Math, Number, String, Array, Object, setTimeout, clearTimeout,
    document: { getElementById: id => nodes[id] || null, createElement: tag => new Node(tag) },
    fetch: async url => { calls.push(url); return { ok: true, json: async () => ({ success: true, data: url.includes('/streams')
      ? { servers: [{ serverId: 7, serverName: 'WAS7', serverType: 'WAS', environment: 'PROD' }], projects: [], containers: [], operator: true, retentionDays: 90 }
      : { rows: [], gaps: [], from: '-', to: '-', scannedSegments: 0 } }) }; } });
  vm.runInContext(logsSource, context);
  await new Promise(setImmediate); await new Promise(setImmediate);
  assert.equal(nodes['logs-from'].value, '2026-11-26T10:24');
  assert.equal(nodes['logs-to'].value, '2026-11-26T10:30');
  assert.equal(nodes['logs-q'].value, 'java.sql.SQLException');
  assert.equal(nodes['logs-server'].value, '7');
  const search = calls.find(url => url.startsWith('/api/v1/logs/search'));
  assert.ok(search, 'searched once after the lists arrived');
  assert.match(search, /serverId=7/);
  assert.match(search, /environment=PROD/);
  assert.match(search, /q=java\.sql\.SQLException/);
  assert.match(search, /from=2026-11-26T10%3A24/);
});

test('briefing styles keep the r18 rules: 38px controls, wrapping text, no gradients, no coloured left band', () => {
  const block = css.slice(css.indexOf('/* r19 AI 로그 브리핑'));
  assert.ok(block.length > 100);
  assert.match(block, /\.lb-tab \{ min-height: 38px;/);
  assert.match(block, /\.lb-filters \.form-select \{ min-height: 38px;/);
  assert.match(block, /\.lb-buttons \.btn \{ min-height: 38px;/);
  assert.match(block, /\.lb-setting-actions \.btn \{ min-height: 38px;/);
  assert.match(block, /\.lb-item\.lb-outage \{ background: #fef2f2; border-color: #fecaca; \}/);
  assert.match(block, /\.lb-excerpt pre \{[^}]*white-space: pre-wrap; word-break: break-all;/);
  assert.match(block, /\.lb-list \{[^}]*min-width: 0;/);
  assert.doesNotMatch(block, /gradient|border-left|inset \d+px 0/);
  assert.doesNotMatch(briefingSource + cardSource, /innerHTML/);
});

test('R3: the settings message shows the watch start time in KST (server converts the stored UTC value with KstTime), never UTC', () => {
  const page = briefingPage(() => ({ items: [], counts: {}, total: 0, projects: [], status: { enabled: false } }));
  assert.equal(page.api.settingsMessage({ effectiveRetentionDays: 90, startedAt: '2026-11-26T05:12:33', startedAtKst: '2026-11-26 14:12:33' }),
    '사건 보관 90일 · 감시 시작 기준 2026-11-26 14:12:33 KST');
  assert.equal(page.api.settingsMessage({ effectiveRetentionDays: 30, startedAt: null, startedAtKst: null }), '사건 보관 30일 · 감시 시작 기준 아직 켠 적 없음');
  assert.doesNotMatch(briefingSource, /UTC/, 'no UTC wording on the briefing screen');
  const controller = readJava('controller/LogBriefingApiController.java');
  assert.match(controller, /out\.put\("startedAtKst", s\.startedAt\(\) == null \? null : KstTime\.toKst\(s\.startedAt\(\), ZoneOffset\.UTC\)\.format\(KST_SECONDS\)\)/);
  assert.match(controller, /DateTimeFormatter\.ofPattern\("yyyy-MM-dd HH:mm:ss"\)/);
});
