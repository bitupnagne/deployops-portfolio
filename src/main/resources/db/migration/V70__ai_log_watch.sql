-- r19: AI 로그 감시와 장애 브리핑(docs/39-ai-log-briefing.md).
-- 중앙 로그 저장소(V68 log_segment)를 1분마다 읽어 오류 후보를 사건(incident)으로 묶고, AI 또는 규칙 판정을 남긴다.
-- 로그 본문은 여기에 두지 않는다. 사건마다 가린(마스킹) 대표 발췌만 남긴다. 시각은 모두 UTC.

-- 세그먼트별 처리 위치. processed_length 는 gzip member 경계(늘 이전에 본 committed_length)이고,
-- skip_lines 는 그 위치부터 이미 처리한 줄 수(한 주기 줄 수 상한에 걸려 member 중간에서 멈춘 경우)다.
CREATE TABLE IF NOT EXISTS log_watch_cursor (
  segment_id BIGINT NOT NULL PRIMARY KEY,
  processed_length BIGINT NOT NULL,
  skip_lines BIGINT NOT NULL DEFAULT 0,
  updated_at DATETIME(3) NOT NULL
);

CREATE TABLE IF NOT EXISTS log_watch_incident (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  signature CHAR(64) NOT NULL,
  project_id BIGINT NULL,
  environment VARCHAR(8) NULL,
  source VARCHAR(16) NOT NULL,
  exception_class VARCHAR(255) NULL,
  normalized_text VARCHAR(512) NOT NULL,
  server_ids VARCHAR(512) NULL,
  server_names VARCHAR(1024) NULL,
  container_names VARCHAR(1024) NULL,
  last_server_id BIGINT NULL,
  first_seen_at DATETIME(6) NOT NULL,
  last_seen_at DATETIME(6) NOT NULL,
  occurrence_count BIGINT NOT NULL,
  last_cycle_count INT NOT NULL,
  excerpt TEXT NOT NULL,
  search_hint VARCHAR(200) NULL,
  verdict VARCHAR(16) NOT NULL,
  severity INT NOT NULL,
  reason VARCHAR(600) NULL,
  action_items VARCHAR(1000) NULL,
  judge_source VARCHAR(8) NOT NULL,
  judge_note VARCHAR(255) NULL,
  model_name VARCHAR(255) NULL,
  judged_at DATETIME(3) NULL,
  ai_pending TINYINT(1) NOT NULL DEFAULT 0,
  status VARCHAR(16) NOT NULL DEFAULT 'NEW',
  acked_by VARCHAR(255) NULL,
  acked_at DATETIME(3) NULL,
  resolved_by VARCHAR(255) NULL,
  resolved_at DATETIME(3) NULL,
  reopened_count INT NOT NULL DEFAULT 0,
  notified_at DATETIME(3) NULL,
  created_at DATETIME(3) NOT NULL,
  updated_at DATETIME(3) NOT NULL,
  UNIQUE KEY uk_log_watch_incident_signature (signature),
  INDEX idx_log_watch_incident_last (last_seen_at),
  INDEX idx_log_watch_incident_project (project_id, last_seen_at),
  INDEX idx_log_watch_incident_pending (ai_pending, last_seen_at)
);

-- 주기 실행 기록(시작·끝·처리 줄 수·후보 수·AI 호출 수·지연). 14일 보관.
CREATE TABLE IF NOT EXISTS log_watch_run (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  instance_id VARCHAR(64) NOT NULL,
  started_at DATETIME(3) NOT NULL,
  finished_at DATETIME(3) NULL,
  status VARCHAR(16) NOT NULL,
  segments_read INT NOT NULL DEFAULT 0,
  lines_read BIGINT NOT NULL DEFAULT 0,
  candidates INT NOT NULL DEFAULT 0,
  incidents_new INT NOT NULL DEFAULT 0,
  incidents_updated INT NOT NULL DEFAULT 0,
  ai_calls INT NOT NULL DEFAULT 0,
  ai_failures INT NOT NULL DEFAULT 0,
  ai_status VARCHAR(16) NULL,
  ai_message VARCHAR(255) NULL,
  lag_sec BIGINT NOT NULL DEFAULT 0,
  skipped_lines BIGINT NOT NULL DEFAULT 0,
  line_cap_hit TINYINT(1) NOT NULL DEFAULT 0,
  message VARCHAR(500) NULL,
  INDEX idx_log_watch_run_started (started_at)
);

-- 여러 Deploy 인스턴스가 떠 있어도 한 곳에서만 감시가 돌게 하는 실행 표식(임대). 행은 하나(id=1)뿐이다.
CREATE TABLE IF NOT EXISTS log_watch_lease (
  id INT NOT NULL PRIMARY KEY,
  owner VARCHAR(64) NULL,
  expires_at DATETIME(3) NULL,
  heartbeat_at DATETIME(3) NULL
);
INSERT INTO log_watch_lease (id) SELECT 1 FROM DUAL WHERE NOT EXISTS (SELECT 1 FROM log_watch_lease WHERE id = 1);

-- 프로젝트별 추가 후보 패턴·제외 패턴(한 줄에 정규식 하나).
CREATE TABLE IF NOT EXISTS log_watch_project_rule (
  project_id BIGINT NOT NULL PRIMARY KEY,
  include_patterns TEXT NULL,
  exclude_patterns TEXT NULL,
  updated_by VARCHAR(255) NULL,
  updated_at DATETIME(3) NOT NULL
);
