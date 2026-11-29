const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/nexus-dependency-catalog.js'), 'utf8');
const flush = async (n = 5) => { for (let i = 0; i < n; i++) await new Promise(resolve => setImmediate(resolve)); };
const deferred = () => { let resolve; const promise = new Promise(r => { resolve = r; }); return {promise, resolve}; };

class Element {
  constructor(tag = 'div') { this.tag = tag; this.children = []; this.dataset = {}; this.events = {}; this.value = ''; this.textContent = ''; this.isConnected = true; this.disabled = false; }
  append(...nodes) { this.children.push(...nodes); }
  replaceChildren(...nodes) { this.children = nodes; }
  addEventListener(name, fn) { (this.events[name] ||= []).push(fn); }
  async fire(name) { for (const fn of this.events[name] || []) await fn(); }
  all() { return this.children.flatMap(child => [child, ...child.all()]); }
  get text() { return [this.textContent, ...this.children.map(c => c.text)].join(' '); }
  button(label) { return this.all().find(e => e.tag === 'button' && e.textContent === label); }
}
function page(fetch, {project = '1', confirm = (t, c, yes) => yes(), prompt = (t, c, o, cb) => cb('취약 버전 제거')} = {}) {
  const ids = new Map(), root = new Element('section');
  const el = id => { if (!ids.has(id)) ids.set(id, new Element()); return ids.get(id); };
  root.querySelector = selector => el(selector.replace('#nxc-', ''));
  el('limit').value = '50';
  const projectSelect = new Element('select'); projectSelect.value = project;
  const prompts = [], confirms = [];
  const document = {getElementById: id => id === 'nxcatalog' ? root : id === 'nxd-project' ? projectSelect : null,
    querySelector: () => null, createElement: tag => new Element(tag)};
  vm.runInNewContext(source, {document, fetch, console,
    openPrompt: (t, c, o, cb) => { prompts.push({t, c, o}); prompt(t, c, o, cb); },
    openConfirm: (t, c, yes, no) => { confirms.push({t, c}); confirm(t, c, yes, no); }});
  return {el, projectSelect, prompts, confirms};
}
const ok = data => Promise.resolve({ok: true, json: async () => ({success: true, data})});
const component = (name, assets) => ({repository: 'dep-hosted', componentId: 'c-' + name, groupId: 'com.ext', artifactId: name, version: '1.0', assets});
const asset = (p, extra = {}) => ({assetId: 'a-' + p, path: p, size: 3, sizeKnown: true, checksumKnown: true, checksums: {sha256: 's'.repeat(64)}, ...extra});

test('paging uses the server cursor for the same query and resets on a new search', async () => {
  const urls = [];
  const screen = page(url => {
    urls.push(url.replace('/api/v1/nexus/deploy-projects/1/dependencies', ''));
    if (url.includes('/delete-requests')) return ok({requests: [], canRequest: true, canApprove: false, userId: 10});
    const more = url.includes('cursor=');
    return ok({repository: 'dep-hosted', observedAt: '2026-11-21T00:00:00Z', items: [component(more ? 'second' : 'first', [])], nextCursor: more ? null : 'CUR'});
  });
  await flush();
  screen.el('query').value = 'com.ext:lib'; screen.el('limit').value = '100';
  await screen.el('search').fire('click');
  assert.equal(screen.el('more').disabled, false);
  screen.el('query').value = 'typed-but-not-searched';
  await screen.el('more').fire('click');
  assert.deepEqual(urls.filter(u => u.startsWith('/components')),
    ['/components?limit=100&q=com.ext%3Alib', '/components?limit=100&q=com.ext%3Alib&cursor=CUR']);
  assert.deepEqual(screen.el('rows').children.map(r => r.dataset.componentId), ['c-first', 'c-second']);
  assert.equal(screen.el('more').disabled, true);
});

test('detail separates Nexus content from import history, shows unknown values and never says unused or safe', async () => {
  const screen = page(url => {
    if (url.includes('/delete-requests')) return ok({requests: [], canRequest: true, canApprove: false, userId: 10});
    if (url.includes('/components/')) return ok({component: component('lib', [asset('com/ext/lib/1.0/lib-1.0.jar', {size: null, sizeKnown: false, checksums: {}, checksumKnown: false})]),
      observedAt: '2026-11-21T00:00:00Z', importHistory: [], gradleEvidence: false, linkedProjects: [], usageNotice: "연결 프로젝트가 표시되지 않아도 '미사용'·'안전한 삭제'를 뜻하지 않습니다."});
    return ok({repository: 'dep-hosted', observedAt: 'x', items: [component('lib', [])], nextCursor: null});
  });
  await flush();
  await screen.el('search').fire('click');
  await screen.el('rows').button('상세').fire('click');
  const text = screen.el('detail').text;
  assert.match(text, /현재 Nexus 내용/);
  assert.match(text, /Deploy 반입 이력/);
  assert.match(text, /확인 불가/);
  assert.match(text, /출처 표시 없음/);
  assert.match(text, /뜻하지 않습니다/);
  assert.doesNotMatch(text.replace(/'미사용'·'안전한 삭제'를 뜻하지 않습니다/g, ''), /미사용|안전한 삭제/);
});

