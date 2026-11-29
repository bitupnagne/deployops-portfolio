ALTER TABLE deploy_component
    ADD COLUMN container_ports VARCHAR(2048) NULL,
    ADD COLUMN container_memory_mib INT NULL;
