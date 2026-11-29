const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

function app(materials) {
  class Element {
    constructor(tag) { this.tag = tag; this.children = []; this.value = ''; this.textContent = ''; this.listeners = {}; }
    append(...children) { this.children.push(...children); }
    replaceChildren(...children) { this.children = children; }
    addEventListener(name, fn) { this.listeners[name] = fn; }
  }
  const ids = ['toolchain-setup', 'toolchain-setup-status', 'toolchain-material-list', 'tc-material-type', 'tc-vendor', 'tc-version',
    'tc-arch', 'tc-raw-repository', 'tc-raw-path', 'tc-sha', 'tc-base-reference'];
  const nodes = Object.fromEntries(ids.map(id => [id, new Element()]));
  Object.assign(nodes['tc-material-type'], {value: 'JDK'}); Object.assign(nodes['tc-vendor'], {value: 'temurin'});
  Object.assign(nodes['tc-version'], {value: '1.8.0_472'}); Object.assign(nodes['tc-arch'], {value: 'amd64'});
  Object.assign(nodes['tc-raw-repository'], {value: 'toolchain-raw'}); Object.assign(nodes['tc-raw-path'], {value: 'jdk/jdk8.tar.gz'});
  Object.assign(nodes['tc-sha'], {value: 'a'.repeat(64)});
  const requests = [], prompts = [];
  const context = vm.createContext({
    document: {getElementById: id => nodes[id], createElement: tag => new Element(tag)},
    openPrompt: (title, content, options, submit) => prompts.push({title, content, options, submit}),
    csrfFetch: async (url, options) => { requests.push({url, options}); return {ok: true, json: async () => ({success: true,
      data: url === '/api/v1/toolchain-materials' && !options.body ? {materials, canApprove: true, userId: 20} : {}})}; }
  });
  vm.runInContext(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/toolchain-setup.js'), 'utf8'), context);
  return {api: context.ToolchainSetup, nodes, requests, prompts};
}

const posts = a => a.requests.filter(r => r.options && r.options.method === 'POST');

test('material registration asks the reason in the shared modal before posting', async () => {
  const a = app([]);
  a.api.register();
  assert.equal(posts(a).length, 0);
  assert.equal(a.prompts.length, 1);
  assert.match(a.prompts[0].title, /재료 등록/);
  await a.prompts[0].submit('JDK 8 패치 반입');
  const body = JSON.parse(posts(a)[0].options.body);
  assert.equal(body.reason, 'JDK 8 패치 반입');
  assert.equal(body.sha256, 'a'.repeat(64));
  assert.equal(body.os, 'linux');
});

test('another approver can approve or reject a pending material, each with a modal reason', async () => {
  const a = app([{id: 5, materialType: 'JDK', vendor: 'temurin', version: '1.8.0_472', status: 'PENDING_APPROVAL',
    location: 'toolchain-raw/jdk8.tar.gz', requesterId: 10}]);
  await a.api.load();
  const buttons = a.nodes['toolchain-material-list'].children[0].children;
  assert.deepEqual(buttons.map(b => b.textContent), ['내용 재확인·재료 승인', '재료 반려']);
  assert.match(a.nodes['toolchain-material-list'].children[0].textContent, /승인 대기/);
  buttons[1].listeners.click();
  assert.match(a.prompts[0].title, /반려/);
  await a.prompts[0].submit('버전 표기 오류');
  const reject = posts(a).find(r => r.url.endsWith('/5/reject'));
  assert.equal(JSON.parse(reject.options.body).reason, '버전 표기 오류');
});

test('requester cannot see approve or reject buttons on their own material', async () => {
  const a = app([{id: 6, materialType: 'JDK', vendor: 'temurin', version: '17.0.12', status: 'PENDING_APPROVAL',
    location: 'toolchain-raw/jdk17.tar.gz', requesterId: 20}]);
  await a.api.load();
  assert.equal(a.nodes['toolchain-material-list'].children[0].children.length, 0);
});
