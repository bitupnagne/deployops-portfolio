const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

// 내부 HTTP 화면(비보안 컨텍스트)에서는 crypto.randomUUID 가 없다. 요청 식별자가 그래도 만들어져야 한다.
function load(crypto) {
  const context = vm.createContext({ document: { getElementById: () => null }, Uint8Array, Math, Date, Array });
  if (crypto !== undefined) context.crypto = crypto;
  context.globalThis = context; context.window = context;
  vm.runInContext(fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/project-toolchains.js'), 'utf8'), context);
  return context.ProjectToolchains;
}
const SERVER_FORMAT = /^[A-Za-z0-9._-]{8,64}$/;

test('uses randomUUID when the browser offers it', () => {
  assert.equal(load({ randomUUID: () => 'uuid-from-browser-0001' }).requestKey(), 'uuid-from-browser-0001');
});

test('falls back to getRandomValues on plain HTTP pages without randomUUID', () => {
  let calls = 0;
  const key = load({ getRandomValues: array => { calls++; for (let i = 0; i < array.length; i++) array[i] = i * 17; return array; } }).requestKey();
  assert.equal(calls, 1);
  assert.match(key, /^[0-9a-f]{32}$/);
  assert.match(key, SERVER_FORMAT);
});

test('still produces a server-acceptable key when no crypto object exists', () => {
  const key = load(undefined).requestKey();
  assert.match(key, SERVER_FORMAT);
});
