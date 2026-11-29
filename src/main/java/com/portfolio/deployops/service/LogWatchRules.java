package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogWatchIncident;
import java.util.List;

/**
 * r19 규칙 판정. AI 가 꺼져 있거나 답이 없을 때(시간 초과·형식 오류) 대신 쓰고, AI 판단을 기다리는 동안에도 화면에 보인다.
 * 메모리 부족·연결 실패 반복·5xx 급증·Nginx crit 이상은 장애(OUTAGE) 후보, 그 밖은 오류(ERROR).
 */
final class LogWatchRules {
    private LogWatchRules() { }

    /** 연결 실패가 한 주기에 이만큼 이상이면 반복으로 본다. */
    static final int CONNECTION_REPEAT = 3;

    record Verdict(String verdict, int severity, String reason, List<String> actions) { }

    record Signals(boolean oom, boolean connection, boolean nginxSevere, boolean http5xx, String httpStatus, long cycleCount,
                   String source, String exceptionClass) { }

    static Verdict judge(Signals s) {
        if (s.oom()) return new Verdict(LogWatchIncident.OUTAGE, 5,
            "메모리 부족(OutOfMemoryError 등)이 기록되었습니다.\n서비스가 멈추거나 재시작되었을 수 있습니다.",
            List.of("컨테이너 메모리 한도와 JVM 힙 설정 확인", "같은 시각 재시작·배포 여부 확인", "로그 조회에서 앞뒤 기록 확인"));
        if (s.http5xx()) return new Verdict(LogWatchIncident.OUTAGE, 4,
            "Nginx 에서 1분에 5xx 응답이 기준 이상 나왔습니다(주로 HTTP " + (s.httpStatus() == null ? "5xx" : s.httpStatus()) + ").\n사용자 요청이 실패하고 있을 수 있습니다.",
            List.of("뒤쪽 WAS·컨테이너 상태 확인", "Nginx 오류 로그의 upstream 오류 확인", "서버 상태 보드에서 상태 확인 결과 확인"));
        if (s.nginxSevere()) return new Verdict(LogWatchIncident.OUTAGE, 4,
            "Nginx 오류 로그에 crit·alert·emerg 수준 기록이 있습니다.",
            List.of("Nginx 오류 로그 확인", "Nginx 설정·인증서·디스크 상태 확인"));
        if (s.connection() && s.cycleCount() >= CONNECTION_REPEAT) return new Verdict(LogWatchIncident.OUTAGE, 4,
            "연결 거부·연결 실패가 한 주기에 " + s.cycleCount() + "번 반복되었습니다.\n연결 대상(DB·외부 연동·뒤쪽 서버)이 응답하지 않을 수 있습니다.",
            List.of("연결 대상 서비스 상태 확인", "방화벽·포트·접속 정보 확인"));
        return new Verdict(LogWatchIncident.ERROR, 3,
            (s.exceptionClass() == null ? "오류 로그가 기록되었습니다." : "예외 " + simpleName(s.exceptionClass()) + " 가 기록되었습니다.")
                + "\n규칙으로만 판정했습니다(장애 여부는 로그를 직접 확인하세요).",
            List.of("로그 조회에서 앞뒤 기록 확인"));
    }

    /** 규칙 판정 둘 중 더 심각한 것(규칙 판정 사건이 재발할 때). */
    static Verdict worse(Verdict a, Verdict b) {
        int ra = rank(a.verdict()), rb = rank(b.verdict());
        if (ra != rb) return ra > rb ? a : b;
        return a.severity() >= b.severity() ? a : b;
    }

    static int rank(String verdict) {
        return switch (verdict == null ? "" : verdict) {
            case LogWatchIncident.OUTAGE -> 4;
            case LogWatchIncident.ERROR -> 3;
            case LogWatchIncident.TRANSIENT -> 2;
            case LogWatchIncident.IGNORE -> 1;
            default -> 0;
        };
    }

    static String simpleName(String className) {
        int dot = className.lastIndexOf('.');
        return dot < 0 ? className : className.substring(dot + 1);
    }
}
