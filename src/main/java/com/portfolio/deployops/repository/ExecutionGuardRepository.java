package com.portfolio.deployops.repository;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ExecutionGuardRepository {
    /**
     * 빌드 환경(toolchain) 시도가 Nexus 를 쓰거나 읽는 중: factory pipeline 의 registry push(BUILDING·응답 유실 UNKNOWN),
     * registry 재검증(VERIFYING), 그리고 worker 가 lease 를 잡고 실제로 단계를 진행하는 동안(RESOLVING 의 RAW 재확인,
     * PREPARING_RUNNERS·APPLYING 의 Runner digest pull/readback). lease 는 단계가 끝나면 항상 놓으므로(release) 소유자 유무로
     * 판단한다(앱·DB 시간대 차이에 영향받지 않음). Runner 준비를 기다리며 쉬고 있는 시도(lease 없음)는
     * 백업·복원을 무기한 막지 않는다. 반대 방향은 ToolchainProvisioningService.advance 가 lease 를 잡은 뒤 guard 를 확인한다.
     */
    String TOOLCHAIN_NEXUS_WORK = "status IN ('BUILDING','VERIFYING','UNKNOWN')"
        + " OR (status NOT IN ('READY','FAILED') AND lease_owner IS NOT NULL)";

    /** 승인 반입 batch·item 과 승인 삭제의 진행·미확정 결과도 백업·복원·전환 선점을 막는다. */
    String DEPENDENCY_WRITES_IDLE = " AND NOT EXISTS (SELECT 1 FROM nexus_dependency_import_batch WHERE status IN ('APPROVED','PUBLISHING','VERIFY_REQUIRED'))"
        + " AND NOT EXISTS (SELECT 1 FROM nexus_dependency_import_item WHERE status IN ('PUBLISHING','VERIFY_REQUIRED'))"
        + " AND NOT EXISTS (SELECT 1 FROM nexus_dependency_delete_request WHERE status IN ('DELETING','VERIFY_REQUIRED'))"
        + " AND NOT EXISTS (SELECT 1 FROM dependency_cache_entry WHERE state IN ('BUILDING','PUBLISHING','VERIFY_REQUIRED'))"
        + " AND NOT EXISTS (SELECT 1 FROM toolchain_build_attempt WHERE " + TOOLCHAIN_NEXUS_WORK + ")";

    @Select("SELECT COUNT(*) FROM toolchain_build_attempt WHERE " + TOOLCHAIN_NEXUS_WORK)
    long toolchainNexusWorkInProgress();

    /** 단건 RAW 등록·checksum 보완·다른 batch 게시·승인 삭제는 게시/삭제 진행 중이거나 결과 미확정(만료 뒤 남은 실행기 포함)일 때 Nexus 에 쓰지 않는다. */
    @Select("SELECT (SELECT COUNT(*) FROM nexus_dependency_import_batch WHERE status IN ('PUBLISHING','VERIFY_REQUIRED'))"
        + " + (SELECT COUNT(*) FROM nexus_dependency_delete_request WHERE status IN ('DELETING','VERIFY_REQUIRED'))")
    long dependencyWritesInProgress();

    /** 모든 인스턴스가 같은 한 행을 잠가 동시 실행 수 확인과 선점을 직렬화한다. */
    @Select("SELECT id FROM deployment_execution_guard WHERE id = 1 FOR UPDATE")
    Integer lockSingleton();

    @Select("SELECT nexus_maintenance_request_id FROM deployment_execution_guard WHERE id=1")
    Long nexusMaintenanceOwner();

    @org.apache.ibatis.annotations.Update("UPDATE deployment_execution_guard SET nexus_maintenance_request_id=#{id} WHERE id=1 AND nexus_maintenance_request_id IS NULL AND nexus_restore_request_id IS NULL AND nexus_promotion_request_id IS NULL AND NOT EXISTS (SELECT 1 FROM nexus_dependency_upload WHERE status IN ('PUBLISHING','VERIFY_REQUIRED'))"
        + DEPENDENCY_WRITES_IDLE)
    int reserveNexusMaintenance(Long id);

    @org.apache.ibatis.annotations.Update("UPDATE deployment_execution_guard SET nexus_maintenance_request_id=NULL WHERE id=1 AND nexus_maintenance_request_id=#{id}")
    int releaseNexusMaintenance(Long id);

    @Select("SELECT COUNT(*) FROM nexus_cleanup_request WHERE status='DELETING'")
    long activeNexusCleanupCount();

    @Select("SELECT nexus_restore_request_id FROM deployment_execution_guard WHERE id=1")
    Long nexusRestoreOwner();
    @org.apache.ibatis.annotations.Update("UPDATE deployment_execution_guard SET nexus_restore_request_id=#{id} WHERE id=1 AND nexus_restore_request_id IS NULL AND nexus_maintenance_request_id IS NULL AND nexus_promotion_request_id IS NULL AND NOT EXISTS (SELECT 1 FROM nexus_dependency_upload WHERE status IN ('PUBLISHING','VERIFY_REQUIRED'))"
        + DEPENDENCY_WRITES_IDLE)
    int reserveNexusRestore(Long id);
    @org.apache.ibatis.annotations.Update("UPDATE deployment_execution_guard SET nexus_restore_request_id=NULL WHERE id=1 AND nexus_restore_request_id=#{id}")
    int releaseNexusRestore(Long id);
    @Select("SELECT nexus_promotion_request_id FROM deployment_execution_guard WHERE id=1")
    Long nexusPromotionOwner();
    @org.apache.ibatis.annotations.Update("UPDATE deployment_execution_guard SET nexus_promotion_request_id=#{id} WHERE id=1 AND nexus_restore_request_id IS NULL AND nexus_maintenance_request_id IS NULL AND nexus_promotion_request_id IS NULL AND NOT EXISTS (SELECT 1 FROM nexus_dependency_upload WHERE status IN ('PUBLISHING','VERIFY_REQUIRED'))"
        + DEPENDENCY_WRITES_IDLE)
    int reserveNexusPromotion(Long id);
    @org.apache.ibatis.annotations.Update("UPDATE deployment_execution_guard SET nexus_promotion_request_id=NULL WHERE id=1 AND nexus_promotion_request_id=#{id}")
    int releaseNexusPromotion(Long id);
    default void assertNoNexusMaintenance() {
        if(nexusMaintenanceOwner()!=null || nexusRestoreOwner()!=null || nexusPromotionOwner()!=null) throw new org.springframework.web.server.ResponseStatusException(
            org.springframework.http.HttpStatus.CONFLICT,"Nexus 백업 유지보수가 진행 중입니다. 결과와 원본 상태 복구를 확인한 뒤 실행해 주세요.");
    }
}
