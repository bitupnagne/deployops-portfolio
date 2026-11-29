package com.portfolio.deployops.service;
import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.repository.*;
import jakarta.annotation.PreDestroy;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;
/** Approved-import authority -> trusted immutable data pack. No project job can publish a shared cache. */
@Service
public class SharedDependencyCacheService {
    private final SharedDependencyCacheRepository repository;
    private final NexusDependencyImportRepository imports;
    private final NexusDependencyUploadService uploads;
    private final NexusMetadataService nexus;
    private final ProjectPermissionService permissions;
    private final DeployComponentRepository components;
    private final ToolchainCatalogRepository toolchains;
    private final ExecutionGuardRepository guard;
    private final SystemSettingService settings;
    private final AuditLogService audit;
    private final TransactionTemplate transaction;
    private final SharedDependencyOciStore store;
    private final ObjectMapper json=new ObjectMapper();
    private final Set<String> local=ConcurrentHashMap.newKeySet();
    private final ExecutorService worker=Executors.newSingleThreadExecutor(r->{
        Thread t=new Thread(r,"shared-dependency-cache");
        t.setDaemon(true);
        return t;
    }
    );
    private final ScheduledExecutorService heartbeat=Executors.newSingleThreadScheduledExecutor(r->{
        Thread t=new Thread(r,"shared-cache-lease");
        t.setDaemon(true);
        return t;
    }
    );
    public SharedDependencyCacheService(SharedDependencyCacheRepository repository,NexusDependencyImportRepository imports,
    NexusDependencyUploadService uploads,NexusMetadataService nexus,ProjectPermissionService permissions,
    DeployComponentRepository components,ToolchainCatalogRepository toolchains,ExecutionGuardRepository guard,
    SystemSettingService settings,AuditLogService audit,TransactionTemplate transaction,SharedDependencyOciStore store){
        this.repository=repository;
        this.imports=imports;
        this.uploads=uploads;
        this.nexus=nexus;
        this.permissions=permissions;
        this.components=components;
        this.toolchains=toolchains;
        this.guard=guard;
        this.settings=settings;
        this.audit=audit;
        this.transaction=transaction;
        this.store=store;
    }
    public record ScopeForm(String scopeId,String hostedRepository,String readEndpoint,List<Long> projectIds,String reason){
    }
    public record ScopeView(String scopeId,String hostedRepository,String readEndpoint,long generation,boolean active,List<Long> projectIds){
    }
    public record BindingForm(Long componentId,String batchId,String scopeId,String reason){
    }
    public record BindingView(Long projectId,String scopeKey,String batchId,String scopeId,long scopeGeneration,String manifestHash){
    }
    public record BatchChoice(String batchId,Long projectId,String repository,String format,String manifestHash,long totalBytes,int fileCount){
    }
    public record Choices(List<ScopeView> scopes,List<BatchChoice> batches,List<BindingView> bindings){
    }
    public record CachePlan(Long projectId,Long componentId,String state,String cacheKey,String contentHash,String scopeId,
    long scopeGeneration,String format,String batchId,String builderReference,String platform,String message,SharedDependencyCacheDescriptor descriptor){
    }
    public SharedDependencyOciStore.WriterConfig writerConfig(){
        return store.writerConfig();
    }
    public SharedDependencyOciStore.WriterConfig configureWriter(Map<String,String> values,SecurityUserDetails actor){
        admin(actor);
        if(values==null||!Set.of("enabled","repositoryPrefix","hostedRepository","username","password").containsAll(values.keySet()))throw bad("캐시 writer 설정을 확인하세요.");
        Map<String,String> saved=new LinkedHashMap<>();
        Map.of("enabled","dependency.cache.enabled","repositoryPrefix","dependency.cache.registry.repository-prefix","hostedRepository","dependency.cache.registry.hosted-repository","username","dependency.cache.registry.username","password","dependency.cache.registry.password").forEach((field,key)->{
            if(values.containsKey(field))saved.put(key,values.get(field));
        }
        );
        if(saved.containsKey("dependency.cache.enabled")&&!Set.of("true","false").contains(saved.get("dependency.cache.enabled")))throw bad("enabled는 true/false입니다.");
        String prefix=values.getOrDefault("repositoryPrefix",writerConfig().repositoryPrefix());
        if(!prefix.isBlank()&&(!prefix.matches("[a-z0-9.-]+(:[0-9]{1,5})?(/[a-z0-9._-]{1,64}){1,4}")||!prefix.substring(0,prefix.indexOf('/')).equals(settings.get("nexus.registry","").replaceAll("^https?://","").replaceAll("/$",""))))throw bad("설정된 내부 Nexus Registry의 전용 캐시 prefix가 필요합니다.");
        transaction.executeWithoutResult(tx -> {
            lock();
            if (saved.entrySet().stream().anyMatch(entry -> !Set.of("dependency.cache.registry.username","dependency.cache.registry.password").contains(entry.getKey())
                && !Objects.equals(entry.getValue(),settings.get(entry.getKey(),"dependency.cache.enabled".equals(entry.getKey())?"false":"")))) {
                assertNoUncertainPublication(null);
            }
            audit.recordCurrentRequired("SHARED_CACHE_WRITER_CONFIG","DependencyCache","writer","writer 설정 변경(비밀값 제외)",AuditResult.SUCCESS);
            settings.saveAll("dependency-cache",saved);
        });
        return writerConfig();
    }
    public ScopeView configureScope(ScopeForm form,SecurityUserDetails actor){
        admin(actor);
        reason(form==null?null:form.reason());
        if(form.scopeId()==null||!form.scopeId().matches("[A-Za-z0-9._-]{1,80}")||form.scopeId().matches("(?i)project-[0-9]+")||form.projectIds()==null||form.projectIds().isEmpty()||form.projectIds().size()>100||new HashSet<>(form.projectIds()).size()!=form.projectIds().size())throw bad("접근 범위와 프로젝트를 확인하세요. project-숫자 형식은 프로젝트 전용 범위에 사용됩니다.");
        try {
            nexus.assertDependencyRepository(form.hostedRepository(),"maven2");
        }
        catch(Exception unavailable){
            throw bad("공용 hosted의 불변 RELEASE 정책을 확인하지 못했습니다.");
        }
        String endpoint=endpoint(form.hostedRepository());
        if(!endpoint.equals(form.readEndpoint()))throw bad("승인된 공용 hosted의 설정된 내부 읽기 endpoint만 사용할 수 있습니다. 읽기 주소에 "+endpoint+" 를 넣으세요(입력: "+(form.readEndpoint()==null||form.readEndpoint().isBlank()?"비어 있음":form.readEndpoint().substring(0,Math.min(200,form.readEndpoint().length())))+").");
        Map<Long,String> members=new TreeMap<>();
        for(Long project:form.projectIds()){
            if(project==null||project<=0||!connected(project,form.hostedRepository()))throw bad("모든 프로젝트를 같은 hosted 읽기 경로에 먼저 연결하세요.");
            members.put(project,memberGeneration(project));
        }
        return transaction.execute(tx->{
            lock();
            var prior=repository.scope(form.scopeId());
            if(prior!=null&&!prior.scopeId().equals(form.scopeId()))throw bad("기존 공유 범위 이름의 대소문자를 그대로 입력하세요.");
            assertNoUncertainPublication(form.scopeId());
            if(prior!=null)repository.invalidate(prior.scopeId());
            var value=new SharedDependencyCacheRepository.Scope(form.scopeId(),form.hostedRepository(),endpoint,prior==null?1:prior.generation()+1,true);
            audit.recordCurrentRequired("SHARED_CACHE_SCOPE_APPROVE","DependencyCache",form.scopeId(),"hosted="+form.hostedRepository()+" projects="+members.keySet()+" reason="+form.reason(),AuditResult.SUCCESS);
            repository.saveScope(value,members);
            return view(value);
        }
        );
    }
    public BindingView bind(Long projectId,BindingForm form,SecurityUserDetails actor){
        requestPermission(actor,projectId);
        if(form==null)throw bad("캐시 선택이 없습니다.");
        reason(form.reason());
        component(projectId,form.componentId());
        return transaction.execute(tx->{
            lock();
            var batch=approved(form.batchId());
            if(!"maven2".equals(batch.getRepositoryFormat()))throw bad("공유 OCI는 현재 Maven/Gradle Maven-layout만 지원합니다. npm은 Nexus와 기존 job cache를 사용합니다.");
            var scope=scopeForBinding(projectId,form.scopeId(),batch);
            checkMember(scope,projectId);
            checkMember(scope,batch.getProjectId());
            if(!scope.hostedRepository().equals(batch.getRepositoryName())||!nexus.dependencyBaseUrl().equals(batch.getNexusBaseUrl()))throw bad("승인 batch의 실제 hosted와 접근 범위가 다릅니다.");
            var value=new SharedDependencyCacheRepository.Binding(projectId,ProjectToolchainBinding.scopeKey(form.componentId()),batch.getId(),scope.scopeId(),scope.generation(),batch.getManifestHash(),batch.getApprovedPreflightHash());
            repository.bind(value);
            audit.recordCurrentRequired("SHARED_CACHE_SELECT","DependencyCache",projectId+":"+value.scopeKey(),"batch="+batch.getId()+" manifest="+batch.getManifestHash()+" scope="+scope.scopeId()+" reason="+form.reason(),AuditResult.SUCCESS);
            return view(value);
        }
        );
    }
    private SharedDependencyCacheRepository.Scope scopeForBinding(Long project,String requested,NexusDependencyImportBatch batch){
        if(requested!=null&&!requested.isBlank()){
            var value=repository.scope(requested);
            if(value==null)throw bad("승인된 접근 범위가 없습니다.");
            return value;
        }
        if(!project.equals(batch.getProjectId())||!connected(project,batch.getRepositoryName()))throw bad("자기 프로젝트의 승인 batch를 선택하세요.");
        String id="project-"+project;
        var value=repository.scope(id);
        String readEndpoint=endpoint(batch.getRepositoryName());
        String generation=memberGeneration(project);
        if(value==null||!repository.members(id).equals(List.of(project))){
            if(value!=null)throw bad("프로젝트 전용 범위 이름을 기존 공유 범위가 사용 중입니다.");
        }else if(value.active()&&value.hostedRepository().equals(batch.getRepositoryName())&&value.readEndpoint().equals(readEndpoint)
            &&Objects.equals(repository.memberGeneration(id,project),generation)){
            return value;
        }else{
            assertNoUncertainPublication(id);
            repository.invalidate(id);
        }
        value=new SharedDependencyCacheRepository.Scope(id,batch.getRepositoryName(),readEndpoint,value==null?1:value.generation()+1,true);
        repository.saveScope(value,Map.of(project,generation));
        return value;
    }
    public Choices listChoices(Long project,SecurityUserDetails actor){
        permissions.assertPermission(actor,project,ProjectPermissionType.PROJECT_VIEW);
        List<ScopeView> scopes=new ArrayList<>();
        Set<Long> projects=new TreeSet<>();
        projects.add(project);
        for(var scope:repository.scopes(project)){
            try{
                checkMember(scope,project);
                scopes.add(view(scope));
                projects.addAll(repository.members(scope.scopeId()));
            }
            catch(RuntimeException stale){
            }
        }
        Map<String,BatchChoice> choices=new TreeMap<>();
        for(Long owner:projects)for(var batch:imports.recentBatches(owner)){
            try{
                approved(batch.getId());
                if(!"maven2".equals(batch.getRepositoryFormat()))continue;
                boolean visible=owner.equals(project)||scopes.stream().anyMatch(s->s.projectIds().contains(owner)&&s.hostedRepository().equals(batch.getRepositoryName()));
                if(visible)choices.put(batch.getId(),new BatchChoice(batch.getId(),owner,batch.getRepositoryName(),batch.getRepositoryFormat(),batch.getManifestHash(),batch.getTotalBytes(),batch.getFileCount()));
            }
            catch(RuntimeException incomplete){
            }
        }
        return new Choices(scopes,List.copyOf(choices.values()),repository.bindings(project).stream().map(SharedDependencyCacheService::view).toList());
    }
    public CachePlan plan(Long project,Long componentId,String builder,String platform){
        var binding=repository.binding(project,ProjectToolchainBinding.scopeKey(componentId));
        if(binding==null&&componentId!=null)binding=repository.binding(project,"*");
        if(binding==null)return empty(project,componentId,"DISABLED","선택한 승인 반입 batch가 없습니다.",builder,platform);
        if(!writerConfig().configured())return empty(project,componentId,"DISABLED","공유 OCI writer 설정이 없어 Nexus에서 빌드합니다.",builder,platform);
        try{
            component(project,componentId);
            var scope=repository.scope(binding.scopeId());
            checkMember(scope,project);
            var batch=approved(binding.batchId());
            checkMember(scope,batch.getProjectId());
            if(binding.scopeGeneration()!=scope.generation()||!binding.manifestHash().equals(batch.getManifestHash())||!binding.approvedPreflightHash().equals(batch.getApprovedPreflightHash())||!scope.hostedRepository().equals(batch.getRepositoryName())||!scope.readEndpoint().equals(endpoint(scope.hostedRepository()))||!nexus.dependencyBaseUrl().equals(batch.getNexusBaseUrl()))throw bad("캐시 승인 범위/반입 증적이 변경됐습니다.");
            var image=toolchains.images().stream().filter(i->i.reference().equals(builder)&&i.getPlatform().equals(platform)).findFirst().orElseThrow(()->bad("고정된 builder digest와 플랫폼을 확인하세요."));
            if(!Set.of("MAVEN","GRADLE").contains(image.getFamily())||!"maven2".equals(batch.getRepositoryFormat()))return empty(project,componentId,"UNSUPPORTED_FORMAT","공유 OCI는 Maven/Gradle Maven-layout만 지원합니다.",builder,platform);
            var spec=new SharedDependencyPack.Spec(scope.scopeId(),scope.generation(),"maven2",builder,platform);
            String content=SharedDependencyPack.contentHash(inventory(batch,null)),key=SharedDependencyPack.key(spec,content);
            var entry=repository.entry(key);
            String state=entry==null?"MISS":entry.state();
            SharedDependencyCacheDescriptor descriptor=null;
            if(entry!=null&&"READY".equals(state)){
                descriptor=json.readValue(entry.descriptorJson(),SharedDependencyCacheDescriptor.class);
                if(!key.equals(descriptor.cacheKey())||!content.equals(descriptor.contentHash())||!store.repository(scope.scopeId()).equals(descriptor.repository())){
                    descriptor=null;
                    state="STALE";
                }
                else state="HIT";
            }
            return new CachePlan(project,componentId,state,key,content,scope.scopeId(),scope.generation(),"maven2",batch.getId(),builder,platform,("HIT".equals(state)?"검증된 공용 의존성 OCI":"Nexus fallback · 캐시 "+state)+artifactWarning(batch),descriptor);
        }
        catch(RuntimeException stale){
            return empty(project,componentId,"STALE","승인 반입/접근 범위/설정 확인 필요 · Nexus fallback",builder,platform);
        }
    }
    public CachePlan plan(Long project,Long component,String builder,String platform,SecurityUserDetails actor){
        permissions.assertPermission(actor,project,ProjectPermissionType.PROJECT_VIEW);
        return plan(project,component,builder,platform);
    }
    public CachePlan request(CachePlan proposed){
        if(proposed==null||proposed.cacheKey()==null)return proposed;
        CachePlan current=plan(proposed.projectId(),proposed.componentId(),proposed.builderReference(),proposed.platform());
        if(!Objects.equals(proposed.cacheKey(),current.cacheKey()))throw bad("승인 캐시 선택이 변경됐습니다.");
        if("HIT".equals(current.state()))return current;
        if(Set.of("MISS","FAILED").contains(current.state()))transaction.executeWithoutResult(tx->{
            lock();
            CachePlan recheck=plan(proposed.projectId(),proposed.componentId(),proposed.builderReference(),proposed.platform());
            if(!proposed.cacheKey().equals(recheck.cacheKey()))throw bad("캐시 선택 변경");
            var existing=repository.entry(recheck.cacheKey());
            if(existing!=null){
                if(repository.retryFailed(recheck.cacheKey(),recheck.batchId(),LocalDateTime.now())){
                    audit.record(AutomaticDispatchService.SYSTEM_ACTOR,"SHARED_CACHE_RETRY","DependencyCache",recheck.cacheKey(),"batch="+recheck.batchId()+" scope="+recheck.scopeId(),AuditResult.SUCCESS,"(system)");
                }
                return;
            }
            audit.record(AutomaticDispatchService.SYSTEM_ACTOR,"SHARED_CACHE_PREPARE","DependencyCache",current.cacheKey(),"batch="+current.batchId()+" scope="+current.scopeId(),AuditResult.SUCCESS,"(system)");
            var entry=new SharedDependencyCacheRepository.Entry(current.cacheKey(),current.scopeId(),current.scopeGeneration(),current.contentHash(),current.builderReference(),current.platform(),current.batchId(),"QUEUED",null,null,null,null);
            try{
                repository.insert(entry);
            }
            catch(DuplicateKeyException exists){
                return;
            }
            var batch=approved(current.batchId());
            for(var item:imports.items(batch.getId()))repository.addRef(current.cacheKey(),batch.getRepositoryName(),item.getTargetPath(),item.getSha256(),item.getSizeBytes());
        }
        );
        enqueue(current.cacheKey());
        return plan(current.projectId(),current.componentId(),current.builderReference(),current.platform());
    }
    public CachePlan status(Long project,String key,SecurityUserDetails actor){
        permissions.assertPermission(actor,project,ProjectPermissionType.PROJECT_VIEW);
        var entry=repository.entry(key);
        if(entry==null)throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        for(var binding:repository.bindings(project)){
            var component="*".equals(binding.scopeKey())?null:Long.valueOf(binding.scopeKey().substring("component:".length()));
            var plan=plan(project,component,entry.builderReference(),entry.platform());
            if(key.equals(plan.cacheKey()))return plan;
        }
        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    public void invalidate(String scope,String reason,SecurityUserDetails actor){
        admin(actor);
        reason(reason);
        transaction.executeWithoutResult(tx->{
            lock();
            assertNoUncertainPublication(scope);
            repository.invalidate(scope);
            audit.recordCurrentRequired("SHARED_CACHE_INVALIDATE","DependencyCache",scope,reason,AuditResult.SUCCESS);
        }
        );
    }
    public void assertDeletionAllowed(String hosted,List<String> paths){
        for(String path:paths)if(repository.protects(hosted,path))throw new ResponseStatusException(HttpStatus.CONFLICT,"공유 의존성 캐시가 이 파일을 참조합니다. 접근 범위 캐시를 먼저 무효화한 뒤 삭제를 승인하세요.");
    }
    @Scheduled(fixedDelayString="${deployops.dependency-cache.poll-ms:15000}") public void poll(){
        for(String key:repository.due())enqueue(key);
    }
    private void enqueue(String key){
        if(local.add(key))worker.submit(()->{
            try{
                reconcile(key);
            }
            finally{
                local.remove(key);
            }
        }
        );
    }
    public void reconcile(String key){
        String owner=UUID.randomUUID().toString();
        Boolean claimed = transaction.execute(tx -> {
            lock();
            return repository.claim(key,owner,LocalDateTime.now())==1;
        });
        if(!Boolean.TRUE.equals(claimed))return;
        var leaseLost = new java.util.concurrent.atomic.AtomicBoolean();
        var renewal=heartbeat.scheduleAtFixedRate(()-> {
            if(repository.heartbeat(key,owner)!=1)leaseLost.set(true);
        },30,30,TimeUnit.SECONDS);
        Runnable progress = () -> {
            if(leaseLost.get()||Thread.currentThread().isInterrupted())throw new IllegalStateException("Cache worker lease lost");
        };
        Path work=null;
        boolean startedPublication=false;
        try{
            var entry=repository.entry(key);
            if(publicationUncertain(entry.state())){
                var descriptor=json.readValue(entry.descriptorJson(),SharedDependencyCacheDescriptor.class);
                if(!key.equals(descriptor.cacheKey())||!entry.scopeId().equals(descriptor.scopeId())
                    ||!entry.contentHash().equals(descriptor.contentHash())||!entry.builderReference().equals(descriptor.builderReference())
                    ||!entry.platform().equals(descriptor.platform())||!store.repository(entry.scopeId()).equals(descriptor.repository())){
                    throw new IllegalStateException("Cache publication evidence mismatch");
                }
                if(store.verify(descriptor,true,progress)){
                    repository.state(key,owner,entry.state(),"READY",null,"검증된 data-only OCI 게시 완료");
                }else if(repository.publicationSettled(key,owner,LocalDateTime.now())){
                    repository.state(key,owner,entry.state(),"FAILED",null,"Nexus에서 캐시 manifest 없음 확인 · 다음 빌드에서 재시도");
                }
                return;
            }
            var scope=repository.scope(entry.scopeId());
            if(scope==null||scope.generation()!=entry.scopeGeneration())throw bad("캐시 접근 범위가 변경됐습니다.");
            var batch=approved(entry.sourceBatchId());
            checkMember(scope,batch.getProjectId());
            store.assertWriterPolicy();
            Path base=Path.of(System.getProperty("user.dir"),"data","dependency-cache-work").toAbsolutePath().normalize();
            Files.createDirectories(base);
            if(Files.isSymbolicLink(base))throw new IllegalStateException("Unsafe cache work root");
            work=Files.createTempDirectory(base,"pack-");
            List<SharedDependencyPack.SourceFile> sources=new ArrayList<>();
            for(var item:imports.items(batch.getId())){
                Path file=Files.createTempFile(work,"asset-",".bin");
                Files.delete(file);
                store.download(batch,item,file,progress);
                sources.add(new SharedDependencyPack.SourceFile(item.getTargetPath(),item.getSizeBytes(),item.getSha256(),file));
            }
            var spec=new SharedDependencyPack.Spec(scope.scopeId(),scope.generation(),"maven2",entry.builderReference(),entry.platform());
            var pack=SharedDependencyPack.create(spec,sources,work.resolve("oci"));
            if(!pack.cacheKey().equals(key))throw new IllegalStateException("Cache content changed");
            String target=store.repository(scope.scopeId());
            var descriptor=store.descriptor(spec,target,pack);
            if(store.verify(descriptor,true,progress)){
                repository.state(key,owner,"BUILDING","READY",json.writeValueAsString(descriptor),"Nexus에서 기존 OCI를 검증했습니다.");
                return;
            }
            progress.run();
            Boolean dispatch=transaction.execute(tx->{
                lock();
                var current=repository.scope(scope.scopeId());
                if(current==null||current.generation()!=scope.generation())return false;
                return repository.state(key,owner,"BUILDING","PUBLISHING",json.writeValueAsString(descriptor),"원격 게시 결과 확인 대기")==1;
            }
            );
            if(!Boolean.TRUE.equals(dispatch))return;
            startedPublication=true;
            Runnable authorizeWrite=()->{
                progress.run();
                if(!repository.openWriteWindow(key,owner,LocalDateTime.now()))throw new IllegalStateException("Cache worker lease lost");
            };
            store.uploadBlobs(target,pack,authorizeWrite);
            store.publishManifest(target,key,pack,authorizeWrite);
            if(store.verify(descriptor,true,progress)){
                repository.state(key,owner,"PUBLISHING","READY",null,"검증된 data-only OCI 게시 완료");
            }else{
                repository.state(key,owner,"PUBLISHING","VERIFY_REQUIRED",null,"Nexus manifest 응답 재확인 대기");
            }
        }
        catch(SharedDependencyOciStore.ManifestConflict conflict){
            var entry=repository.entry(key);
            if(entry!=null&&(!publicationUncertain(entry.state())||startedPublication||repository.publicationSettled(key,owner,LocalDateTime.now()))){
                repository.state(key,owner,entry.state(),"CONFLICT",null,"같은 태그에 다른 OCI 내용이 있습니다. 범위 무효화 후 재연결하세요.");
            }
        }
        catch(Exception failure){
            var entry=repository.entry(key);
            if(entry!=null&&(startedPublication||!publicationUncertain(entry.state()))){
                repository.state(key,owner,entry.state(),startedPublication?"VERIFY_REQUIRED":"FAILED",null,"의존성 캐시 준비/검증 실패 · Nexus fallback");
            }
        }
        finally{
            renewal.cancel(false);
            repository.release(key,owner);
            if(work!=null){
                try(var files=Files.walk(work)){
                    for(Path path:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(path);
                }
                catch(Exception ignored){
                }
            }
        }
    }
    @PreDestroy void stop(){
        worker.shutdownNow();
        heartbeat.shutdownNow();
    }
    private List<SharedDependencyPack.SourceFile> inventory(NexusDependencyImportBatch batch,Path ignored){
        List<SharedDependencyPack.SourceFile> result=new ArrayList<>();
        for(var item:imports.items(batch.getId())){
            if(!Set.of("COMPLETED","SKIPPED").contains(item.getStatus())||!"VERIFIED".equals(item.getChecksumStatus())||!Objects.equals(item.getSha256(),item.getRemoteSha256()))throw bad("원격 내용이 검증된 batch가 필요합니다.");
            result.add(new SharedDependencyPack.SourceFile(item.getTargetPath(),item.getSizeBytes(),item.getSha256(),null));
        }
        if(result.size()!=batch.getFileCount())throw bad("반입 inventory가 바뀌었습니다.");
        return result;
    }
    private NexusDependencyImportBatch approved(String id){
        var batch=id==null?null:imports.findBatch(id);
        if(batch==null||!"COMPLETED".equals(batch.getStatus())||!"COMPLETE".equals(batch.getServerStatus())||batch.getApprovedAt()==null||batch.getApproverId()==null||Objects.equals(batch.getApproverId(),batch.getRequesterId())||Objects.equals(batch.getApproverId(),batch.getCreatedById())||batch.getApprovedPreflightHash()==null||batch.getManifestHash()==null||batch.getPathNamespace()!=null&&!batch.getPathNamespace().isBlank())throw bad("완료·승인·원격 검증된 반입 batch를 선택하세요.");
        inventory(batch,null);
        if("maven2".equals(batch.getRepositoryFormat())) {
            var canonical = imports.items(batch.getId()).stream().map(item ->
                new NexusDependencyManifestService.InventoryItem(item.getTargetPath(),item.getSizeBytes(),item.getSha256(),
                    new NexusDependencyManifestService.Coordinates(item.getCoordGroup(),item.getCoordArtifact(),item.getCoordVersion(),
                        item.getCoordClassifier(),item.getCoordExtension()), item.getItemRole(),
                    List.of(item.getOrigins().split(",",-1)))).toList();
            if(!batch.getManifestHash().equals(NexusDependencyManifestService.manifestHash(canonical)))
                throw bad("반입 inventory가 승인 manifest와 다릅니다.");
        }
        return batch;
    }
    private void checkMember(SharedDependencyCacheRepository.Scope scope,Long project){
        if(scope==null||!scope.active()||!Objects.equals(repository.memberGeneration(scope.scopeId(),project),memberGeneration(project))||!connected(project,scope.hostedRepository()))throw bad("공유 캐시 접근 범위가 변경됐습니다.");
    }
    private boolean connected(Long project,String hosted){
        var binding=uploads.importBinding(project,"maven2");
        return binding!=null&&"maven2".equals(binding.format())&&(hosted.equals(binding.repository())||hosted.equals(settings.get("nexus.dependency."+project+".maven-common","")));
    }
    private String memberGeneration(Long project){
        return ToolchainSpec.sha256(uploads.importBindingGeneration(project,"maven2")+"\n"+settings.get("nexus.dependency."+project+".maven-common","")+"\n"+nexus.runnerMavenBaseUrl());
    }
    private String endpoint(String hosted){
        NexusDependencyPolicy.repository(hosted);
        return nexus.runnerMavenBaseUrl().replaceAll("/$","")+"/repository/"+hosted+"/";
    }
    private void component(Long project,Long id){
        if(id!=null&&!components.findById(id).map(c->project.equals(c.getProjectId())).orElse(false))throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }
    private void requestPermission(SecurityUserDetails actor,Long project){
        if(actor==null||!Set.of("OPERATOR","SUPER_ADMIN").contains(actor.getRole()))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        permissions.assertPermission(actor,project,ProjectPermissionType.CI_VARIABLE_MANAGE);
    }
    private void lock(){
        if(guard.lockSingleton()==null)throw bad("실행 잠금 없음");
        guard.assertNoNexusMaintenance();
        if(guard.dependencyWritesInProgress()!=0)throw bad("의존성 게시·삭제·결과 확인 중에는 캐시 선택/준비를 바꿀 수 없습니다.");
    }
    private void assertNoUncertainPublication(String scope) {
        if(repository.uncertainWrites(scope)!=0)throw bad("Nexus의 캐시 게시 결과를 확인 중입니다. 게시 계정을 확인하거나 결과 확인 후 범위와 저장소 설정을 변경하세요.");
    }
    /**
     * 복원 job 은 캐시 내용을 GitLab artifact 로 빌드 job 에 넘긴다. GitLab 기본 최대 artifact 크기(100 MB)를 넘으면
     * 복원 job 이 실패하고 빌드는 Nexus 에서 받는다(정상 fallback). 관리자가 GitLab 최대 artifact 크기를 확인하도록 알린다.
     */
    private String artifactWarning(NexusDependencyImportBatch batch){
        long limit;
        try{ limit=Long.parseLong(settings.get("dependency.cache.artifact-warning-bytes",String.valueOf(100L*1024*1024)).trim()); }
        catch(NumberFormatException invalid){ limit=100L*1024*1024; }
        if(batch.getTotalBytes()<=limit)return "";
        return " · 주의: 캐시 크기 "+(batch.getTotalBytes()/(1024*1024))+" MB 가 GitLab artifact 기본 최대 크기(100 MB)를 넘을 수 있습니다. "
            +"GitLab 관리자 설정(Admin → Settings → CI/CD → Maximum artifacts size)을 확인하세요. 넘으면 Nexus 에서 받습니다.";
    }
    private static boolean publicationUncertain(String state){
        return "PUBLISHING".equals(state)||"VERIFY_REQUIRED".equals(state);
    }
    private ScopeView view(SharedDependencyCacheRepository.Scope scope){
        return new ScopeView(scope.scopeId(),scope.hostedRepository(),scope.readEndpoint(),scope.generation(),scope.active(),repository.members(scope.scopeId()));
    }
    private static BindingView view(SharedDependencyCacheRepository.Binding value){
        return new BindingView(value.projectId(),value.scopeKey(),value.batchId(),value.scopeId(),value.scopeGeneration(),value.manifestHash());
    }
    private static CachePlan empty(Long project,Long component,String state,String message,String builder,String platform){
        return new CachePlan(project,component,state,null,null,null,0,null,null,builder,platform,message,null);
    }
    private static void admin(SecurityUserDetails actor){
        if(actor==null||!"SUPER_ADMIN".equals(actor.getRole()))throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private static void reason(String reason){
        if(reason==null||reason.isBlank()||reason.length()>500)throw bad("사유를 1~500자로 입력하세요.");
    }
    private static ResponseStatusException bad(String message){
        return new ResponseStatusException(HttpStatus.CONFLICT,message);
    }
}
