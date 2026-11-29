-- 의존성 보관함 승인 삭제 요청 (spec 6.1). Nexus 가 정본이며 목록을 DB 에 복제하지 않는다.
-- 요청 시점의 실제 hosted·component/asset ID·정렬 asset inventory·contentsFingerprint·정책 판단과
-- 승인자·결과 증적만 보존한다. V1__baseline.sql 은 동결이므로 여기서만 만든다.

-- 기존 ENUM 순서를 유지해 저장된 권한의 인덱스를 바꾸지 않는다. 권한을 자동 부여하지 않는다.
ALTER TABLE project_user_permissions MODIFY COLUMN permission ENUM('PROJECT_VIEW','DEPLOY_REQUEST','MR_REVIEW','MR_APPROVE','MR_MERGE','TEST_APPROVE','PROD_APPROVE','TEST_EXECUTE','PROD_EXECUTE','ROLLBACK_EXECUTE','CI_VARIABLE_MANAGE','RUNTIME_CONFIG_MANAGE','RUNTIME_LOG_READ','DEPENDENCY_IMPORT_APPROVE','DEPENDENCY_DELETE_APPROVE') NOT NULL;

CREATE TABLE IF NOT EXISTS nexus_dependency_delete_request (
  id VARCHAR(36) PRIMARY KEY,
  project_id BIGINT NOT NULL,
  requester_id BIGINT NOT NULL,
  approver_id BIGINT NULL,
  reason VARCHAR(500) NOT NULL,
  decision_reason VARCHAR(500) NULL,
  repository_name VARCHAR(60) NOT NULL,
  nexus_base_url VARCHAR(1024) NOT NULL,
  target_kind VARCHAR(16) NOT NULL,
  component_id VARCHAR(256) NOT NULL,
  asset_id VARCHAR(256) NULL,
  coord_group VARCHAR(500) NOT NULL,
  coord_artifact VARCHAR(255) NOT NULL,
  coord_version VARCHAR(255) NOT NULL,
  inventory_json MEDIUMTEXT NOT NULL,
  contents_fingerprint CHAR(64) NOT NULL,
  policy_json TEXT NOT NULL,
  status VARCHAR(32) NOT NULL,
  error_code VARCHAR(64) NULL,
  message VARCHAR(1000) NULL,
  result_json TEXT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  approved_at DATETIME(6) NULL,
  finished_at DATETIME(6) NULL,
  INDEX idx_dep_delete_project (project_id, created_at),
  INDEX idx_dep_delete_status (status, updated_at)
);
