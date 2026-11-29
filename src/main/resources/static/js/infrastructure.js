(() => {
  'use strict';
  const server = document.getElementById('infra-server');
  if (!server) return;
  const script = document.currentScript, content = document.getElementById('content');
  if (script && script.deployPageNavigation !== undefined &&
      (script.deployPageContent !== content || !content || content.deployPageNavigation !== script.deployPageNavigation || !content.contains(server))) return;
  const service = document.getElementById('infra-service');
  const message = document.getElementById('infra-message');
  const result = document.getElementById('infra-result');
  const bind = document.getElementById('infra-nexus-bind');
  const refresh = document.getElementById('infra-history-refresh');
  const retry = document.getElementById('infra-server-retry');
  const actions = [...document.querySelectorAll('[data-infra-action]')];
  const historyContainer = document.getElementById('infra-history');
  const backupId = document.getElementById('infra-backup-id');
  const requests = new Set();
  let active = true;
  let historySequence = 0;
  let pollSequence = 0;
  let serversReady = false;
  let polling;
  const isActive = () => active && server.isConnected && document.getElementById('infra-server') === server;
  function stopPolling() { clearTimeout(polling); ++pollSequence; }
  function cleanup() {
    active = false;
    stopPolling();
    requests.forEach(controller => controller.abort());
    requests.clear();
    window.removeEventListener('deploy:page-leave', cleanup);
    window.removeEventListener('pagehide', cleanup);
  }
  window.addEventListener('deploy:page-leave', cleanup);
  window.addEventListener('pagehide', cleanup);
  function setActions(busy = false) {
    if (!isActive()) return;
    const disabled = busy || !serversReady || !server.value;
    actions.forEach(button => button.disabled = disabled);
    if (bind) bind.disabled = disabled;
    refresh.disabled = disabled;
  }
  function selectedServerReady() {
    return isActive() && serversReady && !!server.value && !!server.selectedOptions[0];
  }
  setActions();
  async function history() {
    if (!isActive()) return;
    const sequence = ++historySequence;
    const container = historyContainer;
    container.replaceChildren();
    if (!server.value) return;
    container.textContent = '작업 이력을 불러오는 중…';
    try {
      const rows = await request('/' + server.value + '/jobs');
      if (!isActive() || sequence !== historySequence) return;
      container.replaceChildren();
      if (!rows.length) container.textContent = '작업 이력이 없습니다.';
      for (const item of rows) {
        const button=document.createElement('button');
        button.type='button'; button.className='btn btn-ghost';
        button.textContent=whenText(item.createdAt) + ' · ' + (ACTION_LABELS[item.action] || item.action) + ' · ' + (STATE_LABELS[item.state] || item.state);
        button.addEventListener('click', () => { stopPolling(); poll(item.taskId, pollSequence); });
        container.append(button);
      }
    } catch (error) {
      if (!isActive() || sequence !== historySequence) return;
      container.textContent = '작업 이력을 불러오지 못했습니다. 새로고침을 눌러 다시 시도해 주세요.'; message.textContent=error.message;
    }
  }
  server.addEventListener('change', () => { stopPolling(); result.textContent = ''; message.textContent = ''; setActions(); history(); });
  document.getElementById('infra-history-refresh').addEventListener('click', history);
  async function request(path, body) {
    if (!isActive()) throw new DOMException('화면을 떠났습니다.', 'AbortError');
    const controller = new AbortController();
    requests.add(controller);
    try {
    const headers = {Accept: 'application/json'};
    if (body) {
      headers['Content-Type'] = 'application/json';
      headers[document.querySelector('meta[name="_csrf_header"]').content] = document.querySelector('meta[name="_csrf"]').content;
    }
    const response = await fetch('/api/v1/infrastructure' + path, {method: body ? 'POST' : 'GET', headers, body: body ? JSON.stringify(body) : undefined, signal: controller.signal});
    const data = await response.json();
    if (!isActive()) throw new DOMException('화면을 떠났습니다.', 'AbortError');
    if (!response.ok || data.success === false) throw new Error(data.message || '작업을 완료하지 못했습니다.');
    return data.data;
    } finally { requests.delete(controller); }
  }
  const STATE_LABELS = {QUEUED: '대기', CLAIMED: '전달됨', RUNNING: '실행 중', SUCCEEDED: '성공', FAILED: '실패', CANCELLED: '취소', UNKNOWN: '결과 확인 필요', RESOLVED_UNKNOWN: '확인 완료'};
  const ACTION_LABELS = {status: '상태 확인', logs: '최근 로그', start: '시작', stop: '정지', restart: '재시작', backup: '백업', restore: '격리 복구'};
  // 서버 시각(ISO, 마이크로초)을 "2026-11-11 18:50:14" 형태로 줄인다.
  function whenText(value) {
    if (typeof window !== 'undefined' && window.DeployTime) return window.DeployTime.kst(value);
    const match = String(value || '').match(/^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})/);
    return match ? match[1] + ' ' + match[2] : String(value || '-');
  }
  // 상태 확인 결과(JSON)는 사람이 읽는 요약을 먼저 보여 주고 원문은 들여쓰기해 아래에 둔다.
  function readableOutput(text) {
    let data;
    try { data = JSON.parse(text); } catch (ignored) { return text; }
    if (!data || !Array.isArray(data.services)) return JSON.stringify(data, null, 2);
    const lines = data.services.map(s => (s.service || '-') + ': ' + (s.running ? '실행 중' : '중지됨') + ' (' + (s.container || '-') + ', ' + (s.status || '-') + ')');
    const head = (data.ready ? '준비됨' : '준비 안 됨') + ' · 역할 ' + (data.role || '-') + (Array.isArray(data.maintenance) && data.maintenance.length ? ' · 유지보수 ' + data.maintenance.length + '건' : '');
    return [head].concat(lines).join('\n') + '\n\n' + JSON.stringify(data, null, 2);
  }

  async function poll(id, sequence) {
    if (!isActive() || sequence !== pollSequence) return;
    try {
      const state = await request('/jobs/' + encodeURIComponent(id));
      if (!isActive() || sequence !== pollSequence) return;
      message.textContent = '작업 ' + id + ' · ' + (STATE_LABELS[state.state] || state.state);
      result.textContent = readableOutput(state.stdout || '');
      if (['QUEUED', 'CLAIMED', 'RUNNING'].includes(state.state)) polling = setTimeout(() => poll(id, sequence), 2500);
      else { setActions(); history(); }
    } catch (error) { if (!isActive() || sequence !== pollSequence) return; message.textContent = error.message; setActions(); }
  }
  // 브라우저 기본 확인창 대신 공통 확인 모달을 쓴다. 모달을 쓸 수 없으면 진행하지 않는다(확인 없이 실행하지 않음).
  const askConfirm = (title, text) => new Promise(resolve => {
    if (typeof openConfirm !== 'function') { resolve(false); return; }
    openConfirm(title, text, () => resolve(true), () => resolve(false), () => resolve(false));
  });
  document.querySelectorAll('[data-infra-action]').forEach(button => button.addEventListener('click', async () => {
    if (!selectedServerReady() || button.disabled) return;
    const action = button.dataset.infraAction;
    const changes = !['status', 'logs'].includes(action);
    if (changes && !await askConfirm('인프라 작업 실행', server.selectedOptions[0].textContent + ' / ' + service.selectedOptions[0].textContent + ' — ' + button.textContent + ' 작업을 진행할까요? 서비스 작업과 백업·복구에는 시간이 걸릴 수 있습니다.')) return;
    if (!isActive() || !selectedServerReady() || button.disabled) return;
    stopPolling();
    const sequence = pollSequence;
    try {
      setActions(true);
      const data = await request('/' + server.value + '/jobs', {action, service: service.value, confirmed: changes, lines: 200, backupId: backupId.value.trim()});
      if (!isActive() || sequence !== pollSequence) return;
      if (data.request.backupId) backupId.value = data.request.backupId;
      await history();
      await poll(data.taskId, sequence);
    } catch (error) { if (!isActive() || sequence !== pollSequence) return; message.textContent = error.message; setActions(); }
  }));
  document.getElementById('infra-nexus-bind')?.addEventListener('click', async () => {
    if (!selectedServerReady() || bind.disabled) return;
    if (!await askConfirm('Nexus 실행 호스트 연결', '선택한 서버에 Nexus 데이터와 백업 실행기가 설치되어 있는지 확인하셨습니까?')) return;
    if (!isActive() || !selectedServerReady()) return;
    try { await request('/nexus-binding', {serverId: Number(server.value)}); if (isActive()) message.textContent = 'Nexus 실행 호스트를 연결했습니다.'; }
    catch (error) { if (isActive()) message.textContent = error.message; }
  });
  async function loadServers() {
    if (!isActive()) return;
    serversReady = false;
    server.disabled = true;
    server.setAttribute('aria-busy', 'true');
    server.replaceChildren();
    const placeholder = document.createElement('option');
    placeholder.value = '';
    placeholder.textContent = '서버 목록 확인 중…';
    server.append(placeholder);
    window.DeploySelect?.sync(server);
    retry.hidden = true;
    setActions();
    message.textContent = '서버 목록을 불러오는 중…';
    try {
    const rows = await request('/servers');
    if (!isActive()) return;
    server.replaceChildren();
    for (const row of rows) {
      const option = document.createElement('option');
      option.value = row.id;
      option.textContent = row.name + ' · ' + row.ip + ' · ' + row.role + ' · ' + (row.registration.registrationState || '등록 필요');
      server.append(option);
    }
    serversReady = rows.length > 0;
    server.disabled = !serversReady;
    message.textContent = serversReady ? '' : '서버 관리에서 인프라 서버를 등록하고 에이전트를 승인해 주세요.';
    if (!serversReady) {
      const option = document.createElement('option');
      option.value = '';
      option.textContent = '등록된 인프라 서버가 없습니다';
      server.append(option);
      retry.hidden = false;
    }
    setActions();
    history();
    } catch (error) {
      if (!isActive()) return;
      server.replaceChildren();
      const option = document.createElement('option');
      option.value = '';
      option.textContent = '서버 목록을 불러오지 못했습니다';
      server.append(option);
      message.textContent = error.message;
      retry.hidden = false;
    } finally {
      if (isActive()) {
        server.setAttribute('aria-busy', 'false');
        window.DeploySelect?.sync(server);
      }
    }
  }
  retry.addEventListener('click', loadServers);
  loadServers();
})();
