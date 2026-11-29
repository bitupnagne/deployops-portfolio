const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');
const vm = require('node:vm');

const app = fs.readFileSync(path.resolve(__dirname, '../../main/resources/static/js/app.js'), 'utf8');
const layout = fs.readFileSync(path.resolve(__dirname, '../../main/resources/templates/layout/main.html'), 'utf8');
const begin = app.indexOf('const commonModalFocus =');
const modalSource = app.slice(begin, app.indexOf('function showBlockers(', begin));

function screen() {
  const nodes = {}, listeners = [];
  const document = {
    activeElement: null,
    getElementById: id => nodes[id],
    addEventListener(type, fn, capture = false) { listeners.push({ type, fn, capture }); },
    removeEventListener(type, fn, capture = false) {
      const i = listeners.findIndex(x => x.type === type && x.fn === fn && x.capture === capture);
      if (i >= 0) listeners.splice(i, 1);
    }
  };
  const dispatch = (type, event) => [...listeners].filter(l => l.type === type).forEach(l => l.fn(event));
  const modal = { id: 'modal-prompt', children: [], classes: new Set(),
    classList: { add: v => modal.classes.add(v), remove: v => modal.classes.delete(v), contains: v => modal.classes.has(v) },
    contains: el => el === modal || modal.children.includes(el),
    querySelector: () => box,
    querySelectorAll: sel => modal.children.filter(c => (sel === 'textarea' && c.tag === 'textarea')
      || (sel === 'button' && c.tag === 'button') || (sel === 'button[id]' && c.tag === 'button' && c.id)) };
  const box = { setAttribute() {}, focus() {} };
  nodes['modal-prompt'] = modal;
  const el = (id, tag) => {
    const n = { id, tag, value: '', textContent: '', placeholder: '', maxLength: 0, tabIndex: 0, disabled: false,
      isConnected: true, onclick: null, onkeydown: null, oninput: null,
      matches: () => false, getAttribute: () => null, getClientRects: () => modal.classes.has('open') ? [{}] : [],
      focus() { document.activeElement = n; dispatch('focusin', { target: n }); } };
    nodes[id] = n; if (tag) modal.children.push(n); return n;
  };
  for (const id of ['modal-prompt-title', 'modal-prompt-content', 'modal-prompt-label', 'modal-prompt-error']) el(id);
  el('modal-prompt-close', 'button'); const input = el('modal-prompt-input', 'textarea');
  el('modal-prompt-cancel', 'button'); const ok = el('modal-prompt-ok', 'button');
  const context = vm.createContext({ document, getComputedStyle: () => ({ visibility: 'visible' }) });
  vm.runInContext(modalSource, context);
  return { context, nodes, input, ok, modal, document, key: (key, extra = {}) => {
    const e = { key, ...extra, preventDefault() {}, stopImmediatePropagation() {} }; dispatch('keydown', e); return e; } };
}

test('layout ships the shared prompt modal with a labelled textarea and both actions', () => {
  for (const id of ['modal-prompt', 'modal-prompt-title', 'modal-prompt-input', 'modal-prompt-error', 'modal-prompt-cancel', 'modal-prompt-ok']) {
    assert.match(layout, new RegExp('id="' + id + '"'));
  }
  assert.match(layout, /for="modal-prompt-input"/);
});

test('prompt focuses the input, rejects blank and short values, then submits trimmed text once', () => {
  const s = screen(); const got = [];
  s.context.openPrompt('PROD 롤백 요청', '설명', { label: '롤백 사유', defaultValue: '', minLength: 5 }, v => got.push(v));
  assert.ok(s.modal.classes.has('open'));
  assert.equal(s.document.activeElement, s.input, 'input receives initial focus');
  s.ok.onclick(); assert.equal(got.length, 0); assert.equal(s.nodes['modal-prompt-error'].textContent, '롤백 사유를 입력해 주세요.');
  s.input.value = ' abc '; s.ok.onclick(); assert.equal(got.length, 0); assert.match(s.nodes['modal-prompt-error'].textContent, /5자 이상/);
  s.input.value = '  이전 버전 복구  '; s.ok.onclick();
  assert.deepEqual(got, ['이전 버전 복구']); assert.ok(!s.modal.classes.has('open'));
  s.ok.onclick && s.ok.onclick(); assert.equal(got.length, 1, 'closed modal never submits again');
});

test('Escape cancels without submitting and Ctrl+Enter submits', () => {
  const s = screen(); const got = [];
  s.context.openPrompt('t', '', { defaultValue: '기본 사유입니다' }, v => got.push(v));
  s.key('Escape'); assert.equal(got.length, 0); assert.ok(!s.modal.classes.has('open'));
  s.context.openPrompt('t', '', { defaultValue: '기본 사유입니다' }, v => got.push(v));
  s.input.onkeydown({ key: 'Enter', ctrlKey: true, preventDefault() {} });
  assert.deepEqual(got, ['기본 사유입니다']);
});

test('Tab cycles through the textarea and buttons inside the prompt', () => {
  const s = screen();
  s.context.openPrompt('t', '', {}, () => {});
  const order = [];
  for (let i = 0; i < 4; i++) { s.key('Tab'); order.push(s.document.activeElement.id); }
  assert.deepEqual(order, ['modal-prompt-close', 'modal-prompt-cancel', 'modal-prompt-ok', 'modal-prompt-input']);
});

test('no screen uses the browser prompt; reasons go through the shared modal', () => {
  const root = path.resolve(__dirname, '../../main/resources');
  const offenders = [];
  const walk = dir => {
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      const full = path.join(dir, entry.name);
      if (entry.isDirectory()) walk(full);
      else if (/\.(html|js)$/.test(entry.name)) {
        const code = fs.readFileSync(full, 'utf8').replace(/<!--[\s\S]*?-->/g, '').replace(/\/\*[\s\S]*?\*\//g, '');
        if (/(^|[^.\w])(window\.)?prompt\s*\(/m.test(code.replace(/openPrompt\s*\(/g, ''))) offenders.push(path.relative(root, full));
      }
    }
  };
  walk(path.join(root, 'templates'));
  walk(path.join(root, 'static/js'));
  assert.deepEqual(offenders, []);
});

test('optional onCancel fires once for Esc or close and never after submit (dependency screens rely on it)', () => {
  const s = screen(); const events = [];
  s.context.openPrompt('사유', '', { onCancel: () => events.push('cancel') }, v => events.push('submit:' + v));
  s.key('Escape');
  assert.deepEqual(events, ['cancel']);
  s.context.openPrompt('사유', '', { onCancel: () => events.push('cancel2') }, v => events.push('submit:' + v));
  s.context.closeModal('modal-prompt'); s.context.closeModal('modal-prompt');
  assert.deepEqual(events, ['cancel', 'cancel2']);
  s.context.openPrompt('사유', '', { onCancel: () => events.push('cancel3') }, v => events.push('submit:' + v));
  s.input.value = ' ok '; s.ok.onclick();
  assert.deepEqual(events, ['cancel', 'cancel2', 'submit:ok']);
  // callers without onCancel keep the old behaviour
  s.context.openPrompt('사유', '', {}, () => {}); s.key('Escape');
});
