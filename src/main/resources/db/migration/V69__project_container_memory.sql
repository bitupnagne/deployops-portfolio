-- r18 WP6: 프로젝트 기본 컨테이너 메모리(MiB). 우선순위 deploy_component > project > 시스템 설정 deploy.container.memory.
ALTER TABLE project ADD COLUMN container_memory_mib INT NULL;
