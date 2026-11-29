var SharedDependencyCache = (function () {
  'use strict';

  const id = name => document.getElementById(name);
  const value = name => id(name)?.value.trim() || '';
  const globalPath = '/api/v1/shared-dependency-cache';
  let generation = 0;

  function project() {
    const page = id('project-data');
    if (!page) throw new Error('프로젝트 상세 화면을 다시 열어 주세요.');
    return {page, componentId: Number(value('build-files-component')) || null,
      path: '/api/v1/deploy-projects/' + encodeURIComponent(page.dataset.id) + '/shared-dependency-cache'};
  }

  function show(message, target = 'shared-cache-status') {
    const element = id(target);
    if (element) element.textContent = message;
  }

  async function send(path, method = 'GET', body) {
    const options = {method, cache: 'no-store'};
    if (body) {
      options.headers = {'Content-Type': 'application/json'};
      options.body = JSON.stringify(body);
    }
    const response = await csrfFetch(path, options);
    const data = await response.json();
    if (!response.ok || !data.success) throw new Error(data.message || '공용 OCI 캐시 요청을 처리하지 못했습니다.');
    return data.data;
  }

  function fill(name, options, selected) {
    const select = id(name);
    if (!select) return;
    select.replaceChildren();
    for (const [key, label] of [['', '선택하세요'], ...options]) {
      const option = document.createElement('option');
      option.value = key;
      option.textContent = label;
      select.append(option);
    }
    if (selected) select.value = selected;
  }

  async function load() {
    const request = ++generation;
    const target = project();
    show('캐시 연결을 조회하는 중입니다.');
    try {
      const data = await send(target.path + (target.componentId ? '?componentId=' + target.componentId : ''));
      if (request !== generation || id('project-data') !== target.page || project().componentId !== target.componentId) return;
      const {choices, plan} = data;
      const scopeKey = target.componentId ? 'component:' + target.componentId : '*';
      const binding = (choices.bindings || []).find(row => row.scopeKey === scopeKey);
      fill('shared-cache-scope', (choices.scopes || []).map(row => [row.scopeId, row.scopeId + ' · ' + row.hostedRepository]), binding?.scopeId);
      fill('shared-cache-batch', (choices.batches || []).map(row => [row.batchId, row.repository + ' · ' + row.batchId]), binding?.batchId);
      show(plan?.message || '빌드 환경과 승인 반입 묶음을 연결한 후 확인할 수 있습니다.');
      const evidence = id('shared-cache-evidence');
      if (!evidence) return;
      evidence.replaceChildren();
      if (plan?.cacheKey) {
        for (const [label, detail] of [['캐시 상태', plan.state], ['캐시 키', plan.cacheKey],
          ['OCI digest', plan.descriptor?.manifestDigest]]) {
          if (!detail) continue;
          const term = document.createElement('dt');
          const description = document.createElement('dd');
          term.textContent = label;
          description.textContent = detail;
          evidence.append(term, description);
        }
      }
    } catch (error) {
      if (request === generation && id('project-data') === target.page) show(error.message);
    }
  }

  async function bind() {
    const target = project();
    try {
      await send(target.path, 'PUT', {componentId: target.componentId, batchId: value('shared-cache-batch'),
        scopeId: value('shared-cache-scope'), reason: value('shared-cache-bind-reason')});
      await load();
    } catch (error) { show(error.message); }
  }

  async function loadWriter() {
    try {
      const config = await send(globalPath + '/writer');
      id('shared-cache-writer-enabled').value = String(config.enabled);
      id('shared-cache-prefix').value = config.repositoryPrefix || '';
      id('shared-cache-docker-hosted').value = config.hostedRepository || '';
      show(config.configured ? '게시 저장소와 인증 설정이 등록되었습니다.' : '게시 저장소와 계정을 입력하세요.', 'shared-cache-writer-status');
    } catch (error) { show(error.message, 'shared-cache-writer-status'); }
  }

  async function saveWriter() {
    try {
      const form = {enabled: value('shared-cache-writer-enabled'), repositoryPrefix: value('shared-cache-prefix'),
        hostedRepository: value('shared-cache-docker-hosted')};
      if (value('shared-cache-writer-user')) form.username = value('shared-cache-writer-user');
      if (id('shared-cache-writer-password').value) form.password = id('shared-cache-writer-password').value;
      await send(globalPath + '/writer', 'PUT', form);
      id('shared-cache-writer-user').value = '';
      id('shared-cache-writer-password').value = '';
      await loadWriter();
    } catch (error) { show(error.message, 'shared-cache-writer-status'); }
  }

  async function saveScope() {
    try {
      const raw = value('shared-cache-projects');
      if (!/^\d+(?:\s*,\s*\d+)*$/.test(raw)) throw new Error('공유 대상 프로젝트 ID를 쉼표로 구분해 입력하세요.');
      await send(globalPath + '/scopes', 'PUT', {scopeId: value('shared-cache-scope-id'), hostedRepository: value('shared-cache-maven-hosted'),
        readEndpoint: value('shared-cache-read-endpoint'), projectIds: raw.split(',').map(Number), reason: value('shared-cache-scope-reason')});
      await load();
    } catch (error) { show(error.message); }
  }

  function invalidate() {
    const scope = value('shared-cache-scope');
    if (!scope) return show('무효화할 공유 범위를 선택하세요.');
    openPrompt('공용 캐시 무효화', scope + ' 범위에서 다음 빌드부터 이전 캐시 사용을 해제합니다.',
      {label: '무효화 사유', confirmLabel: '무효화', maxLength: 500}, async reason => {
        try {
          await send(globalPath + '/scopes/' + encodeURIComponent(scope) + '/invalidate', 'POST', {reason});
          await load();
        } catch (error) { show(error.message); }
      });
  }

  return {load, bind, loadWriter, saveWriter, saveScope, invalidate};
})();
