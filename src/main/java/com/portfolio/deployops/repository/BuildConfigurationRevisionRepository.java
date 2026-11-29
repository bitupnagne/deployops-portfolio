package com.portfolio.deployops.repository;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 비밀값 없는 빌드 설정 원문의 불변 revision. 갱신 SQL 은 두지 않는다. 삭제는 snapshot 이 참조하지 않는
 * revision 을 최고 관리자가 감사 기록과 함께 지우는 {@code BuildConfigurationRevisionService.purge} 경로뿐이다.
 */
@Mapper
public interface BuildConfigurationRevisionRepository {

    record Row(String revisionId, String kind, String contentSha256, String content, int sizeBytes) { }

    /** 같은 revision 이 이미 있으면 아무것도 바꾸지 않는다(동시 저장에서 중복 키 예외로 끝나지 않게). */
    @Insert("""
        INSERT INTO build_configuration_revision (revision_id, kind, content_sha256, content, size_bytes)
        VALUES (#{revisionId}, #{kind}, #{contentSha256}, #{content}, #{sizeBytes})
        ON DUPLICATE KEY UPDATE revision_id = revision_id
        """)
    int insertIfAbsent(@Param("revisionId") String revisionId, @Param("kind") String kind,
                       @Param("contentSha256") String contentSha256, @Param("content") String content,
                       @Param("sizeBytes") int sizeBytes);

    @Select("""
        SELECT revision_id, kind, content_sha256, content, size_bytes
        FROM build_configuration_revision WHERE revision_id = #{revisionId}
        """)
    Row find(@Param("revisionId") String revisionId);

    /** 최신 커밋 행을 읽는 잠금 조회(트랜잭션의 일관 읽기 snapshot 을 쓰지 않는다). */
    @Select("""
        SELECT revision_id, kind, content_sha256, content, size_bytes
        FROM build_configuration_revision WHERE revision_id = #{revisionId} FOR UPDATE
        """)
    Row findLocked(@Param("revisionId") String revisionId);

    /** 어떤 상태든 배포 요청 snapshot 이 revision ID 를 담고 있는가(승인 기록 보존). */
    @Select("SELECT COUNT(*) FROM deploy_request WHERE plan_snapshot_json LIKE #{pattern}")
    long countSnapshotReferences(@Param("pattern") String pattern);

    @Delete("DELETE FROM build_configuration_revision WHERE revision_id = #{revisionId}")
    int delete(@Param("revisionId") String revisionId);
}
