package com.portfolio.deployops.service;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 불변(append-only) 빌드 설정 revision 에 credential 원문이 들어가지 않게 막는 저장 전 검사(plan Task 7 review).
 * 한 번 저장한 원문은 고칠 수 없으므로 의심스러우면 거부하고, 실제 값은 환경변수 참조로만 허용한다.
 *
 * <p>비밀 이름 판정: 이름을 {@code . _ -} 로 나눈 조각이 비밀 단어와 같거나 그 단어로 끝나면 비밀로 본다
 * ({@code db.password}, {@code trustStorePassword}, {@code accessToken} 은 비밀, {@code tokenTtl}, {@code keyAlias} 는 아님).
 */
final class BuildConfigurationSecretScanner {
    private static final Set<String> SECRET_SUFFIXES = Set.of("password", "passwd", "passphrase", "secret", "token",
        "credential", "credentials", "apikey", "privatekey", "secretkey", "accesskey", "authtoken");
    private static final Set<String> SECRET_SEGMENTS = Set.of("pwd", "pass", "auth", "_auth", "_authtoken", "_password");
    /** 허용하는 값: 빈 값 또는 환경변수 참조뿐. */
    private static final Pattern ENV_VALUE = Pattern.compile(
        "\\$\\{env\\.[A-Za-z_][A-Za-z0-9_]*}|\\$\\{[A-Za-z_][A-Za-z0-9_]*}|\\$[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern XML_SECRET_ELEMENT = Pattern.compile(
        "<\\s*(password|passphrase|privateKey)\\b([^>]*?)(/?)>(?:(.*?)<\\s*/\\s*\\1\\s*>)?",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern XML_HTTP_HEADERS = Pattern.compile("<\\s*httpHeaders\\b[^>]*>(.*?)<\\s*/\\s*httpHeaders\\s*>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern XML_VALUE = Pattern.compile("<\\s*value\\b([^>]*)>(.*?)<\\s*/\\s*value\\s*>",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CDATA = Pattern.compile("<!\\[CDATA\\[(.*?)]]>", Pattern.DOTALL);
    /** {@code name = 'v'}, {@code name: "v"}, {@code name 'v'}, {@code name('v')}, {@code setName('v')}. */
    private static final Pattern QUOTED_ASSIGNMENT = Pattern.compile(
        "([A-Za-z_][A-Za-z0-9_.-]*)\\s*(?:=|:|\\(|\\s)\\s*(['\"])(.*?)\\2", Pattern.DOTALL);
    /** properties·npmrc 형식 {@code name=value}(따옴표 없음). */
    private static final Pattern BARE_ASSIGNMENT = Pattern.compile("(?m)^\\s*([A-Za-z0-9_.:/@-]+)\\s*=\\s*(\\S.*?)\\s*$");
    private static final Pattern URL_USER_INFO = Pattern.compile("(?i)[a-z][a-z0-9+.-]*://[^/\\s:@'\"]+:[^/\\s@'\"]+@");
    private static final Pattern SYSTEM_PROPERTY = Pattern.compile("^-D([^=]+)=(.*)$", Pattern.DOTALL);

    private BuildConfigurationSecretScanner() { }

    /** 비밀값이 의심되면 사용자에게 보일 한국어 사유, 없으면 null. 원문 값은 사유에 넣지 않는다. */
    static String findSecret(String kind, String content) {
        if (URL_USER_INFO.matcher(content).find()) return "주소에 사용자 인증 정보가 들어 있습니다.";
        String xml = xmlSecret(content);
        if (xml != null) return xml;
        Matcher quoted = QUOTED_ASSIGNMENT.matcher(content);
        while (quoted.find()) {
            String name = quoted.group(1);
            if (name.length() > 3 && name.startsWith("set") && Character.isUpperCase(name.charAt(3))) name = name.substring(3);
            if (isSecretName(name) && !isAllowedValue(quoted.group(3))) return "'" + shortName(name) + "' 에 문자열 비밀값이 들어 있습니다.";
        }
        if (BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT.equals(kind) || BuildConfigurationRevisionService.NPM_REGISTRY.equals(kind)) {
            Matcher bare = BARE_ASSIGNMENT.matcher(content);
            while (bare.find()) {
                String name = bare.group(1);
                int scope = name.lastIndexOf(':');
                if (scope >= 0) name = name.substring(scope + 1);
                String value = bare.group(2);
                if (value.startsWith("'") || value.startsWith("\"")) continue; // 따옴표 값은 위에서 검사했다.
                if (isSecretName(name.trim()) && !isAllowedValue(value) && !(BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT.equals(kind) && isCodeReference(value)) && !value.matches("(?i)true|false|[0-9]+"))
                    return "'" + shortName(name.trim()) + "' 에 비밀값이 들어 있습니다.";
            }
        }
        return null;
    }

    /** WAR 실행 profile 의 JVM 옵션 {@code -D이름=값} 중 비밀 이름에 환경변수 참조가 아닌 값이 있으면 사유. */
    static String jvmOptionSecret(Iterable<String> options) {
        if (options == null) return null;
        for (String option : options) {
            Matcher property = SYSTEM_PROPERTY.matcher(option == null ? "" : option.trim());
            if (property.matches() && isSecretName(property.group(1)) && !isAllowedValue(stripQuotes(property.group(2))))
                return "JVM 옵션 '-D" + shortName(property.group(1)) + "' 에 비밀값이 들어 있습니다. 배포 서버 환경변수나 설정 파일로 옮겨 주세요.";
        }
        return null;
    }

    private static String xmlSecret(String content) {
        Matcher element = XML_SECRET_ELEMENT.matcher(content);
        while (element.find()) {
            if (!element.group(2).isBlank()) return "<" + element.group(1) + "> 요소에 속성 값이 있습니다.";
            String body = element.group(4) == null ? "" : element.group(4);
            if (!isAllowedValue(unwrapCdata(body))) return "<" + element.group(1) + "> 에 환경변수 참조가 아닌 값이 들어 있습니다.";
        }
        Matcher headers = XML_HTTP_HEADERS.matcher(content);
        while (headers.find()) {
            Matcher value = XML_VALUE.matcher(headers.group(1));
            while (value.find()) {
                if (!value.group(1).isBlank() || !isAllowedValue(unwrapCdata(value.group(2))))
                    return "<httpHeaders> 값은 환경변수 참조만 쓸 수 있습니다.";
            }
        }
        return null;
    }

    static boolean isSecretName(String name) {
        if (name == null) return false;
        for (String segment : name.toLowerCase(Locale.ROOT).split("[._\\-\\s:/]+")) {
            if (segment.isEmpty()) continue;
            if (SECRET_SEGMENTS.contains(segment)) return true;
            for (String suffix : SECRET_SUFFIXES) if (segment.endsWith(suffix)) return true;
        }
        // npmrc 의 _auth, _authToken, _password 처럼 밑줄로 시작하는 이름
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.equals("_auth") || lower.equals("_authtoken") || lower.equals("_password");
    }

    private static boolean isAllowedValue(String value) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.isEmpty() || ENV_VALUE.matcher(trimmed).matches();
    }

    /** Groovy 의 {@code password = deployNexusPassword} 같은 변수 참조(따옴표 없는 식별자·메서드 호출). */
    private static boolean isCodeReference(String value) {
        return value.matches("[A-Za-z_][A-Za-z0-9_.]*(\\(.*\\))?;?");
    }

    private static String unwrapCdata(String body) {
        Matcher cdata = CDATA.matcher(body);
        StringBuilder text = new StringBuilder();
        int last = 0;
        while (cdata.find()) {
            text.append(body, last, cdata.start()).append(cdata.group(1));
            last = cdata.end();
        }
        return text.append(body.substring(last)).toString();
    }

    private static String stripQuotes(String value) {
        String trimmed = value.trim();
        if (trimmed.length() >= 2 && (trimmed.startsWith("'") && trimmed.endsWith("'") || trimmed.startsWith("\"") && trimmed.endsWith("\"")))
            return trimmed.substring(1, trimmed.length() - 1);
        return trimmed;
    }

    private static String shortName(String name) {
        return name.length() > 60 ? name.substring(0, 60) : name;
    }
}
