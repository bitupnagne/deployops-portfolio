/* 인프라 관리 > 로그 조회 (r18 중앙 로그).
 * 모든 값은 textContent 로만 넣는다(HTML 문자열을 만들지 않는다). 시각은 서버가 KST 문자열로 준 값을 그대로 쓴다. */
(() => {
  'use strict';
  const root = document.getElementById('logs-page');
  if (!root) return;
  const script = document.currentScript, content = document.getElementById('content');
  if (script && script.deployPageNavigation !== undefined &&
      (script.deployPageContent !== content || !content || content.deployPageNavigation !== script.deployPageNavigation || !content.contains(root))) return;
  const $ = id => document.getElementById(id);
  const project = $('logs-project'), environment = $('logs-environment'), server = $('logs-server'), source = $('logs-source');
  const container = $('logs-container'), from = $('logs-from'), to = $('logs-to'), q = $('logs-q'), ignoreCase = $('logs-ignore-case');
  const rowsBody = $('logs-rows'), message = $('logs-message'), status = $('logs-status');
  const searchButton = $('logs-search'), downloadButton = $('logs-download'), liveButton = $('logs-live');
  const GAP_STREAM = { journal: '컨테이너', 'nginx-access': 'Nginx 접근', 'nginx-error': 'Nginx 오류' };
  const TRUNCATED = { SEGMENTS: '세그먼트 500개', BYTES: '읽은 양 2GiB', ROWS: '결과 행 수', TIME: '30초' };
  let active = true, liveTimer = null, live = null, searching = false, streamsData = null;

  function cleanup() {
    active = false;
    stopLive();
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

  /** 브라우저 시간대와 무관하게 KST 의 datetime-local 값. */
  function kstInput(offsetMs) {
    return new Date(Date.now() + 9 * 3600 * 1000 + (offsetMs || 0)).toISOString().slice(0, 16);
  }

  async function api(path) {
    const response = await fetch(path, { headers: { Accept: 'application/json' } });
    let data = null;
    try { data = await response.json(); } catch (ignored) { /* non-JSON */ }
    if (!response.ok || !data || data.success === false) throw new Error((data && data.message) || '로그를 불러오지 못했습니다.');
    return data.data;
  }

  function params(extra) {
    const p = new URLSearchParams();
    if (project.value) p.set('projectId', project.value);
    if (server.value) p.set('serverId', server.value);
    if (environment.value) p.set('environment', environment.value);
    p.set('source', source.value || 'CONTAINER');
    if (container.value && source.value === 'CONTAINER') p.set('container', container.value);
    if (from.value) p.set('from', from.value);
    if (to.value) p.set('to', to.value);
    if (q.value) p.set('q', q.value);
    p.set('ignoreCase', ignoreCase.checked ? 'true' : 'false');
    Object.entries(extra || {}).forEach(([key, value]) => p.set(key, value));
    return p;
  }

  function collectionBadge(collection) {
    const tone = { OK: 'completed', LAGGING: 'deploying', WAITING: 'deploying', AGENT_R18_REQUIRED: 'failed', DISABLED: 'failed',
      STORE_FULL: 'failed', STORE_ERROR: 'failed' }[collection.state] || 'pending';
    return el('span', collection.label || collection.state, 'status-badge ' + tone);
  }

  /** 소스 선택지: nginx 호스트 로그는 운영자 이상에게만 보인다(권한 없는 선택지를 보여 주고 403 을 내지 않는다). */
  const OPERATOR_SOURCES = [['NGINX_ACCESS', 'Nginx 접근 로그'], ['NGINX_ERROR', 'Nginx 오류 로그']];
  function renderSources(operator) {
    const previous = source.value || 'CONTAINER';
    source.replaceChildren(option('CONTAINER', '컨테이너'));
    if (operator) OPERATOR_SOURCES.forEach(([value, label]) => source.append(option(value, label)));
    source.value = [...source.children].some(node => node.value === previous) ? previous : 'CONTAINER';
    container.disabled = source.value !== 'CONTAINER';
  }

  function renderStatus(data) {
    status.replaceChildren();
    const servers = Array.isArray(data.servers) ? data.servers : [];
    if (!servers.length) { status.append(el('p', '조회할 WEB·WAS 서버가 없습니다.', 'form-hint')); return; }
    // 저장소가 가득 차면 모든 서버의 수집이 멈춘다. 서버마다 되풀이하지 않고 원인과 조치를 한 번 보여 준다.
    const full = servers.map(row => row.collection || {}).find(collection => collection.state === 'STORE_FULL');
    if (full) status.append(el('p', full.detail || '저장소 가득 참 — 보관 기간을 줄이거나 디스크를 늘려 주세요.', 'logs-store-full'));
    // 저장소에 쓸 수 없을 때도 같다(소유자·권한). 조용히 "수집 대기"로 두지 않는다.
    const broken = servers.map(row => row.collection || {}).find(collection => collection.state === 'STORE_ERROR');
    if (broken) status.append(el('p', broken.detail || '중앙 로그 저장소에 쓸 수 없어 로그 수집이 멈춰 있습니다. 저장소 디렉터리의 소유자와 권한을 확인하세요.', 'logs-store-full'));
    const list = el('ul', null, 'logs-status-list');
    for (const row of servers) {
      const item = el('li');
      item.append(el('strong', row.serverName), ' ', collectionBadge(row.collection || {}));
      const warnings = (row.collection && row.collection.warnings) || [];
      warnings.forEach(text => item.append(' ', el('span', text, 'status-badge deploying')));
      list.append(item);
    }
    status.append(list);
  }

  function fillSelect(select, rows, valueKey, labelKey, keep, emptyLabel) {
    const previous = keep != null ? String(keep) : select.value;
    select.replaceChildren(option('', emptyLabel));
    rows.forEach(row => select.append(option(row[valueKey], row[labelKey])));
    if ([...select.children].some(node => node.value === previous)) select.value = previous;
  }

  async function loadStreams(initialProject) {
    const p = new URLSearchParams();
    const wanted = initialProject != null ? initialProject : project.value;
    if (wanted) p.set('projectId', wanted);
    try {
      const data = await api('/api/v1/logs/streams?' + p.toString());
      if (!active) return;
      streamsData = data;
      fillSelect(project, data.projects || [], 'id', 'name', wanted, data.operator ? '전체(운영자)' : '프로젝트 선택');
      fillSelect(server, (data.servers || []).map(s => ({ id: s.serverId, name: s.serverName + ' · ' + s.serverType + ' · ' + (s.environment || '-') })), 'id', 'name', null, '전체');
      fillSelect(container, (data.containers || []).map(name => ({ id: name, name })), 'id', 'name', null, '전체');
      renderSources(data.operator === true);
      renderStatus(data);
      message.textContent = '조건을 고른 뒤 [검색]을 누르세요. 중앙 보관 기간은 ' + (data.retentionDays || 90) + '일입니다.';
    } catch (error) {
      if (!active) return;
      status.replaceChildren();
      message.textContent = error.message;
    }
  }

  function gapRow(gap) {
    const tr = el('tr', null, 'logs-gap');
    const td = el('td', '수집 공백 ' + gap.from.slice(5, 16) + ' ~ ' + gap.to.slice(5, 16) + ' (' + (gap.reasonLabel || gap.reason) + ') · '
      + gap.serverName + ' · ' + (GAP_STREAM[gap.stream] || gap.stream));
    td.colSpan = 5;
    tr.append(td);
    return tr;
  }

  function lineRow(row, extra) {
    const tr = el('tr', null, row.stream === 'err' ? 'logs-err' : null);
    tr.append(el('td', row.time, 'mono logs-time'), el('td', row.serverName || ''), el('td', row.container || '-', 'mono'), el('td', row.stream));
    const messageCell = el('td', null, 'logs-message');
    messageCell.append(el('span', row.message, 'mono'));
    if (extra && extra.length) {
      const details = el('details', null, 'logs-fold');
      details.append(el('summary', '이어진 ' + extra.length + '줄'));
      const pre = el('pre', extra.map(item => item.message).join('\n'), 'mono');
      details.append(pre);
      messageCell.append(details);
    }
    tr.append(messageCell);
    return tr;
  }

  /** 같은 컨테이너의 연속 err 행(스택 트레이스 등)을 첫 줄 아래로 접는다. */
  function fold(rows) {
    const groups = [];
    for (const row of rows) {
      const last = groups[groups.length - 1];
      if (last && row.stream === 'err' && last.head.stream === 'err' && last.head.container === row.container
          && last.head.serverId === row.serverId && row.tsMicros - last.tail.tsMicros < 1000000) {
        last.rest.push(row); last.tail = row;
      } else groups.push({ head: row, tail: row, rest: [] });
    }
    return groups;
  }

  function renderResult(data) {
    rowsBody.replaceChildren();
    const rows = Array.isArray(data.rows) ? data.rows : [];
    const gaps = Array.isArray(data.gaps) ? data.gaps.slice() : [];
    const groups = fold(rows);
    for (const group of groups) {
      while (gaps.length && gaps[0].fromMicros <= group.head.tsMicros) rowsBody.append(gapRow(gaps.shift()));
      rowsBody.append(lineRow(group.head, group.rest));
    }
    gaps.forEach(gap => rowsBody.append(gapRow(gap)));
    if (!rows.length && !(data.gaps || []).length) {
      const tr = el('tr'), td = el('td', '조건에 맞는 로그가 없습니다.');
      td.colSpan = 5; tr.append(td); rowsBody.append(tr);
    }
    message.textContent = data.from + ' ~ ' + data.to + ' · ' + rows.length + '행 · 세그먼트 ' + data.scannedSegments + '개'
      + (data.truncated ? ' · 일부만 표시(' + (TRUNCATED[data.truncatedReason] || data.truncatedReason) + ' 제한) — 기간이나 검색어를 좁히세요.' : '')
      + (data.skippedNote ? ' · ' + data.skippedNote : '');
  }

  async function search() {
    if (searching) return;
    stopLive();
    searching = true;
    searchButton.disabled = true;
    message.textContent = '검색하는 중…';
    try {
      const data = await api('/api/v1/logs/search?' + params({ limit: '2000' }).toString());
      if (active) renderResult(data);
    } catch (error) {
      if (active) message.textContent = error.message;
    } finally {
      searching = false;
      searchButton.disabled = false;
    }
  }

  function download() {
    window.location.href = '/api/v1/logs/download?' + params().toString();
  }

  function stopLive() {
    clearTimeout(liveTimer);
    liveTimer = null;
    live = null;
    if (liveButton) { liveButton.setAttribute('aria-pressed', 'false'); liveButton.textContent = '실시간 보기'; }
  }

  async function pollLive() {
    if (!active || !live) return;
    const p = new URLSearchParams();
    if (project.value) p.set('projectId', project.value);
    p.set('serverId', server.value);
    p.set('source', source.value || 'CONTAINER');
    if (container.value && source.value === 'CONTAINER') p.set('container', container.value);
    p.set('afterSeq', String(live.afterSeq));
    if (live.epoch) p.set('epoch', live.epoch);
    p.set('limit', '500');
    try {
      const data = await api('/api/v1/logs/tail?' + p.toString());
      if (!active || !live) return;
      if (!data.collected) {
        message.textContent = data.reasonLabel || '이 서버의 로그는 아직 중앙에서 수집되지 않습니다.';
        stopLive();
        return;
      }
      if (data.epoch !== live.epoch) { rowsBody.replaceChildren(); live.epoch = data.epoch; }
      live.afterSeq = data.lastSeq;
      for (const row of data.lines || []) rowsBody.append(lineRow(row));
      while (rowsBody.children.length > 2000) rowsBody.removeChild(rowsBody.children[0]);
      message.textContent = '실시간 보기 중' + (data.lagSec != null ? ' · 수집 지연 ' + data.lagSec + '초' : '') + ' · 3초마다 갱신';
    } catch (error) {
      if (active) message.textContent = error.message;
    }
    if (active && live) liveTimer = setTimeout(pollLive, 3000);
  }

  function toggleLive() {
    if (live) { stopLive(); return; }
    if (!server.value) { message.textContent = '실시간 보기는 서버를 하나 고른 뒤 사용할 수 있습니다.'; return; }
    rowsBody.replaceChildren();
    live = { afterSeq: 0, epoch: null };
    liveButton.setAttribute('aria-pressed', 'true');
    liveButton.textContent = '실시간 멈춤';
    pollLive();
  }

  /* r19 AI 로그 브리핑의 [로그 조회에서 보기]: 서버가 형식을 확인한 값만 data-prefill-* 로 내려 준다. 목록을 받은 뒤 채우고 한 번 검색한다. */
  const prefill = {
    server: root.dataset.prefillServer || '', source: root.dataset.prefillSource || '', environment: root.dataset.prefillEnvironment || '',
    from: root.dataset.prefillFrom || '', to: root.dataset.prefillTo || '', q: root.dataset.prefillQ || ''
  };
  const hasPrefill = Object.values(prefill).some(Boolean);
  function choose(select, value) {
    if (!value || ![...select.children].some(node => node.value === value)) return false;
    select.value = value;
    if (window.DeploySelect && typeof window.DeploySelect.sync === 'function') window.DeploySelect.sync(select);
    return true;
  }
  function applyPrefill() {
    choose(environment, prefill.environment);
    choose(source, prefill.source);
    container.disabled = source.value !== 'CONTAINER';
    choose(server, prefill.server);
    if (prefill.from) from.value = prefill.from;
    if (prefill.to) to.value = prefill.to;
    if (prefill.q) q.value = prefill.q;
  }

  from.value = kstInput(-3600 * 1000);
  to.value = kstInput(0);
  searchButton.addEventListener('click', search);
  downloadButton.addEventListener('click', download);
  if (liveButton) liveButton.addEventListener('click', toggleLive);
  q.addEventListener('keydown', event => { if (event.key === 'Enter') { event.preventDefault(); search(); } });
  project.addEventListener('change', () => { stopLive(); loadStreams(null); });
  source.addEventListener('change', () => { container.disabled = source.value !== 'CONTAINER'; });
  const loaded = loadStreams(root.dataset.projectId || null);
  if (hasPrefill) {
    applyPrefill();
    Promise.resolve(loaded).then(() => { if (!active) return; applyPrefill(); search(); });
  }
  window.DeployLogsPage = { fold, kstInput, applyPrefill, get prefill() { return prefill; }, get streams() { return streamsData; } };
})();
