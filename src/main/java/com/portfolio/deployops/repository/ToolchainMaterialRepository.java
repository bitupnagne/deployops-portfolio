package com.portfolio.deployops.repository;

import com.portfolio.deployops.domain.ToolchainMaterial;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.*;

/** 빌드 환경 재료. 승인/반려는 PENDING_APPROVAL 을 조건으로 거는 CAS 이며 승인된 기록은 갱신하지 않는다. */
@Mapper
public interface ToolchainMaterialRepository {
    @Insert("""
        INSERT INTO toolchain_material (material_key,revision,material_type,vendor,version,os,arch,source_kind,raw_repository,
          raw_path,registry_reference,sha256,live_key,size_bytes,config_digest,status,requester_id,reason,verification_json,verified_at)
        VALUES (#{materialKey},#{revision},#{materialType},#{vendor},#{version},#{os},#{arch},#{sourceKind},#{rawRepository},
          #{rawPath},#{registryReference},#{sha256},#{liveKey},#{sizeBytes},#{configDigest},#{status},#{requesterId},#{reason},
          #{verificationJson},#{verifiedAt})
        """)
    @Options(useGeneratedKeys = true, keyProperty = "id", keyColumn = "id")
    void insert(ToolchainMaterial material);

    @Select("SELECT * FROM toolchain_material WHERE id=#{id}")
    ToolchainMaterial find(Long id);

    @Select("SELECT COALESCE(MAX(revision),0) FROM toolchain_material WHERE material_key=#{materialKey}")
    int maxRevision(String materialKey);

    @Select("""
        SELECT * FROM toolchain_material WHERE material_type=#{type} AND sha256=#{sha256}
          AND status IN ('PENDING_APPROVAL','APPROVED') ORDER BY id LIMIT 1
        """)
    ToolchainMaterial findLiveBySha(@Param("type") String type, @Param("sha256") String sha256);

    @Select("SELECT * FROM toolchain_material ORDER BY material_type, material_key, revision DESC LIMIT 500")
    List<ToolchainMaterial> list();

    @Select("SELECT * FROM toolchain_material WHERE status='APPROVED' ORDER BY material_type, vendor, version, revision DESC")
    List<ToolchainMaterial> approved();

    @Update("""
        UPDATE toolchain_material SET status='APPROVED',approver_id=#{approverId},decision_reason=#{reason},
          verification_json=#{verificationJson},verified_at=#{at},decided_at=#{at}
        WHERE id=#{id} AND status='PENDING_APPROVAL' AND requester_id<>#{approverId} AND sha256=#{sha256}
        """)
    int approve(@Param("id") Long id, @Param("approverId") Long approverId, @Param("reason") String reason,
                @Param("sha256") String sha256, @Param("verificationJson") String verificationJson,
                @Param("at") LocalDateTime at);

    @Update("""
        UPDATE toolchain_material SET status='REJECTED',live_key=NULL,approver_id=#{approverId},decision_reason=#{reason},decided_at=#{at}
        WHERE id=#{id} AND status='PENDING_APPROVAL'
        """)
    int reject(@Param("id") Long id, @Param("approverId") Long approverId, @Param("reason") String reason,
               @Param("at") LocalDateTime at);

    @Update("""
        UPDATE toolchain_material SET verification_json=#{verificationJson},verified_at=#{at}
        WHERE id=#{id} AND status='PENDING_APPROVAL' AND sha256=#{sha256}
        """)
    int reverified(@Param("id") Long id, @Param("sha256") String sha256, @Param("verificationJson") String verificationJson,
                   @Param("at") LocalDateTime at);
}
