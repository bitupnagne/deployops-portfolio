-- Trusted writer only. Scope grants and approved inventories are authority; OCI tags are not.
CREATE TABLE IF NOT EXISTS dependency_cache_scope (
 scope_id VARCHAR(80) PRIMARY KEY, hosted_repository VARCHAR(60) NOT NULL, read_endpoint VARCHAR(1024) NOT NULL,
 generation BIGINT NOT NULL, active BOOLEAN NOT NULL, updated_at DATETIME(6) NOT NULL
);
CREATE TABLE IF NOT EXISTS dependency_cache_scope_project (
 scope_id VARCHAR(80) NOT NULL, project_id BIGINT NOT NULL, binding_generation CHAR(64) NOT NULL,
 PRIMARY KEY(scope_id,project_id)
);
CREATE TABLE IF NOT EXISTS dependency_cache_binding (
 project_id BIGINT NOT NULL, scope_key VARCHAR(64) NOT NULL, batch_id VARCHAR(36) NOT NULL,
 scope_id VARCHAR(80) NOT NULL, scope_generation BIGINT NOT NULL, manifest_hash CHAR(64) NOT NULL,
 approved_preflight_hash CHAR(64) NOT NULL, updated_at DATETIME(6) NOT NULL,
 PRIMARY KEY(project_id,scope_key)
);
CREATE TABLE IF NOT EXISTS dependency_cache_entry (
 cache_key CHAR(64) PRIMARY KEY, scope_id VARCHAR(80) NOT NULL, scope_generation BIGINT NOT NULL,
 content_hash CHAR(64) NOT NULL, builder_reference VARCHAR(500) NOT NULL, platform VARCHAR(32) NOT NULL,
 source_batch_id VARCHAR(36) NOT NULL, state VARCHAR(24) NOT NULL, descriptor_json TEXT NULL,
 lease_owner VARCHAR(80) NULL, lease_until DATETIME(6) NULL, message VARCHAR(500) NULL,
 created_at DATETIME(6) NOT NULL, updated_at DATETIME(6) NOT NULL,
 INDEX idx_dependency_cache_work(state,lease_until)
);
CREATE TABLE IF NOT EXISTS dependency_cache_asset_ref (
 cache_key CHAR(64) NOT NULL, hosted_repository VARCHAR(60) NOT NULL, path_hash CHAR(64) NOT NULL,
 target_path VARCHAR(1000) NOT NULL, sha256 CHAR(64) NOT NULL, size_bytes BIGINT NOT NULL,
 PRIMARY KEY(cache_key,path_hash), INDEX idx_dependency_cache_asset(hosted_repository,path_hash)
);
