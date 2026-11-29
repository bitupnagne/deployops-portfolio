package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.*;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.*;

/**
 * 조합 이미지·생성 시도·준비 요청·프로젝트 선택. 상태 변경은 모두 기대 상태(+lease 소유자, generation)를 조건으로 거는 CAS 다.
 * 시간은 DB 함수 대신 호출자가 넘긴 값으로 비교해 MariaDB·시험 DB 에서 같은 의미를 갖게 한다.
 */
@Mapper
public interface ToolchainCatalogRepository {

    // ---- image ---------------------------------------------------------------------------------------------------
    @Insert("""
        INSERT INTO toolchain_image (spec_hash,family,kind,canonical_spec,display_name,recipe_hash,material_hash,image_repository,
          image_tag,manifest_digest,config_digest,platform,attested_versions,attempt_id,factory_commit,pipeline_id,job_id,verified_at)
        VALUES (#{specHash},#{family},#{kind},#{canonicalSpec},#{displayName},#{recipeHash},#{materialHash},#{imageRepository},
          #{imageTag},#{manifestDigest},#{configDigest},#{platform},#{attestedVersions},#{attemptId},#{factoryCommit},
          #{pipelineId},#{jobId},#{verifiedAt})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    void insertImage(ToolchainImage image);

    @Select("SELECT * FROM toolchain_image WHERE spec_hash=#{specHash}")
    ToolchainImage imageBySpec(String specHash);

    @Select("SELECT * FROM toolchain_image WHERE id=#{id}")
    ToolchainImage image(Long id);

    @Select("SELECT * FROM toolchain_image ORDER BY family, verified_at DESC LIMIT 200")
    List<ToolchainImage> images();

    // ---- attempt -------------------------------------------------------------------------------------------------
    @Insert("""
        INSERT INTO toolchain_build_attempt (id,spec_hash,active_spec_hash,family,kind,canonical_spec,materials_json,material_hash,
          status,trigger_state,requested_by_id,created_at,updated_at)
        VALUES (#{id},#{specHash},#{activeSpecHash},#{family},#{kind},#{canonicalSpec},#{materialsJson},#{materialHash},
          #{status},'NONE',#{requestedById},#{createdAt},#{createdAt})
        """)
    void insertAttempt(ToolchainBuildAttempt attempt);

    @Select("SELECT * FROM toolchain_build_attempt WHERE id=#{id}")
    ToolchainBuildAttempt attempt(String id);

    @Select("SELECT * FROM toolchain_build_attempt WHERE active_spec_hash=#{specHash}")
    ToolchainBuildAttempt activeAttempt(String specHash);

    @Select("SELECT * FROM toolchain_build_attempt WHERE active_spec_hash=#{specHash} FOR UPDATE")
    ToolchainBuildAttempt activeAttemptForUpdate(String specHash);

    @Select("SELECT * FROM toolchain_build_attempt WHERE id=#{id} FOR UPDATE")
    ToolchainBuildAttempt attemptForUpdate(String id);

    @Select("""
        SELECT id FROM toolchain_build_attempt WHERE status NOT IN ('READY','FAILED')
          AND (lease_until IS NULL OR lease_until < #{now}) ORDER BY updated_at LIMIT 20
        """)
    List<String> dueAttempts(LocalDateTime now);

    @Select("SELECT COUNT(*) FROM toolchain_build_attempt WHERE status NOT IN ('READY','FAILED')")
    int activeAttemptCount();

    /** lease 획득: 끝나지 않았고 lease 가 비었거나 만료됐거나 내 것일 때만. */
    @Update("""
        UPDATE toolchain_build_attempt SET lease_owner=#{owner},lease_until=#{until}
        WHERE id=#{id} AND status NOT IN ('READY','FAILED')
          AND (lease_until IS NULL OR lease_until < #{now} OR lease_owner=#{owner})
        """)
    int claim(@Param("id") String id, @Param("owner") String owner, @Param("now") LocalDateTime now,
              @Param("until") LocalDateTime until);

    @Update("UPDATE toolchain_build_attempt SET lease_owner=NULL,lease_until=NULL WHERE id=#{id} AND lease_owner=#{owner}")
    int release(@Param("id") String id, @Param("owner") String owner);

    @Update("""
        UPDATE toolchain_build_attempt SET lease_until=#{until}
        WHERE id=#{id} AND lease_owner=#{owner} AND status NOT IN ('READY','FAILED')
        """)
    int renewLease(@Param("id") String id, @Param("owner") String owner, @Param("until") LocalDateTime until);

    @Update("""
        UPDATE toolchain_build_attempt SET status=#{next},error_code=#{errorCode},message=#{message},updated_at=#{now}
        WHERE id=#{id} AND status=#{expected} AND lease_owner=#{owner}
        """)
    int transition(@Param("id") String id, @Param("owner") String owner, @Param("expected") String expected,
                   @Param("next") String next, @Param("errorCode") String errorCode, @Param("message") String message,
                   @Param("now") LocalDateTime now);

    /** 끝 상태: active_spec_hash 를 비워 같은 spec 의 다음 시도를 허용한다. */
    @Update("""
        UPDATE toolchain_build_attempt SET status=#{next},active_spec_hash=NULL,error_code=#{errorCode},message=#{message},
          updated_at=#{now},finished_at=#{now},lease_owner=NULL,lease_until=NULL
        WHERE id=#{id} AND status=#{expected} AND lease_owner=#{owner}
        """)
    int finish(@Param("id") String id, @Param("owner") String owner, @Param("expected") String expected,
               @Param("next") String next, @Param("errorCode") String errorCode, @Param("message") String message,
               @Param("now") LocalDateTime now);

    /** trigger 직전 durable 기록. 이 행이 커밋된 뒤에만 GitLab 을 호출한다. 한 번 SENDING 이 되면 다시 보내지 않는다. */
    @Update("""
        UPDATE toolchain_build_attempt SET status='BUILDING',trigger_state='SENDING',recipe_hash=#{recipeHash},
          factory_project_id=#{factoryProjectId},factory_ref=#{factoryRef},factory_commit=#{factoryCommit},
          image_repository=#{imageRepository},image_tag=#{imageTag},triggered_at=#{now},updated_at=#{now},message=#{message}
        WHERE id=#{id} AND status='RESOLVING' AND lease_owner=#{owner} AND trigger_state='NONE' AND pipeline_id IS NULL
        """)
    int markTriggering(@Param("id") String id, @Param("owner") String owner, @Param("recipeHash") String recipeHash,
                       @Param("factoryProjectId") Long factoryProjectId, @Param("factoryRef") String factoryRef,
                       @Param("factoryCommit") String factoryCommit, @Param("imageRepository") String imageRepository,
                       @Param("imageTag") String imageTag, @Param("message") String message, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE toolchain_build_attempt SET status='BUILDING',trigger_state='SENT',pipeline_id=#{pipelineId},error_code=NULL,
          message=#{message},updated_at=#{now}
        WHERE id=#{id} AND status=#{expected} AND pipeline_id IS NULL AND lease_owner=#{owner}
        """)
    int bindPipeline(@Param("id") String id, @Param("owner") String owner, @Param("expected") String expected,
                     @Param("pipelineId") long pipelineId, @Param("message") String message, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE toolchain_build_attempt SET status='UNKNOWN',trigger_state='LOST',error_code=#{errorCode},message=#{message},
          updated_at=#{now} WHERE id=#{id} AND status='BUILDING' AND pipeline_id IS NULL AND lease_owner=#{owner}
        """)
    int markTriggerLost(@Param("id") String id, @Param("owner") String owner, @Param("errorCode") String errorCode,
                        @Param("message") String message, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE toolchain_build_attempt SET status='PREPARING_RUNNERS',image_id=#{imageId},job_id=#{jobId},error_code=NULL,
          message=#{message},updated_at=#{now} WHERE id=#{id} AND status='VERIFYING' AND lease_owner=#{owner}
        """)
    int verified(@Param("id") String id, @Param("owner") String owner, @Param("imageId") long imageId,
                 @Param("jobId") long jobId, @Param("message") String message, @Param("now") LocalDateTime now);

    /** 다른 시도가 먼저 같은 spec 이미지를 검증해 둔 경우: trigger 없이 그 이미지를 쓴다. */
    @Update("""
        UPDATE toolchain_build_attempt SET status='PREPARING_RUNNERS',image_id=#{imageId},message=#{message},updated_at=#{now}
        WHERE id=#{id} AND status='RESOLVING' AND lease_owner=#{owner} AND pipeline_id IS NULL
        """)
    int adoptExisting(@Param("id") String id, @Param("owner") String owner, @Param("imageId") long imageId,
                      @Param("message") String message, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE toolchain_build_attempt SET status='APPLYING',runner_preparation=#{preparation},message=#{message},updated_at=#{now}
        WHERE id=#{id} AND status='PREPARING_RUNNERS' AND lease_owner=#{owner}
        """)
    int runnersPrepared(@Param("id") String id, @Param("owner") String owner, @Param("preparation") String preparation,
                        @Param("message") String message, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE toolchain_build_attempt SET runner_preparation=#{preparation},message=#{message},updated_at=#{now}
        WHERE id=#{id} AND status='PREPARING_RUNNERS' AND lease_owner=#{owner}
        """)
    int runnerWaiting(@Param("id") String id, @Param("owner") String owner, @Param("preparation") String preparation,
                      @Param("message") String message, @Param("now") LocalDateTime now);

    @Select("SELECT * FROM toolchain_build_attempt ORDER BY created_at DESC LIMIT 100")
    List<ToolchainBuildAttempt> recentAttempts();

    // ---- request -------------------------------------------------------------------------------------------------
    @Insert("""
        INSERT INTO toolchain_request (id,project_id,scope_key,kind,spec_hash,plan_hash,idempotency_key,requester_id,reason,
          expected_generation,attempt_id,image_id,status,error_code,message,created_at,updated_at)
        VALUES (#{id},#{projectId},#{scopeKey},#{kind},#{specHash},#{planHash},#{idempotencyKey},#{requesterId},#{reason},
          #{expectedGeneration},#{attemptId},#{imageId},#{status},#{errorCode},#{message},#{createdAt},#{createdAt})
        """)
    void insertRequest(ToolchainRequest request);

    @Select("SELECT * FROM toolchain_request WHERE id=#{id}")
    ToolchainRequest request(String id);

    @Select("SELECT * FROM toolchain_request WHERE project_id=#{projectId} AND idempotency_key=#{key}")
    ToolchainRequest requestByKey(@Param("projectId") Long projectId, @Param("key") String key);

    @Select("SELECT * FROM toolchain_request WHERE attempt_id=#{attemptId} AND status='WAITING' ORDER BY created_at")
    List<ToolchainRequest> waitingRequests(String attemptId);

    @Select("SELECT * FROM toolchain_request WHERE project_id=#{projectId} ORDER BY created_at DESC LIMIT 50")
    List<ToolchainRequest> projectRequests(Long projectId);

    @Update("""
        UPDATE toolchain_request SET status=#{next},image_id=#{imageId},error_code=#{errorCode},message=#{message},
          updated_at=#{now},finished_at=#{now} WHERE id=#{id} AND status='WAITING'
        """)
    int finishRequest(@Param("id") String id, @Param("next") String next, @Param("imageId") Long imageId,
                      @Param("errorCode") String errorCode, @Param("message") String message, @Param("now") LocalDateTime now);

    // ---- binding -------------------------------------------------------------------------------------------------
    @Select("SELECT * FROM project_toolchain_binding WHERE project_id=#{projectId} AND scope_key=#{scopeKey} AND kind=#{kind}")
    ProjectToolchainBinding binding(@Param("projectId") Long projectId, @Param("scopeKey") String scopeKey, @Param("kind") String kind);

    @Select("SELECT * FROM project_toolchain_binding WHERE project_id=#{projectId} ORDER BY kind, scope_key")
    List<ProjectToolchainBinding> bindings(Long projectId);

    /** 첫 선택(generation 0 → 1). 동시에 다른 요청이 먼저 넣으면 PK 위반으로 실패한다. */
    @Insert("""
        INSERT INTO project_toolchain_binding (project_id,scope_key,kind,image_id,spec_hash,generation,request_id,updated_by_id,updated_at)
        VALUES (#{projectId},#{scopeKey},#{kind},#{imageId},#{specHash},1,#{requestId},#{updatedById},#{now})
        """)
    void insertBinding(@Param("projectId") Long projectId, @Param("scopeKey") String scopeKey, @Param("kind") String kind,
                       @Param("imageId") long imageId, @Param("specHash") String specHash, @Param("requestId") String requestId,
                       @Param("updatedById") Long updatedById, @Param("now") LocalDateTime now);

    @Update("""
        UPDATE project_toolchain_binding SET image_id=#{imageId},spec_hash=#{specHash},generation=generation+1,
          request_id=#{requestId},updated_by_id=#{updatedById},updated_at=#{now}
        WHERE project_id=#{projectId} AND scope_key=#{scopeKey} AND kind=#{kind} AND generation=#{expected}
        """)
    int casBinding(@Param("projectId") Long projectId, @Param("scopeKey") String scopeKey, @Param("kind") String kind,
                   @Param("expected") long expected, @Param("imageId") long imageId, @Param("specHash") String specHash,
                   @Param("requestId") String requestId, @Param("updatedById") Long updatedById, @Param("now") LocalDateTime now);
}
