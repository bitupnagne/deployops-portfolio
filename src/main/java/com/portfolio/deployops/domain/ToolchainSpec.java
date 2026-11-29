package com.portfolio.deployops.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 빌드·실행 환경 조합의 불변 명세(spec 7.1·7.3). 같은 입력이면 specHash 가 같고 이미지를 다시 만들지 않는다.
 *
 * <p>family: {@code MAVEN}/{@code GRADLE}(kind=BUILD, JDK 필수), {@code TOMCAT_RUNTIME}(kind=RUNTIME).
 * TOMCAT_RUNTIME 의 canonical JSON·specHash 는 Task 12 의 {@link TomcatRuntimeSpecification} 과 완전히 같다
 * (이미 만든 runtime 이미지 label 의 specHash 가 카탈로그와 일치). NODE는 Node/관리자 필드 집합,
 * JDK는 Maven/Gradle 없이 java·javac를 제공하는 빌드 환경이다.
 *
 * <p>build family 의 jdk* 는 <b>도구를 실행하는 JVM</b>(Gradle 실행 JVM, Maven 실행 JVM)이다. 앱 target JDK·runtime 과
 * 분리한다. 라이브러리 반입 batch 는 key 에 넣지 않는다.
 */
public record ToolchainSpec(
    Family family,
    String jdkVendor, String jdkVersion, String jdkArchiveSha256,
    String toolVersion, String toolArchiveSha256,
    String baseImage, String os, String arch,
    String recipeRevision, String configRevision, String nodeManager) {

    /** Existing Java families keep their canonical schema and constructor. */
    public ToolchainSpec(Family family, String jdkVendor, String jdkVersion, String jdkArchiveSha256,
        String toolVersion, String toolArchiveSha256, String baseImage, String os, String arch,
        String recipeRevision, String configRevision) {
        this(family, jdkVendor, jdkVersion, jdkArchiveSha256, toolVersion, toolArchiveSha256,
            baseImage, os, arch, recipeRevision, configRevision, null);
    }

    public enum Family {
        MAVEN("BUILD", "maven"), GRADLE("BUILD", "gradle"), TOMCAT_RUNTIME("RUNTIME", "tomcat"),
        NODE("BUILD", "node"), JDK("BUILD", "javac"),
        /** 앱 이미지의 실행 기반(RUNTIME 슬롯): JRE 또는 JDK 재료, 비root. 빌드(MAVEN/GRADLE, BUILD 슬롯)와 함께 묶을 수 있다. */
        JAVA_RUNTIME("RUNTIME", "java");
        public final String kind;
        public final String toolName;
        Family(String kind, String toolName) { this.kind = kind; this.toolName = toolName; }
        /** 재료가 JDK/JRE 하나뿐인 family(도구 배포본 없음). */
        public boolean jdkOnly() { return this == JDK || this == JAVA_RUNTIME; }
    }

    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DIGEST_REF = Pattern.compile("[a-z0-9][a-z0-9._:/-]*@sha256:[0-9a-f]{64}");
    private static final Pattern TEXT = Pattern.compile("[A-Za-z0-9._+-]{1,64}");
    private static final Pattern MAVEN_VERSION = Pattern.compile("([3-9])\\.([0-9]{1,2})\\.([0-9]{1,3})");
    private static final Pattern GRADLE_VERSION = Pattern.compile("([5-9]|[1-9][0-9])\\.([0-9]{1,2})(\\.[0-9]{1,2})?");

    public ToolchainSpec {
        if (family == null) throw invalid("family");
        if (family == Family.NODE) {
            require(Pattern.compile("npm|yarn"), nodeManager, "Node 패키지 관리자");
            require(Pattern.compile("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}"), jdkVersion, "Node 정확한 버전");
            require(Pattern.compile("[0-9]{1,3}\\.[0-9]{1,3}\\.[0-9]{1,3}"), toolVersion, "관리자 정확한 버전");
            require(SHA256, jdkArchiveSha256, "Node 입력 SHA-256");
            require(SHA256, toolArchiveSha256, "관리자 입력 SHA-256");
            require(DIGEST_REF, baseImage, "base 이미지(@sha256 고정)");
            require(Pattern.compile("linux"), os, "OS");
            require(Pattern.compile("amd64|arm64"), arch, "CPU 아키텍처");
            require(SHA256, recipeRevision, "recipe revision");
            if (configRevision != null) throw invalid("Node config revision");
            jdkVendor = "nodejs";
        } else if (family == Family.TOMCAT_RUNTIME) {
            // 검증·정규화는 Task 12 record 가 정본이다.
            new TomcatRuntimeSpecification(jdkVendor, jdkVersion, jdkArchiveSha256, toolVersion, toolArchiveSha256,
                baseImage, os, arch, recipeRevision, configRevision);
        } else {
            require(TEXT, jdkVendor, "JDK 공급사");
            require(TEXT, jdkVersion, "JDK 정확한 버전(patch 포함)");
            require(SHA256, jdkArchiveSha256, "JDK 입력 SHA-256");
            if (family.jdkOnly()) {
                toolVersion = jdkVersion;
                toolArchiveSha256 = jdkArchiveSha256;
            } else {
                require(family == Family.MAVEN ? MAVEN_VERSION : GRADLE_VERSION, toolVersion,
                    family == Family.MAVEN ? "Maven 정확한 버전(예: 3.9.9)" : "Gradle 정확한 버전(예: 8.5)");
                require(SHA256, toolArchiveSha256, "도구 입력 SHA-256");
            }
            require(DIGEST_REF, baseImage, "base 이미지(@sha256 고정)");
            require(Pattern.compile("linux"), os, "OS");
            require(Pattern.compile("amd64|arm64"), arch, "CPU 아키텍처");
            require(SHA256, recipeRevision, "recipe revision");
            if (configRevision != null && !configRevision.isEmpty())
                throw new IllegalArgumentException("빌드 환경에는 기본 설정 revision 을 쓰지 않습니다.");
            configRevision = null;
            if (!family.jdkOnly()) assertCompatible(family, jdkVersion, toolVersion);
        }
    }

    public static ToolchainSpec of(TomcatRuntimeSpecification runtime) {
        return new ToolchainSpec(Family.TOMCAT_RUNTIME, runtime.jreVendor(), runtime.jreVersion(), runtime.jreArchiveSha256(),
            runtime.tomcatVersion(), runtime.tomcatArchiveSha256(), runtime.baseImage(), runtime.os(), runtime.arch(),
            runtime.recipeRevision(), runtime.configRevision());
    }

    /** 저장한 canonical JSON 에서 다시 만든다. 다시 계산한 canonical JSON 이 원문과 같아야 한다(변조·형식 차이 거절). */
    public static ToolchainSpec fromCanonicalJson(String canonical) {
        Map<String, String> fields = new LinkedHashMap<>();
        Matcher pair = Pattern.compile("\"([A-Za-z0-9]+)\":\"([^\"\\\\]*)\"").matcher(canonical == null ? "" : canonical);
        while (pair.find()) fields.put(pair.group(1), pair.group(2));
        Family family = Family.valueOf(fields.getOrDefault("family", ""));
        ToolchainSpec spec = family == Family.NODE
            ? new ToolchainSpec(family, "nodejs", fields.get("nodeVersion"), fields.get("nodeArchiveSha256"),
                fields.get("managerVersion"), fields.get("managerArchiveSha256"), fields.get("baseImage"), fields.get("os"),
                fields.get("arch"), fields.get("recipeRevision"), null, fields.get("nodeManager"))
            : family == Family.TOMCAT_RUNTIME
            ? new ToolchainSpec(family, fields.get("jreVendor"), fields.get("jreVersion"), fields.get("jreArchiveSha256"),
                fields.get("tomcatVersion"), fields.get("tomcatArchiveSha256"), fields.get("baseImage"), fields.get("os"),
                fields.get("arch"), fields.get("recipeRevision"), fields.get("configRevision"))
            : new ToolchainSpec(family, fields.get("jdkVendor"), fields.get("jdkVersion"), fields.get("jdkArchiveSha256"),
                fields.get("toolVersion"), fields.get("toolArchiveSha256"), fields.get("baseImage"), fields.get("os"),
                fields.get("arch"), fields.get("recipeRevision"), null);
        if (!spec.canonicalJson().equals(canonical)) throw new IllegalArgumentException("저장된 빌드 환경 명세가 canonical 형식이 아닙니다.");
        return spec;
    }

    public String kind() { return family.kind; }

    public String nodeVersion() { return family == Family.NODE ? jdkVersion : null; }

    public TomcatRuntimeSpecification tomcat() {
        if (family != Family.TOMCAT_RUNTIME) throw new IllegalStateException("Tomcat runtime 명세가 아닙니다.");
        return new TomcatRuntimeSpecification(jdkVendor, jdkVersion, jdkArchiveSha256, toolVersion, toolArchiveSha256,
            baseImage, os, arch, recipeRevision, configRevision);
    }

    /** 키 정렬·공백 없는 canonical JSON. 모든 값은 패턴으로 제한되어 escape 가 필요 없다. */
    public String canonicalJson() {
        if (family == Family.TOMCAT_RUNTIME) return tomcat().canonicalJson();
        if (family == Family.NODE) {
            Map<String, String> node = new java.util.TreeMap<>();
            node.put("arch", arch); node.put("baseImage", baseImage); node.put("family", "NODE"); node.put("kind", "BUILD");
            node.put("nodeVersion", nodeVersion()); node.put("nodeArchiveSha256", jdkArchiveSha256);
            node.put("nodeManager", nodeManager); node.put("managerVersion", toolVersion);
            node.put("managerArchiveSha256", toolArchiveSha256); node.put("os", os);
            node.put("recipeRevision", recipeRevision); node.put("schemaVersion", "1");
            return "{" + node.entrySet().stream().map(e -> "\"" + e.getKey() + "\":\"" + e.getValue() + "\"")
                .collect(java.util.stream.Collectors.joining(",")) + "}";
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("arch", arch);
        fields.put("baseImage", baseImage);
        fields.put("family", family.name());
        fields.put("jdkArchiveSha256", jdkArchiveSha256);
        fields.put("jdkVendor", jdkVendor);
        fields.put("jdkVersion", jdkVersion);
        fields.put("kind", family.kind);
        fields.put("os", os);
        fields.put("recipeRevision", recipeRevision);
        fields.put("schemaVersion", "1");
        if (!family.jdkOnly()) {
            fields.put("toolArchiveSha256", toolArchiveSha256);
            fields.put("toolName", family.toolName);
            fields.put("toolVersion", toolVersion);
        }
        StringBuilder json = new StringBuilder("{");
        fields.forEach((key, value) -> json.append(json.length() == 1 ? "" : ",")
            .append('"').append(key).append("\":\"").append(value).append('"'));
        return json.append('}').toString();
    }

    public String specHash() { return sha256(canonicalJson()); }

    /** 사람이 읽는 이름. 정본 식별자는 specHash 이다. */
    public String displayName() {
        return switch (family) {
            case TOMCAT_RUNTIME -> tomcat().displayName();
            case MAVEN -> "maven" + toolVersion + "-jdk" + jdkVersion;
            case GRADLE -> "gradle" + toolVersion + "-jdk" + jdkVersion;
            case NODE -> "node" + nodeVersion() + "-" + nodeManager + toolVersion;
            case JDK -> "jdk" + jdkVersion + "-" + jdkVendor;
            case JAVA_RUNTIME -> "java-runtime" + jdkVersion + "-" + jdkVendor;
        };
    }

    /** "1.8.0_402" → 8, "17.0.9" → 17, "21.0.2+13" → 21. */
    public static int javaMajor(String version) {
        Matcher legacy = Pattern.compile("1\\.([0-9]+)(\\..*)?").matcher(version);
        if (legacy.matches()) return Integer.parseInt(legacy.group(1));
        Matcher modern = Pattern.compile("([0-9]{1,3}).*").matcher(version);
        if (modern.matches()) return Integer.parseInt(modern.group(1));
        throw new IllegalArgumentException("JDK 버전에서 메이저를 읽을 수 없습니다: " + version);
    }

    /**
     * 도구 실행 JVM 호환 조건. Gradle 9+ 는 실행 JVM 17+, Gradle 8.x 는 8~21(8.5 기준 공식 호환표 상한 21),
     * Maven 4 는 17+, Maven 3.9 는 8+. 앱 target JDK 는 이 판단에 쓰지 않는다(Java 8 target 이라고 JDK 8 로 실행하지 않는다).
     */
    static void assertCompatible(Family family, String jdkVersion, String toolVersion) {
        int java = javaMajor(jdkVersion);
        int toolMajor = Integer.parseInt(toolVersion.substring(0, toolVersion.indexOf('.')));
        if (family == Family.GRADLE) {
            if (toolMajor >= 9 && java < 17)
                throw new IllegalArgumentException("Gradle " + toolVersion + " 은 실행 JVM 17 이상이 필요합니다(선택: JDK " + java + ").");
            if (toolMajor == 8 && (java < 8 || java > 21))
                throw new IllegalArgumentException("Gradle " + toolVersion + " 은 실행 JVM 8~21 에서만 실행합니다(선택: JDK " + java + ").");
            if (toolMajor < 8 && java > 17)
                throw new IllegalArgumentException("Gradle " + toolVersion + " 은 JDK " + java + " 실행을 지원하지 않습니다.");
        } else if (family == Family.MAVEN) {
            if (toolMajor >= 4 && java < 17)
                throw new IllegalArgumentException("Maven " + toolVersion + " 은 실행 JVM 17 이상이 필요합니다(선택: JDK " + java + ").");
            if (toolMajor == 3 && java < 8)
                throw new IllegalArgumentException("Maven " + toolVersion + " 은 실행 JVM 8 이상이 필요합니다.");
        }
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void require(Pattern pattern, String value, String label) {
        if (value == null || !pattern.matcher(value).matches())
            throw new IllegalArgumentException("빌드 환경 명세의 " + label + " 값이 올바르지 않습니다.");
    }

    private static IllegalArgumentException invalid(String label) {
        return new IllegalArgumentException("빌드 환경 명세의 " + label + " 값이 올바르지 않습니다.");
    }
}