test('delete request uses the common modal and targets exactly one real id; approval sends the pinned fingerprint', async () => {
  const posts = [];
  const request = {id: 'r-1', repository: 'dep-hosted', targetKind: 'COMPONENT', componentId: 'c-lib', groupId: 'com.ext', artifactId: 'lib', version: '1.0',
    inventory: [{path: 'com/ext/lib/1.0/lib-1.0.jar', size: 3}], contentsFingerprint: 'f'.repeat(64), reason: '취약', status: 'PENDING_APPROVAL',
    requesterId: 10, policy: {usageNotice: '사용 관계 미확인', impact: ['확인 범위 제한']}};
  const make = userId => page((url, options = {}) => {
    if (options.method === 'POST') { posts.push({url: url.replace('/api/v1/nexus/deploy-projects/1/dependencies', ''), body: JSON.parse(options.body)}); return ok(request); }
    if (url.includes('/delete-requests')) return ok({requests: [request], canRequest: true, canApprove: true, userId});
    if (url.includes('/components/')) return ok({component: component('lib', [asset('com/ext/lib/1.0/lib-1.0.jar')]), observedAt: 'x', importHistory: [],
      gradleEvidence: false, linkedProjects: [], usageNotice: 'n'});
    return ok({repository: 'dep-hosted', observedAt: 'x', items: [component('lib', [])], nextCursor: null});
  });
  const requester = make(10); await flush();
  assert.equal(requester.el('requests').button('승인·삭제'), undefined);
  await requester.el('search').fire('click');
  await requester.el('rows').button('상세').fire('click');
  await requester.el('detail').button('이 파일만 삭제 요청').fire('click');
  assert.equal(requester.prompts.at(-1).o.label, '삭제 사유');
  assert.deepEqual(posts.at(-1), {url: '/delete-requests', body: {repository: 'dep-hosted', componentId: 'c-lib', targetKind: 'ASSET',
    assetId: 'a-com/ext/lib/1.0/lib-1.0.jar', reason: '취약 버전 제거'}});
  const approver = make(20); await flush();
  await approver.el('requests').button('승인·삭제').fire('click');
  assert.match(approver.confirms.at(-1).c, /사용 관계 미확인/);
  assert.deepEqual(posts.at(-1), {url: '/delete-requests/r-1/approve', body: {expectedFingerprint: 'f'.repeat(64), acknowledgeUnknownUsage: true}});
});

test('a late delete-request list for project A does not replace project B', async () => {
  const a = deferred();
  const screen = page(url => url.includes('/1/') ? a.promise : ok({requests: [], canRequest: false, canApprove: false, userId: 1}), {project: ''});
  screen.projectSelect.value = '1'; const first = screen.projectSelect.fire('change');
  screen.projectSelect.value = '2'; await screen.projectSelect.fire('change');
  a.resolve({ok: true, json: async () => ({success: true, data: {requests: [{id: 'old', inventory: [], status: 'PENDING_APPROVAL'}], canApprove: true, userId: 1}})});
  await first; await flush();
  assert.equal(screen.el('requests').children.length, 1);
  assert.match(screen.el('requests').text, /삭제 요청이 없습니다/);
});

test('source has no bulk delete and no window.prompt', () => {
  assert.doesNotMatch(source, /window\.(prompt|confirm)\(/);
  assert.doesNotMatch(source, /bulk|일괄 삭제 실행/);
});

test('cancelling the delete reason modal sends nothing and keeps the panel usable', async () => {
  const posts = [];
  let cancel = true;
  const screen = page((url, options = {}) => {
    if (options.method === 'POST') { posts.push(url); return ok({}); }
    if (url.includes('/delete-requests')) return ok({requests: [], canRequest: true, canApprove: false, userId: 10});
    if (url.includes('/components/')) return ok({component: component('lib', [asset('p/x.jar')]), observedAt: 'x', importHistory: [], gradleEvidence: false, linkedProjects: [], usageNotice: 'n'});
    return ok({repository: 'dep-hosted', observedAt: 'x', items: [component('lib', [])], nextCursor: null});
  }, {prompt: (t, c, o, cb) => cancel ? o.onCancel() : cb('사유')});
  await flush();
  await screen.el('search').fire('click');
  await screen.el('rows').button('상세').fire('click');
  await screen.el('detail').button('구성요소 전체 삭제 요청').fire('click');
  assert.deepEqual(posts, []);
  cancel = false;
  await screen.el('detail').button('구성요소 전체 삭제 요청').fire('click');
  assert.equal(posts.length, 1);
});
