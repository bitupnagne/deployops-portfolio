package com.portfolio.deployops.domain;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** Explicit TCP host:container bindings; never accepts Docker options, addresses or port ranges. */
public final class ContainerPortBindings {
    private ContainerPortBindings() { }

    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return null;
        if (raw.length() > 2048) throw invalid();
        Map<Integer, Integer> ports = new TreeMap<>();
        for (String entry : raw.split(",", -1)) {
            String value = entry.trim();
            if (!value.matches("[0-9]{1,5}\\s*:\\s*[0-9]{1,5}")) throw invalid();
            String[] pair = value.split(":");
            int host = Integer.parseInt(pair[0].trim());
            int container = Integer.parseInt(pair[1].trim());
            if (host < 1 || host > 65535 || container < 1 || container > 65535) throw invalid();
            if (ports.putIfAbsent(host, container) != null) {
                throw new IllegalArgumentException("컨테이너 게시 포트에 같은 호스트 포트를 중복 지정할 수 없습니다.");
            }
        }
        return ports.entrySet().stream().map(port -> port.getKey() + ":" + port.getValue())
            .collect(Collectors.joining(","));
    }

    public static List<String> bindings(String raw) {
        String normalized = normalize(raw);
        return normalized == null ? List.of() : List.of(normalized.split(","));
    }

    public static boolean containsHostPort(String raw, Integer port) {
        return port != null && bindings(raw).stream().anyMatch(binding -> binding.startsWith(port + ":"));
    }

    /** Host ports the OS nginx (or other well-known WEB services) owns; a loopback WEB container must not take them. */
    public static final java.util.Set<Integer> WEB_RESERVED_HOST_PORTS = java.util.Set.of(8080, 8443);

    /**
     * A WEB container publishes on 127.0.0.1 next to the OS nginx. Privileged host ports (&lt;1024, e.g. 80/443)
     * and the reserved proxy ports would collide with nginx listeners, so they are refused. Returns null when valid.
     */
    public static String webHostPortProblem(String raw) {
        for (String binding : bindings(raw)) {
            int host = Integer.parseInt(binding.substring(0, binding.indexOf(':')));
            if (host < 1024 || WEB_RESERVED_HOST_PORTS.contains(host)) {
                return "WEB 컨테이너의 호스트 포트 " + host + "는 OS nginx와 겹칠 수 있습니다. 1024 이상이며 8080·8443이 아닌 포트(예: 18080)를 사용하세요.";
            }
        }
        return null;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("컨테이너 게시 포트는 1~65535 범위의 호스트:컨테이너를 쉼표로 구분해 입력하세요. TCP만 지원합니다.");
    }
}
