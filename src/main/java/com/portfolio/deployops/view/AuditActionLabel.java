package com.portfolio.deployops.view;

import java.util.Map;

/**
 * 감사 로그 "행위" 표시 이름. 저장된 값(코드)은 바꾸지 않고 화면에서만 한글 이름으로 보여 준다.
 * 이름이 없는 값(이미 한글이거나 등록되지 않은 코드)은 그대로 돌려준다.
 */
public final class AuditActionLabel {
    private static final Map<String, String> LABELS = Map.ofEntries(
        Map.entry("AGENT_APPROVE", "에이전트 등록 승인"),
        Map.entry("AGENT_ENROLLMENT_ISSUE", "에이전트 등록 코드 발급"),
        Map.entry("AGENT_READ_ONLY_QUERY_RESUME", "에이전트 조회 작업 재개"),
        Map.entry("AGENT_REVOKE", "에이전트 등록 해제"),
        Map.entry("AGENT_UNKNOWN_RESOLVE", "결과 불명 작업 종료(등록 해제 뒤)"),
        Map.entry("AGENT_UNKNOWN_SETTLE", "미확정 작업 확정"),
        Map.entry("INFRASTRUCTURE_JOB_REQUEST", "인프라 작업 요청"),
        Map.entry("LOG_DOWNLOAD", "로그 내려받기"),
        Map.entry("LOG_INCIDENT_ACK", "로그 사건 확인"),
        Map.entry("LOG_INCIDENT_RESOLVE", "로그 사건 해결"),
        Map.entry("LOG_WATCH_PROJECT_RULE_UPDATE", "AI 로그 감시 프로젝트 규칙 변경"),
        Map.entry("LOG_WATCH_RUN_NOW", "AI 로그 감시 즉시 실행"),
        Map.entry("LOG_WATCH_SETTINGS_UPDATE", "AI 로그 감시 설정 변경"),
        Map.entry("LOG_SEARCH", "로그 검색"),
        Map.entry("LOG_SETTINGS_UPDATE", "로그 설정 변경"),
        Map.entry("LOG_TAIL", "최근 로그 조회"),
        Map.entry("NEXUS_AGENT_BINDING", "Nexus 에이전트 연결 변경"),
        Map.entry("RUNNER_TOOLCHAIN_BINDINGS_UPDATE", "Runner 빌드 환경 연결 변경"),
        Map.entry("RUNTIME_BINDING_UPDATE", "실행 설정 연결 변경"),
        Map.entry("RUNTIME_LOG_READ", "컨테이너 로그 조회"),
        Map.entry("RUNTIME_REVISION_CREATE", "실행 설정 개정 생성"),
        Map.entry("SHARED_CACHE_INVALIDATE", "공유 캐시 무효화"),
        Map.entry("SHARED_CACHE_SCOPE_APPROVE", "공유 캐시 범위 승인"),
        Map.entry("SHARED_CACHE_SELECT", "공유 캐시 선택"),
        Map.entry("SHARED_CACHE_WRITER_CONFIG", "공유 캐시 쓰기 설정"),
        Map.entry("STORAGE_BINDING_UPDATE", "저장소 연결 변경"),
        Map.entry("STORAGE_LOCATION_UPDATE", "저장소 위치 변경"));

    private AuditActionLabel() { }

    /** 화면에 보일 이름. 등록된 코드면 한글 이름, 아니면 저장된 값 그대로. */
    public static String label(String action) {
        if (action == null) return "";
        return LABELS.getOrDefault(action, action);
    }

    /** 한글 이름으로 바꿔 보여 준 경우의 원래 코드(보조 표시·검색용). 바꾸지 않았으면 null. */
    public static String code(String action) {
        return action != null && LABELS.containsKey(action) ? action : null;
    }
}
