const test = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

function app(canRequest = true) {
  class Element {
    constructor(tag) { this.tag = tag; this.children = []; this.dataset = {}; this.value = ''; this.textContent = ''; this.disabled = false; this.isConnected = true; }
    append(...children) { this.children.push(...children); }
    get childElementCount() { return this.children.length; }
    replaceChildren(...children) { this.children = children; }
    addEventListener(name, fn) { this[name] = fn; }
  }
  const ids = ['project-data','project-toolchains','toolchain-family','toolchain-runtime','toolchain-tool','toolchain-base',
    'toolchain-status','toolchain-requests','toolchain-bindings','toolchain-preview','toolchain-request','build-files-component'];
  const nodes = Object.fromEntries(ids.map(id => [id, new Element()])); nodes['project-data'].dataset.id = '1';
  const requests = [];
  const payload = { requests: [{requestId:'r1', status:'READY', runnerPreparation:'UNVERIFIED', verifiedImage:'registry/x@sha256:abc'}], canRequest };
  const context = vm.createContext({ document: {getElementById: id => nodes[id], createElement: tag => new Element(tag)},
    crypto:{randomUUID:()=> 'test-request-id'}, showToast:()=>{},
    csrfFetch:async (url, options) => { requests.push({url,options}); return {ok:true,json:async()=>({success:true,data:
      url.includes('/options') ? {families:[{family:'NODE',jdkTypes:['NODE_DIST'],toolType:'NPM_DIST|YARN_DIST'}],materials:{}} : payload})}; }
  });
  context.window=context;
  vm.runInContext(fs.readFileSync(path.resolve(__dirname,'../../main/resources/static/js/project-toolchains.js'),'utf8'), context);
  return {context,nodes,requests,payload};
}

test('unverified historical READY is shown as Runner waiting rather than available', async () => {
  const a=app(); await a.context.ProjectToolchains.load();
  const text=a.nodes['toolchain-requests'].children.map(n=>n.children.map(c=>c.textContent).join(' ')).join(' ');
  assert.match(text,/Runner 준비 미확인/); assert.doesNotMatch(text,/사용 가능/);
});

test('request action requires a current preview and cannot post for a read-only viewer', async () => {
  const a=app(false); await a.context.ProjectToolchains.load(); await a.context.ProjectToolchains.request();
  assert.equal(a.requests.filter(r=>r.options?.method==='POST').length,0);
  assert.equal(a.nodes['toolchain-request'].disabled,true);
});

test('historical successful observation never claims current readiness after cache cleanup', async () => {
  const a=app();a.payload.requests[0].runnerPreparation='PREPARED';a.payload.requests[0].finishedAt='2026-11-22T10:00:00';
  await a.context.ProjectToolchains.load();
  const text=a.nodes['toolchain-requests'].children.map(n=>n.children.map(c=>c.textContent).join(' ')).join(' ');
  assert.match(text,/확인 기록/); assert.match(text,/실행 전 재확인/); assert.doesNotMatch(text,/사용 가능/);
});

function withPrompt(a) {
  const prompts=[]; a.context.openPrompt=(title,content,options,submit)=>prompts.push({title,content,options,submit}); return prompts;
}

test('request reason uses the shared prompt modal and posts plan, generation and reason', async () => {
  const a=app(); const prompts=withPrompt(a); await a.context.ProjectToolchains.load();
  a.payload.planHash='p'.repeat(64);
  const plan={planHash:'p'.repeat(64),generation:3,reuse:'BUILD',displayName:'Gradle 8.5 · JDK 8'};
  const original=a.context.csrfFetch;
  a.context.csrfFetch=async(url,options)=>url.endsWith('toolchain-plans')?{ok:true,json:async()=>({success:true,data:plan})}:original(url,options);
  await a.context.ProjectToolchains.preview();
  await a.context.ProjectToolchains.request();
  assert.equal(prompts.length,1); assert.match(prompts[0].title,/빌드 환경 준비/); assert.equal(prompts[0].options.maxLength,500);
  assert.equal(a.requests.filter(r=>r.url.endsWith('toolchain-requests')&&r.options?.method==='POST').length,0,'no POST before reason');
  await prompts[0].submit('JDK 8 패치 반영');
  const post=a.requests.find(r=>r.url.endsWith('toolchain-requests')&&r.options?.method==='POST');
  const body=JSON.parse(post.options.body);
  assert.equal(body.reason,'JDK 8 패치 반영'); assert.equal(body.planHash,'p'.repeat(64)); assert.equal(body.expectedGeneration,3);
});

