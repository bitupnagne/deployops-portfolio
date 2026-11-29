// r18 UI 정리(UI-POLISH) 회귀: 상자 왼쪽 색 띠("AI 느낌" 장식)가 다시 들어오지 않게 하고,
// 정리한 화면 규칙(전체 화면 캡처 모드, 서버 그룹 상태 칸 초기값)이 빠지지 않게 한다.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');

const root = path.resolve(__dirname, '../../main/resources');
const read = rel => fs.readFileSync(path.join(root, rel), 'utf8');

function files(dir, pattern, out = []) {
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name);
    if (entry.isDirectory()) files(full, pattern, out);
    else if (pattern.test(entry.name)) out.push(full);
  }
  return out;
}

// 구조용 선(장식 띠가 아님)만 허용한다.
//  - .dc-resize::before : 챗봇 창 왼쪽 위 크기 조절 손잡이(ㄱ자 모서리 2px)
const ALLOWED = [/\.dc-resize::before\s*\{[^}]*\}/g];

// 2px 이상 실선 왼쪽 테두리, border-inline-start, border-left-width/color 강조,
// 그리고 왼쪽 안쪽 그림자(inset Npx 0 …) 띠를 모두 찾는다.
const BAND = [
  /border-left\s*:\s*[2-9]\d*px\s+solid/i,
  /border-left-width\s*:\s*[2-9]/i,
  /border-left-color\s*:/i,
  /border-inline-start\s*:\s*[2-9]/i,
  /box-shadow\s*:[^;"]*inset\s+[2-9]\d*px\s+0(?:px)?\s+0/i,
  /borderLeft\s*=/,
  /position:\s*absolute;\s*top:\s*0;\s*left:\s*0;\s*width:\s*[2-8]px;\s*height:\s*100%/i,
];

test('no stylesheet, template or script paints a coloured left band on boxes', () => {
  const targets = [
    ...files(path.join(root, 'static/css'), /\.css$/),
    ...files(path.join(root, 'templates'), /\.html$/),
    ...files(path.join(root, 'static/js'), /\.js$/),
  ];
  const offenders = [];
  for (const file of targets) {
    let text = fs.readFileSync(file, 'utf8');
    for (const allow of ALLOWED) text = text.replace(allow, '');
    text.split(/\r?\n/).forEach((line, i) => {
      for (const re of BAND) if (re.test(line)) offenders.push(`${path.relative(root, file)}:${i + 1}: ${line.trim().slice(0, 120)}`);
    });
  }
  assert.deepEqual(offenders, []);
});

test('decorative gradients and letter tiles are gone from cards, buttons and headings', () => {
  const css = read('static/css/styles.css');
  assert.doesNotMatch(css, /var\(--grad-(main|subtle)\)/);
  assert.doesNotMatch(css, /\.sidebar::before/);
  assert.doesNotMatch(css, /\.kpi-card:first-child \{\s*border-top/);
  assert.doesNotMatch(read('templates/pages/integration.html'), />(URL|GL|NX|ART|SEC)<\/div>/);
  assert.doesNotMatch(read('templates/pages/request-detail.html'), /font-size:11px">(I|CI|R|H|A|▶)<\/span>/);
});

test('full-page capture mode lets the document scroll for manual screenshots (U04)', () => {
  const css = read('static/css/styles.css');
  assert.match(css, /html\[data-capture="full"\] #app \{ height: auto; min-height: 100vh; overflow: visible; \}/);
  assert.match(css, /@media print \{/);
  assert.match(read('templates/layout/main.html'), /capture=full[^<]*setAttribute\('data-capture', 'full'\)/);
});

test('server group status cells show the last known state before a refresh (U13)', () => {
  assert.match(read('templates/pages/server-groups.html'), /th:id="\|st-\$\{s\.id\}\|"[^>]*\s+th:text="\$\{s\.status\?\.name\(\) == 'NORMAL' \? '정상 \(마지막 확인\)'/);
});
