const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/nexus-dependency-imports.js'), 'utf8');
const flush = async (n = 5) => { for (let i = 0; i < n; i++) await new Promise(resolve => setImmediate(resolve)); };
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r; }); return {promise, resolve}; };

class Element {
  constructor(tag = 'div') { this.tag = tag; this.children = []; this.dataset = {}; this.events = {}; this.value = ''; this.textContent = ''; this.isConnected = true; this.files = []; this.disabled = false; }
  append(...nodes) { this.children.push(...nodes); }
  setAttribute(name, value) { (this.attributes ||= {})[name] = String(value); }
  replaceChildren(...nodes) { this.children = nodes; }
  addEventListener(name, fn) { (this.events[name] ||= []).push(fn); }
  async fire(name) { for (const fn of this.events[name] || []) await fn(); }
  all() { return this.children.flatMap(child => [child, ...child.all()]); }
  querySelectorAll(selector) {
    if (selector === 'input[data-retry]') return this.all().filter(e => e.tag === 'input' && e.dataset.retry);
    return [];
  }
  get text() { return [this.textContent, ...this.children.map(c => c.text)].join(' '); }
  buttons() { return this.all().filter(e => e.tag === 'button'); }
  button(label) { return this.buttons().find(b => b.textContent === label); }
}

function page(fetch, {prompt = (t, c, o, cb) => cb('QA 사유'), confirm = (t, c, yes) => yes(), project = ''} = {}) {
  const ids = new Map(), root = new Element('section');
  const el = id => { if (!ids.has(id)) ids.set(id, new Element(id === 'folder' ? 'input' : 'div')); return ids.get(id); };
  root.querySelector = selector => el(selector.replace('#nxi-', ''));
  const projectSelect = new Element('select'); projectSelect.value = project;
  const prompts = [], confirms = [];
  const document = {body: new Element(), getElementById: id => id === 'nxdimport' ? root : id === 'nxd-project' ? projectSelect : null,
    querySelector: () => null, createElement: tag => new Element(tag)};
  const window = {addEventListener() {}, removeEventListener() {}};
  vm.runInNewContext(source, {document, window, fetch, console, setTimeout: () => 0, clearTimeout() {},
    MutationObserver: class { observe() {} disconnect() {} },
    openPrompt: (t, c, o, cb) => { prompts.push({t, c, o}); prompt(t, c, o, cb); },
    openConfirm: (t, c, yes, no) => { confirms.push({t, c}); confirm(t, c, yes, no); }});
  return {el, root, projectSelect, prompts, confirms, window};
}
const ok = data => Promise.resolve({ok: true, json: async () => ({success: true, data})});
const view = (over = {}) => ({batchId: 'b-1', status: 'RECEIVING', fileCount: 2, totalBytes: 6, counts: {}, manifestHash: 'm'.repeat(64),
  preflightHash: 'p'.repeat(64), repository: 'dep-hosted', namespace: '', createdById: 10, requesterId: null, createdAt: '2026-11-21T10:00:00', ...over});
const file = (relative, content) => ({name: relative.split('/').at(-1), webkitRelativePath: relative, size: content.length,
  text: async () => content, slice: (a, b) => ({slice: [relative, a, b]})});
const manifestText = JSON.stringify({schemaVersion: 1, inventory: [{path: 'g/a/1/a-1.pom', size: 3}, {path: 'g/a/1/a-1.jar', size: 3}]});

test('a late response for project A never renders into project B', async () => {
  const a = deferred();
  const screen = page(url => url.includes('/1/') ? a.promise : ok({batches: [view({batchId: 'b-project-b', status: 'COMPLETED'})], canRequest: true, userId: 10}));
  screen.projectSelect.value = '1'; const first = screen.projectSelect.fire('change');
  screen.projectSelect.value = '2'; await screen.projectSelect.fire('change');
  a.resolve({ok: true, json: async () => ({success: true, data: {batches: [view({batchId: 'b-project-a'})], canRequest: true, userId: 10}})});
  await first; await flush();
  const rows = screen.el('batches').children.map(r => r.dataset.batchId);
  assert.deepEqual(rows, ['b-project-b']);
});

