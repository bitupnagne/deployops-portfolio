const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const base = path.join(__dirname, '../../main/resources');
const source = fs.readFileSync(path.join(base, 'static/js/infrastructure.js'), 'utf8');

class Element {
  constructor(id = '') { this.id = id; this.value = ''; this.children = []; this.handlers = {}; this.attrs = {}; this.isConnected = true; this.disabled = false; this.hidden = false; this.dataset = {}; this.textContent = ''; }
  addEventListener(type, fn) { this.handlers[type] = fn; }
  setAttribute(key, value) { this.attrs[key] = value; }
  replaceChildren() { this.children = []; this.value = ''; this.textContent = ''; }
  append(child) { this.children.push(child); if (this.id === 'infra-server' && this.children.length === 1) this.value = String(child.value); }
  get selectedOptions() { return this.children.filter(child => String(child.value) === this.value); }
}
function fixture() {
  const elements = new Map(['infra-server', 'infra-service', 'infra-message', 'infra-result', 'infra-nexus-bind', 'infra-history-refresh', 'infra-server-retry', 'infra-history', 'infra-backup-id'].map(id => [id, new Element(id)]));
  const action = new Element(); action.dataset.infraAction = 'start';
  const requests = [], confirmations = [], syncs = [];
  const events = new Map(), timers = new Map(), held = new Map();
  let timerId = 0;
  let deliver;
  const response = (data, ok = true) => ({ ok, json: async () => ({ success: ok, data, message: ok ? '' : '연결 오류' }) });
  const context = {
    document: { getElementById: id => elements.get(id), querySelectorAll: () => [action], querySelector: () => ({ content: 'csrf' }), createElement: () => new Element() },
    window: { DeploySelect: { sync: node => syncs.push(node) }, addEventListener: (name, fn) => events.set(name, fn), removeEventListener: name => events.delete(name) },
    fetch: async (url, options) => { requests.push({ url, options }); if (held.has(url)) return held.get(url); if (url.endsWith('/servers')) return new Promise(resolve => { deliver = resolve; }); return response([]); },
    // 공통 확인 모달(브라우저 기본 confirm 은 쓰지 않는다): 기록하고 "예"를 누른 것으로 한다.
    openConfirm: (title, message, onYes) => { confirmations.push(message); onYes(); },
    confirm: () => { throw new Error('the browser confirm dialog must not be used'); },
    AbortController, DOMException,
    setTimeout: fn => { timers.set(++timerId, fn); return timerId; }, clearTimeout: id => timers.delete(id)
  };
  vm.runInNewContext(source, context);
  return { elements, action, requests, confirmations, syncs, timers, context,
    fire: name => events.get(name)?.(),
    hold: url => { let done; held.set(url, new Promise(resolve => { done = rows => resolve(response(rows)); })); return done; },
    deliver: (rows, ok = true) => deliver(response(rows, ok)) };
}
const settle = () => new Promise(setImmediate);

test('loading and empty server list cannot send control jobs or show a confirmation', async () => {
  const page = fixture();
  assert.equal(page.action.disabled, true);
  await page.action.handlers.click();
  assert.equal(page.confirmations.length, 0);
  assert.equal(page.requests.length, 1);
  page.deliver([]); await settle();
  assert.equal(page.action.disabled, true);
  assert.equal(page.elements.get('infra-nexus-bind').disabled, true);
  assert.match(page.elements.get('infra-message').textContent, /등록하고/);
  await page.action.handlers.click();
  assert.equal(page.requests.length, 1);
});

