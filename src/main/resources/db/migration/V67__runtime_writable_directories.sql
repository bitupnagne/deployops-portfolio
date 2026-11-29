-- r17: CONTAINER 런타임 설정의 쓰기 가능한 디렉터리(줄바꿈 구분 절대 경로, named volume 으로 마운트).
ALTER TABLE runtime_bindings ADD COLUMN writable_directories VARCHAR(2048) NOT NULL DEFAULT '';