test('zero-size files that the manifest lists get a short-path hint instead of a generic size error', async () => {
  const screen = page(() => ok({batches: [], canRequest: true, userId: 10}), {project: '1'});
  await flush();
  const empty = file('pkg/repository/g/a/1/a-1.jar', 'jar'); empty.size = 0;
  screen.el('folder').files = [file('pkg/manifest.json', manifestText), file('pkg/repository/g/a/1/a-1.pom', 'pom'), empty];
  await screen.el('start').fire('click');
  assert.match(screen.el('message').textContent, /260자.*더 짧은 경로/);
});

test('extra or missing package files are refused before any server request', async () => {
  const calls = [];
  const screen = page((url, options = {}) => { calls.push(options.method || 'GET'); return ok({batches: [], canRequest: true, userId: 10}); }, {project: '1'});
  await flush();
  screen.el('folder').files = [file('pkg/manifest.json', manifestText), file('pkg/repository/g/a/1/a-1.pom', 'pom'),
    file('pkg/repository/g/a/1/a-1.jar', 'jar'), file('pkg/repository/g/a/1/a-1.jar.sha1', 'x')];
  await screen.el('start').fire('click');
  assert.match(screen.el('message').textContent, /목록에 없는 파일/);
  screen.el('folder').files = [file('pkg/manifest.json', manifestText), file('pkg/repository/g/a/1/a-1.pom', 'pom')];
  await screen.el('start').fire('click');
  assert.match(screen.el('message').textContent, /파일이 없거나 크기가 다릅니다/);
  screen.el('folder').files = [file('pkg/repository/g/a/1/a-1.pom', 'pom')];
  await screen.el('start').fire('click');
  assert.match(screen.el('message').textContent, /manifest.json/);
  assert.deepEqual(calls.filter(m => m !== 'GET'), []);
});

test('package upload sends the manifest verbatim, streams each item through the chunk API and then finalizes', async () => {
  const requests = [];
  const items = [{itemId: 'i-1', path: 'g/a/1/a-1.jar', status: 'PENDING'}, {itemId: 'i-2', path: 'g/a/1/a-1.pom', status: 'PENDING'}];
  const screen = page((url, options = {}) => {
    requests.push({url: url.replace('/api/v1/nexus/deploy-projects/1/dependencies', ''), method: options.method, body: options.body,
      type: options.headers && options.headers['Content-Type']});
    if (url.endsWith('/imports') && options.method === 'POST') return ok(view());
    if (url.endsWith('/upload')) return ok({id: 'session-' + url.split('/items/')[1].split('/')[0]});
    if (url.includes('/report')) return ok({batch: view(), items, analysis: {}});
    return ok(url.endsWith('/imports') ? {batches: [], canRequest: true, userId: 10} : view({status: 'ANALYZING'}));
  }, {project: '1'});
  await flush();
  screen.el('folder').files = [file('pkg/manifest.json', manifestText), file('pkg/repository/g/a/1/a-1.pom', 'pom'),
    file('pkg/repository/g/a/1/a-1.jar', 'jar'), file('pkg/reports/summary.txt', 'ignored')];
  await screen.el('start').fire('click');
  const create = requests.find(r => r.url === '/imports' && r.method === 'POST');
  assert.equal(create.body, manifestText);
  assert.equal(create.type, 'application/json');
  const chunks = requests.filter(r => r.method === 'PUT');
  assert.deepEqual(chunks.map(r => r.url), ['/uploads/session-i-1/chunk?offset=0&length=3', '/uploads/session-i-2/chunk?offset=0&length=3']);
  assert.ok(chunks.every(r => r.type === 'application/octet-stream'));
  assert.deepEqual(chunks[0].body.slice, ['pkg/repository/g/a/1/a-1.jar', 0, 3]);
  assert.ok(requests.some(r => r.url === '/imports/b-1/finalize' && r.method === 'POST'));
});

