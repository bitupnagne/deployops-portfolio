/* r18 실시간 로그 공용 helper.
 * 중앙 수집 tail(/api/v1/logs/tail)을 먼저 읽고, 수집되지 않는 경우(r17 에이전트, json-file 컨테이너, 수집 꺼짐)에만
 * 예전 원격 조회(/api/v1/operator/servers/{id}/container-log, 에이전트 task)로 대체한다.
 * 돌려주는 값은 예전 container-log 응답과 같은 모양({ok, supported, text, container})에 mode·lagSec·legacyReason 을 더한 것이다.
 * 대체로 정한 서버·프로젝트는 60초 동안 다시 묻지 않는다(폴링마다 두 번 부르지 않게). */
(function () {
  'use strict';
  if (typeof window === 'undefined' || window.DeployLogTail) return;
  const LEGACY_RECHECK_MS = 60000;
  const states = new Map();

  async function getJson(url) {
    const response = await fetch(url, { headers: { Accept: 'application/json' } });
    let body = null;
    try { body = await response.json(); } catch (ignored) { /* non-JSON */ }
    if (!response.ok || !body || body.success === false) {
      const error = new Error((body && body.message) || '로그를 가져오지 못했습니다.');
      error.status = response.status;
      throw error;
    }
    return body.data || {};
  }

  async function legacy(serverId, projectId, lines, reason) {
    const data = await getJson('/api/v1/operator/servers/' + encodeURIComponent(serverId) + '/container-log?projectId='
      + encodeURIComponent(projectId) + '&lines=' + encodeURIComponent(lines));
    return Object.assign({}, data, { mode: 'legacy', legacyReason: reason || null });
  }

  async function poll(serverId, projectId, lines) {
    const max = Math.max(1, Math.min(Number(lines) || 300, 1000));
    const key = serverId + '|' + projectId;
    let state = states.get(key);
    if (!state) { state = { epoch: null, afterSeq: 0, lines: [], legacyUntil: 0, reason: null }; states.set(key, state); }
    if (Date.now() < state.legacyUntil) return legacy(serverId, projectId, max, state.reason);
    let data = null;
    try {
      const query = new URLSearchParams({ serverId: String(serverId), projectId: String(projectId), afterSeq: String(state.afterSeq), limit: String(max) });
      if (state.epoch) query.set('epoch', state.epoch);
      data = await getJson('/api/v1/logs/tail?' + query.toString());
    } catch (error) {
      if (error && error.status === 403) throw error;
      data = null;
    }
    if (!data || data.collected !== true) {
      state.legacyUntil = Date.now() + LEGACY_RECHECK_MS;
      state.reason = data && data.reasonLabel ? data.reasonLabel : null;
      return legacy(serverId, projectId, max, state.reason);
    }
    if (data.epoch !== state.epoch) { state.lines = []; state.epoch = data.epoch; }
    state.afterSeq = data.lastSeq || 0;
    const containers = new Set();
    for (const line of data.lines || []) {
      state.lines.push(String(line.message == null ? '' : line.message));
      if (line.container) containers.add(line.container);
    }
    if (state.lines.length > max) state.lines = state.lines.slice(-max);
    if (containers.size) state.container = Array.from(containers).join(', ');
    return { ok: true, supported: true, mode: 'central', text: state.lines.join('\n'), container: state.container || '', lagSec: data.lagSec };
  }

  function reset(serverId, projectId) { states.delete(serverId + '|' + projectId); }

  /** 화면 메타 줄에 덧붙일 문구: 구형 대체 배지·수집 지연. */
  function badge(data) {
    if (!data) return '';
    if (data.mode === 'legacy') return '실시간 원격 조회(구형)' + (data.legacyReason ? ' · ' + data.legacyReason : '');
    if (data.mode === 'central') return '중앙 수집' + (data.lagSec != null && data.lagSec > 5 ? ' · 수집 지연 ' + data.lagSec + '초' : '');
    return '';
  }

  window.DeployLogTail = { poll, reset, badge };
}());
