-- Observed Runner/agent/daemon identity is evidence, not a permanent READY flag.
-- Recheck the current GitLab eligible Runner set and daemon before binding/use.
CREATE TABLE IF NOT EXISTS runner_toolchain_availability (
  project_id BIGINT NOT NULL,
  spec_hash CHAR(64) NOT NULL,
  runner_id BIGINT NOT NULL,
  server_id BIGINT NOT NULL,
  agent_binding_id VARCHAR(100) NOT NULL,
  manager_system_id VARCHAR(128) NOT NULL,
  daemon_id VARCHAR(128) NOT NULL,
  image_reference VARCHAR(500) NOT NULL,
  config_digest VARCHAR(71) NOT NULL,
  platform VARCHAR(32) NOT NULL,
  runner_config_hash CHAR(64) NOT NULL,
  checked_at DATETIME(6) NOT NULL,
  PRIMARY KEY (project_id,spec_hash,runner_id)
);
