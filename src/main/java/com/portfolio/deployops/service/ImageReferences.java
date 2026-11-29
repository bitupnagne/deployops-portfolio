package com.portfolio.deployops.service;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 이미지 참조 비교용 정규화. registry 표기 차이(scheme·대소문자·끝 슬래시·tag·Docker Hub 축약
 * {@code tomcat} ≡ {@code docker.io/library/tomcat})만 맞추고, 해석할 수 없는 값은 그대로 두어
 * 비교가 실패하도록(fail closed) 한다.
 */
final class ImageReferences {
    private static final Pattern DIGEST_REFERENCE = Pattern.compile("(.+)@(sha256:[0-9a-f]{64})");

    private ImageReferences() { }

    static String normalizeRepository(String value) {
        if (value == null) return "";
        String normalized = value.trim().toLowerCase(Locale.ROOT).replaceFirst("^[a-z][a-z0-9+.-]*://", "");
        int at = normalized.indexOf('@');
        if (at >= 0) normalized = normalized.substring(0, at);
        while (normalized.endsWith("/")) normalized = normalized.substring(0, normalized.length() - 1);
        int tag = normalized.lastIndexOf(':');
        if (tag > normalized.lastIndexOf('/')) {
            // host:port 만 있는 값(슬래시 없음)은 port 를 tag 로 보지 않는다.
            if (normalized.indexOf('/') > 0) normalized = normalized.substring(0, tag);
        }
        if (normalized.isEmpty()) return normalized;
        int slash = normalized.indexOf('/');
        String first = slash < 0 ? normalized : normalized.substring(0, slash);
        boolean registryHost = slash > 0 && (first.contains(".") || first.contains(":") || "localhost".equals(first));
        if (!registryHost) {
            normalized = "docker.io/" + (slash < 0 ? "library/" + normalized : normalized);
        } else if ("index.docker.io".equals(first) || "registry-1.docker.io".equals(first)) {
            normalized = "docker.io" + normalized.substring(first.length());
        }
        if (normalized.startsWith("docker.io/") && normalized.indexOf('/', "docker.io/".length()) < 0) {
            normalized = "docker.io/library/" + normalized.substring("docker.io/".length());
        }
        return normalized;
    }

    /** {@code repository@sha256:…} 형식 두 값이 같은 이미지인가(digest 같고 정규화한 저장소 같음). */
    static boolean sameDigestReference(String expected, String actual) {
        if (expected == null || actual == null) return false;
        Matcher left = DIGEST_REFERENCE.matcher(expected.trim().toLowerCase(Locale.ROOT));
        Matcher right = DIGEST_REFERENCE.matcher(actual.trim().toLowerCase(Locale.ROOT));
        return left.matches() && right.matches() && left.group(2).equals(right.group(2))
            && normalizeRepository(left.group(1)).equals(normalizeRepository(right.group(1)));
    }
}