test('refresh resumes the open batch; approver sees approve only when not the requester and reasons use the common modal', async () => {
  const posts = [];
  const pending = view({status: 'PENDING_APPROVAL', requesterId: 10, createdById: 10,
    counts: {NEW: 1, SAME_CONTENT: 1}});
  const report = {batch: pending, items: [{itemId: 'i-1', path: 'g/a/1/a-1.jar', action: 'SAME_CONTENT', status: 'RECEIVED', remoteSha256: 'r'.repeat(64)}],
    analysis: {missingMetadata: [], blockingOmissions: []}};
  const make = userId => page((url, options = {}) => {
    if (options.method === 'POST') { posts.push({url, body: JSON.parse(options.body || '{}')}); return ok(pending); }
    return ok(url.includes('/report') ? report : {batches: [pending], canRequest: true, canApprove: true, userId});
  }, {project: '1'});
  const requester = make(10); await flush();
  assert.equal(requester.el('report').button('승인·게시'), undefined);
  assert.ok(requester.el('report').button('취소'));
  assert.match(requester.el('report').text, /동일 내용 · 다시 등록하지 않음/);
  const approver = make(20); await flush();
  const approve = approver.el('report').button('승인·게시');
  assert.ok(approve);
  // double click while the first approval is in flight sends one request
  const first = approve.fire('click'); const second = approve.fire('click');
  await Promise.all([first, second]); await flush();
  const approvals = posts.filter(p => p.url.endsWith('/approve'));
  assert.equal(approvals.length, 1);
  assert.deepEqual(approvals[0].body, {expectedPreflightHash: 'p'.repeat(64)});
  assert.equal(approver.confirms.length, 1);
  await approver.el('report').button('반려').fire('click');
  assert.equal(approver.prompts.at(-1).o.label, '반려 사유');
  assert.deepEqual(posts.at(-1).body, {reason: 'QA 사유'});
});

test('selected retry sends only checked failed items and missing POM / conflict evidence is shown', async () => {
  const posts = [];
  const partial = view({status: 'PARTIAL', remoteStarted: true, counts: {COMPLETED: 1, FAILED: 2}});
  const report = {batch: partial, items: [
    {itemId: 'f-1', path: 'g/a/1/a-1.jar', status: 'FAILED', action: 'NEW'},
    {itemId: 'f-2', path: 'g/b/1/b-1.jar', status: 'FAILED', action: 'NEW'},
    {itemId: 'c-1', path: 'g/c/1/c-1.jar', status: 'CONFLICT', action: 'CONFLICT', sha256: 'a'.repeat(64), remoteSha256: 'b'.repeat(64)}],
    analysis: {missingMetadata: [{directory: 'net/x/thing/0.9', detail: '원본 POM 없이 파일만 있습니다'}], missingMetadataTotal: 1}};
  const screen = page((url, options = {}) => {
    if (options.method === 'POST') { posts.push({url, body: JSON.parse(options.body)}); return ok(partial); }
    return ok(url.includes('/report') ? report : {batches: [partial], canRequest: true, userId: 10});
  }, {project: '1'});
  await flush();
  assert.match(screen.el('report').text, /net\/x\/thing\/0.9/);
  assert.match(screen.el('report').text, /충돌\(원격에 다른 내용\)/);
  const boxes = screen.el('report').querySelectorAll('input[data-retry]');
  assert.deepEqual(boxes.map(b => b.value), ['f-1', 'f-2']);
  await screen.el('report').button('선택 재시도').fire('click');
  assert.match(screen.el('message').textContent, /재시도할 파일을 선택하세요/);
  boxes[1].checked = true;
  await screen.el('report').button('선택 재시도').fire('click');
  assert.deepEqual(posts.map(p => p.body), [{itemIds: ['f-2']}]);
});

