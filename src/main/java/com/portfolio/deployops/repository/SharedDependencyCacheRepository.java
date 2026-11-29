package com.portfolio.deployops.repository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
@Repository
public class SharedDependencyCacheRepository {
    private final JdbcTemplate jdbc;
    public SharedDependencyCacheRepository(JdbcTemplate jdbc){
        this.jdbc=jdbc;
    }
    public record Scope(String scopeId,String hostedRepository,String readEndpoint,long generation,boolean active){
    }
    public record Binding(Long projectId,String scopeKey,String batchId,String scopeId,long scopeGeneration,String manifestHash,String approvedPreflightHash){
    }
    public record Entry(String cacheKey,String scopeId,long scopeGeneration,String contentHash,String builderReference,String platform,
    String sourceBatchId,String state,String descriptorJson,String leaseOwner,LocalDateTime leaseUntil,String message){
    }
    public Scope scope(String id){
        var rows=jdbc.query("SELECT * FROM dependency_cache_scope WHERE scope_id=?",(r,n)->new Scope(r.getString("scope_id"),r.getString("hosted_repository"),r.getString("read_endpoint"),r.getLong("generation"),r.getBoolean("active")),id);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public List<Scope> scopes(Long project){
        return jdbc.query("SELECT s.* FROM dependency_cache_scope s JOIN dependency_cache_scope_project p ON p.scope_id=s.scope_id WHERE p.project_id=? AND s.active=TRUE ORDER BY s.scope_id",(r,n)->new Scope(r.getString("scope_id"),r.getString("hosted_repository"),r.getString("read_endpoint"),r.getLong("generation"),r.getBoolean("active")),project);
    }
    public List<Long> members(String scope){
        return jdbc.queryForList("SELECT project_id FROM dependency_cache_scope_project WHERE scope_id=? ORDER BY project_id",Long.class,scope);
    }
    public String memberGeneration(String scope,Long project){
        var rows=jdbc.queryForList("SELECT binding_generation FROM dependency_cache_scope_project WHERE scope_id=? AND project_id=?",String.class,scope,project);
        return rows.isEmpty()?null:rows.getFirst();
    }
    public void saveScope(Scope scope,Map<Long,String> members){
        jdbc.update("INSERT INTO dependency_cache_scope(scope_id,hosted_repository,read_endpoint,generation,active,updated_at) VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE hosted_repository=VALUES(hosted_repository),read_endpoint=VALUES(read_endpoint),generation=VALUES(generation),active=VALUES(active),updated_at=VALUES(updated_at)",scope.scopeId(),scope.hostedRepository(),scope.readEndpoint(),scope.generation(),scope.active(),LocalDateTime.now());
        jdbc.update("DELETE FROM dependency_cache_scope_project WHERE scope_id=?",scope.scopeId());
        members.forEach((project,generation)->jdbc.update("INSERT INTO dependency_cache_scope_project(scope_id,project_id,binding_generation) VALUES(?,?,?)",scope.scopeId(),project,generation));
    }
    public void invalidate(String scope){
        jdbc.update("UPDATE dependency_cache_scope SET generation=generation+1,updated_at=? WHERE scope_id=?",LocalDateTime.now(),scope);
        jdbc.update("UPDATE dependency_cache_entry SET state='INVALIDATED',lease_owner=NULL,lease_until=NULL,updated_at=? WHERE scope_id=?",LocalDateTime.now(),scope);
    }
    public int uncertainWrites(String scope) {
        Integer count=scope==null
            ?jdbc.queryForObject("SELECT COUNT(*) FROM dependency_cache_entry WHERE state IN ('PUBLISHING','VERIFY_REQUIRED')",Integer.class)
            :jdbc.queryForObject("SELECT COUNT(*) FROM dependency_cache_entry WHERE scope_id=? AND state IN ('PUBLISHING','VERIFY_REQUIRED')",Integer.class,scope);
        return count==null?0:count;
    }
    public Binding binding(Long project,String scopeKey){
        return bindings(project).stream().filter(b->b.scopeKey().equals(scopeKey)).findFirst().orElse(null);
    }
    public List<Binding> bindings(Long project){
        return jdbc.query("SELECT * FROM dependency_cache_binding WHERE project_id=? ORDER BY scope_key",(r,n)->new Binding(r.getLong("project_id"),r.getString("scope_key"),r.getString("batch_id"),r.getString("scope_id"),r.getLong("scope_generation"),r.getString("manifest_hash"),r.getString("approved_preflight_hash")),project);
    }
    public void bind(Binding b){
        jdbc.update("INSERT INTO dependency_cache_binding(project_id,scope_key,batch_id,scope_id,scope_generation,manifest_hash,approved_preflight_hash,updated_at) VALUES(?,?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE batch_id=VALUES(batch_id),scope_id=VALUES(scope_id),scope_generation=VALUES(scope_generation),manifest_hash=VALUES(manifest_hash),approved_preflight_hash=VALUES(approved_preflight_hash),updated_at=VALUES(updated_at)",b.projectId(),b.scopeKey(),b.batchId(),b.scopeId(),b.scopeGeneration(),b.manifestHash(),b.approvedPreflightHash(),LocalDateTime.now());
    }
    public Entry entry(String key){
        var rows=jdbc.query("SELECT * FROM dependency_cache_entry WHERE cache_key=?",(org.springframework.jdbc.core.RowMapper<Entry>)this::entry,key);
        return rows.isEmpty()?null:rows.getFirst();
    }
    private Entry entry(ResultSet r,int n)throws SQLException{
        return new Entry(r.getString("cache_key"),r.getString("scope_id"),r.getLong("scope_generation"),r.getString("content_hash"),r.getString("builder_reference"),r.getString("platform"),r.getString("source_batch_id"),r.getString("state"),r.getString("descriptor_json"),r.getString("lease_owner"),r.getTimestamp("lease_until")==null?null:r.getTimestamp("lease_until").toLocalDateTime(),r.getString("message"));
    }
    public void insert(Entry e){
        jdbc.update("INSERT INTO dependency_cache_entry(cache_key,scope_id,scope_generation,content_hash,builder_reference,platform,source_batch_id,state,created_at,updated_at) VALUES(?,?,?,?,?,?,?,'QUEUED',?,?)",e.cacheKey(),e.scopeId(),e.scopeGeneration(),e.contentHash(),e.builderReference(),e.platform(),e.sourceBatchId(),LocalDateTime.now(),LocalDateTime.now());
    }
    public boolean retryFailed(String key,String batchId,LocalDateTime now){
        return jdbc.update("UPDATE dependency_cache_entry SET state='QUEUED',source_batch_id=?,descriptor_json=NULL,message=NULL,updated_at=? WHERE cache_key=? AND state='FAILED' AND lease_owner IS NULL AND updated_at<=?",
            batchId,now,key,now.minusMinutes(2))==1;
    }
    public void addRef(String key,String repository,String path,String sha,long size){
        jdbc.update("INSERT INTO dependency_cache_asset_ref(cache_key,hosted_repository,path_hash,target_path,sha256,size_bytes) VALUES(?,?,?,?,?,?)",key,repository,com.portfolio.deployops.domain.ToolchainSpec.sha256(path),path,sha,size);
    }
    public boolean protects(String repository,String path){
        Integer count=jdbc.queryForObject("SELECT COUNT(*) FROM dependency_cache_asset_ref r JOIN dependency_cache_entry e ON e.cache_key=r.cache_key WHERE r.hosted_repository=? AND r.path_hash=? AND e.state<>'INVALIDATED'",Integer.class,repository,com.portfolio.deployops.domain.ToolchainSpec.sha256(path));
        return count!=null&&count>0;
    }
    public int claim(String key,String owner,LocalDateTime now){
        return jdbc.update("UPDATE dependency_cache_entry SET lease_owner=?,lease_until=?,state=CASE WHEN state='QUEUED' THEN 'BUILDING' ELSE state END WHERE cache_key=? AND state IN ('QUEUED','BUILDING','PUBLISHING','VERIFY_REQUIRED') AND (lease_until IS NULL OR lease_until<?)",owner,now.plusMinutes(2),key,now);
    }
    public int heartbeat(String key,String owner){
        return jdbc.update("UPDATE dependency_cache_entry SET lease_until=? WHERE cache_key=? AND lease_owner=? AND state NOT IN ('READY','INVALIDATED','FAILED')",LocalDateTime.now().plusMinutes(2),key,owner);
    }
    public boolean openWriteWindow(String key,String owner,LocalDateTime now){
        return jdbc.update("UPDATE dependency_cache_entry SET updated_at=?,lease_until=? WHERE cache_key=? AND lease_owner=? AND state='PUBLISHING' AND lease_until>=?",
            now,now.plusMinutes(2),key,owner,now)==1;
    }
    public boolean publicationSettled(String key,String owner,LocalDateTime now){
        // PUBLISHING may survive a worker crash during the final in-flight request.
        Integer settled=jdbc.queryForObject("SELECT COUNT(*) FROM dependency_cache_entry WHERE cache_key=? AND lease_owner=? AND ((state='PUBLISHING' AND updated_at<=?) OR (state='VERIFY_REQUIRED' AND updated_at<=?))",
            Integer.class,key,owner,now.minusMinutes(16),now.minusMinutes(2));
        return settled!=null&&settled==1;
    }
    public int state(String key,String owner,String expected,String next,String descriptor,String message){
        return jdbc.update("UPDATE dependency_cache_entry SET state=?,descriptor_json=COALESCE(?,descriptor_json),message=?,updated_at=? WHERE cache_key=? AND state=? AND lease_owner=?",next,descriptor,message,LocalDateTime.now(),key,expected,owner);
    }
    public void release(String key,String owner){
        jdbc.update("UPDATE dependency_cache_entry SET lease_owner=NULL,lease_until=NULL WHERE cache_key=? AND lease_owner=?",key,owner);
    }
    public List<String> due(){
        return jdbc.queryForList("SELECT cache_key FROM dependency_cache_entry WHERE state IN ('QUEUED','BUILDING','PUBLISHING','VERIFY_REQUIRED') AND (lease_until IS NULL OR lease_until<?) ORDER BY updated_at LIMIT 10",String.class,LocalDateTime.now());
    }
}
