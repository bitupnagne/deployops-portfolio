-- One sample per minute per registration with the most recent observation in that minute.
CREATE TABLE IF NOT EXISTS server_agent_runtime_snapshot (
  server_id BIGINT NOT NULL,
  generation BIGINT NOT NULL,
  sample_minute DATETIME NOT NULL,
  observed_at DATETIME(3) NOT NULL,
  snapshot_json MEDIUMTEXT NOT NULL,
  PRIMARY KEY (server_id, generation, sample_minute),
  INDEX idx_agent_runtime_observed (observed_at),
  CONSTRAINT fk_agent_runtime_server FOREIGN KEY (server_id) REFERENCES server(id) ON DELETE CASCADE
);
