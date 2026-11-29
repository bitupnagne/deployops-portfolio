package com.portfolio.deployops.repository;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * Nexus 이미지 정리 전에 빌드 환경(toolchain) 참조를 읽는 조회 전용 mapper (spec 7.2, plan Task 7).
 * 활성 프로젝트 선택·진행 중 생성 시도·실행 가능한 승인 snapshot 이 가리키는 builder/runtime 과 재료를 모은다.
 */
@Mapper
public interface BuildEnvironmentReferenceRepository {

    record ImageReference(Long id, String imageRepository, String manifestDigest, String canonicalSpec) { }

    record AttemptReference(String imageRepository, Long imageId, String canonicalSpec, String materialsJson) { }

    @Select("""
        SELECT i.id, i.image_repository, i.manifest_digest, i.canonical_spec FROM toolchain_image i
        WHERE i.id IN (SELECT b.image_id FROM project_toolchain_binding b)
        """)
    List<ImageReference> boundImages();

    @Select("SELECT id, image_repository, manifest_digest, canonical_spec FROM toolchain_image WHERE id = #{id}")
    ImageReference image(@Param("id") Long id);

    @Select("""
        SELECT image_repository, image_id, canonical_spec, materials_json FROM toolchain_build_attempt
        WHERE status NOT IN ('READY','FAILED')
        """)
    List<AttemptReference> activeAttempts();

    @Select("""
        SELECT image_repository FROM toolchain_image
        UNION SELECT image_repository FROM toolchain_build_attempt WHERE image_repository IS NOT NULL
        """)
    List<String> toolchainRepositories();

    @Select("SELECT registry_reference FROM toolchain_material WHERE registry_reference IS NOT NULL AND status <> 'REJECTED'")
    List<String> registryMaterials();

    @Select("""
        <script>
        SELECT plan_snapshot_json FROM deploy_request
        WHERE plan_snapshot_json LIKE '%"buildEnvironment"%' AND status IN
        <foreach collection="statuses" item="status" open="(" separator="," close=")">#{status}</foreach>
        </script>
        """)
    List<String> pinnedSnapshots(@Param("statuses") List<String> statuses);
}
