/* 대시보드 > AI 로그 브리핑 카드 (r19). 감시가 꺼져 있으면 카드를 숨긴다.
 * "최근 1시간 장애 n건, 오류 n건" + 최근 24시간 안의 처리 안 된 장애 3건. 보는 사람의 프로젝트 권한으로 서버가 거른 값이다.
 * 값은 textContent 로만 넣는다. */
(() => {
  'use strict';
  const card = document.getElementById('dash-log-briefing');
  if (!card) return;
  const script = document.currentScript, content = document.getElementById('content');
  if (script && script.deployPageNavigation !== undefined &&
      (script.deployPageContent !== content || !content || content.deployPageNavigation !== script.deployPageNavigation || !content.contains(card))) return;
  const counts = document.getElementById('dash-lb-counts'), list = document.getElementById('dash-lb-list'), status = document.getElementById('dash-lb-status');

  function el(tag, text, className) {
    const node = document.createElement(tag);
    if (text != null) node.textContent = String(text);
    if (className) node.className = className;
    return node;
  }

  function open(event) {
    if (typeof window.navigate === 'function') {
      event.preventDefault();
      window.navigate('log-briefing', null, { verdict: 'OUTAGE' });
    }
  }

  function render(d) {
    if (!d || d.enabled !== true) { card.hidden = true; return; }
    card.hidden = false;
    const outages = Number(d.outageLastHour || 0), errors = Number(d.errorLastHour || 0);
    counts.textContent = '최근 1시간 장애 ' + outages + '건, 오류 ' + errors + '건';
    card.classList.toggle('lb-card-alert', outages > 0);
    list.replaceChildren();
    const latest = Array.isArray(d.latestOutages) ? d.latestOutages : [];
    if (!latest.length) list.append(el('li', '최근 24시간 동안 처리하지 않은 장애가 없습니다.', 'muted'));
    latest.forEach(row => {
      const item = el('li');
      const link = el('a');
      link.href = '/deploy/log-briefing?verdict=OUTAGE';
      link.addEventListener('click', open);
      link.append(el('strong', '⚠ ' + (row.projectName || '-') + (row.environment ? ' · ' + row.environment : '')));
      link.append(el('span', ' · ' + (row.servers || '-') + ' · ' + String(row.lastSeen || '').slice(5, 16) + ' KST · 심각도 ' + row.severity + ' · ' + (row.statusLabel || '')));
      if (row.reason) link.append(el('div', row.reason, 'lb-card-reason'));
      item.append(link);
      list.append(item);
    });
    const s = d.status || {};
    const parts = [];
    if (s.lastRun) parts.push('마지막 감시 ' + String(s.lastRun.startedAt || '').slice(11, 16) + ' KST');
    if (s.aiLabel) parts.push(s.aiLabel);
    status.textContent = parts.join(' · ');
  }

  fetch('/api/v1/log-briefing/summary', { headers: { Accept: 'application/json' } })
    .then(r => r.json())
    .then(res => { if (res && res.success) render(res.data); })
    .catch(() => {});
  window.DeployLogBriefingCard = { render };
})();
