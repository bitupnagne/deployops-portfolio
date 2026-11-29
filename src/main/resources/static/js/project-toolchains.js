var ProjectToolchains = (function () {
  'use strict';
  const states = new WeakMap(), el = id => document.getElementById(id);
  function state() {
    const page = el('project-data');
    if (!page || !el('project-toolchains')) return null;
    if (!states.has(page)) {
      const s = {page, plan:null, canRequest:false, busy:false, sequence:0, options:{}};
      ['toolchain-family','toolchain-runtime','toolchain-tool','toolchain-base','build-files-component'].forEach(id => {
        el(id)?.addEventListener('change', () => { s.plan=null; s.sequence++; if(id==='toolchain-family') choices(s); buttons(s); });
      });
      states.set(page,s);
    }
    return states.get(page);
  }
  const current = s => el('project-data')===s.page && s.page.isConnected!==false;
  const endpoint = (s,suffix) => '/api/v1/deploy-projects/'+encodeURIComponent(s.page.dataset.id)+'/'+suffix;
  function message(text) { if(el('toolchain-status')) el('toolchain-status').textContent=text; }
  function buttons(s) {
    if(!current(s)) return;
    el('toolchain-preview').disabled=s.busy;
    el('toolchain-request').disabled=s.busy||!s.canRequest||!s.plan||s.plan.reuse==='BLOCKED';
  }
  async function api(url,body) {
    const options=body===undefined?{cache:'no-store'}:{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(body)};
    const response=await csrfFetch(url,options), result=await response.json();
    if(!response.ok||!result.success) throw new Error(result.message||'빌드 환경 요청을 처리하지 못했습니다.');
    return result.data;
  }
  function fill(id,rows) {
    const select=el(id); if(!select) return;
    select.replaceChildren();
    rows.forEach(row => { const option=document.createElement('option'); option.value=String(row.value); option.textContent=row.label; select.append(option); });
  }
  function choices(s) {
    const family=el('toolchain-family').value || s.options.families?.[0]?.family;
    const contract=s.options.families?.find(f=>f.family===family); if(!contract) return;
    const byType=types=>types.flatMap(type=>s.options.materials?.[type]||[])
      .map(m=>({value:m.id,label:m.vendor+' '+m.version+' · '+m.os+'/'+m.arch+' · #'+m.id}));
    fill('toolchain-runtime',byType(contract.jdkTypes));
    fill('toolchain-tool',byType(String(contract.toolType).split('|')));
    el('toolchain-tool').disabled=family==='JDK'||family==='JAVA_RUNTIME';
    fill('toolchain-base',byType(['BASE_IMAGE']));
    if(el('toolchain-runtime-label')) el('toolchain-runtime-label').textContent=family==='NODE'?'Node 버전':'JDK · JRE 버전';
    if(el('toolchain-tool-label')) el('toolchain-tool-label').textContent=family==='NODE'?'npm · Yarn 버전':'도구 버전';
  }
  function selection() {
    const number=id=>el(id)?.value?Number(el(id).value):null;
    return {family:el('toolchain-family').value,componentId:number('build-files-component'),
      jdkMaterialId:number('toolchain-runtime'),toolMaterialId:number('toolchain-tool'),baseMaterialId:number('toolchain-base')};
  }
  const scopeLabel = key => !key||key==='*'?'프로젝트 기본':String(key).startsWith('component:')?'배포 단위 #'+String(key).slice(10):key;
  const kindLabel = kind => kind==='RUNTIME'?'실행 이미지':'빌드 이미지';
  function statusLabel(row) {
    const ready=row.status==='READY'&&row.runnerPreparation==='PREPARED';
    if(ready) return 'Runner 준비 확인 기록 · 실행 전 재확인';
    if(row.status==='READY') return 'Runner 준비 미확인';
    if(row.status==='FAILED'&&row.errorCode==='CANCELLED_BY_ADMIN') return '준비 취소';
    if(row.status==='FAILED') return '준비 실패'+(row.errorCode?' ('+row.errorCode+')':'');
    if(row.status==='STALE') return '준비 완료 · 선택 변경으로 미적용';
    if(row.status==='WAITING') return row.attemptStatus==='PREPARING_RUNNERS'||row.attemptStatus==='APPLYING'?'Runner 준비 확인 중':
      row.attemptStatus==='UNKNOWN'?'생성 결과 확인 중':'빌드 환경 준비 중';
    return '상태 확인 필요';
  }
  function renderBindings(rows) {
    const box=el('toolchain-bindings'); if(!box) return;
    box.replaceChildren();
    if(!rows.length){const empty=document.createElement('p');empty.textContent='적용된 빌드 환경이 없습니다.';box.append(empty);return;}
    rows.forEach(row=>{
      const item=document.createElement('div'), head=document.createElement('p'), ref=document.createElement('p'), spec=document.createElement('p');
      head.textContent=scopeLabel(row.scopeKey)+' · '+kindLabel(row.kind)+' · '+(row.displayName||'')+' · 변경 번호 '+row.generation;
      ref.className='mono';ref.textContent=row.reference||'이미지 정보 없음';
      spec.className='form-hint';spec.textContent='specHash '+(row.specHash||'')+' · Runner 준비는 실행 전 재확인';
      item.append(head,ref,spec);box.append(item);
    });
  }
  function render(s,data) {
    s.canRequest=data.canRequest===true;
    const list=el('toolchain-requests');list.replaceChildren();
    (data.requests||[]).forEach(row=>{
      const item=document.createElement('div'), status=document.createElement('p'), ref=document.createElement('p');
      const ready=row.status==='READY'&&row.runnerPreparation==='PREPARED';
      status.textContent=scopeLabel(row.scopeKey)+' · '+statusLabel(row);
      ref.textContent=(row.verifiedImage||row.specHash||'')+' · '+(ready?
        '확인 시각: '+(row.finishedAt||'기록 없음')+' · cache나 Runner 변경은 다음 실행 전에 다시 확인합니다.':(row.message||''));
      item.append(status,ref);
      if(row.status==='WAITING') {
        const actions=document.createElement('div');
        actions.className='build-config-actions';
        if(s.canRequest) {
          const check=document.createElement('button');check.type='button';check.className='btn btn-ghost';check.textContent='준비 상태 다시 확인';
          check.addEventListener('click',()=>reconcile(row.requestId));actions.append(check);
        }
        if(data.canCancel===true && row.attemptId) {
          const cancel=document.createElement('button');cancel.type='button';cancel.className='btn btn-ghost danger';cancel.textContent='준비 취소';
          cancel.addEventListener('click',()=>confirmCancellation(s,row.attemptId));actions.append(cancel);
        }
        if(actions.childElementCount) item.append(actions);
      }
      list.append(item);
    });
    renderBindings(data.bindings||[]);
    buttons(s);
  }
  // "환경 종류" 선택지: 한글 이름을 앞에 두고 코드는 괄호 안에 보조로 붙인다. 등록되지 않은 종류는 코드 그대로 보인다.
  const FAMILY_LABELS={MAVEN:'Maven 빌드 환경',GRADLE:'Gradle 빌드 환경',NODE:'Node 빌드 환경 · React/Vue',JDK:'Java 개발 도구(JDK)',
    JAVA_RUNTIME:'Java 실행 이미지 · JRE/JDK, 비root',TOMCAT_RUNTIME:'Tomcat 실행 이미지'};
  function familyLabel(family){const name=FAMILY_LABELS[family];return name?name+' ('+family+')':String(family||'');}
  async function load() {
    const s=state();if(!s||s.busy)return;s.busy=true;buttons(s);
    try {
      const [options,data]=await Promise.all([api('/api/v1/toolchains/options'),api(endpoint(s,'toolchain-requests'))]);
      if(!current(s))return;s.options=options;
      fill('toolchain-family',(options.families||[]).map(f=>({value:f.family,label:familyLabel(f.family)})));
      choices(s);render(s,data);s.plan=null;
      message('승인된 Linux 재료를 선택하세요. 실제 Runner에서 digest 실행을 확인한 뒤에만 사용 가능합니다.');
    } catch(e){if(current(s))message(e.message);} finally{s.busy=false;buttons(s);}
  }
  async function preview() {
    const s=state();if(!s||s.busy)return;s.busy=true;s.plan=null;const seq=++s.sequence;buttons(s);
    try {
      const plan=await api(endpoint(s,'toolchain-plans'),selection());
      if(!current(s)||seq!==s.sequence)return;s.plan=plan;
      message(plan.reuse==='BLOCKED'?(plan.materialIssues||[]).join(' / '):
        (plan.reuse==='REUSE'?'기존 검증 이미지 재사용 · Runner 재확인 필요':plan.reuse==='JOIN'?'진행 중인 준비 작업에 참여':'새 조합 이미지 생성 예정')+' · '+plan.displayName);
    } catch(e){if(current(s))message(e.message);} finally{s.busy=false;buttons(s);}
  }
  // 중복 요청 식별자. crypto.randomUUID 는 보안 컨텍스트(HTTPS·localhost)에서만 있으므로 내부 HTTP 화면에서는
  // getRandomValues 로 만든다(server-agent.js 와 같은 방식). 서버 형식: 영문·숫자·._- 8~64자.
  function requestKey() {
    const c=globalThis.crypto;
    if(c&&typeof c.randomUUID==='function') return c.randomUUID();
    if(c&&typeof c.getRandomValues==='function') return Array.from(c.getRandomValues(new Uint8Array(16)),b=>b.toString(16).padStart(2,'0')).join('');
    return 'req-'+Date.now().toString(36)+'-'+Math.random().toString(36).slice(2,12);
  }
  function request() {
    const s=state();if(!s||s.busy||!s.canRequest||!s.plan)return;
    const plan=s.plan, chosen=selection(), seq=s.sequence;
    openPrompt('빌드 환경 준비 요청', (plan.displayName||'선택한 조합')+' · '+scopeLabel(chosen.componentId?'component:'+chosen.componentId:'*')
      +' — 같은 조합 이미지가 있으면 재사용하고, 없으면 중앙 factory에서 생성합니다.',
      {label:'준비 사유',confirmLabel:'준비 요청',maxLength:500}, reason=>submit(s,plan,chosen,seq,reason));
  }
  async function submit(s,plan,chosen,seq,reason) {
    if(!current(s)||s.busy||s.plan!==plan||seq!==s.sequence){message('선택이 바뀌었습니다. 준비 계획을 다시 확인하세요.');return;}
    s.busy=true;buttons(s);
    try {
      await api(endpoint(s,'toolchain-requests'),{selection:chosen,planHash:plan.planHash,expectedGeneration:plan.generation,
        idempotencyKey:requestKey(),reason});
      if(!current(s))return;s.plan=null;render(s,await api(endpoint(s,'toolchain-requests')));
      message('준비를 요청했습니다. 이미지 생성과 Runner 확인 결과를 다시 조회할 수 있습니다.');
    } catch(e){if(current(s))message(e.message);} finally{s.busy=false;buttons(s);}
  }
  async function reconcile(id) {
    const s=state();if(!s||s.busy)return;s.busy=true;buttons(s);
    try {await api('/api/v1/toolchain-requests/'+encodeURIComponent(id)+'/reconcile',{});
      const data=await api(endpoint(s,'toolchain-requests'));if(current(s))render(s,data);
    } catch(e){if(current(s))message(e.message);} finally{s.busy=false;buttons(s);}
  }
  function confirmCancellation(s,attemptId) {
    if(!current(s)||s.busy)return;
    openPrompt('빌드 환경 준비 취소',
      '이 조합을 기다리는 모든 준비 요청이 종료됩니다. 실행 중인 파이프라인은 GitLab에서 별도로 취소하세요.',
      {label:'취소 사유',confirmLabel:'준비 취소',maxLength:500}, reason=>cancelAttempt(s,attemptId,reason));
  }
  async function cancelAttempt(s,attemptId,reason) {
    if(!current(s)||s.busy)return;
    s.busy=true;buttons(s);
    try {
      await api('/api/v1/toolchain-attempts/'+encodeURIComponent(attemptId)+'/cancel',{reason});
      const data=await api(endpoint(s,'toolchain-requests'));
      if(current(s)){render(s,data);message('빌드 환경 준비를 취소했습니다.');}
    } catch(e){if(current(s))message(e.message);} finally{s.busy=false;buttons(s);}
  }
  return {load,preview,request,reconcile,requestKey};
})();
