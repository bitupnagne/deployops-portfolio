/* 인프라 관리 > AI 로그 브리핑 (r19).
 * 값은 모두 textContent·value 로만 넣는다(HTML 문자열을 만들지 않는다). 시각은 서버가 준 KST 문자열을 그대로 쓴다.
 * 권한은 서버가 거른다(보는 사람의 프로젝트 권한). 감시 설정 칸은 최고 관리자 화면에만 있다. */
(() => {
  'use strict';
  const root = document.getElementById('lb-page');
  if (!root) return;
  const script = document.currentScript, content = document.getElementById('content');
  if (script && script.deployPageNavigation !== undefined &&
      (script.deployPageContent !== content || !content || content.deployPageNavigation !== script.deployPageNavigation || !content.contains(root))) return;
  const $ = id => document.getElementById(id);
  const statusBox = $('lb-status'), list = $('lb-list'), message = $('lb-message'), more = $('lb-more'), refresh = $('lb-refresh');
  const project = $('lb-project'), environment = $('lb-environment'), range = $('lb-range'), state = $('lb-state');
  const tabs = Array.from(root.querySelectorAll('.lb-tab'));
  const STATUS_TONE = { NEW: 'failed', ACK: 'pending', RESOLVED: 'completed' };
  const RUN_LABEL = { OK: '정상', LAGGING: '지연', ERROR: '오류', RUNNING: '실행 중', SKIPPED: '다른 인스턴스가 실행' };
  const REFRESH_MS = 60000;
  let verdict = ['OUTAGE', 'ERROR', 'TRANSIENT', 'IGNORE'].includes(root.dataset.verdict) ? root.dataset.verdict : '';
  let page = 0, loading = false, active = true, timer = null, items = [], ruleProjects = [];

  function cleanup() {
    active = false;
    clearTimeout(timer);
    window.removeEventListener('deploy:page-leave', cleanup);
    window.removeEventListener('pagehide', cleanup);
  }
  window.addEventListener('deploy:page-leave', cleanup);
  window.addEventListener('pagehide', cleanup);

  function el(tag, text, className) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = String(text);
    if (className) node.className = className;
    return node;
  }
  function option(value, label) { const node = el('option', label); node.value = String(value); return node; }
  function toast(text, kind) { if (typeof window.showToast === 'function') window.showToast(text, kind); else if (typeof showToast === 'function') showToast(text, kind); }

  function csrfHeaders() {
    const token = document.querySelector('meta[name="_csrf"]'), header = document.querySelector('meta[name="_csrf_header"]');
    const headers = { Accept: 'application/json', 'Content-Type': 'application/json' };
    if (token && header) headers[header.content] = token.content;
    return headers;
  }

  async function api(path, options) {
    const response = await fetch(path, Object.assign({ headers: { Accept: 'application/json' } }, options || {}));
    let data = null;
    try { data = await response.json(); } catch (ignored) { /* non-JSON */ }
    if (!response.ok || !data || data.success === false) throw new Error((data && data.message) || '요청을 처리하지 못했습니다.');
    return data;
  }

  function params(pageNo) {
    const p = new URLSearchParams();
    if (verdict) p.set('verdict', verdict);
    if (project.value) p.set('projectId', project.value);
    if (environment.value) p.set('environment', environment.value);
    p.set('range', range.value || '24h');
    if (state.value) p.set('status', state.value);
    p.set('page', String(pageNo || 0));
    return p;
  }

  function lagText(seconds) {
    if (!seconds) return '0초';
    return seconds >= 120 ? Math.round(seconds / 60) + '분' : seconds + '초';
  }

  /** 감시 상태 줄의 조각들(마지막 실행, 지연, AI 연결). */
  function statusParts(s) {
    if (!s) return [];
    const parts = [s.enabled ? '감시 켜짐 · ' + s.intervalSec + '초마다' : '감시 꺼짐 — 최고 관리자가 아래 [감시 설정]에서 켤 수 있습니다'];
    const run = s.lastRun;
    if (run) {
      parts.push('마지막 실행 ' + run.startedAt + ' KST(' + (RUN_LABEL[run.status] || run.status) + ')');
      parts.push('감시 지연 ' + lagText(run.lagSec));
      if (run.stale) parts.push('최근 ' + Math.round(run.ageSec / 60) + '분 동안 실행 기록 없음');
      if (run.message) parts.push(run.message);
    } else {
      parts.push(s.enabled ? '아직 실행 기록 없음(켠 뒤 1~2분 안에 첫 실행)' : '실행 기록 없음');
    }
    if (s.aiLabel) parts.push(s.aiLabel);
    return parts;
  }

  function renderStatus(s) {
    statusBox.replaceChildren();
    const parts = statusParts(s);
    parts.forEach((text, index) => {
      if (index) statusBox.append(el('span', '·', 'lb-status-sep'));
      statusBox.append(el('span', text, 'lb-status-part'));
    });
    const warn = s && s.enabled && (s.aiState === 'FAIL' || (s.lastRun && (s.lastRun.stale || s.lastRun.status === 'LAGGING' || s.lastRun.status === 'ERROR')));
    statusBox.className = 'lb-status' + (s && !s.enabled ? ' off' : '') + (warn ? ' warn' : '');
  }

  function renderTabs(counts) {
    tabs.forEach(tab => {
      const selected = (tab.dataset.verdict || '') === verdict;
      tab.classList.toggle('active', selected);
      tab.setAttribute('aria-selected', selected ? 'true' : 'false');
      const count = tab.querySelector('.lb-tab-count');
      if (count && counts) count.textContent = String(counts[count.dataset.count] || 0);
    });
  }

  function renderProjects(options) {
    const previous = project.value;
    project.replaceChildren(option('', '전체'));
    (options || []).forEach(row => project.append(option(row.id, row.name)));
    if ([...project.children].some(node => node.value === previous)) project.value = previous;
  }

  function actionButton(label, className, handler) {
    const button = el('button', label, 'btn sm ' + className);
    button.type = 'button';
    button.addEventListener('click', () => handler(button));
    return button;
  }

  /** 사건 한 건. 장애는 배경색과 ⚠ 아이콘으로 강조하고 목록 맨 위에 온다(서버 정렬). */
  function itemNode(row) {
    const verdictKey = String(row.verdict || '').toLowerCase();
    const li = el('li', null, 'lb-item lb-' + verdictKey + (row.status === 'RESOLVED' ? ' lb-resolved' : ''));
    li.dataset.id = String(row.id);
    const head = el('div', null, 'lb-item-head');
    head.append(el('span', (row.verdict === 'OUTAGE' ? '⚠ ' : '') + (row.verdictLabel || row.verdict), 'lb-verdict lb-verdict-' + verdictKey));
    head.append(el('span', '심각도 ' + row.severity + '/5', 'lb-sev'));
    head.append(el('strong', row.projectName || row.sourceLabel, 'lb-project'));
    if (row.environment) head.append(el('span', row.environment, 'env-badge ' + (row.environment === 'PROD' ? 'prod' : 'test')));
    head.append(el('span', row.statusLabel || row.status, 'status-badge ' + (STATUS_TONE[row.status] || 'pending')));
    li.append(head);
    li.append(el('p', '마지막 ' + row.lastSeen + ' KST · 처음 ' + row.firstSeen + ' KST · 누적 ' + row.count + '건(마지막 주기 '
      + row.lastCycleCount + '건)' + (row.reopenedCount ? ' · 다시 열림 ' + row.reopenedCount + '번' : ''), 'lb-meta'));
    const where = ['서버 ' + (row.servers || '-')];
    if (row.containers) where.push('컨테이너 ' + row.containers);
    where.push(row.sourceLabel);
    if (row.exceptionClass && row.exceptionClass !== 'HTTP_5XX') where.push(row.exceptionClass);
    li.append(el('p', where.join(' · '), 'lb-meta'));
    if (row.reason) li.append(el('p', row.reason, 'lb-reason'));
    const actions = Array.isArray(row.actions) ? row.actions : [];
    if (actions.length) {
      li.append(el('p', '확인할 것', 'lb-label'));
      const ul = el('ul', null, 'lb-actions');
      actions.forEach(text => ul.append(el('li', text)));
      li.append(ul);
    }
    const judge = [row.judgeLabel];
    if (row.model) judge.push('모델 ' + row.model);
    if (row.judgedAt && row.judgeSource === 'AI') judge.push(row.judgedAt.slice(11, 16) + ' KST');
    if (row.judgeSource !== 'AI' && row.judgeNote) judge.push(row.judgeNote);
    li.append(el('p', judge.join(' · '), 'lb-judge'));
    const details = el('details', null, 'lb-excerpt');
    details.append(el('summary', '대표 발췌 보기(비밀값은 가림)'), el('pre', row.excerpt || '', 'mono'));
    li.append(details);
    const buttons = el('div', null, 'lb-buttons');
    if (typeof row.logsLink === 'string' && /^\/deploy\/logs(\?|$)/.test(row.logsLink)) {
      const link = el('a', '로그 조회에서 보기', 'btn btn-ghost sm');
      link.href = row.logsLink;
      buttons.append(link);
    }
    if (row.status === 'NEW') buttons.append(actionButton('확인', 'btn-ghost', button => change(row, 'ack', button)));
    if (row.status !== 'RESOLVED') buttons.append(actionButton('해결', 'btn-primary', button => change(row, 'resolve', button)));
    const done = [];
    if (row.ackedBy) done.push('확인 ' + row.ackedBy + (row.ackedAt ? ' ' + row.ackedAt.slice(5, 16) : ''));
    if (row.resolvedBy) done.push('해결 ' + row.resolvedBy + (row.resolvedAt ? ' ' + row.resolvedAt.slice(5, 16) : ''));
    if (done.length) buttons.append(el('span', done.join(' · '), 'form-hint'));
    li.append(buttons);
    return li;
  }

  function render(data, append) {
    renderStatus(data.status);
    renderTabs(data.counts);
    renderProjects(data.projects);
    const rows = Array.isArray(data.items) ? data.items : [];
    if (!append) { list.replaceChildren(); items = []; }
    rows.forEach(row => { items.push(row); list.append(itemNode(row)); });
    if (!items.length) list.append(el('li', '조건에 맞는 사건이 없습니다.', 'lb-item lb-empty'));
    const total = Number(data.total || 0);
    message.textContent = '사건 ' + total + '건 중 ' + items.length + '건 표시 · 장애가 맨 위에 옵니다 · 1분마다 새로 고칩니다';
    more.hidden = items.length >= total;
  }

  async function load(append) {
    if (loading) return;
    loading = true;
    const nextPage = append ? page + 1 : 0;
    try {
      const response = await api('/api/v1/log-briefing/incidents?' + params(nextPage).toString());
      if (!active) return;
      page = nextPage;
      render(response.data || {}, append);
    } catch (error) {
      if (active) message.textContent = error.message;
    } finally {
      loading = false;
      schedule();
    }
  }

  function schedule() {
    clearTimeout(timer);
    if (!active) return;
    timer = setTimeout(() => {
      if (!active) return;
      if (page === 0 && !(document.hidden)) load(false); else schedule();
    }, REFRESH_MS);
  }

  async function change(row, kind, button) {
    const run = async () => {
      button.disabled = true;
      try {
        const response = await api('/api/v1/log-briefing/incidents/' + encodeURIComponent(row.id) + '/' + kind, { method: 'POST', headers: csrfHeaders() });
        toast(response.message || '처리했습니다.', 'success');
        await load(false);
      } catch (error) {
        toast(error.message, 'error');
        button.disabled = false;
      }
    };
    if (kind === 'resolve' && typeof window.openConfirm === 'function') {
      window.openConfirm('사건 해결', '이 사건을 해결로 표시합니다. 같은 오류가 다시 나오면 사건이 다시 열립니다. 감사 로그에 남습니다.', run);
    } else {
      run();
    }
  }

  tabs.forEach(tab => tab.addEventListener('click', () => { verdict = tab.dataset.verdict || ''; renderTabs(null); load(false); }));
  [project, environment, range, state].forEach(select => select.addEventListener('change', () => load(false)));
  more.addEventListener('click', () => load(true));
  if (refresh) refresh.addEventListener('click', () => { load(false); if (settingsRoot) loadSettings(); });

  // ------------------------------------------------------------------ 감시 설정(최고 관리자 화면에만 있음)
  const settingsRoot = $('lb-settings');

  function lines(text) { return String(text || '').split('\n').map(s => s.trim()).filter(Boolean); }
  function numberId(key) { return 'lb-num-' + key.replace(/[^a-z0-9]+/gi, '-'); }

  function fillSettings(d) {
    $('lb-set-enabled').checked = d.enabled === true;
    $('lb-set-ai').checked = d.aiEnabled === true;
    const box = $('lb-set-numbers');
    box.replaceChildren();
    (d.bounds || []).forEach(bound => {
      const group = el('div', null, 'form-group');
      const id = numberId(bound.key);
      const label = el('label', bound.label + ' (' + bound.min + '~' + bound.max + ', 기본 ' + bound['default'] + ')', 'form-label');
      label.htmlFor = id;
      const input = el('input', null, 'form-input');
      input.id = id; input.type = 'number'; input.min = String(bound.min); input.max = String(bound.max); input.step = '1';
      input.dataset.key = bound.key;
      input.value = String((d.numbers || {})[bound.key] ?? bound['default']);
      group.append(label, input);
      box.append(group);
    });
    const retention = $('lb-set-retention');
    retention.value = d.retentionDays == null ? '' : String(d.retentionDays);
    retention.placeholder = '로그 보관과 같게(' + d.logRetentionDays + '일)';
    $('lb-set-include').value = (d.includePatterns || []).join('\n');
    $('lb-set-exclude').value = (d.excludePatterns || []).join('\n');
    ruleProjects = Array.isArray(d.projects) ? d.projects : [];
    const select = $('lb-rule-project'), previous = select.value;
    select.replaceChildren(option('', '프로젝트 선택'));
    ruleProjects.forEach(row => select.append(option(row.id, row.name + ((row.includePatterns || []).length + (row.excludePatterns || []).length ? ' · 규칙 있음' : ''))));
    if ([...select.children].some(node => node.value === previous)) select.value = previous;
    fillRule();
    $('lb-set-message').textContent = settingsMessage(d);
  }

  /** 설정 아래 안내 줄. 시각은 화면 규칙대로 KST(서버가 KstTime 으로 바꾼 startedAtKst). */
  function settingsMessage(d) {
    return '사건 보관 ' + d.effectiveRetentionDays + '일 · 감시 시작 기준 ' + (d.startedAtKst ? d.startedAtKst + ' KST' : '아직 켠 적 없음');
  }

  function fillRule() {
    const row = ruleProjects.find(p => String(p.id) === $('lb-rule-project').value);
    $('lb-rule-include').value = row ? (row.includePatterns || []).join('\n') : '';
    $('lb-rule-exclude').value = row ? (row.excludePatterns || []).join('\n') : '';
  }

  function settingsForm() {
    const numbers = {};
    document.querySelectorAll('#lb-set-numbers input[data-key]').forEach(input => {
      numbers[input.dataset.key] = input.value === '' ? null : Number(input.value);
    });
    return {
      enabled: $('lb-set-enabled').checked, aiEnabled: $('lb-set-ai').checked, numbers,
      retentionDays: $('lb-set-retention').value.trim(),
      includePatterns: lines($('lb-set-include').value), excludePatterns: lines($('lb-set-exclude').value)
    };
  }

  async function loadSettings() {
    try {
      const response = await api('/api/v1/settings/log-watch');
      if (active) fillSettings(response.data || {});
    } catch (error) {
      if (active) $('lb-set-message').textContent = error.message;
    }
  }

  async function saveSettings() {
    const button = $('lb-set-save');
    button.disabled = true;
    try {
      const response = await api('/api/v1/settings/log-watch', { method: 'PUT', headers: csrfHeaders(), body: JSON.stringify(settingsForm()) });
      fillSettings(response.data || {});
      toast(response.message || '저장했습니다.', 'success');
      load(false);
    } catch (error) {
      $('lb-set-message').textContent = error.message;
      toast(error.message, 'error');
    } finally {
      button.disabled = false;
    }
  }

  async function runNow() {
    const button = $('lb-run-now');
    button.disabled = true;
    try {
      const response = await api('/api/v1/settings/log-watch/run-now', { method: 'POST', headers: csrfHeaders() });
      $('lb-set-message').textContent = response.message || '';
      setTimeout(() => { if (active) load(false); }, 5000);
    } catch (error) {
      $('lb-set-message').textContent = error.message;
    } finally {
      button.disabled = false;
    }
  }

  async function saveRule() {
    const id = $('lb-rule-project').value;
    if (!id) { $('lb-rule-message').textContent = '프로젝트를 고르세요.'; return; }
    const button = $('lb-rule-save');
    button.disabled = true;
    try {
      const response = await api('/api/v1/settings/log-watch/projects/' + encodeURIComponent(id), {
        method: 'PUT', headers: csrfHeaders(),
        body: JSON.stringify({ includePatterns: lines($('lb-rule-include').value), excludePatterns: lines($('lb-rule-exclude').value) })
      });
      fillSettings(response.data || {});
      $('lb-rule-message').textContent = response.message || '저장했습니다.';
    } catch (error) {
      $('lb-rule-message').textContent = error.message;
    } finally {
      button.disabled = false;
    }
  }

  if (settingsRoot) {
    $('lb-set-save').addEventListener('click', saveSettings);
    $('lb-run-now').addEventListener('click', runNow);
    $('lb-rule-save').addEventListener('click', saveRule);
    $('lb-rule-project').addEventListener('change', fillRule);
    loadSettings();
  }

  renderTabs(null);
  load(false);
  window.DeployLogBriefing = { itemNode, statusParts, params, settingsForm, settingsMessage, get items() { return items; } };
})();
