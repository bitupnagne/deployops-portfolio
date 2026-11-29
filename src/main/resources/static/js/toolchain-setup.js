var ToolchainSetup = (function () {
  'use strict';

  const id = name => document.getElementById(name);
  const value = name => id(name).value.trim();
  const materials = '/api/v1/toolchain-materials';
  const factory = '/api/v1/toolchains/factory-config';
  const runners = '/api/v1/toolchain-runners';
  const STATUS = {PENDING_APPROVAL: '승인 대기', APPROVED: '승인됨', REJECTED: '반려됨'};
  const factoryFields = {projectId: 'tc-factory-project', ref: 'tc-factory-ref', commit: 'tc-factory-commit',
    jobName: 'tc-factory-job', imageRepository: 'tc-factory-registry'};

  // r17 U09: 긴 RAW 경로·SHA-256 은 칸보다 길어 끝이 잘렸다. 마우스를 올리면 전체 값을 보이게 한다.
  for (const name of ['tc-raw-path', 'tc-sha']) {
    const input = typeof document !== 'undefined' && document.getElementById ? document.getElementById(name) : null;
    if (input && input.addEventListener) input.addEventListener('input', () => { input.title = input.value; });
  }

  async function send(path, method = 'GET', body) {
    const options = {method, cache: 'no-store'};
    if (body !== undefined) {
      options.headers = {'Content-Type': 'application/json'};
      options.body = JSON.stringify(body);
    }
    const response = await csrfFetch(path, options);
    const result = await response.json();
    if (!response.ok || !result.success) throw new Error(result.message || '빌드 환경 설정을 처리하지 못했습니다.');
    return result.data;
  }

  function message(text) {
    const status = id('toolchain-setup-status');
    if (status) status.textContent = text;
  }

  async function load() {
    const box = id('toolchain-setup');
    if (!box) return;
    try {
      const data = await send(materials);
      if (id('toolchain-setup') !== box) return;
      const list = id('toolchain-material-list');
      list.replaceChildren();
      for (const row of data.materials) {
        const item = document.createElement('li');
        item.textContent = '#' + row.id + ' · ' + row.materialType + ' ' + row.vendor + ' ' + row.version
          + ' · ' + (STATUS[row.status] || row.status) + ' · ' + row.location;
        if (data.canApprove && row.requesterId !== data.userId && row.status === 'PENDING_APPROVAL') {
          const approve = document.createElement('button');
          approve.className = 'btn btn-ghost';
          approve.type = 'button';
          approve.textContent = '내용 재확인·재료 승인';
          approve.addEventListener('click', () => openPrompt('빌드 재료 승인', '등록된 원본의 SHA-256을 다시 확인합니다.',
            {label: '승인 사유', confirmLabel: '재료 승인', maxLength: 500}, reason => run(async () => {
              await send(materials + '/' + encodeURIComponent(row.id) + '/approve', 'POST', {reason});
            })));
          const reject = document.createElement('button');
          reject.className = 'btn btn-ghost';
          reject.type = 'button';
          reject.textContent = '재료 반려';
          reject.addEventListener('click', () => openPrompt('빌드 재료 반려', '반려한 재료는 옵션에 표시되지 않습니다. 바뀐 입력은 새 revision으로 다시 등록합니다.',
            {label: '반려 사유', confirmLabel: '재료 반려', maxLength: 500}, reason => run(async () => {
              await send(materials + '/' + encodeURIComponent(row.id) + '/reject', 'POST', {reason});
            })));
          item.append(approve, reject);
        }
        list.append(item);
      }
      if (id('tc-factory-project')) {
        const [configuration, bindings] = await Promise.all([send(factory), send(runners)]);
        if (id('toolchain-setup') !== box) return;
        for (const [key, field] of Object.entries(factoryFields)) id(field).value = configuration.config[key] ?? '';
        const list = id('toolchain-runner-list');
        list.replaceChildren();
        for (const row of bindings) {
          const item = document.createElement('li');
          item.textContent = 'Runner #' + row.runnerId + ' · 등록 서버 #' + row.serverId;
          list.append(item);
        }
      }
      message('현재 설정을 불러왔습니다.');
    } catch (error) { message(error.message); }
  }

  async function run(action) {
    try { await action(); await load(); } catch (error) { message(error.message); }
  }

  function register() {
    const form = {materialType: value('tc-material-type'), vendor: value('tc-vendor'),
      version: value('tc-version'), os: 'linux', arch: value('tc-arch'), rawRepository: value('tc-raw-repository'),
      rawPath: value('tc-raw-path'), sha256: value('tc-sha'), registryReference: value('tc-base-reference')};
    openPrompt('빌드 재료 등록', form.materialType + ' ' + form.vendor + ' ' + form.version
      + ' — 서버가 내부 저장소의 실제 파일·digest를 확인한 뒤 다른 승인자의 승인을 기다립니다.',
      {label: '등록 사유', confirmLabel: '재료 등록·검증', maxLength: 500},
      reason => run(() => send(materials, 'POST', {...form, reason})));
  }

  function saveFactory() {
    return run(() => send(factory, 'PUT', Object.fromEntries(Object.entries(factoryFields).map(([key, field]) => [key, value(field)]))));
  }

  function bindRunner() {
    return run(async () => {
      const runnerId = Number(value('tc-runner-id')), serverId = Number(value('tc-server-id'));
      if (![runnerId, serverId].every(number => Number.isSafeInteger(number) && number > 0)) throw new Error('양수 Runner ID와 서버 ID를 입력하세요.');
      const existing = await send(runners);
      await send(runners, 'PUT', [...existing.filter(row => row.runnerId !== runnerId), {runnerId, serverId}]);
    });
  }

  return {load, register, saveFactory, bindRunner};
})();
