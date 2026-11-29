/* 인프라 관리 > 서버 상태 보드.
 * 에이전트가 바깥으로만 보낸 최신 실행 상태를 5초마다 읽는다. 모든 값은 textContent 로만 넣는다(HTML 문자열을 만들지 않는다). */
(() => {
  'use strict';
  const list = document.getElementById('server-status-list');
  if (!list) return;
  const script = document.currentScript, content = document.getElementById('content');
  if (script && script.deployPageNavigation !== undefined &&
      (script.deployPageContent !== content || !content || content.deployPageNavigation !== script.deployPageNavigation || !content.contains(list))) return;
  const message = document.getElementById('server-status-message');
  const environment = document.getElementById('server-status-environment');
  const role = document.getElementById('server-status-role');
  const auto = document.getElementById('server-status-auto');
  const refreshButton = document.getElementById('server-status-refresh');
  const POLL_MS = 5000;
  const CONTAINER_STATES = { created: '생성됨', running: '실행 중', paused: '일시 정지', restarting: '재시작 중', removing: '삭제 중', exited: '종료됨', dead: '실패' };
  const REGISTRATION = { NOT_REGISTERED: '미등록', AWAITING_ENROLLMENT: '설치 등록 대기', PENDING: '관리자 승인 대기', ACTIVE: '등록 승인됨', REVOKED: '등록 해제됨', SSH: 'SSH 관리 서버' };
  let active = true, timer = null, loading = false, rows = [], controller = null, serverTime = null;
  const openLogs = new Map();
  const isActive = () => active && list.isConnected && document.getElementById('server-status-list') === list;

  function cleanup() {
    active = false;
    clearTimeout(timer);
    if (controller) controller.abort();
    window.removeEventListener('deploy:page-leave', cleanup);
    window.removeEventListener('pagehide', cleanup);
    document.removeEventListener('visibilitychange', onVisibility);
  }
  window.addEventListener('deploy:page-leave', cleanup);
  window.addEventListener('pagehide', cleanup);

  function el(tag, text, className) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = String(text);
    if (className) node.className = className;
    return node;
  }
  function badge(text, tone) { return el('span', text, 'status-badge ' + tone); }
  // r18: 회전 타이머의 마지막 logrotate 실행(초 단위 경과). 값이 없으면 빈 문자열.
  function lastRotationRun(ageSec, prefix) {
    if (typeof ageSec !== 'number' || !Number.isFinite(ageSec) || ageSec < 0) return '';
    const minutes = Math.floor(ageSec / 60), hours = Math.floor(ageSec / 3600), days = Math.floor(ageSec / 86400);
    const text = days >= 1 ? days + '일 전' : hours >= 1 ? hours + '시간 전' : minutes >= 1 ? minutes + '분 전' : '방금';
    // 타이머는 매일 실행한다. 이틀 넘게 실행이 없으면 서버가 오래 꺼져 있었거나 타이머가 멈춘 것이다.
    return prefix + '마지막 실행 ' + text + (ageSec > 2 * 86400 ? ' (이틀 넘게 실행 안 됨)' : '');
  }

  function when(value) {
    const match = String(value || '').match(/^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})/);
    return match ? match[1] + ' ' + match[2] : '-';
  }
  function fact(dl, label, value) { dl.append(el('dt', label), el('dd', value)); }
  function address(host) { return String(host).includes(':') ? '[' + host + ']' : String(host); }

  async function api(path) {
    controller = new AbortController();
    const response = await fetch(path, { headers: { Accept: 'application/json' }, signal: controller.signal });
    let data = null;
    try { data = await response.json(); } catch (ignored) { /* non-JSON error page */ }
    if (!response.ok || !data || data.success === false) throw new Error((data && data.message) || '서버 상태를 불러오지 못했습니다.');
    // 카드 시각과 같은 시계로 "마지막 조회"를 보인다. 서버가 한국 시각(KST)으로 바꿔 준 값이며 브라우저 시각을 섞지 않는다(r18 V06).
    serverTime = response.headers && typeof response.headers.get === 'function' ? response.headers.get('X-Deploy-Server-Time') : null;
    return data.data;
  }

  function containerTable(server, snapshot) {
    const wrap = el('div', null, 'table-scroll');
    const table = el('table', null, 'data-table');
    const head = el('thead'), headRow = el('tr');
    for (const title of ['컨테이너 / 이미지', '상태', '재시작', 'CPU / 메모리', '게시 포트', '로그']) {
      const th = el('th', title); th.scope = 'col'; headRow.append(th);
    }
    head.append(headRow);
    const body = el('tbody');
    const containers = Array.isArray(snapshot.containers) ? snapshot.containers : [];
    if (!containers.length) {
      const tr = el('tr'), td = el('td', snapshot.containerQueryFailed
        ? '컨테이너 상태 수집에 실패했습니다. 서버의 docker 상태와 에이전트 버전을 확인하세요.'
        : '수집된 배포 관리 컨테이너가 없습니다.');
      td.colSpan = 6; tr.append(td); body.append(tr);
    }
    for (const row of containers) {
      const tr = el('tr');
      const name = el('td');
      name.append(el('strong', row.name), el('br'));
      const image = el('span', String(row.imageId || '').slice(7, 19), 'mono'); image.title = String(row.imageId || '');
      name.append(image);
      const state = el('td');
      state.append(badge(CONTAINER_STATES[row.state] || row.state, row.state === 'running' ? 'completed' : row.state === 'restarting' ? 'deploying' : 'failed'));
      const restarts = el('td', row.restartCount + '회');
      const usage = el('td', (row.cpuPercent == null ? '—' : row.cpuPercent + '%') + ' / ' + (row.memory || '—'));
      const ports = el('td', null, 'mono');
      const bindings = Array.isArray(row.ports) ? row.ports : [];
      if (!bindings.length) ports.textContent = '—';
      for (const port of bindings) ports.append(el('div', address(port.hostAddress) + ':' + port.hostPort + ' → ' + port.containerPort + '/' + port.protocol));
      const log = el('td');
      // r18: journald 가 아닌 컨테이너는 중앙에 수집되지 않는다 — 재배포하면 journald 로 바뀐다.
      if (row.logDriver && row.logDriver !== 'journald' && !String(row.name).endsWith('.deploy-previous')) {
        log.append(badge('재배포 필요(' + row.logDriver + ')', 'deploying'), el('br'));
      }
      if (!String(row.name).endsWith('.deploy-previous')) {
        const button = el('button', '최근 로그', 'rbtn');
        button.type = 'button';
        button.addEventListener('click', () => loadLog(server, row, button));
        log.append(button);
      } else log.textContent = '직전 보존본';
      tr.append(name, state, restarts, usage, ports, log);
      body.append(tr);
    }
    table.append(head, body);
    wrap.append(table);
    return wrap;
  }

  async function loadLog(server, row, button) {
    const key = server.serverId + ':' + row.projectId;
    const card = button.closest('[data-server-card]');
    const output = card && card.querySelector('[data-server-log]');
    if (!output) return;
    output.hidden = false;
    output.textContent = row.name + ' 로그를 조회하고 있습니다…';
    openLogs.set(server.serverId, key);
    try {
      const collection = server.logCollection || {};
      // r18: 중앙 수집이 정상인 서버는 중앙 tail 을 읽는다(에이전트 task 를 쓰지 않는다). 아니면 예전 원격 조회.
      if (collection.state === 'OK' || collection.state === 'LAGGING') {
        const central = await fetch('/api/v1/logs/tail?serverId=' + encodeURIComponent(server.serverId) + '&projectId='
          + encodeURIComponent(row.projectId) + '&limit=100', { headers: { Accept: 'application/json' } }).then(response => response.json());
        if (!isActive() || openLogs.get(server.serverId) !== key || !output.isConnected) return;
        const tail = central && central.success !== false ? central.data : null;
        if (tail && tail.collected === true) {
          const lines = (tail.lines || []).map(line => line.message);
          output.textContent = (lines.join('\n') || '표시할 로그가 없습니다.') + '\n── 중앙 수집' + (tail.lagSec > 5 ? ' · 수집 지연 ' + tail.lagSec + '초' : '') + ' ──';
          return;
        }
      }
      const data = await fetch('/api/v1/operator/servers/' + encodeURIComponent(server.serverId) + '/container-log?projectId='
        + encodeURIComponent(row.projectId) + '&lines=100', { headers: { Accept: 'application/json' } }).then(response => response.json());
      if (!isActive() || openLogs.get(server.serverId) !== key || !output.isConnected) return;
      output.textContent = data && data.success !== false ? ((data.data && data.data.text) || '표시할 로그가 없습니다.')
        : ((data && data.message) || '프로젝트 로그를 조회할 수 없습니다.');
    } catch (ignored) {
      if (isActive() && output.isConnected) output.textContent = '프로젝트 로그를 조회할 수 없습니다.';
    }
  }

  function card(server) {
    const article = el('article', null, 'server-status-card');
    article.dataset.serverCard = String(server.serverId);
    article.append(el('h3', server.name + ' · ' + server.serverType + ' · ' + (server.environment || '-')));
    const meta = el('div', null, 'server-status-meta');
    meta.append(el('span', (server.groupName || '그룹 미지정') + ' · ' + (server.ipAddress || '-'), 'form-hint'));
    if (server.registrationState === 'SSH') meta.append(badge('SSH 관리 서버 · 상태 수집 없음', 'deploying'));
    else {
      meta.append(badge(server.connectionState === 'CONNECTED' ? '에이전트 연결됨' : '에이전트 연결 끊김', server.connectionState === 'CONNECTED' ? 'completed' : 'failed'));
      meta.append(el('span', REGISTRATION[server.registrationState] || server.registrationState, 'form-hint'));
      if (server.ready === false) meta.append(badge('준비 검사 실패', 'failed'));
      // r19 버전 짝: 에이전트가 Deploy 가 권하는 최소 버전보다 낮다. 배포는 막지 않고 갱신만 안내한다.
      if (server.agentUpdateRequired === true) meta.append(badge('에이전트 갱신 필요', 'deploying'));
    }
    article.append(meta);
    const facts = el('dl', null, 'server-status-facts');
    fact(facts, '마지막 연결', when(server.lastSeenAt));
    fact(facts, '에이전트 버전', (server.agentVersion || '-') + (server.agentUpdateRequired === true
      ? ' — 에이전트 갱신 필요(최소 ' + (server.minAgentVersion || '-') + '). 그 서버에 역할 패치(또는 새 전체 패키지)를 적용해 에이전트를 갱신하세요.' : ''));
    const snapshot = server.snapshot;
    if (server.logCollection) {
      // r18 "로그 수집": 정상 / 지연 / 에이전트 r18 필요 / 수집 대기 / 수집 꺼짐 + 재배포 필요·로컬 보존·시계 차이 경고
      const logValue = el('dd');
      logValue.append(['STORE_FULL', 'STORE_ERROR'].includes(server.logCollection.state)
        ? badge(server.logCollection.label || '저장소 가득 참', 'failed')
        : el('span', server.logCollection.label || server.logCollection.state));
      if (server.logCollection.detail) logValue.append(el('div', server.logCollection.detail));
      (server.logCollection.warnings || []).forEach(text => logValue.append(el('div', text)));
      facts.append(el('dt', '로그 수집'), logValue);
    }
    if (server.busyTask) {
      // r18 N5: 결과를 알 수 없는 작업이 남아 있으면 이 서버로 배포할 수 없다. 무엇을 해야 하는지와 그 창을 여는 버튼을 준다.
      const value = el('dd');
      value.append(badge('미확정 작업', 'failed'));
      value.append(el('div', '작업 도중 에이전트가 재시작되어 결과를 알 수 없는 작업이 있습니다. 정리될 때까지 이 서버로는 배포하지 않습니다. '
        + '1~2분 안에 에이전트가 실제 결과를 보고하면 스스로 풀리고, 풀리지 않으면 이 순서로 진행하세요: '
        + '① 에이전트 창의 [미확정 작업 확정] ② 실패한 배포 요청 상세의 [트래픽 복구] ③ 새 배포 요청.'));
      const failed = server.busyTask.request;
      if (failed && Number.isInteger(failed.id)) {
        const link = el('a', '실패한 요청 ' + (failed.reqNo || failed.id) + ' 열기', 'btn btn-ghost sm');
        link.href = '/deploy/request-detail?id=' + encodeURIComponent(failed.id);
        value.append(link, ' ');
      }
      if (server.busyTask.settleAllowed !== true && server.busyTask.settleBlockedReason) value.append(el('div', server.busyTask.settleBlockedReason, 'form-hint'));
      if (window.DeployAgent && typeof window.DeployAgent.open === 'function') {
        const open = el('button', '에이전트 창 열기', 'btn btn-ghost sm');
        open.type = 'button';
        open.dataset.agentServer = String(server.serverId);
        open.dataset.agentName = server.name || '';
        open.dataset.agentAdmin = list.dataset.agentAdmin === 'true' ? 'true' : 'false';
        open.dataset.agentTestAllowed = 'true';
        open.addEventListener('click', () => window.DeployAgent.open(open));
        value.append(open);
      }
      facts.append(el('dt', '배포 가능 여부'), value);
    }
    fact(facts, '상태 수집 시각', snapshot ? when(server.observedAt) + (server.stale ? ' (이전 상태)' : '') : '아직 수집된 실행 상태가 없습니다.');
    if (snapshot) {
      fact(facts, 'Docker', snapshot.dockerAvailable ? '응답함' : '응답 없음 또는 미설치');
      if (snapshot.nginxActive !== null && snapshot.nginxActive !== undefined) {
        fact(facts, 'OS Nginx', (snapshot.nginxActive ? '실행 중' : '중지 또는 확인 불가') + ' · ' + (snapshot.nginxConfigOk ? '설정 검증 통과' : '설정 확인 필요'));
      }
      if (snapshot.webGuardOk !== null && snapshot.webGuardOk !== undefined) {
        fact(facts, 'WEB 컨테이너 외부 노출 차단', snapshot.webGuardOk ? '적용됨' : '빠짐 — 방화벽 재적재 후 규칙이 지워졌을 수 있습니다. 서버에서 deploy-web-docker-guard.sh apply 를 실행하세요');
      }
      if (snapshot.selinux && snapshot.selinux.mode) {
        const mode = snapshot.selinux.mode;
        fact(facts, 'SELinux (Nginx 프록시)', mode === 'Absent' || mode === 'Disabled' ? (mode === 'Absent' ? '도구 없음 · 확인 불필요' : '사용 안 함 · 확인 불필요')
          : mode + ' · ' + (snapshot.selinux.proxyAllowed === true ? 'httpd_can_network_connect 켜짐'
            : snapshot.selinux.proxyAllowed === false ? 'httpd_can_network_connect 꺼짐 — 컨테이너 프록시가 502 가 됩니다. setsebool -P httpd_can_network_connect 1'
              : 'httpd_can_network_connect 확인 필요'));
      }
      if (snapshot.nginxLogRotationOk === false) {
        fact(facts, 'Nginx 로그 회전', '동작하지 않음 — logrotate 가 없거나 회전 타이머(deploy-nginx-logrotate.timer)가 꺼져 있거나 마지막 실행이 실패해 /var/log/nginx 로그가 계속 커집니다. logrotate 를 설치하고 설치기를 다시 실행해 주세요(타이머 확인: systemctl status deploy-nginx-logrotate.timer).'
          + lastRotationRun(snapshot.nginxLogRotationLastRunAgeSec, ' · '));
      } else if (snapshot.nginxLogRotationOk === true) {
        // 값이 없으면(예전 에이전트이거나 설치 뒤 첫 실행 전) 마지막 실행은 적지 않는다.
        fact(facts, 'Nginx 로그 회전', '매일 회전 · 7일 보존' + lastRotationRun(snapshot.nginxLogRotationLastRunAgeSec, ' · '));
      }
      const disks = Array.isArray(snapshot.disks) ? snapshot.disks : null;
      // 마운트별로 한 줄씩(긴 한 줄이 좁은 화면에서 단어 중간에 끊기지 않게, r17 U03).
      const diskValue = el('dd');
      if (!disks) diskValue.textContent = '수집 안 함(이전 에이전트)';
      else if (!disks.length) diskValue.textContent = '-';
      else disks.forEach(disk => diskValue.append(el('div', disk.mount + ' ' + disk.usedPercent + '% 사용 (남은 ' + Math.round(disk.availableMiB / 1024) + 'GiB)')));
      facts.append(el('dt', '디스크'), diskValue);
      const listeners = Array.isArray(snapshot.listeners) ? snapshot.listeners : null;
      fact(facts, '대기 중인 TCP 포트', listeners ? (listeners.map(row => address(row.address) + ':' + row.port).join(', ') || '-') : '수집 안 함');
      if (snapshot.containerQueryFailed) fact(facts, '참고', '컨테이너 상태 수집 실패 — docker inspect 가 실패했습니다.');
      else if (snapshot.truncated) fact(facts, '참고', '컨테이너가 많아 일부만 표시합니다.');
    }
    article.append(facts);
    if (snapshot) article.append(containerTable(server, snapshot));
    const log = el('pre', null, 'agent-result server-status-log');
    log.dataset.serverLog = '';
    log.hidden = true;
    log.setAttribute('aria-live', 'polite');
    article.append(log);
    return article;
  }

  function render() {
    const visible = rows.filter(row => (!environment.value || row.environment === environment.value) && (!role.value || row.serverType === role.value));
    // Keep an open log while the board refreshes.
    const preserved = new Map();
    list.querySelectorAll('[data-server-card]').forEach(node => {
      const log = node.querySelector('[data-server-log]');
      if (log && !log.hidden) preserved.set(node.dataset.serverCard, log.textContent);
    });
    const cards = visible.map(card);
    cards.forEach(node => {
      const text = preserved.get(node.dataset.serverCard);
      if (text != null) { const log = node.querySelector('[data-server-log]'); log.hidden = false; log.textContent = text; }
    });
    list.replaceChildren(...cards);
    if (!visible.length) list.append(el('p', rows.length ? '조건에 맞는 서버가 없습니다.' : '등록된 WEB·WAS 서버가 없습니다.', 'form-hint'));
  }

  async function refresh() {
    if (!isActive() || loading) return;
    loading = true;
    try {
      const data = await api('/api/v1/server-status');
      if (!isActive()) return;
      rows = Array.isArray(data) ? data : [];
      render();
      message.textContent = '마지막 조회 ' + (serverTime ? when(serverTime) : '-') + ' · 서버 ' + rows.length + '대 · 시각은 모두 한국 시각(KST)';
    } catch (error) {
      if (isActive() && error.name !== 'AbortError') message.textContent = error.message;
    } finally {
      loading = false;
      schedule();
    }
  }
  function schedule() {
    clearTimeout(timer);
    if (isActive() && auto.checked && !document.hidden) timer = setTimeout(refresh, POLL_MS);
  }
  function onVisibility() { if (!document.hidden) refresh(); else clearTimeout(timer); }
  document.addEventListener('visibilitychange', onVisibility);
  environment.addEventListener('change', render);
  role.addEventListener('change', render);
  auto.addEventListener('change', schedule);
  refreshButton.addEventListener('click', refresh);
  refresh();
})();
