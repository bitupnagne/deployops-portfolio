package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.NexusDependencyDeleteRequest;
import java.util.List;
import org.apache.ibatis.annotations.*;

/** 승인 삭제 요청. 대상 목록을 정본으로 복제하지 않고 요청 시점 snapshot·증적만 보존한다. */
@Mapper
public interface NexusDependencyDeleteRequestRepository {
    @Insert("""
        INSERT INTO nexus_dependency_delete_request
          (id,project_id,requester_id,reason,repository_name,nexus_base_url,target_kind,component_id,asset_id,
           coord_group,coord_artifact,coord_version,inventory_json,contents_fingerprint,policy_json,status,error_code,message)
        VALUES (#{id},#{projectId},#{requesterId},#{reason},#{repositoryName},#{nexusBaseUrl},#{targetKind},#{componentId},
           #{assetId},#{coordGroup},#{coordArtifact},#{coordVersion},#{inventoryJson},#{contentsFingerprint},#{policyJson},
           #{status},#{errorCode},#{message})
        """)
    void insert(NexusDependencyDeleteRequest request);

    @Select("SELECT * FROM nexus_dependency_delete_request WHERE id=#{id}")
    NexusDependencyDeleteRequest find(String id);

    @Select("SELECT * FROM nexus_dependency_delete_request WHERE project_id=#{projectId} ORDER BY created_at DESC LIMIT 100")
    List<NexusDependencyDeleteRequest> recent(Long projectId);

    @Select("""
        SELECT COUNT(*) FROM nexus_dependency_delete_request WHERE repository_name=#{repository} AND component_id=#{componentId}
          AND status IN ('PENDING_APPROVAL','APPROVED','DELETING','VERIFY_REQUIRED')
        """)
    long openFor(@Param("repository") String repository, @Param("componentId") String componentId);

    @Select("SELECT COUNT(*) FROM nexus_dependency_delete_request WHERE status IN ('DELETING','VERIFY_REQUIRED')")
    long writeActiveCount();

    @Update("""
        UPDATE nexus_dependency_delete_request SET status='DELETING',approver_id=#{approverId},approved_at=CURRENT_TIMESTAMP(6),
          message='승인 완료 · 삭제 직전 재조회 일치 · Nexus 삭제 중',updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status='PENDING_APPROVAL' AND contents_fingerprint=#{fingerprint} AND requester_id<>#{approverId}
        """)
    int startDelete(@Param("id") String id, @Param("approverId") Long approverId, @Param("fingerprint") String fingerprint);

    @Update("""
        UPDATE nexus_dependency_delete_request SET status=#{next},approver_id=COALESCE(approver_id,#{actorId}),
          decision_reason=COALESCE(#{reason},decision_reason),error_code=#{errorCode},message=#{message},
          result_json=COALESCE(#{resultJson},result_json),
          finished_at=CASE WHEN #{next} IN ('COMPLETED','REJECTED','CANCELLED','STALE','BLOCKED','FAILED') THEN CURRENT_TIMESTAMP(6) ELSE NULL END,
          updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status=#{expected}
        """)
    int transition(@Param("id") String id, @Param("expected") String expected, @Param("next") String next,
                   @Param("actorId") Long actorId, @Param("reason") String reason, @Param("errorCode") String errorCode,
                   @Param("message") String message, @Param("resultJson") String resultJson);

    /** DELETE 응답이 끊긴 요청은 조회로만 확정한다. 자동 재삭제하지 않는다. */
    @Update("""
        UPDATE nexus_dependency_delete_request SET status='VERIFY_REQUIRED',error_code='DELETE_LEASE_EXPIRED',
          message='삭제 응답을 확인하지 못했습니다. 결과 확인으로 원격 부재를 먼저 조회하세요.',updated_at=CURRENT_TIMESTAMP(6)
        WHERE status='DELETING' AND updated_at < TIMESTAMPADD(MINUTE, -10, CURRENT_TIMESTAMP(6))
        """)
    int expireLeases();
}
