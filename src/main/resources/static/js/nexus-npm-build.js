/* npm 전용 hosted/읽기 group 연결. 인증 토큰은 브라우저에서 입력/전송하지 않는다. */
(function(){
 'use strict';
 const root=document.getElementById('nxdnpm'),project=document.getElementById('nxd-project');
 if(!root||!project)return;
 const el=name=>document.getElementById('nxnpm-'+name);
 let generation=0,canManage=false,nextCursor='',catalogSequence=0,catalogQuery='',deleteInfo={},deleteSequence=0;
 const current=ctx=>root.isConnected&&ctx.generation===generation&&ctx.projectId===project.value;
 const context=()=>({projectId:project.value,generation});
 const base=ctx=>'/api/v1/nexus/deploy-projects/'+encodeURIComponent(ctx.projectId)+'/dependencies/npm-build';
 async function request(ctx,suffix,body,common=false){
  if(!current(ctx))throw Error('프로젝트 선택이 바뀌었습니다.');
  const token=document.querySelector('meta[name="_csrf"]')?.content,header=document.querySelector('meta[name="_csrf_header"]')?.content;
  const route=common?base(ctx).replace(/\/npm-build$/,''):base(ctx);
  const response=await fetch(route+suffix,{method:body?'POST':'GET',cache:'no-store',headers:body?{'Content-Type':'application/json',...(token&&header?{[header]:token}:{})}:{},...(body?{body:JSON.stringify(body)}:{})});
  const result=await response.json();if(!current(ctx))throw Error('프로젝트 선택이 바뀌었습니다.');if(!response.ok||!result.success)throw Error(result.message||'npm 작업을 처리하지 못했습니다.');return result.data;
 }
 const node=(tag,text)=>{const value=document.createElement(tag);if(text!=null)value.textContent=text;return value;};
 // r17 U12: Nexus npm 자산은 SHA-256 을 주지 않는 경우가 많다. "확인 불가" 대신 실제 제공된 checksum 을 보인다.
 const npmChecksum=checksum=>checksum?.sha256?'SHA-256 '+checksum.sha256
  :checksum?.sha512?'SHA-512 '+checksum.sha512+' (Nexus 가 SHA-256 미제공)'
  :checksum?.sha1?'SHA-1 '+checksum.sha1+' (Nexus 가 SHA-256 미제공)':'Nexus 가 checksum 을 제공하지 않음';
 const packageName=(group,name)=>String(name||'').startsWith('@')||!group?name:(String(group).startsWith('@')?group:'@'+group)+'/'+name;
 const ask=(title,description)=>new Promise(resolve=>openPrompt(title,description,{label:'사유',maxLength:500,onCancel:()=>resolve(null)},resolve));
 const confirmDelete=description=>new Promise(resolve=>openConfirm('npm 버전 삭제 승인',description,()=>resolve(true),()=>resolve(false),()=>resolve(false)));
 function actionButton(label,ctx,handler){
  const button=node('button',label);button.type='button';button.className='btn btn-ghost btn-sm';
  button.addEventListener('click',async()=>{if(button.disabled||!current(ctx))return;button.disabled=true;
   try{await handler();}catch(error){if(current(ctx))el('status').textContent=error.message;}
   finally{if(current(ctx))button.disabled=false;}
  });return button;
 }
 async function deleteAction(ctx,row,path,body={}){
  await request(ctx,'/delete-requests/'+encodeURIComponent(row.id)+path,body,true);await loadDeletes(ctx);
 }
 async function requestDelete(ctx,component){
  const reason=await ask('npm 버전 삭제 승인 요청',component.repository+' / '+packageName(component.group,component.name)+'@'+component.version+'\n실제 component '+component.id+'의 버전 전체를 삭제합니다. 다른 버전은 삭제하지 않습니다. 사용 관계와 공용 영향을 검토해야 합니다.');
  if(reason==null||!current(ctx))return;
  await request(ctx,'/delete-requests',{repository:component.repository,componentId:component.id,targetKind:'NPM_VERSION',assetId:null,reason},true);
  el('status').textContent='npm 버전 삭제 승인을 요청했습니다.';await loadDeletes(ctx);
 }
 async function approveDelete(ctx,row){
  const files=(row.inventory||[]).map(asset=>asset.path+' · '+asset.size+' B · SHA-256 '+(asset.sha256||'확인 불가')).join('\n');
  const policy=row.policy||{};
  const confirmed=await confirmDelete('저장소 '+row.repository+' / component '+row.componentId+'\nfingerprint '+row.contentsFingerprint+'\n삭제할 파일:\n'+files+'\n\n'+(policy.usageNotice||'사용 관계는 완전히 확인되지 않았습니다.')+'\n'+(policy.impact||[]).join('\n')+'\n위 미확인·공용 영향을 검토했습니다. 삭제 직전 내용이 같을 때만 실행합니다.');
  if(confirmed&&current(ctx))await deleteAction(ctx,row,'/approve',{expectedFingerprint:row.contentsFingerprint,acknowledgeUnknownUsage:true});
 }
 // r19 R11: 삭제 요청 상태를 Maven 표(nexus-dependency-catalog.js)와 같은 한국어로 보인다.
 const DELETE_STATUS={PENDING_APPROVAL:'승인 대기',APPROVED:'승인됨',DELETING:'삭제 중',COMPLETED:'삭제 완료(원격 부재 확인)',
  REJECTED:'반려됨',CANCELLED:'취소됨',STALE:'대상 변경으로 중단',BLOCKED:'보호 정책으로 중단',FAILED:'실패',
  VERIFY_REQUIRED:'결과 미확정 · 결과 확인 필요'};
 async function loadDeletes(ctx=context()){
  if(!ctx.projectId)return;
  const sequence=++deleteSequence,data=await request(ctx,'/delete-requests',undefined,true);
  if(!current(ctx)||sequence!==deleteSequence)return;deleteInfo=data;el('requests').replaceChildren();
  const rows=(data.requests||[]).filter(row=>row.targetKind==='NPM_VERSION'),me=Number(data.userId);
  if(!rows.length){const row=node('tr'),cell=node('td','npm 삭제 요청이 없습니다.');cell.colSpan=5;row.append(cell);el('requests').append(row);}
  rows.forEach(row=>{
   const tr=node('tr'),actions=node('td');
   tr.append(node('td',packageName(row.groupId,row.artifactId)+'@'+row.version+' · '+row.repository),
    node('td',(row.inventory||[]).length+'개 파일 · '+row.contentsFingerprint),node('td',row.reason),node('td',(DELETE_STATUS[row.status]||row.status)+(row.message?' · '+row.message:'')));
   if(row.status==='PENDING_APPROVAL'&&data.canApprove&&me!==Number(row.requesterId)){
    actions.append(actionButton('승인·삭제',ctx,()=>approveDelete(ctx,row)),actionButton('반려',ctx,async()=>{const reason=await ask('npm 삭제 반려','반려 사유는 요청자와 감사 기록에 남습니다.');if(reason!=null&&current(ctx))await deleteAction(ctx,row,'/reject',{reason});}));
   }
   if(row.status==='PENDING_APPROVAL'&&me===Number(row.requesterId))actions.append(actionButton('취소',ctx,()=>deleteAction(ctx,row,'/cancel')));
   if(row.status==='VERIFY_REQUIRED'&&(data.canRequest||data.canApprove))actions.append(actionButton('결과 확인',ctx,()=>deleteAction(ctx,row,'/verify')));
   tr.append(actions);el('requests').append(tr);
  });
 }
 async function load(){
  generation++;catalogSequence++;deleteSequence++;deleteInfo={};nextCursor='';el('rows').replaceChildren();el('requests').replaceChildren();el('more').disabled=true;const ctx=context();canManage=false;el('apply').disabled=true;el('hosted').value='';el('read').value='';
  if(!ctx.projectId)return;
  try{const data=await request(ctx,'');if(!current(ctx))return;
   canManage=data.canManage===true;el('hosted').value=data.binding.hosted||'';el('read').value=data.binding.readRepository||'';
   el('repositories').replaceChildren(...data.repositories.map(row=>{const option=document.createElement('option');option.value=row.name;return option;}));
   el('apply').disabled=!canManage;el('status').textContent=data.binding.registryUrl||'npm hosted와 읽기 hosted/group을 선택하세요.';
  }catch(error){if(current(ctx))el('status').textContent=error.message;}
  if(current(ctx))try{await loadDeletes(ctx);}catch(error){if(current(ctx))el('status').textContent=error.message;}
 }
 async function catalog(more){
  const ctx=context();if(!ctx.projectId)return;
  const sequence=++catalogSequence;
  if(!more){catalogQuery=el('query').value.trim();nextCursor='';el('rows').replaceChildren();}
  else if(!nextCursor)return;
  el('more').disabled=true;
  try{
   await loadDeletes(ctx);
   const data=await request(ctx,'/components?q='+encodeURIComponent(catalogQuery)+(nextCursor?'&cursor='+encodeURIComponent(nextCursor):''));
   if(!current(ctx)||sequence!==catalogSequence)return;
   data.items.forEach(item=>{
    const row=document.createElement('tr'),name=document.createElement('td'),version=document.createElement('td'),assets=document.createElement('td');
    name.textContent=packageName(item.group,item.name);version.textContent=item.version;
    assets.textContent=(item.assets||[]).map(asset=>asset.path+' · '+(asset.fileSize==null?'크기 확인 불가':asset.fileSize+' B')+' · '+npmChecksum(asset.checksum)).join('\n');
    assets.style&&(assets.style.whiteSpace='pre-wrap');row.append(name,version,assets);
    const actions=node('td');if(data.deleteSupported&&deleteInfo.canRequest)actions.append(actionButton('버전 전체 삭제 요청',ctx,()=>requestDelete(ctx,item)));
    row.append(actions);el('rows').append(row);
   });
   nextCursor=data.nextCursor||'';el('more').disabled=!nextCursor;el('status').textContent=data.repository+' · Nexus 확인 '+((typeof window !== 'undefined' && window.DeployTime)?window.DeployTime.kst(data.observedAt):data.observedAt)+' · '+data.notice;
  }catch(error){if(current(ctx)&&sequence===catalogSequence)el('status').textContent=error.message;}
 }
 function apply(){
  const ctx=context();if(!canManage||!ctx.projectId)return;
  const body={hosted:el('hosted').value.trim(),readRepository:el('read').value.trim(),reason:el('reason').value.trim()};
  if(!body.hosted||!body.readRepository||!body.reason){el('status').textContent='저장소 두 개와 변경 사유를 입력하세요.';return;}
  openConfirm('npm 저장소를 연결할까요?',body.hosted+' → '+body.readRepository+'\n승인된 Node CI가 이 연결을 사용합니다. 기존 GitLab CI는 검토·적용해야 합니다.',async()=>{
   if(!current(ctx))return;el('apply').disabled=true;
   try{const result=await request(ctx,'/apply',body);if(current(ctx))el('status').textContent=result.registryUrl+' · '+(result.message||'연결 저장 완료');}
   catch(error){if(current(ctx))el('status').textContent=error.message;}
   finally{if(current(ctx))el('apply').disabled=!canManage;}
  });
 }
 el('load').addEventListener('click',load);el('apply').addEventListener('click',apply);project.addEventListener('change',load);
 el('search').addEventListener('click',()=>catalog(false));el('more').addEventListener('click',()=>catalog(true));
 el('refresh-deletes').addEventListener('click',async()=>{const ctx=context();try{await loadDeletes(ctx);}catch(error){if(current(ctx))el('status').textContent=error.message;}});
})();
