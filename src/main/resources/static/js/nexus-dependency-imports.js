/* 의존성 패키지(Maven·Gradle) 승인 반입. 외부 PC 도구가 만든 폴더(manifest.json + repository/)를 받아
 * 기존 청크 전송으로 item 별 수신 → 서버 재검증·원격 사전검사 → 승인 요청 → 다른 승인자 승인 → 게시 결과·선택 재시도.
 * 비동기 응답은 같은 화면·프로젝트 세대에만 적용한다. 서버가 상태·권한·해시의 정본이다. */
(() => {
  'use strict';
  const root = document.getElementById('nxdimport');
  const projectSelect = document.getElementById('nxd-project');
  if (!root || !projectSelect) return;
  const element = id => root.querySelector('#nxi-' + id);
  const CHUNK = 8 * 1024 * 1024;
  const STATUS = {RECEIVING:'파일 수신 중', ANALYZING:'서버 재검증·원격 사전검사 중', BLOCKED:'승인 불가(보완 필요)',
    READY_FOR_APPROVAL:'분석 완료 · 승인 요청 전', PENDING_APPROVAL:'승인 대기', APPROVED:'승인됨 · 게시 대기', PUBLISHING:'Nexus 게시 중',
    COMPLETED:'Nexus 등록 완료', PARTIAL:'부분 완료', FAILED:'실패', VERIFY_REQUIRED:'결과 미확정 · 결과 확인 필요',
    REJECTED:'반려됨', CANCELLED:'취소됨', CLOSED_UNRESOLVED:'미해결 종료(관리자)'};
  const ITEM = {PENDING:'수신 전', RECEIVED:'수신 확인', QUEUED:'게시 대기', PUBLISHING:'게시 중', COMPLETED:'등록 완료',
    SKIPPED:'동일 내용 · 건너뜀', VERIFY_REQUIRED:'결과 미확정', FAILED:'실패(재시도 가능)', CONFLICT:'충돌',
    REAPPROVAL_REQUIRED:'재승인 필요', UNRESOLVED:'미해결 종료'};
  const ACTION = {NEW:'새 파일', SAME_CONTENT:'동일 내용', CONFLICT:'충돌'};
  let generation = 0, busy = false, stopped = false, info = {}, batches = [], selected = null, report = null, pollTimer = null;
  const context = () => ({generation, projectId: projectSelect.value});
  const current = ctx => root.isConnected && ctx.generation === generation && ctx.projectId === projectSelect.value;
  const stale = () => Object.assign(Error('이전 프로젝트 응답은 적용하지 않았습니다.'), {stale:true});
  const requireCurrent = ctx => { if (!current(ctx)) throw stale(); };
  const base = ctx => '/api/v1/nexus/deploy-projects/' + encodeURIComponent(ctx.projectId) + '/dependencies';
  const headers = json => {
    const token = document.querySelector('meta[name="_csrf"]'), name = document.querySelector('meta[name="_csrf_header"]');
    return {...(json ? {'Content-Type':'application/json'} : {}), ...(token && name ? {[name.content]:token.content} : {})};
  };
  const message = text => { element('message').textContent = text; };
  const size = bytes => Number(bytes || 0).toLocaleString() + ' B';
  const short = hash => hash ? String(hash).slice(0, 12) + '…' : '-';
  async function request(ctx, path, method = 'GET', body, contentType) {
    requireCurrent(ctx);
    let response, result;
    const sent = contentType ? {...headers(false), 'Content-Type': contentType} : headers(body !== undefined);
    try {
      response = await fetch(base(ctx) + path, {method, cache:'no-store', headers:sent,
        ...(body === undefined ? {} : {body: contentType ? body : JSON.stringify(body)})});
      result = await response.json();
    } catch (error) { requireCurrent(ctx); throw error; }
    requireCurrent(ctx);
    if (!response.ok || !result.success) throw Error(result.message || '요청을 처리하지 못했습니다.');
    return result.data;
  }
  function controls() {
    const canRequest = info.canRequest === true;
    element('folder').disabled = busy || !canRequest;
    element('start').disabled = busy || !canRequest;
    element('pause').disabled = !busy;
    element('refresh').disabled = busy;
  }
  function node(tag, text, className) {
    const el = document.createElement(tag);
    if (text != null) el.textContent = text;
    if (className) el.className = className;
    return el;
  }
  function button(label, handler, primary) {
    const b = node('button', label, 'btn ' + (primary ? 'btn-primary' : 'btn-ghost') + ' btn-sm');
    b.type = 'button';
    b.addEventListener('click', () => guarded(b, handler));
    return b;
  }
  async function guarded(b, handler) {
    if (busy) return;
    const ctx = context();
    busy = true; b.disabled = true; controls();
    try { await handler(ctx); }
    catch (e) { if (current(ctx) && !e.stale) message(e.message); }
    finally { busy = false; if (current(ctx)) { b.disabled = false; controls(); } }
  }
  function counts(view) {
    const c = view.counts || {};
    return '파일 ' + view.fileCount + '개 · ' + size(view.totalBytes) + ' · 새 파일 ' + (c.NEW || 0) + ' · 동일 내용 ' + (c.SAME_CONTENT || 0)
      + ' · 충돌 ' + (c.REMOTE_CONFLICT || 0) + ' · 등록 ' + (c.COMPLETED || 0) + ' · 건너뜀 ' + (c.SKIPPED || 0)
      + ' · 미확정 ' + (c.VERIFY_REQUIRED || 0) + ' · 실패 ' + (c.FAILED || 0) + ' · 수신 전 ' + (c.PENDING || 0);
  }
  function renderBatches() {
    const body = element('batches'); body.replaceChildren();
    if (!batches.length) { const tr = node('tr'); const td = node('td', '반입 이력이 없습니다.'); td.colSpan = 4; tr.append(td); body.append(tr); return; }
    batches.forEach(view => {
      const tr = node('tr'); tr.dataset.batchId = view.batchId;
      tr.append(node('td', ((typeof window !== 'undefined' && window.DeployTime) ? window.DeployTime.kst(view.createdAt) : (view.createdAt || '').replace('T', ' ').slice(0, 19))),
        node('td', STATUS[view.status] || view.status), node('td', counts(view)));
      const td = node('td'); td.append(button('보기', ctx => open(ctx, view.batchId))); tr.append(td);
      body.append(tr);
    });
  }
  async function load() {
    generation++; stopped = true; busy = false; clearTimeout(pollTimer);
    const ctx = context();
    info = {}; batches = []; selected = null; report = null;
    element('report').replaceChildren(); renderBatches(); controls();
    if (!ctx.projectId) { message('프로젝트를 선택하세요.'); return; }
    const data = await request(ctx, '/imports');
    info = data; batches = data.batches || [];
    renderBatches(); controls();
    const open_ = batches.find(b => !['COMPLETED','REJECTED','CANCELLED','CLOSED_UNRESOLVED'].includes(b.status));
    if (open_) await open(ctx, open_.batchId);
    else message(info.canRequest ? '외부 PC 도구가 만든 패키지 폴더를 선택하세요.' : '조회 권한만 있습니다. 반입 요청은 운영자 역할과 프로젝트 CI 관리 권한이 필요합니다.');
  }
  async function refreshList(ctx) {
    const data = await request(ctx, '/imports');
    info = data; batches = data.batches || []; renderBatches(); controls();
  }
  async function open(ctx, batchId) {
    report = await request(ctx, '/imports/' + encodeURIComponent(batchId) + '/report');
    selected = batchId; renderReport(ctx); poll(ctx);
  }
  function poll(ctx) {
    clearTimeout(pollTimer);
    if (!report || !(['ANALYZING','APPROVED','PUBLISHING'].includes(report.batch.status) && (report.batch.running || report.batch.status !== 'APPROVED'))) return;
    pollTimer = setTimeout(async () => {
      try { if (current(ctx) && selected === report.batch.batchId) { await open(ctx, selected); await refreshList(ctx); } }
      catch (e) { if (current(ctx) && !e.stale) message(e.message); }
    }, 1500);
  }
  const FOLD_ROWS = 10;
  function list(title, rows, render) {
    const section = node('div');
    if (!rows || !rows.length) return section;
    section.append(node('h4', title));
    const ul = node('ul', null, 'nx-import-list');
    rows.slice(0, 200).forEach(row => ul.append(node('li', render(row))));
    if (rows.length > 200) ul.append(node('li', '… 외 ' + (rows.length - 200) + '건'));
    // 항목이 많으면 접어 두고, 펼쳐도 목록 안에서만 스크롤한다(화면이 수만 px 로 늘어나지 않게).
    if (rows.length > FOLD_ROWS) {
      const fold = node('details', null, 'nx-import-fold');
      fold.append(node('summary', rows.length + '건 펼쳐 보기'), ul);
      section.append(fold);
    } else section.append(ul);
    return section;
  }
  function renderReport(ctx) {
    const box = element('report'); box.replaceChildren();
    if (!report) return;
    const view = report.batch, analysis = report.analysis || {}, items = report.items || [];
    const me = Number(info.userId);
    box.append(node('h3', '반입 batch ' + view.batchId.slice(0, 8) + ' · ' + (STATUS[view.status] || view.status), 'nx-step-title'));
    box.append(node('p', counts(view)));
    box.append(node('p', 'manifestHash ' + view.manifestHash + ' · 사전검사 ' + (view.preflightHash || '미실시')
      + ' · 저장소 ' + view.repository + (view.namespace ? ' (' + view.namespace + ')' : ''), 'mono'));
    if (view.message) box.append(node('p', (view.errorCode ? '[' + view.errorCode + '] ' : '') + view.message, 'notice-box'));
    box.append(node('p', '패키지 검사와 Nexus 등록은 빌드 성공을 뜻하지 않습니다. 전이 의존성 완전성은 빈 캐시 CI 실행으로 확인하세요.', 'form-hint'));
    if (analysis.clientStatusDisagrees) box.append(node('p', '도구 보고(COMPLETE)와 서버 재계산(INCOMPLETE)이 다릅니다. 서버 판정을 따릅니다.', 'notice-box'));
    box.append(list('누락 메타데이터(원본 POM 없음) ' + (analysis.missingMetadataTotal || 0) + '건', analysis.missingMetadata,
      m => (m.directory || '') + ' — ' + (m.detail || m.code)));
    box.append(list('차단 제외 항목 ' + (analysis.blockingOmissionsTotal || 0) + '건', analysis.blockingOmissions,
      o => (o.reason || '') + ' · ' + (o.path || '(경로 없음)') + ' — ' + (o.detail || '')));
    box.append(list('충돌(원격에 다른 내용)', items.filter(i => i.action === 'CONFLICT' || i.status === 'CONFLICT'),
      i => i.path + ' · 로컬 ' + short(i.sha256) + ' / 원격 ' + short(i.remoteSha256)));
    box.append(list('동일 내용 · 다시 등록하지 않음', items.filter(i => i.action === 'SAME_CONTENT'),
      i => i.path + ' · SHA-256 ' + short(i.remoteSha256)));
    if (analysis.unresolvedReferences) box.append(node('p', '참고: 도구가 확인하지 못한 parent/BOM/plugin 참조 ' + analysis.unresolvedReferences + '건(전이 의존성은 CI 로 확인).', 'form-hint'));
    const retryable = items.filter(i => i.status === 'FAILED');
    const table = node('table', null, 'data-table'), head = node('tr');
    ['선택', '경로', '판정', '상태', '메시지'].forEach(h => head.append(node('th', h)));
    const thead = node('thead'); thead.append(head);
    const tbody = node('tbody');
    items.slice(0, 500).forEach(i => {
      const tr = node('tr'); tr.dataset.itemId = i.itemId;
      const pick = node('td');
      if (i.status === 'FAILED') { const cb = node('input'); cb.type = 'checkbox'; cb.value = i.itemId; cb.dataset.retry = '1'; pick.append(cb); }
      tr.append(pick, node('td', i.path), node('td', ACTION[i.action] || '-'), node('td', ITEM[i.status] || i.status), node('td', i.message || ''));
      tbody.append(tr);
    });
    table.append(thead, tbody);
    // 파일별 판정 표: 높이를 제한하고 표 영역 안에서 스크롤한다. 재시도 선택란은 그대로 쓸 수 있다.
    const shown = Math.min(items.length, 500);
    box.append(node('h4', '파일별 판정 ' + shown + '건' + (shown > FOLD_ROWS ? ' · 목록 안에서 스크롤합니다' : '')));
    const wrap = node('div', null, 'table-wrap nx-import-items'); wrap.tabIndex = 0;
    wrap.setAttribute('role', 'region'); wrap.setAttribute('aria-label', '파일별 판정 목록');
    wrap.append(table); box.append(wrap);
    if (report.itemsTruncated || items.length > 500) box.append(node('p', '문제 항목부터 일부만 표시합니다.', 'form-hint'));
    const actions = node('div', null, 'nx-actions');
    const owner = me === Number(view.createdById) || me === Number(view.requesterId);
    const canCancel = info.superAdmin === true || (owner && (info.canRequest || info.canApprove));
    const approverOk = info.canApprove && me !== Number(view.createdById) && me !== Number(view.requesterId);
    if (info.canRequest && ['BLOCKED','READY_FOR_APPROVAL','PENDING_APPROVAL'].includes(view.status)
        || (info.canRequest && view.status === 'FAILED' && !view.remoteStarted)
        || (info.canRequest && view.status === 'ANALYZING' && !view.running))
      actions.append(button('다시 분석', ctx2 => finalize(ctx2, view)));
    if (info.canRequest && view.status === 'READY_FOR_APPROVAL') actions.append(button('승인 요청', ctx2 => requestApproval(ctx2, view), true));
    if (approverOk && view.status === 'PENDING_APPROVAL') {
      actions.append(button('승인·게시', ctx2 => approve(ctx2, view), true));
      actions.append(button('반려', ctx2 => reject(ctx2, view)));
    }
    if ((view.status === 'VERIFY_REQUIRED' || (view.status === 'APPROVED' && !view.running)) && (info.canRequest || info.canApprove))
      actions.append(button(view.status === 'APPROVED' ? '실행 재개' : '결과 확인', ctx2 => act(ctx2, view, '/reconcile'), true));
    if (info.canRequest && ['PARTIAL','FAILED'].includes(view.status) && view.remoteStarted && retryable.length)
      actions.append(button('선택 재시도', ctx2 => retry(ctx2, view)));
    if (canCancel && (['RECEIVING','BLOCKED','READY_FOR_APPROVAL','PENDING_APPROVAL','APPROVED','PUBLISHING'].includes(view.status)
        || (view.status === 'FAILED' && !view.remoteStarted)))
      actions.append(button(view.status === 'PUBLISHING' ? '게시 중단 요청' : '취소', ctx2 => cancel(ctx2, view)));
    if (info.superAdmin === true && !view.running
        && (view.status === 'VERIFY_REQUIRED' || (['PARTIAL','FAILED'].includes(view.status) && view.remoteStarted)))
      actions.append(button('미해결로 종료(관리자)', ctx2 => closeUnresolved(ctx2, view)));
    box.append(actions);
  }
  // 취소·Esc·닫기도 반드시 끝나야 busy 가 풀린다(null/false).
  const ask = (title, content, options) => new Promise(resolve => openPrompt(title, content, {...options, onCancel: () => resolve(null)}, resolve));
  const confirm = (title, content) => new Promise(resolve => openConfirm(title, content, () => resolve(true), () => resolve(false), () => resolve(false)));
  async function act(ctx, view, path, body) {
    await request(ctx, '/imports/' + encodeURIComponent(view.batchId) + path, 'POST', body === undefined ? {} : body);
    await open(ctx, view.batchId); await refreshList(ctx);
  }
  async function finalize(ctx, view) { await act(ctx, view, '/finalize'); message('서버가 수신 파일을 다시 해시하고 원격 사전검사를 진행합니다.'); }
  async function requestApproval(ctx, view) {
    const reason = await ask('의존성 반입 승인 요청', '다른 승인자가 manifest·목적지·사전검사 결과를 확인해 승인합니다.\n' + counts(view),
      {label:'요청 사유', confirmLabel:'승인 요청', maxLength:500});
    if (reason == null) return;
    requireCurrent(ctx);
    await act(ctx, view, '/request-approval', {manifestHash: view.manifestHash, reason});
    message('승인을 요청했습니다.');
  }
  async function approve(ctx, view) {
    const ok = await confirm('의존성 반입 승인', '저장소 ' + view.repository + '\nmanifest ' + view.manifestHash + '\n사전검사 ' + view.preflightHash
      + '\n' + counts(view) + '\n새 파일만 등록하고 동일 내용은 건너뜁니다. 게시 직전 원격 충돌이 생기면 전체를 멈춥니다.');
    if (!ok) return;
    requireCurrent(ctx);
    await act(ctx, view, '/approve', {expectedPreflightHash: view.preflightHash});
    message('승인했습니다. 게시 결과를 확인하세요.');
  }
  async function reject(ctx, view) {
    const reason = await ask('의존성 반입 반려', '반려 사유는 요청자에게 보이고 감사 로그에 남습니다.', {label:'반려 사유', confirmLabel:'반려', maxLength:500});
    if (reason == null) return;
    requireCurrent(ctx);
    await act(ctx, view, '/reject', {reason});
  }
  async function cancel(ctx, view) {
    const ok = await confirm('반입 batch 취소', view.status === 'PUBLISHING' ? '다음 파일부터 게시를 멈춥니다. 이미 등록한 파일은 삭제하지 않습니다.' : '이 batch 를 취소하고 서버 임시 파일을 정리합니다.');
    if (!ok) return;
    requireCurrent(ctx);
    await act(ctx, view, '/cancel');
  }
  async function closeUnresolved(ctx, view) {
    const reason = await ask('미해결로 종료', '원격 결과를 확정할 수 없는 파일을 미해결로 기록하고 batch 를 닫습니다. 서버 임시 파일을 정리하며 원격 파일은 삭제하지 않습니다. Nexus 상태는 직접 확인해야 합니다.',
      {label:'종료 사유', confirmLabel:'미해결로 종료', maxLength:500});
    if (reason == null) return;
    requireCurrent(ctx);
    await act(ctx, view, '/close', {reason});
  }
  async function retry(ctx, view) {
    const ids = [...element('report').querySelectorAll('input[data-retry]')].filter(cb => cb.checked).map(cb => cb.value);
    if (!ids.length) throw Error('재시도할 파일을 선택하세요. 원격 없음이 확인된 실패 파일만 선택할 수 있습니다.');
    await act(ctx, view, '/retry', {itemIds: ids});
    message('선택한 ' + ids.length + '개 파일을 게시 직전 원격 재확인 후 다시 보냅니다.');
  }
  /** 선택한 폴더에서 manifest.json 과 repository/ 파일을 찾는다. 목록 외 파일·크기 불일치는 서버에 보내기 전에 막는다. */
  function packageFiles(files, manifest) {
    const byPath = new Map(), extra = [];
    for (const file of files) {
      const parts = (file.webkitRelativePath || file.name).split('/');
      const index = parts.indexOf('repository');
      if (index < 0) continue;
      byPath.set(parts.slice(index + 1).join('/'), file);
    }
    const inventory = new Map((manifest.inventory || []).map(item => [item.path, item]));
    for (const path of byPath.keys()) if (!inventory.has(path)) extra.push(path);
    const missing = [...inventory.values()].filter(item => !byPath.has(item.path) || byPath.get(item.path).size !== item.size).map(i => i.path);
    // Windows 에서 전체 경로가 약 260자를 넘으면 브라우저가 파일을 크기 0 으로 읽는다.
    const zeroSized = [...inventory.values()].filter(item => item.size > 0 && byPath.has(item.path) && byPath.get(item.path).size === 0).map(i => i.path);
    return {byPath, extra, missing, zeroSized};
  }
  async function start() {
    if (busy) return;
    const ctx = context();
    if (!ctx.projectId || info.canRequest !== true) throw Error('프로젝트와 반입 요청 권한을 먼저 확인하세요.');
    const files = [...(element('folder').files || [])];
    const manifestFile = files.find(file => { const p = (file.webkitRelativePath || file.name).split('/'); return p[p.length - 1] === 'manifest.json' && p.length <= 2; });
    if (!manifestFile) throw Error('도구가 만든 패키지 폴더(manifest.json 과 repository 폴더가 있는 폴더)를 선택하세요.');
    const text = await manifestFile.text();
    requireCurrent(ctx);
    let manifest;
    try { manifest = JSON.parse(text); } catch (e) { throw Error('manifest.json 을 읽을 수 없습니다.'); }
    const found = packageFiles(files, manifest);
    if (found.extra.length) throw Error('manifest 목록에 없는 파일이 repository 폴더에 있습니다(' + found.extra.length + '개, 예: ' + found.extra[0] + '). 도구로 다시 만드세요.');
    if (found.zeroSized.length) throw Error('파일 ' + found.zeroSized.length + '개가 크기 0 으로 읽혔습니다(예: ' + found.zeroSized[0]
      + '). Windows 에서 전체 경로가 260자를 넘으면 브라우저가 파일을 읽지 못합니다. 패키지 폴더를 C:\\pkg 처럼 더 짧은 경로로 옮긴 뒤 다시 선택하세요.');
    if (found.missing.length) throw Error('manifest 의 파일이 없거나 크기가 다릅니다(' + found.missing.length + '개, 예: ' + found.missing[0] + ').');
    busy = true; stopped = false; controls();
    try {
      message('패키지를 서버에 등록합니다(서버가 manifestHash·완전성을 다시 계산).');
      const view = await request(ctx, '/imports', 'POST', text, 'application/json');
      await refreshList(ctx);
      report = await request(ctx, '/imports/' + view.batchId + '/report'); selected = view.batchId; renderReport(ctx);
      if (view.status === 'RECEIVING') {
        const pending = (await request(ctx, '/imports/' + view.batchId + '/report')).items.filter(i => i.status === 'PENDING');
        let done = 0;
        for (const item of pending) {
          if (stopped) break;
          const session = await request(ctx, '/imports/' + view.batchId + '/items/' + item.itemId + '/upload', 'POST', {});
          const file = found.byPath.get(item.path);
          // 새로고침 뒤 재개: 이미 다 받은 세션은 건너뛰고 받은 위치부터 이어 보낸다(최종 SHA-256 은 서버 분석이 다시 확인).
          const received = session.status === 'READY' ? file.size : Math.max(0, Number(session.receivedBytes) || 0);
          for (let offset = received; offset < file.size && !stopped; offset += CHUNK) {
            const length = Math.min(CHUNK, file.size - offset);
            await request(ctx, '/uploads/' + session.id + '/chunk?offset=' + offset + '&length=' + length, 'PUT', file.slice(offset, offset + length), 'application/octet-stream');
          }
          done++;
          message('파일 수신 ' + done + ' / ' + pending.length + ' · ' + item.path);
        }
        if (stopped) { message('수신을 일시정지했습니다. 같은 폴더를 다시 선택하면 이어서 수신합니다.'); return; }
        await request(ctx, '/imports/' + view.batchId + '/finalize', 'POST', {});
        message('수신 완료 · 서버 재검증·원격 사전검사를 진행합니다.');
      } else message('이미 수신한 batch 입니다. 현재 상태를 표시합니다.');
      await open(ctx, view.batchId); await refreshList(ctx);
    } finally { busy = false; if (current(ctx)) controls(); }
  }
  const action = fn => async () => {
    const ctx = context();
    try { await fn(); } catch (e) { if (root.isConnected && !e.stale && (current(ctx) || fn === load)) message(e.message); }
  };
  projectSelect.addEventListener('change', action(load));
  element('start').addEventListener('click', action(start));
  element('pause').addEventListener('click', () => { stopped = true; message('현재 청크가 끝나면 수신을 멈춥니다.'); });
  element('refresh').addEventListener('click', action(async () => { const ctx = context(); await refreshList(ctx); if (selected) await open(ctx, selected); }));
  const unload = () => { stopped = true; generation++; clearTimeout(pollTimer); };
  window.addEventListener('beforeunload', unload);
  const observer = new MutationObserver(() => { if (!root.isConnected) { unload(); observer.disconnect(); window.removeEventListener('beforeunload', unload); } });
  observer.observe(document.body, {childList:true, subtree:true});
  controls();
  if (projectSelect.value) action(load)();
  window.NexusDependencyImports = {packageFiles};
})();
