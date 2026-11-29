package com.portfolio.deployops.service;

/**
 * Nexus 가 연동 계정의 요청을 거부했거나(401/403) 그 계정으로 저장소가 보이지 않는 경우(browse 권한 부족).
 * 메시지는 고정 문구 + 저장소 이름·형식·필요한 권한 종류만 담는다(응답 본문·URL·계정은 싣지 않는다).
 * IllegalArgumentException 을 상속해 기존 호출부·테스트의 의미는 그대로이고, 웹 요청에서는
 * GlobalExceptionHandler 가 "서버 오류(500)" 대신 400 + 이 문구로 보인다(r17 D3).
 */
public class NexusRefusalException extends IllegalArgumentException {
    public NexusRefusalException(String message) { super(message); }

    /** Nexus privilege 이름의 형식 부분(raw·npm·maven2·docker). 알 수 없는 값은 '*'. */
    static String privilegeFormat(String format) {
        return format != null && format.matches("raw|npm|maven2|docker") ? format : "*";
    }

    static NexusRefusalException notVisible(String repository, String format) {
        String f = privilegeFormat(format);
        return new NexusRefusalException("연동 계정으로 저장소 '" + repository + "'(" + f + ")를 조회할 수 없습니다. "
            + "저장소가 없거나 Deploy 연동 계정 Role 에 nx-repository-view-" + f + "-*-browse 와 nx-repository-view-" + f
            + "-*-read 권한이 없습니다. Nexus 에서 Role 권한을 추가한 뒤 다시 시도하세요.");
    }

    static NexusRefusalException denied(String action, String format, String privileges) {
        String f = privilegeFormat(format);
        return new NexusRefusalException("Nexus 가 " + action + " 요청을 거부했습니다(권한 부족). Deploy 연동 계정 Role 에 "
            + "nx-repository-view-" + f + "-*-" + privileges + " 권한을 추가하세요.");
    }
}
