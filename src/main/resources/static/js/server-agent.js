(function () {
  'use strict';
  let active = null;
  const labels = { NOT_REGISTERED: '미등록', AWAITING_ENROLLMENT: '설치 등록 대기', PENDING: '관리자 승인 대기', ACTIVE: '등록 승인됨', REVOKED: '등록 해제됨' };
  const taskLabels = {QUEUED:'전달 대기',CLAIMED:'수신됨',RUNNING:'실행 중',SUCCEEDED:'완료',FAILED:'실패',UNKNOWN:'결과 확인 필요',CANCELLED:'취소',RESOLVED_UNKNOWN:'관리자 확인 종료',NOT_DELIVERED:'전달하지 못함(에이전트가 받아 가지 않음)'};
  const containerStates = { created: '생성됨', running: '실행 중', paused: '일시 정지', restarting: '재시작 중', removing: '삭제 중', exited: '종료됨', dead: '실패' };
  function readinessText(value) {
    if (!value || typeof value !== 'object') return '연결·준비 검사를 실행해 주세요.';
    const checks=value.checks || {};
    const parts=[value.ready === true ? '배포 준비됨' : '준비 확인 필요'];
    if(checks.docker) parts.push(checks.docker.ready
      ? `Docker ${checks.docker.version || '정상'}`
      : value.role === 'WEB' ? 'Docker 미준비 (nginx 기반 WEB 배포에는 불필요)' : 'Docker 확인 필요');
    if(checks.nginx) parts.push(`nginx ${checks.nginx.ready ? '실행·설정 정상' : '실행 또는 설정 확인 필요'}`);
    if(checks.helpers) parts.push(checks.helpers.ready ? '필수 제어 기능 정상' : '제어 기능 설치 확인 필요');
    return parts.join(' · ');
  }
  const esc = value => String(value == null ? '' : value).replace(/[&<>"']/g, c => ({'&':'&amp;', '<':'&lt;', '>':'&gt;', '"':'&quot;', "'":'&#39;'}[c]));
  async function api(path, method = 'GET', value) {
    const headers = { 'Content-Type': 'application/json' };
    const csrf = document.querySelector('meta[name="_csrf"]');
    const csrfHeader = document.querySelector('meta[name="_csrf_header"]');
    if (csrf && csrfHeader) headers[csrfHeader.content] = csrf.content;
    const response = await fetch(path, { method, headers, body: value === undefined ? undefined : JSON.stringify(value) });
    const body = await response.json();
    if (!response.ok || body.success === false) throw new Error(body.message || '에이전트 요청을 처리하지 못했습니다.');
    return body.data;
  }
  function endpoint(state, suffix = '') { return `/api/v1/servers/${state.id}/agent${suffix}`; }
  function toggleFields(prefix) {
    const mode = document.getElementById(`${prefix}-control`);
    if (!mode) return;
    mode.value = 'AGENT';
  }
  function close() {
    if (!active) return;
    const state = active; active = null;
    clearInterval(state.runtimeTimer);
    state.host.remove();
    if (state.opener && state.opener.isConnected) state.opener.focus();
  }
  // 서버 시각(ISO, 마이크로초 포함)을 화면용 "2026-11-11 18:38:22"(한국 시각)로 바꾼다. 공통 규칙은 app.js 의 DeployTime.
  function when(value) {
    if (!value) return '-';
    if (typeof window !== 'undefined' && window.DeployTime) return window.DeployTime.kst(value);
    const match = String(value).match(/^(\d{4}-\d{2}-\d{2})T(\d{2}:\d{2}:\d{2})/);
    return match ? `${match[1]} ${match[2]}` : String(value);
  }

  function runtimeCell(row, ...lines) {
    const cell = document.createElement('td');
    lines.forEach((line, index) => { if (index) cell.append(document.createElement('br')); cell.append(line); });
    return cell;
  }
  function runtimeText(text, className) {
    const node = document.createElement('span');
    node.textContent = String(text);
    if (className) node.className = className;
    return node;
  }
  // DOM only: every agent-reported value goes through textContent.
  function runtimeRow(row) {
    const tr = document.createElement('tr');
    const name = document.createElement('strong'); name.textContent = row.name;
    const image = runtimeText(row.imageId.slice(7, 19), 'mono'); image.title = row.imageId;
    const ports = document.createElement('td'); ports.className = 'mono';
    if (!row.ports.length) ports.textContent = '—';
    row.ports.forEach(port => {
      const address = port.hostAddress.includes(':') ? `[${port.hostAddress}]` : port.hostAddress;
      const line = document.createElement('div'); line.textContent = `${address}:${port.hostPort} → ${port.containerPort}/${port.protocol}`;
      ports.append(line);
    });
    const log = document.createElement('td');
    if (!row.name.endsWith('.deploy-previous')) {
      const button = document.createElement('button');
      button.type = 'button'; button.className = 'rbtn'; button.dataset.runtimeLog = String(row.projectId); button.textContent = '프로젝트 로그';
      log.append(button);
    }
    tr.append(runtimeCell(row, name, image),
      runtimeCell(row, runtimeText(containerStates[row.state] || row.state), runtimeText(`재시작 ${row.restartCount}회`, 'form-hint')),
      runtimeCell(row, runtimeText(row.cpuPercent == null ? '—' : row.cpuPercent + '%'), runtimeText(row.memory || '—')),
      ports, log);
    return tr;
  }
  async function refreshRuntime(state, panel) {
    if (active !== state || !panel.open || document.hidden || state.runtimeLoading) return;
    if (!state.opener.isConnected) { close(); return; }
    state.runtimeLoading = true;
    const status = panel.querySelector('[data-runtime-status]');
    const rows = panel.querySelector('[data-runtime-rows]');
    try {
      const data = await api(endpoint(state, '/runtime'));
      if (active !== state || !panel.open) return;
      const snapshot = data?.snapshot;
      if (!snapshot) {
        status.textContent = '아직 수집된 실행 상태가 없습니다.';
        rows.textContent = '';
        state.runtimeObservedAt = null;
        return;
      }
      const details = [`수집 ${when(data.observedAt)}`, snapshot.dockerAvailable ? 'Docker 연결됨' : 'Docker 연결 불가'];
      if (data.stale) details.push('이전 상태');
      if (snapshot.nginxActive !== null) details.push(snapshot.nginxActive ? 'Nginx 실행 중' : 'Nginx 중지 또는 확인 불가');
      if (snapshot.nginxConfigOk !== null) details.push(snapshot.nginxConfigOk ? '설정 검증 통과' : '설정 확인 필요');
      if (snapshot.containerQueryFailed) details.push('컨테이너 상태 수집 실패');
      else if (snapshot.truncated) details.push('일부 컨테이너 생략');
      if (snapshot.selinux && snapshot.selinux.proxyAllowed === false) details.push('SELinux httpd_can_network_connect 꺼짐');
      const description = details.join(' · ');
      if (status.textContent !== description) status.textContent = description;
      if (state.runtimeObservedAt !== data.observedAt) {
        state.runtimeObservedAt = data.observedAt;
        const focus = rows.contains(document.activeElement) ? document.activeElement.dataset.runtimeLog : null;
        if (snapshot.containers.length) rows.replaceChildren(...snapshot.containers.map(runtimeRow));
        else { const empty = document.createElement('tr'), cell = document.createElement('td'); cell.colSpan = 5; cell.textContent = snapshot.containerQueryFailed ? '컨테이너 상태 수집에 실패했습니다. 서버의 docker 상태를 확인하세요.' : '수집된 관리 컨테이너가 없습니다.'; empty.append(cell); rows.replaceChildren(empty); }
        if (focus) Array.from(rows.querySelectorAll('[data-runtime-log]')).find(button => button.dataset.runtimeLog === focus)?.focus({preventScroll:true});
      }
    } catch (_) {
      if (active === state && panel.open) status.textContent = '실행 상태를 조회할 수 없습니다.';
    } finally { state.runtimeLoading = false; }
  }

  function bindRuntime(state, panel) {
    panel.addEventListener('toggle', () => {
      clearInterval(state.runtimeTimer);
      if (!panel.open || active !== state) return;
      refreshRuntime(state, panel);
      state.runtimeTimer = setInterval(() => refreshRuntime(state, panel), 5000);
    });
    panel.addEventListener('click', async event => {
      const button = event.target.closest('[data-runtime-log]');
      if (!button) return;
      const load = state.runtimeLogLoad = (state.runtimeLogLoad || 0) + 1;
      const log = panel.querySelector('[data-runtime-log-output]');
      log.hidden = false;
      log.textContent = '로그를 조회하고 있습니다…';
      try {
        // r18: 중앙 수집 tail 을 먼저, 수집되지 않으면(r17 에이전트 등) 예전 원격 조회로 대체한다(log-tail.js).
        const data = window.DeployLogTail
          ? await window.DeployLogTail.poll(state.id, button.dataset.runtimeLog, 100)
          : await api(`/api/v1/operator/servers/${state.id}/container-log?projectId=${encodeURIComponent(button.dataset.runtimeLog)}&lines=100`);
        const note = window.DeployLogTail ? window.DeployLogTail.badge(data) : '';
        if (active === state && load === state.runtimeLogLoad) log.textContent = (data?.text || '표시할 로그가 없습니다.') + (note ? `\n── ${note} ──` : '');
      } catch (_) {
        if (active === state && load === state.runtimeLogLoad) log.textContent = '프로젝트 로그를 조회할 수 없습니다.';
      }
    });
  }

  async function refresh(state) {
    const sequence = state.refreshSequence = (state.refreshSequence || 0) + 1;
    const data = await api(endpoint(state));
    if (active !== state || sequence !== state.refreshSequence) return;
    state.data = data;
    const busy = data.busyTask;
    const connected = ['PENDING','ACTIVE'].includes(data.registrationState) && data.connected;
    const preparation = busy ? (busy.state === 'UNKNOWN' ? '미확정 작업 있음 · 정리될 때까지 이 서버로 배포하지 않습니다(아래 "미확정 작업 확정" 참고).' : '작업 진행 중 · 완료 후 다시 검사해 주세요.')
      : data.registrationState !== 'ACTIVE' ? '등록 승인이 필요합니다.'
      : !connected ? '에이전트 연결을 확인해 주세요.' : readinessText(data.readiness);
    const field = state.host.querySelector('[data-agent-information]');
    const items = [
      ['등록', labels[data.registrationState] || data.registrationState || '미등록'],
      ['연결', connected ? '연결됨' : '연결 대기 또는 끊김'],
      ['마지막 응답(KST)', when(data.lastSeenAt)], ['호스트', data.hostname || '-'],
      ['유형 / 버전', `${data.role || '-'} / ${data.version || '-'}`], ['서버 식별', data.machineId || '-'],
      ['준비 상태', preparation]
    ];
    field.innerHTML = items.map(([name, value]) => `<dt>${esc(name)}</dt><dd>${esc(value)}</dd>`).join('');
    state.host.querySelector('[data-agent-task]').textContent = busy ? `작업 ${busy.id} · ${taskLabels[busy.state] || busy.state}` : '진행 중인 작업 없음';
    state.host.querySelector('[data-agent-history]').innerHTML = (data.recentTasks || []).map(task => `<tr><td class="mono">${esc(task.id)}<br>${esc(task.kind)}</td><td>${esc(taskLabels[task.state] || task.state)}</td><td>${esc(when(task.finishedAt))}</td><td>${esc(task.state === 'NOT_DELIVERED' ? '시작되지 않음' : task.exitCode == null ? '-' : task.exitCode)}</td></tr>`).join('') || '<tr><td colspan="4">아직 작업 기록이 없습니다.</td></tr>';
    state.host.querySelector('[data-agent-approve]').hidden = !state.admin || data.registrationState !== 'PENDING';
    state.host.querySelector('[data-agent-revoke]').hidden = !state.admin || !['ACTIVE','PENDING'].includes(data.registrationState);
    state.host.querySelector('[data-agent-resolve]').hidden = !state.admin || data.registrationState !== 'REVOKED' || !busy || !['UNKNOWN','UNCERTAIN'].includes(busy.state);
    state.host.querySelector('[data-agent-resume-query]').hidden = !state.admin || !busy || busy.readOnlyQueryRecoverable !== true;
    // r18 N5: 등록을 유지한 채 미확정 작업을 확정한다. 조건이 안 맞으면 버튼 대신 이유를 보여 준다.
    const settle = state.host.querySelector('[data-agent-settle]');
    const unknown = !!busy && ['UNKNOWN','UNCERTAIN'].includes(busy.state) && data.registrationState === 'ACTIVE' && busy.readOnlyQueryRecoverable !== true;
    settle.hidden = !unknown;
    // 실패한 요청으로 가는 링크(확정 뒤 그 요청에서 트래픽 복구를 해야 한다, r18 N6).
    const requestLink = settle.querySelector('[data-agent-settle-request]');
    const failed = unknown && busy.request && Number.isInteger(busy.request.id) ? busy.request : null;
    requestLink.hidden = !failed;
    if (failed) { requestLink.href = '/deploy/request-detail?id=' + encodeURIComponent(failed.id); requestLink.textContent = '실패한 요청 ' + (failed.reqNo || failed.id) + ' 열기'; }
    if (unknown) {
      const blocked = settle.querySelector('[data-agent-settle-blocked]');
      const allowed = state.admin && busy.settleAllowed === true;
      blocked.hidden = allowed;
      blocked.textContent = allowed ? '' : !state.admin ? '확정은 최고 관리자만 할 수 있습니다. 최고 관리자에게 이 화면을 알려 주세요.'
        : (busy.settleBlockedReason || '지금은 확정할 수 없습니다. 잠시 뒤 [상태 새로고침]을 눌러 주세요.');
      settle.querySelector('[data-agent-settle-form]').hidden = !allowed;
    }
    const codeButton = state.host.querySelector('[data-agent-code]');
    codeButton.disabled = data.registrationState === 'ACTIVE' || !!busy;
    // 등록이 승인된 서버에서는 새 코드를 발급할 수 없다. 흐린 버튼만 보이면 고장처럼 보이므로 이유를 적는다(r18 W4).
    const codeNote = state.host.querySelector('[data-agent-code-note]');
    if (codeNote) {
      codeNote.hidden = data.registrationState !== 'ACTIVE';
      codeNote.textContent = data.registrationState === 'ACTIVE'
        ? '이미 등록이 승인된 서버라 새 등록 코드는 발급하지 않습니다. 다시 등록하려면 먼저 [등록 해제]를 눌러 주세요.' : '';
    }
    codeButton.title = data.registrationState === 'ACTIVE' ? '등록 승인된 서버에서는 발급할 수 없습니다. 먼저 등록을 해제하세요.' : '';
  }
  async function action(state, button, callback) {
    if (state.running) return;
    state.running = true;
    button.disabled = true;
    const result = state.host.querySelector('[data-agent-result]');
    result.textContent = '처리 중입니다…';
    try { await callback(result); }
    catch (error) { if (active === state) result.textContent = error.message; }
    finally { state.running = false; if (button.isConnected) button.disabled = false; }
  }
  function open(button) {
    close();
    const id = Number(button.dataset.agentServer);
    if (!Number.isSafeInteger(id) || id < 1) return;
    const host = document.createElement('div'); host.className = 'modal-overlay';
    host.innerHTML = `<div class="modal agent-modal" role="dialog" aria-modal="true" aria-labelledby="agent-dialog-title">
      <div class="modal-header"><h3 id="agent-dialog-title" class="modal-title">에이전트 · ${esc(button.dataset.agentName || id)}</h3><button type="button" class="modal-close" data-agent-close aria-label="닫기">×</button></div>
      <div class="modal-body"><p class="form-hint">서버의 에이전트가 Deploy에 연결해 승인된 작업을 수행합니다. 서버 로그인 비밀번호를 입력하지 않습니다.</p>
        <dl class="agent-information" data-agent-information><dt>상태</dt><dd>확인 중…</dd></dl>
        <p data-agent-task class="form-hint"></p><details><summary>최근 에이전트 작업</summary><div class="table-scroll"><table class="data-table"><thead><tr><th>작업</th><th>상태</th><th>완료</th><th>종료 코드</th></tr></thead><tbody data-agent-history></tbody></table></div></details>
        <details data-agent-runtime hidden><summary>서버 실행 상태</summary>
          <p class="form-hint" data-runtime-status role="status">실행 상태 확인 중…</p>
          <div class="table-scroll"><table class="data-table"><thead><tr><th scope="col">컨테이너 / 이미지</th><th scope="col">상태</th><th scope="col">CPU / 메모리</th><th scope="col">게시 포트</th><th scope="col">로그</th></tr></thead><tbody data-runtime-rows></tbody></table></div>
          <pre class="agent-result" data-runtime-log-output hidden aria-live="polite"></pre>
        </details>
        <div class="agent-actions"><button type="button" class="btn btn-ghost sm" data-agent-refresh>상태 새로고침</button><button type="button" class="btn btn-primary sm" data-agent-test>연결·준비 검사</button></div>
        <section data-agent-admin-section><h4>설치·등록</h4><p class="form-hint">등록 코드를 대상 서버의 root 전용 파일(권한 600)에 보관하고, 설치 응답파일의 DEPLOY_AGENT_ENROLLMENT_CODE_FILE에 그 파일 경로를 입력하세요. 설치 후 호스트와 유형을 확인하고 등록을 승인합니다. 코드는 한 번만 표시됩니다.</p>
          <div class="agent-actions"><button type="button" class="btn btn-ghost sm" data-agent-code>등록 코드 발급</button><button type="button" class="btn btn-primary sm" data-agent-approve hidden>등록 승인</button><button type="button" class="btn btn-ghost sm" data-agent-revoke hidden>등록 해제</button></div>
          <p class="form-hint" data-agent-code-note hidden></p>
          <div class="agent-enrollment-result" data-agent-code-result hidden><label class="form-label" for="agent-registration-code">일회성 등록 코드</label><textarea id="agent-registration-code" class="form-input mono" rows="3" readonly autocomplete="off" spellcheck="false" aria-label="일회성 등록 코드"></textarea><button type="button" class="btn btn-ghost sm" data-agent-code-copy>등록 코드 복사</button><p class="form-hint" data-agent-expiry></p></div>
          <div data-agent-resume-query hidden><label class="form-label" for="agent-query-reason">읽기 전용 조회 재개 사유</label><input id="agent-query-reason" class="form-input" maxlength="500"><label class="agent-confirm"><input type="checkbox" data-agent-query-ack>미확정 상태 조회만 종료하며 백업·복원 작업을 성공 처리하거나 재실행하지 않음을 확인했습니다.</label><button type="button" class="btn btn-primary sm" data-agent-query-button>읽기 전용 조회 재개</button><p class="form-hint">고정 Nexus 결과 파일의 읽기·존재 검사에만 사용할 수 있습니다. 이후 백업·복원 화면에서 상태를 새로 조회하세요.</p></div>
          <div class="agent-settle" data-agent-settle hidden>
            <h4>미확정 작업 확정</h4>
            <p class="agent-settle-lead">작업 도중 에이전트나 서버가 재시작되어 결과를 알 수 없는 작업이 있습니다. 이 작업이 정리될 때까지 이 서버로는 배포하지 않습니다.</p>
            <ol class="agent-steps">
              <li>먼저 1~2분 기다립니다. 에이전트가 다시 연결되면 실제 결과를 스스로 보고하고 이 표시는 사라집니다.</li>
              <li>사라지지 않으면 서버의 컨테이너가 어떤 버전으로 서비스 중인지 확인합니다(서버 상태 보드, 서비스 현황).</li>
              <li>아래에 확인한 내용을 사유로 적고 [미확정 작업 확정]을 누릅니다. 등록 해제나 재등록은 필요 없습니다.</li>
              <li>확정한 뒤, 실패한 배포 요청 상세에서 [트래픽 복구]를 실행합니다. WAS 배포가 nginx 에서 트래픽을 빼 둔 채 끊겼을 수 있습니다. <a data-agent-settle-request hidden></a></li>
              <li>트래픽 복구가 끝난 다음에 새 배포 요청을 만듭니다. 순서를 바꿔 새 배포를 먼저 하면 "미복귀 롤링"으로 거절됩니다. 실패한 요청은 실패로 남습니다.</li>
            </ol>
            <p class="form-hint" data-agent-settle-blocked hidden></p>
            <div data-agent-settle-form>
              <label class="form-label" for="agent-settle-reason">확정 사유</label><input id="agent-settle-reason" class="form-input" maxlength="500" placeholder="예: 직전 버전이 서비스 중임을 확인">
              <label class="agent-confirm"><input type="checkbox" data-agent-settle-ack>서버의 실제 상태를 확인했고, 이 작업을 성공으로 처리하지 않는다는 것을 이해했습니다.</label>
              <button type="button" class="btn btn-primary sm" data-agent-settle-button>미확정 작업 확정</button>
            </div>
            <p class="form-hint">에이전트 신원이 의심스러우면(다른 서버가 응답한다고 보이면) 확정하지 말고 [등록 해제] 뒤 다시 등록하세요.</p>
          </div>
          <p class="agent-settled" data-agent-settled role="status" hidden></p>
          <div data-agent-resolve hidden><label class="form-label" for="agent-resolve-reason">결과 불명 작업 종료 사유</label><input id="agent-resolve-reason" class="form-input" maxlength="500"><label class="agent-confirm"><input type="checkbox" data-agent-stopped>해당 서버에서 이전 작업과 프로세스가 중지된 것을 직접 확인했습니다.</label><button type="button" class="btn btn-ghost sm" data-agent-resolve-button>결과 불명 작업 종료</button><p class="form-hint">작업 성공으로 처리하지 않습니다. 서버 상태를 확인하고 새 등록·배포를 진행하세요.</p></div>
        </section><p class="agent-result" data-agent-result role="status" aria-live="polite"></p><details data-agent-diagnostic-panel hidden><summary>상세 진단 결과</summary><pre class="agent-result" data-agent-diagnostic></pre></details>
      </div><div class="modal-footer"><button type="button" class="btn btn-ghost" data-agent-close>닫기</button></div></div>`;
    document.body.append(host);
    const state = { id, host, opener: button, admin: button.dataset.agentAdmin === 'true', running: false };
    active = state;
    if (button.dataset.agentRuntimeAllowed === 'true') {
      const panel = host.querySelector('[data-agent-runtime]');
      panel.hidden = false;
      bindRuntime(state, panel);
    }
    host.querySelector('[data-agent-admin-section]').hidden = !state.admin;
    host.querySelector('[data-agent-test]').hidden = button.dataset.agentTestAllowed === 'false';
    host.querySelectorAll('[data-agent-close]').forEach(item => item.onclick = close);
    host.addEventListener('keydown', event => {
      if (event.key === 'Escape') close();
      if (event.key !== 'Tab') return;
      const controls = Array.from(host.querySelectorAll('button,input,textarea,summary')).filter(item => !item.disabled && item.getClientRects().length);
      if (!controls.length) return;
      if (event.shiftKey && document.activeElement === controls[0]) { event.preventDefault(); controls[controls.length - 1].focus(); }
      else if (!event.shiftKey && document.activeElement === controls[controls.length - 1]) { event.preventDefault(); controls[0].focus(); }
    });
    const bind = (selector, callback) => { const item = host.querySelector(selector); item.onclick = () => action(state, item, callback); };
    bind('[data-agent-refresh]', async output => { await refresh(state); if (active === state) output.textContent = '상태를 갱신했습니다.'; });
    bind('[data-agent-test]', async output => {
      const data = await api(`/api/v1/servers/${id}/check`, 'POST');
      if (active !== state) return;
      output.textContent = data.message || (data.ready ? '배포 준비 검사를 통과했습니다.' : '준비 검사를 통과하지 못했습니다.');
      if (data.checks) { host.querySelector('[data-agent-diagnostic-panel]').hidden=false; host.querySelector('[data-agent-diagnostic]').textContent=typeof data.checks === 'string' ? data.checks : JSON.stringify(data.checks, null, 2); }
      await refresh(state);
    });
    bind('[data-agent-code-copy]', async output => {
      const field = host.querySelector('#agent-registration-code');
      field.focus(); field.select();
      try {
        if (navigator.clipboard && window.isSecureContext) await navigator.clipboard.writeText(field.value);
        else if (!document.execCommand('copy')) throw new Error('copy unavailable');
        output.textContent = '등록 코드를 복사했습니다.';
      } catch (_) { output.textContent = '코드를 선택했습니다. Ctrl+C로 복사하세요.'; }
    });
    bind('[data-agent-code]', async output => {
      const data = await api(endpoint(state, '/enrollment-code'), 'POST', {});
      if (active !== state) return;
      host.querySelector('[data-agent-code-result]').hidden = false;
      host.querySelector('#agent-registration-code').value = data.enrollmentCode;
      host.querySelector('[data-agent-expiry]').textContent = `만료: ${when(data.expiresAt)} · 서버 ID: ${id}`;
      output.textContent = '코드를 발급했습니다. 대상 서버 설치에 사용하세요.'; await refresh(state);
      if (active === state) { const field = host.querySelector('#agent-registration-code'); field.scrollIntoView({block:'center'}); field.focus({preventScroll:true}); field.select(); }
    });
    bind('[data-agent-approve]', async output => {
      if (!state.data || !state.data.agentBindingId || !state.data.machineId) throw new Error('등록 정보를 새로 확인해 주세요.');
      await api(endpoint(state, '/approve'), 'POST', {agentBindingId:state.data.agentBindingId,machineId:state.data.machineId,role:state.data.role});
      if (active === state) { output.textContent = '등록을 승인했습니다. 연결·준비 검사를 진행하세요.'; await refresh(state); }
    });
    bind('[data-agent-revoke]', async output => {
      // 브라우저 기본 확인창 대신 공통 확인 모달. 모달을 쓸 수 없으면 해제하지 않는다.
      const agreed = await new Promise(resolve => {
        if (typeof openConfirm !== 'function') { resolve(false); return; }
        openConfirm('에이전트 등록 해제', '이 서버의 에이전트 등록을 해제할까요? 실행 중인 작업을 중지시키는 동작은 아닙니다.',
          () => resolve(true), () => resolve(false), () => resolve(false));
      });
      if (!agreed || active !== state) return;
      await api(endpoint(state, '/revoke'), 'POST', {}); if (active === state) { output.textContent = '등록을 해제했습니다.'; await refresh(state); }
    });
    bind('[data-agent-query-button]', async output => {
      const reason = host.querySelector('#agent-query-reason').value.trim();
      if (!reason || !host.querySelector('[data-agent-query-ack]').checked) throw new Error('조회 재개 사유와 읽기 전용 작업 확인이 필요합니다.');
      if (!state.data?.busyTask?.readOnlyQueryRecoverable) throw new Error('작업 상태를 새로 확인해 주세요.');
      await api(endpoint(state, `/tasks/${state.data.busyTask.id}/resume-query`), 'POST', {reason, acknowledged: true});
      if (active === state) { await refresh(state); output.textContent = '미확정 조회를 종료했습니다. 백업·복원 화면에서 상태를 새로 조회하세요. 원래 작업을 성공 처리하거나 재실행하지 않았습니다.'; }
    });
    bind('[data-agent-resolve-button]', async output => {
      const reason = host.querySelector('#agent-resolve-reason').value.trim();
      if (!reason || !host.querySelector('[data-agent-stopped]').checked) throw new Error('이전 작업 중지 확인과 종료 사유를 입력해 주세요.');
      await api(endpoint(state, `/tasks/${state.data.busyTask.id}/resolve`), 'POST', {reason, executionStopped: true});
      if (active === state) { output.textContent = '결과 불명 작업을 종료했습니다. 실제 서비스 상태를 확인하세요.'; await refresh(state); }
    });
    bind('[data-agent-settle-button]', async output => {
      const reason = host.querySelector('#agent-settle-reason').value.trim();
      if (!reason) throw new Error('확정 사유를 입력해 주세요.');
      if (!host.querySelector('[data-agent-settle-ack]').checked) throw new Error('서버 상태를 확인했다는 표시가 필요합니다.');
      if (!state.data?.busyTask?.settleAllowed) throw new Error('작업 상태를 새로 확인해 주세요.');
      const failed = state.data.busyTask.request || null;
      await api(endpoint(state, `/tasks/${state.data.busyTask.id}/settle`), 'POST', {reason, acknowledged: true});
      if (active === state) {
        await refresh(state);
        output.textContent = '미확정 작업을 확정했습니다. 다음 순서로 진행하세요: ① 실패한 배포 요청 상세에서 [트래픽 복구] ② 그다음 새 배포 요청. 실패한 요청은 실패로 남습니다.';
        const next = host.querySelector('[data-agent-settled]');
        if (next) {
          next.replaceChildren();
          next.hidden = false;
          next.append('다음 할 일: 실패한 배포 요청에서 [트래픽 복구]를 먼저 실행한 뒤 새 배포 요청을 만듭니다. ');
          if (failed && Number.isInteger(failed.id)) {
            const link = document.createElement('a');
            link.className = 'btn btn-ghost sm';
            link.href = '/deploy/request-detail?id=' + encodeURIComponent(failed.id);
            link.textContent = '실패한 요청 ' + (failed.reqNo || failed.id) + ' 열기';
            next.append(link);
          }
        }
      }
    });
    refresh(state).catch(error => { if (active === state) host.querySelector('[data-agent-result]').textContent = error.message; });
    host.querySelector('[data-agent-close]').focus();
  }
  window.DeployAgent = { open, close, toggleFields };
})();