test('load failure exposes retry and a successful retry enables controls and synchronizes the select', async () => {
  const page = fixture();
  page.deliver(null, false); await settle();
  assert.equal(page.action.disabled, true);
  assert.equal(page.elements.get('infra-server-retry').hidden, false);
  assert.match(page.elements.get('infra-message').textContent, /연결 오류/);
  const retry = page.elements.get('infra-server-retry').handlers.click();
  page.deliver([{ id: 7, name: 'gitlab-server', ip: '192.0.2.82', role: 'GITLAB', registration: { registrationState: 'APPROVED' } }]);
  await retry; await settle();
  assert.equal(page.action.disabled, false);
  assert.equal(page.elements.get('infra-server').disabled, false);
  assert.equal(page.elements.get('infra-server-retry').hidden, true);
  assert.match(page.elements.get('infra-history').textContent, /작업 이력이 없습니다/);
  assert.ok(page.syncs.length >= 2);
});

test('SSR keeps every operation disabled before JavaScript starts', () => {
  const html = fs.readFileSync(path.join(base, 'templates/pages/infrastructure.html'), 'utf8');
  for (const tag of html.matchAll(/<button\b[^>]*data-infra-action=[^>]+>/g)) assert.match(tag[0], /\bdisabled\b/);
  assert.match(html, /<select id="infra-server"[^>]*disabled/);
  assert.match(html, /id="infra-nexus-bind"[^>]*disabled/);
});

const servers = [{ id: 7, name: 'gitlab-server', ip: '192.0.2.82', role: 'GITLAB', registration: { registrationState: 'APPROVED' } }];

test('late operation reply after leaving cannot touch the next page or start polling', async () => {
  const page = fixture(); page.deliver(servers); await settle();
  page.action.dataset.infraAction = 'status';
  const finishJob = page.hold('/api/v1/infrastructure/7/jobs');
  const pending = page.action.handlers.click();
  page.fire('deploy:page-leave');
  const nextBackup = new Element('infra-backup-id'); nextBackup.value = 'NEXT';
  page.elements.set('infra-backup-id', nextBackup);
  finishJob({ request: { backupId: 'OLD' }, taskId: 'old-task' });
  await pending; await settle();
  assert.equal(nextBackup.value, 'NEXT');
  assert.equal(page.requests.filter(r => r.url.endsWith('/jobs/old-task')).length, 0);
  assert.equal(page.requests.at(-1).options.signal.aborted, true);
  assert.equal(page.timers.size, 0);
});

test('late running poll after page leave cannot schedule another poll', async () => {
  const page = fixture();
  const finishHistory = page.hold('/api/v1/infrastructure/7/jobs');
  page.deliver(servers); await settle();
  finishHistory([{ createdAt: 'today', action: 'status', state: 'RUNNING', taskId: 'old-task' }]); await settle();
  const finishPoll = page.hold('/api/v1/infrastructure/jobs/old-task');
  page.elements.get('infra-history').children[0].handlers.click();
  page.fire('deploy:page-leave');
  finishPoll({ state: 'RUNNING', stdout: 'old output' }); await settle();
  assert.equal(page.timers.size, 0);
  assert.equal(page.elements.get('infra-result').textContent, '');
  assert.equal(page.requests.at(-1).options.signal.aborted, true);
});

test('older history response cannot replace the newly selected server history', async () => {
  const page = fixture();
  const oldHistory = page.hold('/api/v1/infrastructure/7/jobs');
  page.deliver(servers); await settle();
  const nextHistory = page.hold('/api/v1/infrastructure/8/jobs');
  page.elements.get('infra-server').value = '8';
  page.elements.get('infra-server').handlers.change();
  nextHistory([]); await settle();
  oldHistory([{ createdAt: 'old', action: 'old', state: 'OLD', taskId: 'old' }]); await settle();
  assert.equal(page.elements.get('infra-history').textContent, '작업 이력이 없습니다.');
  assert.equal(page.elements.get('infra-history').children.length, 0);
});

test('stale delayed script cannot attach handlers to a later page instance', () => {
  const page = fixture();
  page.fire('deploy:page-leave');
  const content = new Element('content'); content.deployPageNavigation = 3; content.contains = () => true;
  page.elements.set('content', content);
  page.context.document.currentScript = { deployPageNavigation: 2, deployPageContent: content };
  const before = page.requests.length;
  vm.runInNewContext(source, page.context);
  assert.equal(page.requests.length, before);
});
