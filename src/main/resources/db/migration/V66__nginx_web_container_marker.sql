-- r17: an nginx policy created with the "this server's WEB container" destination records the project it targets.
-- Only marked rows are treated as local WEB container proxies; a legacy reverse proxy to 127.0.0.1 stays a normal policy.
ALTER TABLE nginx_change_request
    ADD COLUMN web_container_project_id BIGINT NULL;
