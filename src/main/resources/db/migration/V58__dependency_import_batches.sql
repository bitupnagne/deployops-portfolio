-- 의존성 패키지(Maven·Gradle) 승인 반입 batch (spec 6).
-- 외부 PC 도구(tools/dependency-package)가 만든 schemaVersion=1 manifest 의 inventory 를 batch/item 으로 보존하고,
-- 서버가 다시 계산한 manifestHash·완전성·원격 사전검사(preflightHash)에 승인을 결속한다.
-- V1__baseline.sql 은 동결이므로 새 표·열은 여기서만 만든다(재실행 안전을 위해 IF NOT EXISTS).

-- 기존 ENUM 순서를 유지해 저장된 권한의 인덱스를 바꾸지 않는다. 권한을 자동 부여하지 않는다.
ALTER TABLE project_user_permissions MODIFY COLUMN permission ENUM('PROJECT_VIEW','DEPLOY_REQUEST','MR_REVIEW','MR_APPROVE','MR_MERGE','TEST_APPROVE','PROD_APPROVE','TEST_EXECUTE','PROD_EXECUTE','ROLLBACK_EXECUTE','CI_VARIABLE_MANAGE','RUNTIME_CONFIG_MANAGE','RUNTIME_LOG_READ','DEPENDENCY_IMPORT_APPROVE') NOT NULL;

CREATE TABLE IF NOT EXISTS nexus_dependency_import_batch (
  id VARCHAR(36) PRIMARY KEY,
  project_id BIGINT NOT NULL,
  created_by_id BIGINT NOT NULL,
  requester_id BIGINT NULL,
  approver_id BIGINT NULL,
  request_reason VARCHAR(500) NULL,
  decision_reason VARCHAR(500) NULL,
  status VARCHAR(32) NOT NULL,
  error_code VARCHAR(64) NULL,
  message VARCHAR(1000) NULL,
  manifest_hash CHAR(64) NOT NULL,
  report_hash CHAR(64) NOT NULL,
  collector_version VARCHAR(32) NOT NULL,
  client_status VARCHAR(16) NOT NULL,
  server_status VARCHAR(16) NOT NULL,
  analysis_json MEDIUMTEXT NULL,
  repository_name VARCHAR(60) NOT NULL,
  repository_format VARCHAR(16) NOT NULL,
  nexus_base_url VARCHAR(1024) NOT NULL,
  path_namespace VARCHAR(1000) NOT NULL DEFAULT '',
  binding_generation CHAR(64) NOT NULL,
  preflight_hash CHAR(64) NULL,
  approved_preflight_hash CHAR(64) NULL,
  file_count INT NOT NULL,
  total_bytes BIGINT NOT NULL,
  remote_started BOOLEAN NOT NULL DEFAULT FALSE,
  cancel_requested BOOLEAN NOT NULL DEFAULT FALSE,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  approved_at DATETIME(6) NULL,
  finished_at DATETIME(6) NULL,
  INDEX idx_dep_import_project (project_id, created_at),
  INDEX idx_dep_import_status (status, updated_at)
);

CREATE TABLE IF NOT EXISTS nexus_dependency_import_item (
  id VARCHAR(36) PRIMARY KEY,
  batch_id VARCHAR(36) NOT NULL,
  target_path VARCHAR(1000) NOT NULL,
  path_sha256 CHAR(64) NOT NULL,
  size_bytes BIGINT NOT NULL,
  sha256 CHAR(64) NOT NULL,
  item_role VARCHAR(16) NOT NULL,
  coord_group VARCHAR(500) NOT NULL,
  coord_artifact VARCHAR(255) NOT NULL,
  coord_version VARCHAR(255) NOT NULL,
  coord_classifier VARCHAR(255) NOT NULL DEFAULT '',
  coord_extension VARCHAR(64) NOT NULL,
  origins VARCHAR(32) NOT NULL,
  upload_id VARCHAR(36) NULL,
  action VARCHAR(16) NULL,
  remote_sha256 CHAR(64) NULL,
  status VARCHAR(32) NOT NULL,
  checksum_status VARCHAR(16) NULL,
  attempts INT NOT NULL DEFAULT 0,
  message VARCHAR(500) NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_dep_import_item_path (batch_id, path_sha256),
  INDEX idx_dep_import_item_status (batch_id, status)
);

-- 기존 청크 전송 세션을 batch item 에 결속한다. 결속된 세션은 단건 등록 API 로 게시할 수 없다.
ALTER TABLE nexus_dependency_upload ADD COLUMN IF NOT EXISTS batch_id VARCHAR(36) NULL;
ALTER TABLE nexus_dependency_upload ADD COLUMN IF NOT EXISTS item_id VARCHAR(36) NULL;
CREATE INDEX IF NOT EXISTS idx_nexus_upload_batch ON nexus_dependency_upload (batch_id, item_id);
