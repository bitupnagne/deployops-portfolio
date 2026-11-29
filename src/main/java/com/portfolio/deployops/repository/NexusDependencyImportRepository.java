package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.NexusDependencyImportBatch;
import com.portfolio.deployops.domain.NexusDependencyImportItem;
import java.util.List;
import org.apache.ibatis.annotations.*;

/** 반입 batch/item. 상태 변경은 기대 상태를 조건으로 거는 CAS 로만 한다. */
@Mapper
public interface NexusDependencyImportRepository {
    /** 원격 쓰기가 진행 중이거나 결과가 미확정인 batch. 유지보수 guard·다른 게시와 상호 배제한다. */
    String WRITE_ACTIVE = "'APPROVED','PUBLISHING','VERIFY_REQUIRED'";

    @Insert("""
        INSERT INTO nexus_dependency_import_batch
          (id,project_id,created_by_id,status,error_code,message,manifest_hash,report_hash,collector_version,
           client_status,server_status,analysis_json,repository_name,repository_format,nexus_base_url,path_namespace,
           binding_generation,file_count,total_bytes)
        VALUES (#{id},#{projectId},#{createdById},#{status},#{errorCode},#{message},#{manifestHash},#{reportHash},
           #{collectorVersion},#{clientStatus},#{serverStatus},#{analysisJson},#{repositoryName},#{repositoryFormat},
           #{nexusBaseUrl},#{pathNamespace},#{bindingGeneration},#{fileCount},#{totalBytes})
        """)
    void insertBatch(NexusDependencyImportBatch batch);

    @Select("SELECT * FROM nexus_dependency_import_batch WHERE id=#{id}")
    NexusDependencyImportBatch findBatch(String id);

    @Select("SELECT * FROM nexus_dependency_import_batch WHERE id=#{id} FOR UPDATE")
    NexusDependencyImportBatch lockBatch(String id);

    @Select("""
        SELECT id,project_id,created_by_id,requester_id,approver_id,request_reason,decision_reason,status,error_code,message,
          manifest_hash,report_hash,collector_version,client_status,server_status,repository_name,repository_format,
          nexus_base_url,path_namespace,binding_generation,preflight_hash,approved_preflight_hash,file_count,total_bytes,
          remote_started,cancel_requested,created_at,updated_at,approved_at,finished_at
        FROM nexus_dependency_import_batch WHERE project_id=#{projectId} ORDER BY created_at DESC LIMIT 50
        """)
    List<NexusDependencyImportBatch> recentBatches(Long projectId);

    @Select("""
        SELECT * FROM nexus_dependency_import_batch WHERE project_id=#{projectId} AND created_by_id=#{createdById}
          AND manifest_hash=#{manifestHash} AND status IN ('RECEIVING','ANALYZING','BLOCKED','READY_FOR_APPROVAL','PENDING_APPROVAL')
        ORDER BY created_at DESC LIMIT 1
        """)
    NexusDependencyImportBatch findOpen(@Param("projectId") Long projectId, @Param("createdById") Long createdById,
                                        @Param("manifestHash") String manifestHash);

    @Update("""
        UPDATE nexus_dependency_import_batch SET status=#{next},error_code=#{errorCode},message=#{message},
          updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id} AND status=#{expected}
        """)
    int transition(@Param("id") String id, @Param("expected") String expected, @Param("next") String next,
                   @Param("errorCode") String errorCode, @Param("message") String message);

    @Update("""
        UPDATE nexus_dependency_import_batch SET status=#{next},error_code=#{errorCode},message=#{message},
          preflight_hash=#{preflightHash},updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id} AND status='ANALYZING'
        """)
    int analyzed(@Param("id") String id, @Param("next") String next, @Param("errorCode") String errorCode,
                 @Param("message") String message, @Param("preflightHash") String preflightHash);

    @Update("""
        UPDATE nexus_dependency_import_batch SET status='PENDING_APPROVAL',requester_id=#{requesterId},
          request_reason=#{reason},error_code=NULL,message='승인 대기',updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status='READY_FOR_APPROVAL' AND manifest_hash=#{manifestHash}
        """)
    int requestApproval(@Param("id") String id, @Param("manifestHash") String manifestHash,
                        @Param("requesterId") Long requesterId, @Param("reason") String reason);

    @Update("""
        UPDATE nexus_dependency_import_batch SET status='APPROVED',approver_id=#{approverId},approved_at=CURRENT_TIMESTAMP(6),
          approved_preflight_hash=preflight_hash,error_code=NULL,message='승인 완료 · 게시 대기',updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status='PENDING_APPROVAL' AND preflight_hash=#{preflightHash}
          AND binding_generation=#{bindingGeneration} AND requester_id<>#{approverId} AND created_by_id<>#{approverId}
        """)
    int approve(@Param("id") String id, @Param("approverId") Long approverId, @Param("preflightHash") String preflightHash,
                @Param("bindingGeneration") String bindingGeneration);

