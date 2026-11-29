package com.portfolio.deployops.domain;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Tomcat 실행(runtime) 이미지 조합의 불변 명세(spec 7.1·7.3, family=TOMCAT_RUNTIME, kind=RUNTIME).
 *
 * <p>JRE vendor·정확한 patch·입력 SHA, Tomcat 정확한 버전·입력 SHA, base digest, OS/arch, recipe revision,
 * 기본 설정 revision 이 같으면 specHash 가 같고 이미지를 다시 만들지 않는다. JRE patch 가 바뀌면 새 spec 이다.
 * 앱 WAR·context·JVM 옵션·포트·쓰기 디렉터리는 프로젝트 실행 profile 값이며 여기에 넣지 않는다.
 */
public record TomcatRuntimeSpecification(
    String jreVendor, String jreVersion, String jreArchiveSha256,
    String tomcatVersion, String tomcatArchiveSha256,
    String baseImage, String os, String arch,
    String recipeRevision, String configRevision) {

    public static final String FAMILY = "TOMCAT_RUNTIME";
    public static final String KIND = "RUNTIME";
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DIGEST_REF = Pattern.compile("[a-z0-9][a-z0-9._:/-]*@sha256:[0-9a-f]{64}");
    private static final Pattern TOMCAT_VERSION = Pattern.compile("(9\\.0|10\\.1|11\\.0)\\.[0-9]{1,3}");
    private static final Pattern TEXT = Pattern.compile("[A-Za-z0-9._+-]{1,64}");

    public TomcatRuntimeSpecification {
        require(TEXT, jreVendor, "JRE 공급사");
        require(TEXT, jreVersion, "JRE 정확한 버전(patch 포함)");
        require(SHA256, jreArchiveSha256, "JRE 입력 SHA-256");
        require(TOMCAT_VERSION, tomcatVersion, "Tomcat 정확한 버전(예: 9.0.124)");
        require(SHA256, tomcatArchiveSha256, "Tomcat 입력 SHA-256");
        require(DIGEST_REF, baseImage, "base 이미지(@sha256 고정)");
        require(Pattern.compile("linux"), os, "OS");
        require(Pattern.compile("amd64|arm64"), arch, "CPU 아키텍처");
        require(SHA256, recipeRevision, "recipe revision");
        require(SHA256, configRevision, "기본 설정 revision");
    }

    /** "9" 또는 "10.1" 처럼 서블릿 namespace 를 결정하는 메이저. */
    public String tomcatMajor() {
        return tomcatVersion.startsWith("9.") ? "9" : tomcatVersion.substring(0, tomcatVersion.lastIndexOf('.'));
    }

    /** 키 순서·공백이 고정된 canonical JSON. 모든 값은 위 패턴으로 제한되어 escape 가 필요 없다. */
    public String canonicalJson() {
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("arch", arch);
        fields.put("baseImage", baseImage);
        fields.put("configRevision", configRevision);
        fields.put("family", FAMILY);
        fields.put("jreArchiveSha256", jreArchiveSha256);
        fields.put("jreVendor", jreVendor);
        fields.put("jreVersion", jreVersion);
        fields.put("kind", KIND);
        fields.put("os", os);
        fields.put("recipeRevision", recipeRevision);
        fields.put("schemaVersion", "1");
        fields.put("tomcatArchiveSha256", tomcatArchiveSha256);
        fields.put("tomcatVersion", tomcatVersion);
        StringBuilder json = new StringBuilder("{");
        fields.forEach((key, value) -> json.append(json.length() == 1 ? "" : ",")
            .append('"').append(key).append("\":\"").append(value).append('"'));
        return json.append('}').toString();
    }

    public String specHash() {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(canonicalJson().getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 사람이 읽는 이름(예: tomcat9.0.124-jre1.8.0_512). 정본 식별자는 specHash 이다. */
    public String displayName() {
        return "tomcat" + tomcatVersion + "-jre" + jreVersion;
    }

    private static void require(Pattern pattern, String value, String label) {
        if (value == null || !pattern.matcher(value).matches())
            throw new IllegalArgumentException("Tomcat runtime 명세의 " + label + " 값이 올바르지 않습니다.");
    }
}
