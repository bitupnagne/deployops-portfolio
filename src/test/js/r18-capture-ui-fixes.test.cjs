// r18 매뉴얼 캡처 중 본 화면 결함(docs/images/r18/UI-ISSUES.md U1~U12)의 회귀.
const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const root = path.resolve(__dirname, '../../main/resources');
const read = rel => fs.readFileSync(path.join(root, rel), 'utf8');
const detail = read('templates/pages/project-detail.html');
const audit = read('templates/pages/audit.html');
const requestDetail = read('templates/pages/request-detail.html');
const users = read('templates/pages/users.html');
const css = read('static/css/styles.css');
const interactions = read('static/js/ui-interactions.js');
const toolchains = read('static/js/project-toolchains.js');
const imports = read('static/js/nexus-dependency-imports.js');
const agent = read('static/js/server-agent.js');

test('U1: the health path and the container runtime box use the full width of the unit dialog', () => {
  assert.match(detail, /<div class="form-group full">\s*<label class="form-label" for="cmp-hpath">헬스 경로<\/label>/);
  assert.match(detail, /<fieldset class="form-group full" id="cmp-runtime-settings">\s*<legend class="form-label">컨테이너 실행 설정<\/legend>/);
  assert.doesNotMatch(detail, /<fieldset class="form-group" id="cmp-runtime-settings">/);
});

