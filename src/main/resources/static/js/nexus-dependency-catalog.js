/* 의존성 보관함: Nexus 정본 조회(cursor 페이지)·상세(현재 Nexus 내용과 Deploy 반입 이력 분리)·승인 삭제.
 * 삭제는 실제 component/asset ID 하나씩만 요청하며 일괄 삭제는 없다. 사용 관계를 모르는 상태를 '미사용/안전'으로 표시하지 않는다. */
(() => {
  'use strict';
  const root = document.getElementById('nxcatalog');
  const projectSelect = document.getElementById('nxd-project');
  if (!root || !projectSelect) return;
  const element = id => root.querySelector('#nxc-' + id);
  const STATUS = {PENDING_APPROVAL:'승인 대기', APPROVED:'승인됨', DELETING:'삭제 중', COMPLETED:'삭제 완료(원격 부재 확인)',
    REJECTED:'반려됨', CANCELLED:'취소됨', STALE:'대상 변경으로 중단', BLOCKED:'보호 정책으로 중단', FAILED:'실패',
    VERIFY_REQUIRED:'결과 미확정 · 결과 확인 필요'};
  let generation = 0, busy = false, info = {}, cursor = null, query = '', rows = [];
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
  const unknown = '확인 불가';
  const node = (tag, text, className) => { const el = document.createElement(tag); if (text != null) el.textContent = text; if (className) el.className = className; return el; };
  async function request(ctx, path, method = 'GET', body) {
    requireCurrent(ctx);
    let response, result;
    try {
      response = await fetch(base(ctx) + path, {method, cache:'no-store', headers:headers(body !== undefined),
        ...(body === undefined ? {} : {body: JSON.stringify(body)})});
      result = await response.json();
    } catch (error) { requireCurrent(ctx); throw error; }
    requireCurrent(ctx);
    if (!response.ok || !result.success) throw Error(result.message || '요청을 처리하지 못했습니다.');
    return result.data;
  }
  function button(label, handler, primary) {
    const b = node('button', label, 'btn ' + (primary ? 'btn-primary' : 'btn-ghost') + ' btn-sm');
    b.type = 'button';
    b.addEventListener('click', async () => {
      if (busy) return;
      const ctx = context();
      busy = true; b.disabled = true;
      try { await handler(ctx); } catch (e) { if (current(ctx) && !e.stale) message(e.message); }
      finally { busy = false; if (current(ctx)) b.disabled = false; }
    });
    return b;
  }
  // 취소·Esc·닫기도 반드시 끝나야 busy 가 풀린다(null/false).
  const ask = (title, content, options) => new Promise(resolve => openPrompt(title, content, {...options, onCancel: () => resolve(null)}, resolve));
  const confirm = (title, content) => new Promise(resolve => openConfirm(title, content, () => resolve(true), () => resolve(false), () => resolve(false)));
  function renderRows() {
    const body = element('rows'); body.replaceChildren();
    if (!rows.length) { const tr = node('tr'), td = node('td', '조회 결과가 없습니다(Nexus 기준).'); td.colSpan = 4; tr.append(td); body.append(tr); }
    rows.forEach(c => {
      const tr = node('tr'); tr.dataset.componentId = c.componentId;
      tr.append(node('td', c.groupId + ':' + c.artifactId), node('td', c.version), node('td', c.assets.length + '개 파일'));
      const td = node('td'); td.append(button('상세', ctx => detail(ctx, c.componentId))); tr.append(td);
      body.append(tr);
    });
    element('more').disabled = !cursor;
  }
  async function search(ctx, more) {
    if (!more) { query = element('query').value.trim(); cursor = null; rows = []; element('detail').replaceChildren(); }
    const limit = element('limit').value === '100' ? 100 : 50;
    const page = await request(ctx, '/components?limit=' + limit + (query ? '&q=' + encodeURIComponent(query) : '')
      + (more && cursor ? '&cursor=' + encodeURIComponent(cursor) : ''));
    rows = more ? rows.concat(page.items) : page.items; cursor = page.nextCursor;
    renderRows();
    message('Nexus ' + page.repository + ' 조회 시각 ' + ((typeof window !== 'undefined' && window.DeployTime) ? window.DeployTime.kst(page.observedAt) : page.observedAt) + ' · ' + rows.length + '개' + (cursor ? ' · 다음 목록 있음' : ''));
  }
  async function detail(ctx, componentId) {
    const data = await request(ctx, '/components/' + encodeURIComponent(componentId));
    const box = element('detail'); box.replaceChildren();
    const c = data.component;
    box.append(node('h4', '현재 Nexus 내용 · ' + c.groupId + ':' + c.artifactId + ':' + c.version));
    box.append(node('p', '저장소 ' + c.repository + ' · component ID ' + c.componentId + ' · 확인 시각 ' + ((typeof window !== 'undefined' && window.DeployTime) ? window.DeployTime.kst(data.observedAt) : data.observedAt), 'mono'));
    const table = node('table', null, 'data-table'), head = node('tr');
    ['파일(asset ID)', '크기', 'SHA-256', '작업'].forEach(h => head.append(node('th', h)));
    const thead = node('thead'); thead.append(head); const tbody = node('tbody');
    c.assets.forEach(a => {
      const tr = node('tr');
      tr.append(node('td', a.path + ' (' + a.assetId + ')'), node('td', a.sizeKnown ? Number(a.size).toLocaleString() + ' B' : unknown),
        node('td', a.checksums && a.checksums.sha256 ? a.checksums.sha256 : unknown));
      const td = node('td');
      if (info.canRequest) td.append(button('이 파일만 삭제 요청', ctx2 => requestDelete(ctx2, c, a)));
      tr.append(td); tbody.append(tr);
    });
    table.append(thead, tbody); box.append(table);
    box.append(node('h4', 'Deploy 반입 이력(현재 Nexus 내용과 SHA-256 이 같은 경우만 연결)'));
    if (!data.importHistory.length) box.append(node('p', '연결된 반입 이력 없음(외부 CLI·Nexus 콘솔 등록이거나 내용이 바뀜).'));
    else data.importHistory.forEach(h => box.append(node('p', h.path + ' · batch ' + String(h.batchId).slice(0, 8) + ' · ' + h.status + (h.finishedAt ? ' · ' + h.finishedAt : ''))));
    box.append(node('p', data.gradleEvidence ? '출처: 반입 패키지 도구 기록상 Gradle 캐시에서 수집됨' : '출처 표시 없음(Gradle 여부는 수집 도구 기록이 있을 때만 표시)'));
    box.append(node('p', '확인 가능한 연결 프로젝트: ' + (data.linkedProjects.length ? data.linkedProjects.map(p => p.name + '(' + p.relation + ')').join(', ') : '없음') + ' · 그 밖의 사용은 확인하지 않았습니다.'));
    box.append(node('p', data.usageNotice, 'notice-box'));
    if (info.canRequest) box.append(button('구성요소 전체 삭제 요청', ctx2 => requestDelete(ctx2, c, null)));
  }
  async function requestDelete(ctx, component, asset) {
    const target = asset ? asset.path + ' (asset ' + asset.assetId + ')'
      : component.groupId + ':' + component.artifactId + ':' + component.version + ' 전체 ' + component.assets.length + '개 파일';
    const reason = await ask('의존성 삭제 승인 요청', target + '\n다른 승인자가 고정된 대상·내용을 확인해 승인해야 삭제됩니다. 사용 관계는 확인되지 않았습니다.'
      + (asset ? '\n단일 파일 삭제는 POM·.module·checksum 관계를 깨뜨릴 수 있습니다.' : ''), {label:'삭제 사유', confirmLabel:'삭제 승인 요청', maxLength:500});
    if (reason == null) return;
    requireCurrent(ctx);
    await request(ctx, '/delete-requests', 'POST', {repository: component.repository, componentId: component.componentId,
      targetKind: asset ? 'ASSET' : 'COMPONENT', assetId: asset ? asset.assetId : null, reason});
    message('삭제 승인을 요청했습니다.');
    await loadRequests(ctx);
  }
  async function loadRequests(ctx) {
    const data = await request(ctx, '/delete-requests');
    info = {...info, ...data};
    const body = element('requests'); body.replaceChildren();
    const me = Number(data.userId);
    const visibleRequests=data.requests.filter(r=>r.targetKind!=='NPM_VERSION');
    if (!visibleRequests.length) { const tr = node('tr'), td = node('td', '삭제 요청이 없습니다.'); td.colSpan = 5; tr.append(td); body.append(tr); }
    visibleRequests.forEach(r => {
      const tr = node('tr'); tr.dataset.requestId = r.id;
      tr.append(node('td', r.groupId + ':' + r.artifactId + ':' + r.version + ' · ' + (r.targetKind === 'ASSET' ? '단일 파일' : '구성요소 전체')),
        node('td', (r.inventory || []).length + '개 파일 · fingerprint ' + String(r.contentsFingerprint).slice(0, 12) + '…'),
        node('td', r.reason), node('td', (STATUS[r.status] || r.status) + (r.message ? ' · ' + r.message : '')));
      const td = node('td');
      if (r.status === 'PENDING_APPROVAL' && data.canApprove && me !== Number(r.requesterId)) {
        td.append(button('승인·삭제', ctx2 => approve(ctx2, r), true), button('반려', ctx2 => reject(ctx2, r)));
      }
      if (r.status === 'PENDING_APPROVAL' && me === Number(r.requesterId)) td.append(button('취소', ctx2 => act(ctx2, r, '/cancel')));
      if (r.status === 'VERIFY_REQUIRED' && (data.canRequest || data.canApprove)) td.append(button('결과 확인', ctx2 => act(ctx2, r, '/verify'), true));
      tr.append(td); body.append(tr);
    });
  }
  async function act(ctx, r, path, body) {
    await request(ctx, '/delete-requests/' + encodeURIComponent(r.id) + path, 'POST', body === undefined ? {} : body);
    await loadRequests(ctx);
  }
  async function approve(ctx, r) {
    const files = (r.inventory || []).map(a => a.path + ' (' + (a.size == null ? unknown : a.size + ' B') + ')').join('\n');
    const policy = r.policy || {};
    const ok = await confirm('의존성 삭제 승인', '저장소 ' + r.repository + ' · ' + r.targetKind + ' ' + (r.assetId || r.componentId)
      + '\n삭제될 파일:\n' + files + '\n\n' + (policy.usageNotice || '') + '\n' + (policy.impact || []).join('\n')
      + '\n\n위 사용 관계 미확인·공용 영향을 확인했으며 승인 직전 Nexus 를 다시 조회해 내용이 같을 때만 삭제합니다.');
    if (!ok) return;
    requireCurrent(ctx);
    await act(ctx, r, '/approve', {expectedFingerprint: r.contentsFingerprint, acknowledgeUnknownUsage: true});
  }
  async function reject(ctx, r) {
    const reason = await ask('의존성 삭제 반려', '반려 사유는 요청자에게 보이고 감사 로그에 남습니다.', {label:'반려 사유', confirmLabel:'반려', maxLength:500});
    if (reason == null) return;
    requireCurrent(ctx);
    await act(ctx, r, '/reject', {reason});
  }
  async function load() {
    generation++; busy = false;
    const ctx = context();
    info = {}; cursor = null; rows = []; renderRows(); element('detail').replaceChildren(); element('requests').replaceChildren();
    if (!ctx.projectId) return;
    await loadRequests(ctx);
  }
  const action = fn => async () => {
    const ctx = context();
    try { await fn(ctx); } catch (e) { if (root.isConnected && !e.stale && (current(ctx) || fn === load)) message(e.message); }
  };
  projectSelect.addEventListener('change', action(load));
  element('search').addEventListener('click', action(ctx => search(ctx, false)));
  element('more').addEventListener('click', action(ctx => search(ctx, true)));
  element('more').disabled = true;
  if (projectSelect.value) action(load)();
})();