test('applied bindings are shown read-only with scope, digest and generation', async () => {
  const a=app();
  a.payload.bindings=[{scopeKey:'*',kind:'BUILD',generation:2,specHash:'s'.repeat(64),reference:'registry/b@sha256:'+'a'.repeat(64),displayName:'Gradle 8.5 · JDK 8',runnerReadiness:'REQUIRES_RECHECK'},
    {scopeKey:'component:7',kind:'BUILD',generation:1,specHash:'t'.repeat(64),reference:'registry/b@sha256:'+'b'.repeat(64),displayName:'Node 22',runnerReadiness:'REQUIRES_RECHECK'}];
  await a.context.ProjectToolchains.load();
  const box=a.nodes['toolchain-bindings'];
  const text=JSON.stringify(box.children.map(n=>n.children.map(c=>c.textContent)));
  assert.match(text,/프로젝트 기본/); assert.match(text,/배포 단위 #7/); assert.match(text,/@sha256:a{64}/); assert.match(text,/변경 번호 2/);
  assert.match(text,/실행 전 재확인/);
  assert.ok(box.children.every(n=>n.children.every(c=>c.tag!=='button'&&c.tag!=='input')),'read-only');
});

test('failed and stale requests are shown in Korean, not raw status codes', async () => {
  const a=app();
  a.payload.requests=[{requestId:'f1',status:'FAILED',errorCode:'PIPELINE_FAILED',message:'factory 실패'},
    {requestId:'s1',status:'STALE',errorCode:'SELECTION_CHANGED',message:'선택 변경'},
    {requestId:'w1',status:'WAITING',attemptStatus:'BUILDING',scopeKey:'component:3'}];
  await a.context.ProjectToolchains.load();
  const text=a.nodes['toolchain-requests'].children.map(n=>n.children.map(c=>c.textContent).join(' ')).join(' | ');
  assert.match(text,/준비 실패/); assert.match(text,/선택 변경으로 미적용/); assert.match(text,/배포 단위 #3/);
  assert.doesNotMatch(text,/\bFAILED\b|\bSTALE\b/);
});

test('only administrator sees cancel for a pending attempt', async () => {
  const rows = [
    {requestId:'waiting', attemptId:'attempt-1', status:'WAITING', attemptStatus:'UNKNOWN'},
    {requestId:'finished', attemptId:'attempt-2', status:'FAILED', attemptStatus:'FAILED'}
  ];
  for (const canCancel of [false, true]) {
    const a=app();
    a.payload.canCancel=canCancel;
    a.payload.requests=rows;
    await a.context.ProjectToolchains.load();
    const cards=a.nodes['toolchain-requests'].children;
    const actions=card=>card.children.flatMap(child=>child.children).map(button=>button.textContent);
    assert.equal(actions(cards[0]).includes('준비 취소'),canCancel);
    assert.equal(actions(cards[1]).includes('준비 취소'),false);
  }
});

test('cancel requests a reason and refreshes the status after confirmation', async () => {
  const a=app();
  const prompts=withPrompt(a);
  const attemptId='attempt-1';
  a.payload.canCancel=true;
  a.payload.requests=[{requestId:'waiting', attemptId, status:'WAITING', attemptStatus:'UNKNOWN'}];
  await a.context.ProjectToolchains.load();

  const button=a.nodes['toolchain-requests'].children[0].children.flatMap(child=>child.children)
    .find(child=>child.textContent==='준비 취소');
  assert.ok(button);
  button.click();
  assert.equal(prompts.length,1);
  assert.match(prompts[0].content,/모든 준비 요청/);
  assert.equal(a.requests.some(request=>request.options?.method==='POST'),false);

  a.payload.requests[0]={requestId:'waiting', attemptId, status:'FAILED', errorCode:'CANCELLED_BY_ADMIN'};
  await prompts[0].submit('Runner 점검 후 다시 요청');
  const post=a.requests.find(request=>request.options?.method==='POST');
  assert.equal(post.url,'/api/v1/toolchain-attempts/'+attemptId+'/cancel');
  assert.deepEqual(JSON.parse(post.options.body),{reason:'Runner 점검 후 다시 요청'});
  assert.match(a.nodes['toolchain-requests'].children[0].children[0].textContent,/준비 취소/);
  assert.match(a.nodes['toolchain-status'].textContent,/취소했습니다/);
});
