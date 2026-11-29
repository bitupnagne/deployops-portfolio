-- r18: 중앙 로그 저장소 인덱스(docs/33-central-log-shipping-contract.md).
-- 로그 본문은 deployops.logs.root 아래 다중 member gzip 파일에 있고, 이 표들은 커서·세그먼트 통계·수집 공백만 담는다.
-- server FK 는 두지 않는다(서버를 지운 뒤에도 보존 기간까지 로그를 남긴다). 시각은 모두 UTC.
CREATE TABLE IF NOT EXISTS log_stream (
  server_id BIGINT NOT NULL,
  stream VARCHAR(32) NOT NULL,
  machine_id CHAR(32) NULL,
  cursor_value VARCHAR(512) NULL,
  last_entry_ts DATETIME(6) NULL,
  last_batch_at DATETIME(3) NULL,
  updated_at DATETIME(3) NOT NULL,
  PRIMARY KEY (server_id, stream)
);

CREATE TABLE IF NOT EXISTS log_segment (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  server_id BIGINT NOT NULL,
  server_name VARCHAR(255) NOT NULL,
  source VARCHAR(16) NOT NULL,
  project_id BIGINT NULL,
  component_id BIGINT NULL,
  environment VARCHAR(8) NULL,
  container_name VARCHAR(255) NULL,
  hour_start DATETIME NOT NULL,
  seq INT NOT NULL,
  rel_path VARCHAR(512) NOT NULL,
  first_ts DATETIME(6) NOT NULL,
  last_ts DATETIME(6) NOT NULL,
  line_count BIGINT NOT NULL,
  raw_bytes BIGINT NOT NULL,
  committed_length BIGINT NOT NULL,
  sealed TINYINT(1) NOT NULL DEFAULT 0,
  sha256 CHAR(64) NULL,
  prev_sha256 CHAR(64) NULL,
  state VARCHAR(16) NOT NULL DEFAULT 'OK',
  created_at DATETIME(3) NOT NULL,
  sealed_at DATETIME(3) NULL,
  UNIQUE KEY uk_log_segment_path (rel_path),
  UNIQUE KEY uk_log_segment_key (server_id, source, container_name, hour_start, seq),
  INDEX idx_log_segment_project (project_id, hour_start),
  INDEX idx_log_segment_server (server_id, source, hour_start),
  INDEX idx_log_segment_last (sealed, last_ts)
);

CREATE TABLE IF NOT EXISTS log_gap (
  id BIGINT AUTO_INCREMENT PRIMARY KEY,
  server_id BIGINT NOT NULL,
  stream VARCHAR(32) NOT NULL,
  from_ts DATETIME(6) NOT NULL,
  to_ts DATETIME(6) NOT NULL,
  reason VARCHAR(24) NOT NULL,
  detected_at DATETIME(3) NOT NULL,
  INDEX idx_log_gap_server (server_id, from_ts)
);