    @Update("""
        UPDATE nexus_dependency_import_batch SET status=#{next},approver_id=#{actorId},decision_reason=#{reason},
          message=#{message},finished_at=CURRENT_TIMESTAMP(6),updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status=#{expected}
        """)
    int decide(@Param("id") String id, @Param("expected") String expected, @Param("next") String next,
               @Param("actorId") Long actorId, @Param("reason") String reason, @Param("message") String message);

    @Update("""
        UPDATE nexus_dependency_import_batch SET status=#{next},error_code=#{errorCode},message=#{message},
          finished_at=CASE WHEN #{next} IN ('COMPLETED','FAILED','PARTIAL','CANCELLED','CLOSED_UNRESOLVED') THEN CURRENT_TIMESTAMP(6) ELSE NULL END,
          updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id} AND status=#{expected}
        """)
    int finish(@Param("id") String id, @Param("expected") String expected, @Param("next") String next,
               @Param("errorCode") String errorCode, @Param("message") String message);

    @Update("UPDATE nexus_dependency_import_batch SET remote_started=TRUE,updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id}")
    void markRemoteStarted(String id);

    @Update("UPDATE nexus_dependency_import_batch SET cancel_requested=TRUE,updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id} AND status='PUBLISHING'")
    int requestCancel(String id);

    @Update("UPDATE nexus_dependency_import_batch SET cancel_requested=FALSE WHERE id=#{id}")
    void clearCancel(String id);

    @Update("UPDATE nexus_dependency_import_batch SET message=#{message},updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id} AND status='PUBLISHING'")
    int heartbeat(@Param("id") String id, @Param("message") String message);

    @Update("UPDATE nexus_dependency_import_batch SET message=#{message},updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id} AND status='APPROVED'")
    int heartbeatApproved(@Param("id") String id, @Param("message") String message);

    @Select("SELECT COUNT(*) FROM nexus_dependency_import_batch WHERE status IN (" + WRITE_ACTIVE + ")")
    long writeActiveCount();

    @Select("SELECT COUNT(*) FROM nexus_dependency_import_batch WHERE status='PUBLISHING'")
    long publishingCount();

    @Select("""
        SELECT COUNT(*) FROM nexus_dependency_import_batch WHERE repository_name=#{repository}
          AND status IN ('PENDING_APPROVAL','APPROVED','PUBLISHING','VERIFY_REQUIRED')
        """)
    long pendingWritesTo(String repository);

    /** 실행기 응답이 끊긴 게시는 자동 해제하지 않는다. Nexus 가 이미 bytes 를 받았을 수 있다. */
    @Update("""
        UPDATE nexus_dependency_import_item SET status='VERIFY_REQUIRED',message='게시 실행기의 응답이 끊겼습니다. 원격 결과를 확인하세요.',
          updated_at=CURRENT_TIMESTAMP(6)
        WHERE status='PUBLISHING' AND batch_id IN (SELECT id FROM nexus_dependency_import_batch WHERE status='PUBLISHING'
          AND updated_at < TIMESTAMPADD(MINUTE, -10, CURRENT_TIMESTAMP(6)))
        """)
    int expireItemLeases();

    @Update("""
        UPDATE nexus_dependency_import_batch SET status='VERIFY_REQUIRED',error_code='EXECUTOR_LEASE_EXPIRED',
          message='게시 실행기의 응답이 끊겼습니다. 결과 확인으로 원격 상태를 먼저 대조하세요.',updated_at=CURRENT_TIMESTAMP(6)
        WHERE status='PUBLISHING' AND updated_at < TIMESTAMPADD(MINUTE, -10, CURRENT_TIMESTAMP(6))
        """)
    int expireBatchLeases();

    default void expireLeases() { expireItemLeases(); expireBatchLeases(); }

    @Insert("""
        <script>
        INSERT INTO nexus_dependency_import_item
          (id,batch_id,target_path,path_sha256,size_bytes,sha256,item_role,coord_group,coord_artifact,coord_version,
           coord_classifier,coord_extension,origins,status)
        VALUES
        <foreach collection="items" item="i" separator=",">
          (#{i.id},#{i.batchId},#{i.targetPath},#{i.pathSha256},#{i.sizeBytes},#{i.sha256},#{i.itemRole},#{i.coordGroup},
           #{i.coordArtifact},#{i.coordVersion},#{i.coordClassifier},#{i.coordExtension},#{i.origins},#{i.status})
        </foreach>
        </script>
        """)
    void insertItems(@Param("items") List<NexusDependencyImportItem> items);

