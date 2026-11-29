-- WAR on Tomcat 실행 profile(spec 7.3): context 경로·HTTP 포트·JVM 옵션·쓰기 디렉터리·서버 설치 벤더/native 경로.
-- 배포시스템이 검증한 canonical JSON 만 저장한다. NULL 이면 기존처럼 저장소 Dockerfile 로 이미지를 만든다.
-- V1__baseline.sql 은 동결이므로 이 컬럼은 여기서만 추가한다(재실행 안전을 위해 IF NOT EXISTS).
ALTER TABLE project
    ADD COLUMN IF NOT EXISTS war_runtime_profile TEXT NULL AFTER runtime_base_image;