test('source never uses window.prompt or window.confirm', () => {
  assert.doesNotMatch(source, /window\.(prompt|confirm)\(/);
});

test('resume skips items whose session is already fully received and continues others from receivedBytes', async () => {
  const puts = [];
  const items = [{itemId: 'done', path: 'g/a/1/a-1.jar', status: 'PENDING'}, {itemId: 'half', path: 'g/a/1/a-1.pom', status: 'PENDING'}];
  const sessions = {done: {id: 's-done', status: 'READY', receivedBytes: 3, totalBytes: 3}, half: {id: 's-half', status: 'RECEIVING', receivedBytes: 2, totalBytes: 3}};
  const screen = page((url, options = {}) => {
    if (options.method === 'PUT') { puts.push(url.split('/dependencies')[1]); return ok({}); }
    if (url.endsWith('/imports') && options.method === 'POST') return ok(view());
    if (url.endsWith('/upload')) return ok(sessions[url.split('/items/')[1].split('/')[0]]);
    if (url.includes('/report')) return ok({batch: view(), items, analysis: {}});
    return ok(url.endsWith('/imports') ? {batches: [], canRequest: true, userId: 10} : view({status: 'ANALYZING'}));
  }, {project: '1'});
  await flush();
  screen.el('folder').files = [file('pkg/manifest.json', manifestText), file('pkg/repository/g/a/1/a-1.pom', 'pom'), file('pkg/repository/g/a/1/a-1.jar', 'jar')];
  await screen.el('start').fire('click');
  assert.deepEqual(puts, ['/uploads/s-half/chunk?offset=2&length=1']);
});

test('cancelling or pressing Esc in the common modal releases the panel instead of locking it', async () => {
  const posts = [];
  const ready = view({status: 'READY_FOR_APPROVAL', createdById: 10});
  let cancelNext = true;
  const screen = page((url, options = {}) => {
    if (options.method === 'POST') { posts.push(url); return ok(ready); }
    return ok(url.includes('/report') ? {batch: ready, items: [], analysis: {}} : {batches: [ready], canRequest: true, userId: 10});
  }, {project: '1', prompt: (t, c, o, cb) => { if (cancelNext) o.onCancel(); else cb('사유'); }});
  await flush();
  await screen.el('report').button('승인 요청').fire('click');
  assert.deepEqual(posts, []);
  cancelNext = false;
  await screen.el('report').button('승인 요청').fire('click');
  assert.equal(posts.filter(u => u.endsWith('/request-approval')).length, 1);
});

test('cancel is shown only to the creator, requester or SUPER_ADMIN; close-unresolved only to SUPER_ADMIN', async () => {
  const stuck = view({status: 'VERIFY_REQUIRED', createdById: 10, requesterId: 10, remoteStarted: true});
  const pending = view({status: 'PENDING_APPROVAL', createdById: 10, requesterId: 10});
  const make = (batch, data) => page(url => ok(url.includes('/report') ? {batch, items: [], analysis: {}} : {batches: [batch], ...data}), {project: '1'});
  const otherApprover = make(pending, {canApprove: true, canRequest: false, userId: 20}); await flush();
  assert.equal(otherApprover.el('report').button('취소'), undefined);
  const creator = make(pending, {canRequest: true, userId: 10}); await flush();
  assert.ok(creator.el('report').button('취소'));
  const operator = make(stuck, {canRequest: true, userId: 10}); await flush();
  assert.equal(operator.el('report').button('미해결로 종료(관리자)'), undefined);
  const admin = make(stuck, {canRequest: true, canApprove: false, superAdmin: true, userId: 1}); await flush();
  assert.ok(admin.el('report').button('미해결로 종료(관리자)'));
});
