-- 빌드·실행 환경(toolchain) 카탈로그와 중앙 factory 영속 상태 (spec 7.1·7.2·7.3).
-- 재료(material)는 승인된 불변 입력, 이미지(image)는 specHash 당 하나, 시도(attempt)는 같은 spec 의 진행 중 시도를
-- active_spec_hash UNIQUE 로 하나만 허용한다(여러 프로젝트의 같은 조합 요청을 합친다).
-- 프로젝트 선택(binding)은 generation CAS 로만 바꾼다. 비밀번호·토큰은 어느 열에도 저장하지 않는다.
-- V1__baseline.sql 은 동결이므로 새 표는 여기서만 만든다(재실행 안전을 위해 IF NOT EXISTS).

CREATE TABLE IF NOT EXISTS toolchain_material (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  material_key VARCHAR(200) NOT NULL,
  revision INT NOT NULL,
  material_type VARCHAR(32) NOT NULL,
  vendor VARCHAR(64) NOT NULL,
  version VARCHAR(64) NOT NULL,
  os VARCHAR(16) NOT NULL,
  arch VARCHAR(16) NOT NULL,
  source_kind VARCHAR(16) NOT NULL,
  raw_repository VARCHAR(60) NULL,
  raw_path VARCHAR(500) NULL,
  registry_reference VARCHAR(500) NULL,
  sha256 CHAR(64) NOT NULL,
  -- 승인 대기·승인 재료의 "종류:SHA-256". 반려되면 NULL 로 비워 같은 내용을 다시 등록할 수 있게 한다(NULL 은 UNIQUE 중복 허용).
  live_key VARCHAR(100) NULL,
  size_bytes BIGINT NULL,
  config_digest VARCHAR(71) NULL,
  status VARCHAR(24) NOT NULL,
  requester_id BIGINT NOT NULL,
  approver_id BIGINT NULL,
  reason VARCHAR(500) NOT NULL,
  decision_reason VARCHAR(500) NULL,
  verification_json TEXT NULL,
  verified_at DATETIME(6) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  decided_at DATETIME(6) NULL,
  UNIQUE KEY uk_toolchain_material_revision (material_key, revision),
  UNIQUE KEY uk_toolchain_material_live (live_key),
  INDEX idx_toolchain_material_status (status, material_type)
);

CREATE TABLE IF NOT EXISTS toolchain_image (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  spec_hash CHAR(64) NOT NULL,
  family VARCHAR(24) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  canonical_spec TEXT NOT NULL,
  display_name VARCHAR(128) NOT NULL,
  recipe_hash CHAR(64) NOT NULL,
  material_hash CHAR(64) NOT NULL,
  image_repository VARCHAR(300) NOT NULL,
  image_tag VARCHAR(128) NOT NULL,
  manifest_digest VARCHAR(71) NOT NULL,
  config_digest VARCHAR(71) NOT NULL,
  platform VARCHAR(32) NOT NULL,
  attested_versions TEXT NOT NULL,
  attempt_id VARCHAR(36) NOT NULL,
  factory_commit CHAR(40) NOT NULL,
  pipeline_id BIGINT NOT NULL,
  job_id BIGINT NOT NULL,
  verified_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  UNIQUE KEY uk_toolchain_image_spec (spec_hash)
);

CREATE TABLE IF NOT EXISTS toolchain_build_attempt (
  id VARCHAR(36) PRIMARY KEY,
  spec_hash CHAR(64) NOT NULL,
  active_spec_hash CHAR(64) NULL,
  family VARCHAR(24) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  canonical_spec TEXT NOT NULL,
  materials_json TEXT NOT NULL,
  material_hash CHAR(64) NOT NULL,
  recipe_hash CHAR(64) NULL,
  status VARCHAR(24) NOT NULL,
  trigger_state VARCHAR(16) NOT NULL DEFAULT 'NONE',
  lease_owner VARCHAR(64) NULL,
  lease_until DATETIME(6) NULL,
  factory_project_id BIGINT NULL,
  factory_ref VARCHAR(255) NULL,
  factory_commit CHAR(40) NULL,
  image_repository VARCHAR(300) NULL,
  image_tag VARCHAR(128) NULL,
  pipeline_id BIGINT NULL,
  job_id BIGINT NULL,
  image_id BIGINT NULL,
  runner_preparation VARCHAR(32) NULL,
  error_code VARCHAR(64) NULL,
  message VARCHAR(1000) NULL,
  requested_by_id BIGINT NOT NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  triggered_at DATETIME(6) NULL,
  finished_at DATETIME(6) NULL,
  UNIQUE KEY uk_toolchain_attempt_active_spec (active_spec_hash),
  INDEX idx_toolchain_attempt_status (status, lease_until),
  INDEX idx_toolchain_attempt_spec (spec_hash, created_at)
);

CREATE TABLE IF NOT EXISTS toolchain_request (
  id VARCHAR(36) PRIMARY KEY,
  project_id BIGINT NOT NULL,
  scope_key VARCHAR(64) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  spec_hash CHAR(64) NOT NULL,
  plan_hash CHAR(64) NOT NULL,
  idempotency_key VARCHAR(64) NOT NULL,
  requester_id BIGINT NOT NULL,
  reason VARCHAR(500) NOT NULL,
  expected_generation BIGINT NOT NULL,
  attempt_id VARCHAR(36) NULL,
  image_id BIGINT NULL,
  status VARCHAR(24) NOT NULL,
  error_code VARCHAR(64) NULL,
  message VARCHAR(1000) NULL,
  created_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  finished_at DATETIME(6) NULL,
  UNIQUE KEY uk_toolchain_request_idempotency (project_id, idempotency_key),
  INDEX idx_toolchain_request_attempt (attempt_id, status),
  INDEX idx_toolchain_request_project (project_id, created_at)
);

-- component 가 없는 프로젝트 기본값은 NULL 대신 명시적 scope_key '*' 로 정규화한다(NULL UNIQUE 회피).
CREATE TABLE IF NOT EXISTS project_toolchain_binding (
  project_id BIGINT NOT NULL,
  scope_key VARCHAR(64) NOT NULL,
  kind VARCHAR(16) NOT NULL,
  image_id BIGINT NOT NULL,
  spec_hash CHAR(64) NOT NULL,
  generation BIGINT NOT NULL,
  request_id VARCHAR(36) NOT NULL,
  updated_by_id BIGINT NOT NULL,
  updated_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
  PRIMARY KEY (project_id, scope_key, kind)
);
