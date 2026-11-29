const test=require('node:test');const assert=require('node:assert/strict');const fs=require('node:fs');const vm=require('node:vm');const path=require('node:path');
const source=fs.readFileSync(path.resolve(__dirname,'../../main/resources/static/js/nexus-npm-build.js'),'utf8');
function screen(fetchImpl){
 const node=()=>({children:[],listeners:{},disabled:false,append(...nodes){this.children.push(...nodes);},replaceChildren(...nodes){this.children=nodes;},addEventListener(event,fn){this.listeners[event]=fn;}});
 const listeners={},calls=[];const fields=Object.fromEntries(['project','hosted','read','reason','load','apply','status','repositories','query','search','more','rows','requests','refresh-deletes'].map(k=>[k,{...node(),value:k==='project'?'1':'',addEventListener:(event,fn)=>listeners[k+':'+event]=fn}]));
 const root={isConnected:true};let confirm,prompt;
 const context={document:{getElementById:id=>id==='nxdnpm'?root:id==='nxd-project'?fields.project:fields[id.replace('nxnpm-','')],querySelector:()=>({content:'csrf'}),createElement:node},
 fetch:async(url,options)=>{calls.push({url,options});return fetchImpl(url,options);},openConfirm:(title,description,fn)=>{confirm=fn;},openPrompt:(title,description,options,fn)=>{prompt={options,fn};}};
 vm.createContext(context);vm.runInContext(source,context);return {fields,listeners,calls,confirm:()=>confirm?.(),submitPrompt:value=>prompt.fn(value),cancelPrompt:()=>prompt.options.onCancel()};
}
const response=data=>({ok:true,json:async()=>({success:true,data})});
test('npm link uses a separate binding and shared confirmation without transmitting credentials',async()=>{
 const app=screen(async(_url,options)=>response(options?.method==='POST'?{registryUrl:'https://nexus/repository/npm/'}:{canManage:true,binding:{hosted:'npm-hosted',readRepository:'npm-group'},repositories:[{name:'npm-hosted'}]}));
 await app.listeners['load:click']();app.fields.reason.value='프로젝트 npm 연결';app.listeners['apply:click']();await app.confirm();
 const request=app.calls.find(c=>c.options?.method==='POST');assert.equal(request.url,'/api/v1/nexus/deploy-projects/1/dependencies/npm-build/apply');
 assert.deepEqual(JSON.parse(request.options.body),{hosted:'npm-hosted',readRepository:'npm-group',reason:'프로젝트 npm 연결'});
 assert.doesNotMatch(request.options.body,/password|authToken|DEPLOYOPS_NPM_TOKEN/);
});
test('late npm binding from another project cannot replace current selection',async()=>{
 let finish;const app=screen(async url=>url.includes('/1/')?new Promise(resolve=>finish=resolve):response({canManage:false,binding:{hosted:'project-b',readRepository:'group-b'},repositories:[]}));
 const first=app.listeners['load:click']();app.fields.project.value='2';await app.listeners['project:change']();finish(response({canManage:true,binding:{hosted:'old'},repositories:[]}));await first;
 assert.equal(app.fields.hosted.value,'project-b');assert.equal(app.fields.apply.disabled,true);
});
test('npm catalog uses bound hosted live assets and server cursor without direct delete',async()=>{
 const app=screen(async()=>response({repository:'npm-hosted',observedAt:'now',nextCursor:'CUR',notice:'npm 삭제 미지원',items:[{group:'scope',name:'demo',version:'1.0.0',assets:[{path:'@scope/demo/-/demo-1.0.0.tgz',fileSize:123,checksum:{sha256:'a'.repeat(64)}}]}]}));
 app.fields.query.value='@scope/demo';await app.listeners['search:click']();await app.listeners['more:click']();
 const pages=app.calls.filter(call=>call.url.includes('/components?'));assert.match(pages[0].url,/npm-build\/components\?q=%40scope%2Fdemo$/);assert.match(pages[1].url,/cursor=CUR/);
 assert.equal(app.fields.rows.children.length,2);assert.match(app.fields.rows.children[0].children[2].textContent,/123 B/);
 assert.equal(app.fields.rows.children[0].children[0].textContent,'@scope/demo');
 assert.match(app.fields.status.textContent,/삭제 미지원/);assert.doesNotMatch(source,/method:\s*['"]DELETE|targetKind:\s*['"]ASSET/);
});

const component={id:'real-npm-version',repository:'npm-hosted',name:'@scope/demo',version:'1.0.0',assets:[{id:'real-asset',path:'@scope/demo/-/demo-1.0.0.tgz',fileSize:123,checksum:{sha256:'a'.repeat(64)}}]};
const deletion={id:'delete-id',repository:'npm-hosted',componentId:component.id,targetKind:'NPM_VERSION',artifactId:'@scope/demo',version:'1.0.0',requesterId:10,status:'PENDING_APPROVAL',contentsFingerprint:'f'.repeat(64),inventory:[{path:component.assets[0].path,size:123,sha256:'a'.repeat(64)}],policy:{usageNotice:'사용관계 미확인'},reason:'삭제 사유'};
function buttons(node){return (node.children||[]).flatMap(child=>[...(child.listeners?.click?[child]:[]),...buttons(child)]);}

test('npm deletion requests exactly one whole version through the shared reason modal',async()=>{
 const app=screen(async(url,options)=>response(url.includes('/components?')?{repository:'npm-hosted',items:[component],deleteSupported:true,observedAt:'now',notice:'n'}:
  {requests:[],canRequest:true,canApprove:false,userId:10}));
 await app.listeners['search:click']();const requestButton=buttons(app.fields.rows).find(button=>button.textContent.includes('삭제 요청'));
 const pending=requestButton.listeners.click();assert.equal(app.calls.filter(call=>call.options.method==='POST').length,0);
 app.submitPrompt('사용 종료');await pending;
 const post=app.calls.find(call=>call.options.method==='POST');assert.match(post.url,/\/dependencies\/delete-requests$/);
 assert.deepEqual(JSON.parse(post.options.body),{repository:'npm-hosted',componentId:component.id,targetKind:'NPM_VERSION',assetId:null,reason:'사용 종료'});
});
test('another npm approver confirms the pinned fingerprint and uncertain results only verify',async()=>{
 let requests=[deletion,{...deletion,id:'self',requesterId:20},{...deletion,id:'uncertain',status:'VERIFY_REQUIRED'}];
 const app=screen(async()=>response({requests,canRequest:false,canApprove:true,userId:20}));
 await app.listeners['refresh-deletes:click']();
 const all=buttons(app.fields.requests);assert.equal(all.filter(button=>button.textContent==='승인·삭제').length,1);
 const pending=all.find(button=>button.textContent==='승인·삭제').listeners.click();await app.confirm();await pending;
 const approval=app.calls.find(call=>call.url.endsWith('/delete-id/approve'));
 assert.deepEqual(JSON.parse(approval.options.body),{expectedFingerprint:'f'.repeat(64),acknowledgeUnknownUsage:true});
 await buttons(app.fields.requests).find(button=>button.textContent==='결과 확인').listeners.click();
 assert.equal(app.calls.filter(call=>call.url.endsWith('/uncertain/verify')).length,1);
 assert.equal(app.calls.filter(call=>call.options.method==='DELETE').length,0);
});
test('cancelling the npm deletion reason modal sends no request and releases the button',async()=>{
 const app=screen(async url=>response(url.includes('/components?')?{repository:'npm-hosted',items:[component],deleteSupported:true,observedAt:'now',notice:'n'}:
  {requests:[],canRequest:true,canApprove:false,userId:10}));
 await app.listeners['search:click']();const button=buttons(app.fields.rows).find(button=>button.textContent.includes('삭제 요청'));
 const pending=button.listeners.click();app.cancelPrompt();await pending;
 assert.equal(button.disabled,false);assert.equal(app.calls.filter(call=>call.options.method==='POST').length,0);
});
test('npm deletion requests show the status in Korean like the Maven table (r19 R11)',async()=>{
 const rows=[{...deletion,status:'PENDING_APPROVAL',message:''},{...deletion,id:'done',status:'COMPLETED',message:'원격 부재 확인'}];
 const app=screen(async()=>response({requests:rows,canRequest:false,canApprove:false,userId:30}));
 await app.listeners['refresh-deletes:click']();
 const texts=app.fields.requests.children.flatMap(tr=>tr.children.map(td=>td.textContent));
 assert.ok(texts.includes('승인 대기'),texts.join('|'));
 assert.ok(texts.includes('삭제 완료(원격 부재 확인) · 원격 부재 확인'),texts.join('|'));
 assert.ok(!texts.some(text=>/PENDING_APPROVAL|COMPLETED/.test(text||'')),texts.join('|'));
});
