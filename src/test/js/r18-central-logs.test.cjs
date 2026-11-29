const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const read = rel => fs.readFileSync(path.resolve(__dirname, '../../main/resources', rel), 'utf8');
const tailSource = read('static/js/log-tail.js');
const logsSource = read('static/js/logs.js');
const statusSource = read('static/js/server-status.js');
const logsTemplate = read('templates/pages/logs.html');
const layout = read('templates/layout/main.html');
const integration = read('templates/pages/integration.html');
const projects = read('templates/pages/projects.html');
const detail = read('templates/pages/project-detail.html');
const serverMap = read('templates/pages/server-map.html');
const app = read('static/js/app.js');
const pages = fs.readFileSync(path.resolve(__dirname, '../../main/java/com/portfolio/deployops/controller/PageViewController.java'), 'utf8');

function tailContext(responses) {
  const calls = [];
  const window = {};
  const context = vm.createContext({
    window, URLSearchParams, Date, Math, Number, String, Array, Set, Map, Object, encodeURIComponent,
    fetch: async url => {
      calls.push(url);
      const body = responses(url, calls.length);
      return { ok: true, status: 200, json: async () => ({ success: true, data: body }) };
    }
  });
  vm.runInContext(tailSource, context);
  return { helper: window.DeployLogTail, calls };
}

test('central tail is read first and accumulates by seq without the agent task queue', async () => {
  let n = 0;
  const { helper, calls } = tailContext(url => {
    if (!url.startsWith('/api/v1/logs/tail')) throw new Error('legacy must not be called: ' + url);
    n++;
    return n === 1
      ? { collected: true, epoch: 'e1', lastSeq: 2, lagSec: 1, lines: [{ seq: 1, message: 'one', container: 'c' }, { seq: 2, message: 'two', container: 'c' }] }
      : { collected: true, epoch: 'e1', lastSeq: 3, lagSec: 9, lines: [{ seq: 3, message: 'three', container: 'c' }] };
  });
  const first = await helper.poll(3, 6, 300);
  assert.equal(first.mode, 'central');
  assert.equal(first.text, 'one\ntwo');
  const second = await helper.poll(3, 6, 300);
  assert.equal(second.text, 'one\ntwo\nthree');
  assert.match(calls[1], /afterSeq=2/);
  assert.match(calls[1], /epoch=e1/);
  assert.equal(helper.badge(second), '중앙 수집 · 수집 지연 9초');
});

test('old agents and json-file containers fall back to the legacy remote query with a badge', async () => {
  const { helper, calls } = tailContext(url => url.startsWith('/api/v1/logs/tail')
    ? { collected: false, reason: 'AGENT_R18_REQUIRED', reasonLabel: '에이전트 r18 필요' }
    : { ok: true, supported: true, text: 'legacy line', container: 'deploy-project-6' });
  const data = await helper.poll(3, 6, 120);
  assert.equal(data.mode, 'legacy');
  assert.equal(data.text, 'legacy line');
  assert.equal(calls[1], '/api/v1/operator/servers/3/container-log?projectId=6&lines=120');
  assert.match(helper.badge(data), /^실시간 원격 조회\(구형\) · 에이전트 r18 필요/);
  await helper.poll(3, 6, 120);
  assert.equal(calls.length, 3, 'within 60 seconds the decision is cached and the central tail is not asked again');
  assert.ok(calls[2].includes('container-log'));
});

