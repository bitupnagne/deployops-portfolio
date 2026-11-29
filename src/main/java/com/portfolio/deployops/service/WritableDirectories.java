package com.portfolio.deployops.service;

import java.util.ArrayList;
import java.util.List;

/**
 * CONTAINER 런타임의 "쓰기 가능한 디렉터리" 목록 검증. 각 경로는 컨테이너 안에서 named volume 으로 마운트된다(호스트 경로 아님).
 *
 * <p>규칙은 {@link TomcatRuntimeService#parseProfile} 의 쓰기 디렉터리와 같다: 2단계 이상의 안전한 절대 경로,
 * 시스템·JRE 경로와 위·아래로 겹치지 않음, 서로 겹치지 않음, 중복 금지. 추가로 관리 로그({@code /app/logs})·{@code /tmp}·앱 JAR 은
 * 예약 경로라서 쓸 수 없다(기존 "파일 로그 유지"·"/tmp 크기" 설정이 그대로 담당한다).
 */
public final class WritableDirectories {
    public static final int MAX = 8;
    /** 경로 하나의 최대 길이와 저장(줄바꿈 구분) 전체 길이. DB 열(VARCHAR 2048)을 넘지 않게 한다. */
    public static final int MAX_PATH_LENGTH = 200;
    public static final int MAX_TOTAL_LENGTH = 1800;
    private static final List<String> RESERVED = List.of("/app/logs", "/tmp", "/app/app.jar");

    private WritableDirectories() {}

    /** 공백 제거·검증한 목록. 잘못되면 한국어 메시지의 IllegalArgumentException. null 은 빈 목록. */
    public static List<String> normalize(List<String> raw) {
        List<String> result = new ArrayList<>();
        if (raw == null) return List.of();
        for (String item : raw) {
            String path = item == null ? "" : item.trim();
            if (path.isEmpty()) continue;
            if (path.length() > MAX_PATH_LENGTH) throw invalid("쓰기 가능한 디렉터리 경로는 " + MAX_PATH_LENGTH + "자 이하로 입력하세요: " + path.substring(0, 40) + "…");
            if (result.contains(path)) throw invalid("쓰기 가능한 디렉터리가 중복되었습니다: " + path);
            if (!TomcatRuntimeService.ABSOLUTE.matcher(path).matches()
                || List.of(path.split("/")).contains("..") || List.of(path.split("/")).contains("."))
                throw invalid("쓰기 가능한 디렉터리는 '/'로 시작하는 2단계 이상 절대 경로로 입력하세요(예: /data/app, 공백·특수문자 불가): " + path);
            for (String system : TomcatRuntimeService.PROTECTED_PATHS)
                if (TomcatRuntimeService.overlaps(path, system))
                    throw invalid("쓰기 가능한 디렉터리에 JRE·시스템 경로(또는 그 상위·하위)를 지정할 수 없습니다: " + path);
            for (String reserved : RESERVED)
                if (TomcatRuntimeService.overlaps(path, reserved))
                    throw invalid(path + " 는 예약된 경로입니다(/app/logs 는 '파일 로그 유지', /tmp 는 '/tmp 크기' 설정을 쓰세요).");
            result.add(path);
        }
        if (result.size() > MAX) throw invalid("쓰기 가능한 디렉터리는 " + MAX + "개까지 지정할 수 있습니다.");
        for (int i = 0; i < result.size(); i++)
            for (int j = i + 1; j < result.size(); j++)
                if (TomcatRuntimeService.overlaps(result.get(i), result.get(j)))
                    throw invalid("쓰기 가능한 디렉터리는 서로 겹치지 않게 지정하세요: " + result.get(i) + ", " + result.get(j));
        if (join(result).length() > MAX_TOTAL_LENGTH) throw invalid("쓰기 가능한 디렉터리 경로의 전체 길이가 너무 깁니다(합계 " + MAX_TOTAL_LENGTH + "자 이하).");
        return List.copyOf(result);
    }

    /** DB 저장 형식: 줄바꿈으로 구분. */
    public static String join(List<String> paths) { return paths == null ? "" : String.join("\n", paths); }

    public static List<String> parse(String stored) {
        if (stored == null || stored.isBlank()) return List.of();
        return List.of(stored.split("\n"));
    }

    private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
