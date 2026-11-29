-- 승인 snapshot 이 참조하는 비밀값 없는 빌드 설정 원문(Maven settings·Gradle init script·npm registry·WAR 실행 profile)의
-- 불변 revision (spec 8, plan Task 7). revision_id = SHA-256(kind + 줄바꿈 + 원문), content_sha256 = SHA-256(원문).
-- 같은 내용은 한 번만 저장하고 갱신·삭제 경로는 두지 않는다. 실제 credential 은 원문에 넣지 않고 환경변수 참조로만 둔다.
-- V1__baseline.sql 은 동결이므로 새 표는 여기서만 만든다(재실행 안전을 위해 IF NOT EXISTS).

CREATE TABLE IF NOT EXISTS build_configuration_revision (
  revision_id CHAR(64) NOT NULL PRIMARY KEY,
  kind VARCHAR(32) NOT NULL,
  content_sha256 CHAR(64) NOT NULL,
  content LONGTEXT NOT NULL,
  size_bytes INT NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_build_configuration_revision_content (kind, content_sha256)
);