test('live log panels use the shared helper and keep the old path only as fallback', () => {
  assert.match(layout, /log-tail\.js[\s\S]*server-agent\.js/);
  assert.equal((serverMap.match(/smLogFetch\(/g) || []).length, 3);
  assert.match(serverMap, /window\.DeployLogTail\.poll/);
  assert.match(read('static/js/server-agent.js'), /window\.DeployLogTail\.poll\(state\.id/);
  assert.match(statusSource, /\/api\/v1\/logs\/tail\?serverId=/);
  assert.doesNotMatch(tailSource + logsSource, /innerHTML/);
});

test('status board shows the log collection column and redeploy-required containers', () => {
  assert.match(statusSource, /'로그 수집'/);
  assert.match(statusSource, /재배포 필요\('/);
  assert.match(statusSource, /collection\.state === 'OK' \|\| collection\.state === 'LAGGING'/);
});

test('logs page is registered for every signed-in user and renders only with textContent', () => {
  assert.match(layout, /data-page="logs" th:href="@\{\/deploy\/logs\}">/);
  assert.match(pages, /"logs",/);
  assert.match(pages, /Map\.entry\("logs", "인프라 관리 > 로그 조회"\)/);
  assert.match(app, /'logs':\s+\{ label: '인프라 관리 > 로그 조회' \}/);
  for (const id of ['logs-project', 'logs-environment', 'logs-server', 'logs-source', 'logs-container', 'logs-from', 'logs-to', 'logs-q', 'logs-download'])
    assert.match(logsTemplate, new RegExp('id="' + id + '"'));
  assert.match(logsTemplate, /data-project-id=\$\{logProjectId\}/);
  assert.match(detail, /data-project-logs[\s\S]*@\{\/deploy\/logs\(projectId=\$\{project\.id\}\)\}/);
});

test('logs page folds consecutive err lines of the same container and keeps KST strings from the server', () => {
  const nodes = {};
  class Node {
    constructor(tag) { this.tagName = tag; this.children = []; this._text = ''; this.dataset = {}; this.listeners = {}; this.value = ''; this.checked = true; this.disabled = false; this.attrs = {}; }
    get textContent() { return this.children.length ? this.children.map(c => c.textContent).join('') : this._text; }
    set textContent(v) { this.children = []; this._text = String(v); }
    set innerHTML(v) { throw new Error('innerHTML is forbidden'); }
    append(...items) { items.forEach(item => this.children.push(typeof item === 'string' ? Object.assign(new Node('#text'), { _text: item }) : item)); }
    appendChild(item) { this.children.push(item); }
    replaceChildren(...items) { this.children = []; this.append(...items); }
    removeChild(item) { this.children.splice(this.children.indexOf(item), 1); }
    addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
    setAttribute(k, v) { this.attrs[k] = v; }
  }
  for (const id of ['logs-page', 'logs-project', 'logs-environment', 'logs-server', 'logs-source', 'logs-container', 'logs-from', 'logs-to', 'logs-q',
    'logs-ignore-case', 'logs-rows', 'logs-message', 'logs-status', 'logs-search', 'logs-download', 'logs-live']) nodes[id] = new Node('div');
  const window = { addEventListener() {}, removeEventListener() {}, location: {} };
  const context = vm.createContext({
    window, URLSearchParams, Date, Math, Number, String, Array, Object, setTimeout, clearTimeout,
    document: { getElementById: id => nodes[id] || null, createElement: tag => new Node(tag) },
    fetch: async () => ({ ok: true, json: async () => ({ success: true, data: { servers: [], projects: [], containers: [], operator: false, retentionDays: 90 } }) })
  });
  vm.runInContext(logsSource, context);
  const groups = window.DeployLogsPage.fold([
    { tsMicros: 1, stream: 'err', container: 'a', serverId: 1, message: 'Exception' },
    { tsMicros: 2, stream: 'err', container: 'a', serverId: 1, message: '  at x' },
    { tsMicros: 3, stream: 'out', container: 'a', serverId: 1, message: 'ok' },
    { tsMicros: 4, stream: 'err', container: 'b', serverId: 1, message: 'other' }
  ]);
  assert.deepEqual(JSON.parse(JSON.stringify(groups.map(g => [g.head.message, g.rest.length]))), [['Exception', 1], ['ok', 0], ['other', 0]]);
  assert.match(window.DeployLogsPage.kstInput(0), /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/);
});

test('integration page has the log retention card with the agreed bounds and PII masking on by default', () => {
  assert.match(integration, /id="log-retention-days" type="number" min="7" max="3650" step="1" value="90"/);
  assert.match(integration, /id="log-pii-masking" checked/);
  assert.match(integration, /id="log-ingest-enabled" checked/);
  assert.match(integration, /fetch\('\/api\/v1\/settings\/logs', \{ method: 'PUT'/);
});

test('project wizard sends project memory and initial deploy units, detail edits memory', () => {
  assert.match(projects, /id="wiz-container-memory" type="number" min="16" max="1048576"/);
  assert.match(projects, /containerMemoryMiB: wizMemoryValue\(document\.getElementById\('wiz-container-memory'\)\)/);
  assert.match(projects, /initialComponents: wizInitialComponents\(\)/);
  assert.match(projects, /id="wiz-sum-memory"/);
  assert.match(projects, /\/api\/v1\/projects\/memory-capacity\?/);
  assert.match(detail, /id="proj-container-memory" type="number" min="16" max="1048576"/);
  assert.match(detail, /body\.containerMemoryMiB = memory;/);
  assert.match(detail, /비우면 프로젝트 기본 \$\{project\?\.containerMemoryMiB\} MiB 상속/);
});
