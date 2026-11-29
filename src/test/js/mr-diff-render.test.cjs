const test = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const html = readFileSync(path.resolve(__dirname, '../../main/resources/templates/pages/project-detail.html'), 'utf8');
const pick = name => {
  const start = html.indexOf(`  function ${name}(`);
  assert.notEqual(start, -1, `${name} exists`);
  const end = html.slice(start).search(/\r?\n  }\r?\n/);
  return html.slice(start, start + end) + '\n  }\n';
};
const context = vm.createContext({});
vm.runInContext(pick('escHtml') + '\n' + pick('mrDiffHtml'), context);

test('MR diff lines are classified by their unified-diff prefix and stay escaped', () => {
  const out = context.mrDiffHtml('@@ -1 +1 @@\n-old <b>\n+new\n ctx\n\\ No newline at end of file\n');
  assert.match(out, /mr-diff-hunk">@@ -1 \+1 @@</);
  assert.match(out, /mr-diff-del">-old &lt;b&gt;</);
  assert.match(out, /mr-diff-add">\+new</);
  assert.match(out, /mr-diff-ctx"> ctx</);
  assert.match(out, /mr-diff-meta">\\ No newline/);
  assert.equal((out.match(/mr-diff-line/g) || []).length, 5, 'trailing newline does not add an empty line');
  assert.doesNotMatch(out, /<b>/);
});

test('empty diff renders nothing', () => {
  assert.equal(context.mrDiffHtml(''), '');
});