    @Select("SELECT * FROM nexus_dependency_import_item WHERE batch_id=#{batchId} ORDER BY target_path")
    List<NexusDependencyImportItem> items(String batchId);

    @Select("SELECT * FROM nexus_dependency_import_item WHERE batch_id=#{batchId} AND id=#{id}")
    NexusDependencyImportItem item(@Param("batchId") String batchId, @Param("id") String id);

    @lombok.Data
    class ItemCount { private String status; private String action; private long cnt; }

    @lombok.Data
    class HistoryRow {
        private String path; private String sha256; private String status; private String origins;
        private String batchId; private String collectorVersion; private java.time.LocalDateTime finishedAt;
    }

    @Select("SELECT status, action, COUNT(*) AS cnt FROM nexus_dependency_import_item WHERE batch_id=#{batchId} GROUP BY status, action")
    List<ItemCount> itemCounts(String batchId);

    @Update("""
        UPDATE nexus_dependency_import_item SET upload_id=#{uploadId},updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status='PENDING' AND ((#{previous} IS NULL AND upload_id IS NULL) OR upload_id=#{previous})
        """)
    int bindUpload(@Param("id") String id, @Param("previous") String previous, @Param("uploadId") String uploadId);

    @Update("UPDATE nexus_dependency_import_item SET upload_id=NULL,status='PENDING',message=#{message},updated_at=CURRENT_TIMESTAMP(6) WHERE id=#{id}")
    void resetUpload(@Param("id") String id, @Param("message") String message);

    @Update("""
        UPDATE nexus_dependency_import_item SET status=#{next},message=#{message},updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id} AND status=#{expected}
        """)
    int transitionItem(@Param("id") String id, @Param("expected") String expected, @Param("next") String next,
                       @Param("message") String message);

    @Update("""
        UPDATE nexus_dependency_import_item SET status=#{status},action=#{action},remote_sha256=#{remoteSha256},
          checksum_status=#{checksumStatus},attempts=#{attempts},message=#{message},updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{id}
        """)
    void saveItem(NexusDependencyImportItem item);

    /**
     * 게시 중 item 저장은 item 기대 상태와 batch PUBLISHING(실행기 lease 유효)을 함께 조건으로 건다.
     * lease 가 만료돼 VERIFY_REQUIRED 로 바뀐 뒤에는 0행이 되어 실행기가 멈춘다(덮어쓰기 없음).
     */
    @Update("""
        UPDATE nexus_dependency_import_item SET status=#{item.status},action=#{item.action},remote_sha256=#{item.remoteSha256},
          checksum_status=#{item.checksumStatus},attempts=#{item.attempts},message=#{item.message},updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{item.id} AND status=#{expected}
          AND EXISTS (SELECT 1 FROM nexus_dependency_import_batch b WHERE b.id=#{item.batchId} AND b.status='PUBLISHING')
        """)
    int saveItemWhilePublishing(@Param("item") NexusDependencyImportItem item, @Param("expected") String expected);

    /** 상태 기대값 CAS 저장(결과 확인·관리자 종료용). */
    @Update("""
        UPDATE nexus_dependency_import_item SET status=#{item.status},action=#{item.action},remote_sha256=#{item.remoteSha256},
          checksum_status=#{item.checksumStatus},attempts=#{item.attempts},message=#{item.message},updated_at=CURRENT_TIMESTAMP(6)
        WHERE id=#{item.id} AND status=#{expected}
        """)
    int saveItemIf(@Param("item") NexusDependencyImportItem item, @Param("expected") String expected);

    @Update("UPDATE nexus_dependency_import_item SET status=#{next},message=#{message},updated_at=CURRENT_TIMESTAMP(6) WHERE batch_id=#{batchId} AND status=#{expected}")
    int transitionItems(@Param("batchId") String batchId, @Param("expected") String expected, @Param("next") String next,
                        @Param("message") String message);

    /** Deploy 반입 이력: 해당 hosted 에 등록·동일 내용 확인된 경로. Nexus 현재 내용과 별개로 표시한다. */
    @Select("""
        <script>
        SELECT i.target_path AS path, i.sha256 AS sha256, i.status AS status, i.origins AS origins, b.id AS batch_id,
          b.collector_version AS collector_version, b.finished_at AS finished_at
        FROM nexus_dependency_import_item i JOIN nexus_dependency_import_batch b ON b.id=i.batch_id
        WHERE b.project_id=#{projectId} AND b.repository_name=#{repository} AND i.status IN ('COMPLETED','SKIPPED')
          AND i.target_path IN <foreach collection="paths" item="p" open="(" separator="," close=")">#{p}</foreach>
        ORDER BY b.finished_at DESC LIMIT 500
        </script>
        """)
    List<HistoryRow> history(@Param("projectId") Long projectId, @Param("repository") String repository,
                                      @Param("paths") List<String> paths);
}
