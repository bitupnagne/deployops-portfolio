const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const source = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/nexus-workspace.js'), 'utf8');

function fixture(initial = 'repositories', href = 'http://localhost/deploy/nexus-operations') {
  const listeners = new Map();
  const keys = ['repositories', 'dependencies', 'cleanup', 'backup', 'restore', 'promotion'];
  const tabs = keys.map(key => ({dataset: {nxTab: key}, disabled: true, handlers: {}, attrs: {},
    getAttribute: () => key === 'dependencies' ? 'nxdependency' : 'nxpanel-' + key,
    setAttribute(name, value) { this.attrs[name] = value; },
    addEventListener(name, handler) { this.handlers[name] = handler; },
    closest() { return null; }, focus() { this.focused = true; }}));
  const panels = keys.map(key => ({dataset: {nxPanel: key}, hidden: key !== initial, focus() {}}));
  const root = {dataset: {initialPanel: initial}, querySelectorAll(selector) {
    return selector === '[data-nx-tab]' ? tabs : selector === '[data-nx-panel]' ? panels : [];
  }};
  const location = {href};
  const history = {state: null, replaceState(_state, _title, url) { location.href = String(url); }};
  const window = {addEventListener(name, fn) { listeners.set(name, fn); }, removeEventListener(name) { listeners.delete(name); }};
  vm.runInNewContext(source, {document: {querySelector: () => root, getElementById: () => null},
    location, history, window, URL});
  return {tabs, panels, root, location, listeners, visible: () => panels.filter(panel => !panel.hidden).map(panel => panel.dataset.nxPanel)};
}

test('initialization preserves the server-rendered panel and enables bound tabs', () => {
  const ui = fixture('dependencies');
  assert.deepEqual(ui.visible(), ['dependencies']);
  assert.ok(ui.tabs.every(tab => !tab.disabled));
  assert.equal(ui.tabs[1].attrs['aria-selected'], 'true');
  assert.equal(ui.root.dataset.workspaceBound, 'true');
});

test('fragment initialization does not inherit the previous screen hash', () => {
  const ui = fixture('dependencies', 'http://localhost/deploy/project-detail?id=7#nxpanel-backup');
  assert.deepEqual(ui.visible(), ['dependencies']);
});

test('direct Nexus hash links and later hash changes select one panel', () => {
  const ui = fixture('repositories', 'http://localhost/deploy/nexus-operations#nxpanel-backup');
  assert.deepEqual(ui.visible(), ['backup']);
  ui.location.href = 'http://localhost/deploy/nexus-operations#nxpanel-restore';
  ui.listeners.get('hashchange')();
  assert.deepEqual(ui.visible(), ['restore']);
});

test('click and keyboard tab selection remain functional and navigation cleans listeners', () => {
  const ui = fixture();
  ui.tabs[2].handlers.click();
  assert.deepEqual(ui.visible(), ['cleanup']);
  let prevented = false;
  ui.tabs[2].handlers.keydown({key: 'ArrowRight', preventDefault() { prevented = true; }});
  assert.equal(prevented, true);
  assert.deepEqual(ui.visible(), ['backup']);
  assert.equal(ui.tabs[3].focused, true);
  ui.listeners.get('deploy:page-leave')();
  assert.equal(ui.listeners.size, 0);
});