test('U2: the unit dialog keeps [취소][저장] at the bottom right when editing, with [삭제] on the same row', () => {
  const start = detail.indexOf('<div id="component-modal"');
  const dialog = detail.slice(start, detail.indexOf('</div>\n  </div>', detail.indexOf('data-ui-edit-save', start)));
  assert.match(detail.slice(start, start + 400), /data-ui-edit-modal data-ui-edit-record="#cmp-id" data-ui-edit-actions="footer"/);
  assert.match(dialog, /<div class="modal-footer">\s*<button class="btn btn-ghost" type="button" onclick="closeComponentModal\(\)" data-ui-edit-cancel>취소<\/button>\s*<button class="btn btn-primary" type="button" onclick="saveComponent\(\)" data-ui-edit-save>저장<\/button>/);
  // The shared script leaves such a dialog's actions where they are and puts the delete button into the same footer.
  assert.match(interactions, /const footerActions = overlay => overlay\.dataset\.uiEditActions === 'footer';/);
  assert.match(interactions, /const syncModal = overlay => \{\s*if \(footerActions\(overlay\)\) return;/);
  assert.match(interactions, /if \(footer && !footer\.closest\('form'\)\) \{ slot\.classList\.add\('ds-edit-delete-inline'\); footer\.prepend\(slot\); \}\s*else dialog\.appendChild\(slot\);/);
  assert.match(css, /\.modal-footer > \.ds-edit-delete-inline \{ margin-right:auto; padding:0; border:0; background:transparent; \}/);
});

test('U3/U4: the audit table fits its area and shows Korean action names with the code as secondary text', () => {
  assert.match(audit, /<table class="data-table audit-log-table" style="width:100%;min-width:960px;table-layout:fixed">/);
  assert.doesNotMatch(audit, /min-width:1280px/);
  const widths = [...audit.matchAll(/<col style="width:(\d+)px">/g)].map(m => Number(m[1]));
  assert.deepEqual(widths, [118, 110, 190, 150, 84, 124]);
  assert.ok(widths.reduce((a, b) => a + b, 0) < 960, 'the target column keeps the remaining width');
  assert.match(audit, /th:text="\$\{T\(com\.portfolio\.deployops\.view\.AuditActionLabel\)\.label\(log\.action\)\}"/);
  assert.match(audit, /th:if="\$\{actionCode != null\}" class="mono audit-action-code" th:text="\$\{actionCode\}"/);
  const labels = fs.readFileSync(path.resolve(__dirname, '../../main/java/com/portfolio/deployops/view/AuditActionLabel.java'), 'utf8');
  for (const [code, name] of [['AGENT_UNKNOWN_SETTLE', '미확정 작업 확정'], ['LOG_SEARCH', '로그 검색'], ['LOG_TAIL', '최근 로그 조회'], ['LOG_DOWNLOAD', '로그 내려받기']])
    assert.ok(labels.includes(`Map.entry("${code}", "${name}")`), code);
  assert.match(css, /\.audit-log-table \.audit-action-code \{ display: block;/);
});

test('U5/U6: the release digest wraps inside the card and an empty execution log explains itself', () => {
  assert.match(requestDetail, /\.data-table\.rd-artifacts\{min-width:0;table-layout:fixed\}/);
  assert.match(requestDetail, /\.rd-artifacts td\.mono\{overflow-wrap:anywhere;word-break:break-all\}/);
  assert.doesNotMatch(requestDetail, /\.rd-artifacts td\.mono\{[^}]*min-width/);
  assert.match(requestDetail, /th:if="\$\{retryReady and !execReady and !execLive\}">지금 표시할 실행 로그가 없습니다\./);
  assert.match(requestDetail, /#persisted-execution-log-text:empty\{display:none\}/);
  assert.match(requestDetail, /저장된 원격 명령 기록이 없습니다\./);
});

test('U7/U8: role choices use the Korean names of the list, and the ignore-case toggle keeps a right margin', () => {
  for (const [code, name] of [['DEVELOPER', '개발자'], ['APPROVER', '승인자'], ['OPERATOR', '운영자'], ['PROJECT_MANAGER', '프로젝트 관리자'], ['SUPER_ADMIN', '최고 관리자']])
    assert.ok(users.includes(`<option value="${code}">${name}</option>`), code);
  assert.doesNotMatch(users, /<option value="[A-Z_]+">[A-Z_]+<\/option>/);
  assert.match(css, /@media \(min-width: 1280px\) \{ \.logs-filters > \.toggle-field \{ flex: 0 0 auto; margin-right: 12px; white-space: nowrap; \} \}/);
});

test('U11: toolchain kinds are named in Korean with the code in brackets', () => {
  const start = toolchains.indexOf('const FAMILY_LABELS=');
  const body = toolchains.slice(start, toolchains.indexOf('async function load()', start));
  const context = {};
  vm.runInNewContext(body + '\nthis.familyLabel = familyLabel;', context);
  assert.equal(context.familyLabel('MAVEN'), 'Maven 빌드 환경 (MAVEN)');
  assert.equal(context.familyLabel('GRADLE'), 'Gradle 빌드 환경 (GRADLE)');
  assert.equal(context.familyLabel('TOMCAT_RUNTIME'), 'Tomcat 실행 이미지 (TOMCAT_RUNTIME)');
  assert.equal(context.familyLabel('JDK'), 'Java 개발 도구(JDK) (JDK)');
  assert.equal(context.familyLabel('JAVA_RUNTIME'), 'Java 실행 이미지 · JRE/JDK, 비root (JAVA_RUNTIME)');
  assert.equal(context.familyLabel('NODE'), 'Node 빌드 환경 · React/Vue (NODE)');
  assert.equal(context.familyLabel('FUTURE_KIND'), 'FUTURE_KIND');
  assert.match(toolchains, /fill\('toolchain-family',\(options\.families\|\|\[\]\)\.map\(f=>\(\{value:f\.family,label:familyLabel\(f\.family\)\}\)\)\);/);
});

test('U12: the import report folds long lists and scrolls the per-file table inside a bounded area', () => {
  assert.match(imports, /const FOLD_ROWS = 10;/);
  assert.match(imports, /if \(rows\.length > FOLD_ROWS\) \{\s*const fold = node\('details', null, 'nx-import-fold'\);\s*fold\.append\(node\('summary', rows\.length \+ '건 펼쳐 보기'\), ul\);/);
  assert.match(imports, /const wrap = node\('div', null, 'table-wrap nx-import-items'\); wrap\.tabIndex = 0;/);
  assert.match(css, /\.nx-import-items \{ max-height: 420px; overflow: auto;/);
  assert.match(css, /\.nx-import-fold > \.nx-import-list \{ max-height: 260px; overflow: auto;/);
  assert.match(css, /\.nx-import-fold > summary \{[^}]*min-height: 38px/);
});

test('N10 display: a task the agent never took is named, not shown as a bare exit code', () => {
  assert.match(agent, /NOT_DELIVERED:'전달하지 못함\(에이전트가 받아 가지 않음\)'/);
  assert.match(agent, /task\.state === 'NOT_DELIVERED' \? '시작되지 않음' : task\.exitCode == null \? '-' : task\.exitCode/);
});

test('V4: the WEB health path fields say that /healthz must answer exactly "ok"', () => {
  const projects = read('templates/pages/projects.html');
  for (const [source, id, input] of [[detail, 'cmp-hpath-body-hint', 'cmp-hpath'], [projects, 'wiz-unit-web-health-body-hint', 'wiz-unit-web-health']]) {
    const at = source.indexOf('id="' + id + '"');
    assert.ok(at > 0, id);
    const text = source.slice(at, source.indexOf('</p>', at));
    assert.match(text, /응답 본문이 정확히 ok\(앞뒤 공백 제외\)여야 통과합니다\./);
    assert.match(text, /\{"status":"ok"\} 같은 JSON 이나 다른 글자가 있으면 실패하고 새 버전으로 바꾸지 않습니다\./);
    assert.match(source, new RegExp('id="' + input + '"[^>]*aria-describedby="' + id + ' '));
  }
  // The unit dialog shows it for WEB containers only.
  assert.match(detail, /const bodyHint = document\.getElementById\('cmp-hpath-body-hint'\);\s*if \(bodyHint\) bodyHint\.hidden = !\(web && container\);/);
});

test('W3: no page script uses the browser confirm/alert/prompt dialogs', () => {
  const dir = path.join(root, 'static/js');
  const offenders = [];
  for (const name of fs.readdirSync(dir).filter(file => file.endsWith('.js'))) {
    const source = fs.readFileSync(path.join(dir, name), 'utf8');
    // window.confirm(...) or a bare confirm(/alert(/prompt( call that is not a method, a declaration or a local wrapper.
    const local = /(?:function|const|let|var)\s+(confirm|alert|prompt)\b/.test(source) || /[{,]\s*(confirm|alert|prompt)\s*[,}:]/.test(source);
    source.split(/\r?\n/).forEach((line, index) => {
      if (/^\s*(\/\/|\*)/.test(line)) return;
      if (/window\.(confirm|alert|prompt)\s*\(/.test(line)) offenders.push(name + ':' + (index + 1));
      else if (!local && /(^|[^.\w$])(confirm|alert|prompt)\s*\(/.test(line)) offenders.push(name + ':' + (index + 1));
    });
  }
  assert.deepEqual(offenders, []);
  assert.match(agent, /openConfirm\('에이전트 등록 해제', '이 서버의 에이전트 등록을 해제할까요\? 실행 중인 작업을 중지시키는 동작은 아닙니다\.',/);
  assert.match(agent, /if \(!agreed \|\| active !== state\) return;\s*await api\(endpoint\(state, '\/revoke'\), 'POST', \{\}\);/);
  const infrastructure = read('static/js/infrastructure.js');
  assert.match(infrastructure, /if \(typeof openConfirm !== 'function'\) \{ resolve\(false\); return; \}/);
  assert.match(infrastructure, /await askConfirm\('인프라 작업 실행',/);
  assert.match(infrastructure, /await askConfirm\('Nexus 실행 호스트 연결',/);
});

test('the fixes add no coloured left bands or gradients', () => {
  const added = css.slice(css.indexOf('/* 미확정 확정 뒤의 다음 할 일(r18 N6). */'));
  assert.doesNotMatch(added, /border-left|border-inline-start|gradient|box-shadow:\s*inset/);
});
