package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.TomcatRuntimeSpecification;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * WAR on Tomcat 실행(spec 7.3): 서블릿 namespace 로 Tomcat 메이저 후보 제시, runtime spec 재사용 판단,
 * 프로젝트 실행 profile 검증과 앱 이미지 Dockerfile 생성.
 *
 * <p>특정 프로젝트 전용 경로·이름을 두지 않는다. 프로젝트별 차이는 profile 값(context·JVM 옵션·포트·
 * 쓰기 디렉터리·서버 설치 벤더/native 경로)으로만 표현한다. 업무 라이브러리는 runtime 이미지에 굽지 않는다.
 */
@Service
public class TomcatRuntimeService {

    public static final String TOMCAT_HOME = "/usr/local/tomcat";
    public static final int RUNTIME_UID = 10001;
    /**
     * runtime 이미지가 실행 중 쓰는 디렉터리. 읽기 전용 rootfs 에서는 <b>tmpfs</b> 로만 연결한다
     * (특히 webapps-expanded 는 매 기동 빈 상태여야 한다. 남은 디렉터리는 server.xml deployIgnore 로도 배포하지 않는다).
     */
    public static final List<String> RUNTIME_TMPFS_DIRECTORIES = List.of(TOMCAT_HOME + "/logs",
        TOMCAT_HOME + "/temp", TOMCAT_HOME + "/work", TOMCAT_HOME + "/webapps-expanded");

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern CONTEXT = Pattern.compile("/|(/[A-Za-z0-9._-]{1,64}){1,4}");
    /** 최소 2단계 절대 경로(/data/app). 루트 바로 아래(/opt, /data)는 다른 설치물을 가리거나 소유를 바꿀 수 있어 받지 않는다. */
    static final Pattern ABSOLUTE = Pattern.compile("(/[A-Za-z0-9._-]{1,128}){2,16}");
    private static final Set<String> PROFILE_KEYS = Set.of("contextPath", "httpPort", "jvmOptions",
        "writableDirectories", "vendorReadOnlyPaths", "nativeLibraryPaths");
    /** 위·아래 어느 방향으로도 겹치면 안 되는 경로(Tomcat·JRE 설치, OS 시스템 경로). */
    static final List<String> PROTECTED_PATHS = List.of(TOMCAT_HOME, "/opt/java", "/bin", "/boot", "/dev",
        "/etc", "/lib", "/lib32", "/lib64", "/libx32", "/proc", "/run", "/sbin", "/sys", "/usr", "/var/lib", "/var/run",
        "/var/cache", "/var/spool", "/root");
    // JVM 옵션 허용 목록: 메모리·스택, 안전한 -XX 일부, 예약되지 않은 -D. agent·OnError·보안 관리자 등은 막는다.
    private static final Pattern JVM_MEMORY = Pattern.compile("-X(ms|mx|mn|ss)[0-9]{1,6}[kKmMgG]?");
    private static final Pattern JVM_XX_FLAG = Pattern.compile("-XX:[+-](UseG1GC|UseParallelGC|UseSerialGC|UseConcMarkSweepGC"
        + "|UseStringDeduplication|HeapDumpOnOutOfMemoryError|ExitOnOutOfMemoryError|CrashOnOutOfMemoryError"
        + "|UseContainerSupport|PrintGCDetails|PrintGCDateStamps|DisableExplicitGC|AlwaysPreTouch)");
    private static final Pattern JVM_XX_VALUE = Pattern.compile("-XX:(MaxMetaspaceSize|MetaspaceSize|MaxPermSize|PermSize"
        + "|MaxRAMPercentage|InitialRAMPercentage|MinRAMPercentage|MaxGCPauseMillis|ParallelGCThreads|ConcGCThreads"
        + "|MaxDirectMemorySize|ReservedCodeCacheSize|NewRatio|SurvivorRatio)=[0-9]{1,6}(\\.[0-9]{1,3})?[kKmMgG]?");
    private static final Pattern JVM_HEAP_DUMP_PATH = Pattern.compile("-XX:HeapDumpPath=((/[A-Za-z0-9._-]{1,128}){2,16})");
    private static final Pattern JVM_SYSTEM_PROPERTY = Pattern.compile("-D([A-Za-z0-9._-]{1,128})(=[A-Za-z0-9._:+/,@%-]{0,255})?");
    private static final List<String> RESERVED_PROPERTY_PREFIXES = List.of("catalina.", "deploy.", "java.library.path",
        "java.security.", "java.io.tmpdir", "java.class.path", "java.ext.dirs", "java.endorsed.dirs", "java.home",
        "java.util.logging.", "java.protocol.handler.pkgs", "java.system.class.loader", "org.apache.catalina.",
        "org.apache.tomcat.", "sun.boot.", "jdk.internal.", "user.dir", "user.home", "ignore.endorsed.dirs");

    public enum ServletNamespace { JAVAX, JAKARTA, UNKNOWN }

    /** 프로젝트 실행 profile(이미지 spec 밖). 저장은 canonical JSON. */
    public record WarRuntimeProfile(String contextPath, int httpPort, List<String> jvmOptions,
                                    List<String> writableDirectories, List<String> vendorReadOnlyPaths,
                                    List<String> nativeLibraryPaths) {
        /** webapps 아래 WAR 파일 이름: "/" → ROOT, "/a/b" → a#b (Tomcat 규칙). */
        public String warFileName() {
            return (contextPath.equals("/") ? "ROOT" : contextPath.substring(1).replace('/', '#')) + ".war";
        }
    }

    // ---------------------------------------------------------------- Tomcat 메이저 후보

    /**
     * 빌드 파일 선언만 읽어 javax(Tomcat 9) / jakarta(Tomcat 10.1) 후보를 제시한다. 결과는 후보이며 사람이 확정한다.
     * Spring Boot 2.x → javax, 3.x 이상 → jakarta. servlet API 좌표가 있으면 그 근거를 함께 본다.
     */
    public Map<String, Object> suggestTomcat(Map<String, String> files) {
        List<String> evidence = new ArrayList<>();
        Set<ServletNamespace> votes = new LinkedHashSet<>();
        Pattern bootParent = Pattern.compile("(?s)<parent>.*?<artifactId>\\s*spring-boot-starter-parent\\s*</artifactId>.*?<version>\\s*([0-9]+)\\.[^<]*</version>.*?</parent>");
        Pattern bootGradle = Pattern.compile("org\\.springframework\\.boot['\"]?\\s*\\)?\\s*version\\s*\\(?\\s*['\"]([0-9]+)\\.|spring-boot-gradle-plugin:([0-9]+)\\.");
        for (var entry : (files == null ? Map.<String, String>of() : files).entrySet()) {
            String path = entry.getKey(), text = entry.getValue() == null ? "" : entry.getValue();
            String declarative = text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "").replaceAll("(?s)<!--.*?-->", "");
            Matcher boot = (path.endsWith("pom.xml") ? bootParent : bootGradle).matcher(declarative);
            if (boot.find()) {
                int major = Integer.parseInt(boot.group(1) != null ? boot.group(1) : boot.group(2));
                votes.add(major >= 3 ? ServletNamespace.JAKARTA : ServletNamespace.JAVAX);
                evidence.add(path + ": Spring Boot " + major + ".x 선언 → " + (major >= 3 ? "jakarta" : "javax"));
            }
            if (declarative.contains("jakarta.servlet-api") || declarative.contains("jakarta.servlet:")) {
                votes.add(ServletNamespace.JAKARTA); evidence.add(path + ": jakarta.servlet API 좌표");
            }
            if (declarative.contains("javax.servlet-api") || declarative.contains("javax.servlet:")) {
                votes.add(ServletNamespace.JAVAX); evidence.add(path + ": javax.servlet API 좌표");
            }
        }
        ServletNamespace namespace = votes.size() == 1 ? votes.iterator().next() : ServletNamespace.UNKNOWN;
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("servletNamespace", namespace.name());
        result.put("suggestedTomcatMajor", switch (namespace) { case JAVAX -> "9"; case JAKARTA -> "10.1"; case UNKNOWN -> null; });
        result.put("evidence", evidence);
        result.put("confirmationRequired", true);
        result.put("message", switch (namespace) {
            case JAVAX -> "javax.* 서블릿(Spring Boot 2.x 등)으로 보여 Tomcat 9 후보를 제시합니다. 담당자가 확인 후 확정하세요.";
            case JAKARTA -> "jakarta.* 서블릿(Spring Boot 3 이상 등)으로 보여 Tomcat 10.1 후보를 제시합니다. 담당자가 확인 후 확정하세요.";
            case UNKNOWN -> votes.isEmpty()
                ? "서블릿 namespace 근거를 찾지 못했습니다. Tomcat 9(javax)/10.1(jakarta) 중 직접 선택하세요."
                : "javax 와 jakarta 근거가 함께 있습니다. 실제 WAR 의 서블릿 API 를 확인한 뒤 직접 선택하세요.";
        });
        return result;
    }

    // ---------------------------------------------------------------- runtime spec 재사용

    /** 같은 specHash 의 이미지가 이미 있으면 생성 0회 재사용, 없으면 새로 만든다. 기존 이미지는 바꾸지 않는다. */
    public String plan(TomcatRuntimeSpecification spec, Set<String> existingSpecHashes) {
        return existingSpecHashes != null && existingSpecHashes.contains(spec.specHash()) ? "REUSE" : "BUILD";
    }

    /** recipe Dockerfile 원문의 revision(CR 제거 SHA-256). */
    public String recipeRevision(String dockerfileRecipe) {
        return DependencyCacheKeyService.sha256(normalize(dockerfileRecipe));
    }

    /** 기본 설정(server.xml + setenv.sh) 원문의 revision. */
    public String configRevision(String serverXml, String setenvSh) {
        byte[] server = normalize(serverXml), setenv = normalize(setenvSh);
        byte[] joined = new byte[server.length + setenv.length + 1];
        System.arraycopy(server, 0, joined, 0, server.length);
        joined[server.length] = 0;
        System.arraycopy(setenv, 0, joined, server.length + 1, setenv.length);
        return DependencyCacheKeyService.sha256(joined);
    }

    // ---------------------------------------------------------------- 프로젝트 실행 profile

    /** 화면/API 의 JSON 을 검증해 canonical JSON 으로 돌려준다. 빈 값이면 null(WAR runtime 미사용). */
    public String normalizeProfile(String json) {
        WarRuntimeProfile profile = parseProfile(json);
        return profile == null ? null : toJson(profile);
    }

    public WarRuntimeProfile parseProfile(String json) {
        if (json == null || json.isBlank()) return null;
        if (json.length() > 8192) throw invalid("WAR 실행 설정은 8KB 이내로 입력하세요.");
        JsonNode node;
        try { node = JSON.readTree(json); }
        catch (Exception e) { throw invalid("WAR 실행 설정을 JSON 으로 읽을 수 없습니다."); }
        if (node == null || !node.isObject()) throw invalid("WAR 실행 설정은 JSON 객체여야 합니다.");
        for (var name : node.propertyNames())
            if (!PROFILE_KEYS.contains(name)) throw invalid("WAR 실행 설정에 알 수 없는 항목이 있습니다: " + name);
        String context = node.path("contextPath").isMissingNode() ? "/" : node.path("contextPath").asString("");
        if (!CONTEXT.matcher(context).matches() || context.contains("/."))
            throw invalid("context 경로는 \"/\" 또는 \"/이름\" 형식으로 입력하세요.");
        // "/ROOT" 는 Tomcat 에서 "/" 와 같은 파일 이름(ROOT.war)이 되어 의미가 겹친다.
        if (!context.equals("/") && context.substring(1).split("/")[0].equalsIgnoreCase("ROOT"))
            throw invalid("context 경로의 첫 이름으로 ROOT 를 쓸 수 없습니다. 최상위 경로는 \"/\" 로 입력하세요.");
        JsonNode portNode = node.path("httpPort");
        int port = portNode.isMissingNode() ? 8080 : portNode.isInt() ? portNode.asInt() : -1;
        if (port < 1024 || port > 65535) throw invalid("Tomcat HTTP 포트는 1024~65535 사이의 정수로 입력하세요(비root 실행).");
        List<String> writable = paths(node, "writableDirectories", "쓰기 디렉터리");
        List<String> vendor = paths(node, "vendorReadOnlyPaths", "서버 설치 벤더 파일 경로");
        List<String> natives = paths(node, "nativeLibraryPaths", "native 라이브러리 경로");
        List<String> mounts = new ArrayList<>(writable);
        mounts.addAll(vendor);
        for (int i = 0; i < mounts.size(); i++)
            for (int j = i + 1; j < mounts.size(); j++)
                if (overlaps(mounts.get(i), mounts.get(j)))
                    throw invalid("쓰기 디렉터리·벤더 경로는 서로 겹치지 않게 지정하세요: " + mounts.get(i) + ", " + mounts.get(j));
        for (String path : natives)
            if (vendor.stream().noneMatch(v -> path.equals(v) || path.startsWith(v + "/")))
                throw invalid("native 라이브러리 경로는 읽기 전용 벤더 경로 안에 있어야 합니다: " + path);
        List<String> jvm = strings(node, "jvmOptions", 64);
        for (String option : jvm) validateJvmOption(option, writable);
        return new WarRuntimeProfile(context, port, jvm, writable, vendor, natives);
    }

    public String toJson(WarRuntimeProfile profile) {
        ObjectNode node = JSON.createObjectNode();
        node.put("contextPath", profile.contextPath());
        node.put("httpPort", profile.httpPort());
        profile.jvmOptions().forEach(node.putArray("jvmOptions")::add);
        profile.writableDirectories().forEach(node.putArray("writableDirectories")::add);
        profile.vendorReadOnlyPaths().forEach(node.putArray("vendorReadOnlyPaths")::add);
        profile.nativeLibraryPaths().forEach(node.putArray("nativeLibraryPaths")::add);
        return node.toString();
    }

    /**
     * 배포 서버에서 연결해야 하는 경로: tmpfs(runtime 실행 디렉터리, 매 기동 비움), 쓰기(프로젝트 선언 → 배포 서버 volume),
     * 읽기 전용(서버 설치 벤더 파일).
     */
    public Map<String, List<String>> requiredMounts(WarRuntimeProfile profile) {
        Map<String, List<String>> result = new LinkedHashMap<>();
        result.put("tmpfs", RUNTIME_TMPFS_DIRECTORIES);
        result.put("writable", profile.writableDirectories());
        result.put("readOnly", profile.vendorReadOnlyPaths());
        return result;
    }

    private void validateJvmOption(String option, List<String> writable) {
        boolean allowed = JVM_MEMORY.matcher(option).matches() || JVM_XX_FLAG.matcher(option).matches()
            || JVM_XX_VALUE.matcher(option).matches();
        Matcher dump = JVM_HEAP_DUMP_PATH.matcher(option);
        if (dump.matches()) {
            String path = dump.group(1);
            if (writable.stream().noneMatch(w -> path.equals(w) || path.startsWith(w + "/")))
                throw invalid("HeapDumpPath 는 선언한 쓰기 디렉터리 안으로 지정하세요: " + option);
            allowed = true;
        }
        Matcher property = JVM_SYSTEM_PROPERTY.matcher(option);
        if (property.matches()) {
            String name = property.group(1);
            if (RESERVED_PROPERTY_PREFIXES.stream().anyMatch(name::startsWith))
                throw invalid("배포시스템·Tomcat·JVM 보안이 쓰는 시스템 속성은 지정할 수 없습니다(포트·native 경로는 전용 항목 사용): " + option);
            allowed = true;
        }
        if (!allowed)
            throw invalid("허용하지 않는 JVM 옵션입니다. -Xms/-Xmx/-Xmn/-Xss, 일부 -XX(GC·메모리), -D이름=값만 쓸 수 있습니다"
                + "(agent·OnError·보안 관리자·클래스 경로 옵션 불가): " + option);
    }

    // ---------------------------------------------------------------- 앱 이미지

    /**
     * 앱 이미지 Dockerfile. runtime 을 digest 로 받아 WAR 한 개만 복사한다(--network=none --pull=false 로 빌드).
     * WAR 는 root 소유·읽기 전용이며 실행 계정(10001)은 선언한 쓰기 디렉터리에만 쓴다.
     */
    public String appDockerfile(WarRuntimeProfile profile) {
        String war = TOMCAT_HOME + "/webapps/" + profile.warFileName();
        List<String> catalinaOpts = new ArrayList<>(profile.jvmOptions());
        if (!profile.nativeLibraryPaths().isEmpty())
            catalinaOpts.add("-Djava.library.path=" + String.join(":", profile.nativeLibraryPaths()));
        StringBuilder file = new StringBuilder();
        file.append("# 배포시스템 생성: WAR on Tomcat 앱 이미지 (runtime 은 RUNTIME_BASE_IMAGE@sha256 로 고정)\n");
        file.append("ARG RUNTIME_BASE_IMAGE\n");
        file.append("FROM ${RUNTIME_BASE_IMAGE}\n");
        file.append("ARG WAR_SHA256\n");
        file.append("USER 0:0\n");
        file.append("COPY --chown=0:0 app.war ").append(war).append("\n");
        // WAR 는 읽기 전용 webapps/ 에 두고 context 설명자가 가리킨다. 실행 시 쓰기 가능한 webapps-expanded/ 에 풀린다.
        String descriptor = TOMCAT_HOME + "/conf/Catalina/localhost/" + profile.warFileName().replaceAll("\\.war$", ".xml");
        StringBuilder run = new StringBuilder("RUN printf '%s  %s\\n' \"$WAR_SHA256\" ").append(war).append(" | sha256sum -c - && chmod 0444 ").append(war)
            .append(" && printf '<Context docBase=\"%s\"/>\\n' ").append(war).append(" > ").append(descriptor)
            .append(" && chmod 0444 ").append(descriptor);
        // runtime 이미지에 이미 있는 경로의 소유·권한은 바꾸지 않는다. 있으면 빌드를 멈춘다.
        for (String path : profile.writableDirectories())
            run.append(" && ! test -e ").append(path)
                .append(" && install -d -o ").append(RUNTIME_UID).append(" -g ").append(RUNTIME_UID).append(" -m 0750 ").append(path);
        for (String path : profile.vendorReadOnlyPaths())
            run.append(" && ! test -e ").append(path).append(" && install -d -o 0 -g 0 -m 0755 ").append(path);
        file.append(run).append("\n");
        file.append("USER ").append(RUNTIME_UID).append(":").append(RUNTIME_UID).append("\n");
        file.append("ENV DEPLOY_HTTP_PORT=").append(profile.httpPort());
        if (!catalinaOpts.isEmpty()) file.append(" CATALINA_OPTS=\"").append(String.join(" ", catalinaOpts)).append("\"");
        if (!profile.nativeLibraryPaths().isEmpty())
            file.append(" LD_LIBRARY_PATH=\"").append(String.join(":", profile.nativeLibraryPaths())).append("\"");
        file.append("\n");
        file.append("LABEL deploy.war.context=\"").append(profile.contextPath()).append("\"")
            .append(" deploy.war.sha256=\"${WAR_SHA256}\"")
            .append(" deploy.mount.tmpfs=\"").append(String.join(",", RUNTIME_TMPFS_DIRECTORIES)).append("\"")
            .append(" deploy.mount.writable=\"").append(String.join(",", profile.writableDirectories())).append("\"")
            .append(" deploy.mount.read-only=\"").append(String.join(",", profile.vendorReadOnlyPaths())).append("\"\n");
        file.append("EXPOSE ").append(profile.httpPort()).append("\n");
        return file.toString();
    }

    private List<String> strings(JsonNode node, String field, int max) {
        JsonNode values = node.path(field);
        if (values.isMissingNode() || values.isNull()) return List.of();
        if (!values.isArray() || values.size() > max) throw invalid(field + " 는 " + max + "개 이하의 목록이어야 합니다.");
        List<String> result = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isString()) throw invalid(field + " 목록에는 문자열만 입력하세요.");
            String text = value.asString().trim();
            if (!text.isEmpty() && !result.contains(text)) result.add(text);
        }
        return List.copyOf(result);
    }

    private List<String> paths(JsonNode node, String field, String label) {
        List<String> values = strings(node, field, 32);
        for (String path : values) {
            if (!ABSOLUTE.matcher(path).matches() || List.of(path.split("/")).contains("..") || List.of(path.split("/")).contains("."))
                throw invalid(label + "는 '/'로 시작하는 2단계 이상 절대 경로로 입력하세요(예: /data/app, 공백·특수문자 불가): " + path);
            // 위(조상)·아래(자손) 어느 쪽으로 겹쳐도 Tomcat·JRE·시스템 파일을 가리거나 소유를 바꿀 수 있다.
            for (String system : PROTECTED_PATHS)
                if (overlaps(path, system))
                    throw invalid(label + "에 Tomcat·JRE 설치 경로나 시스템 경로(또는 그 상위)를 지정할 수 없습니다: " + path);
        }
        return values;
    }

    static boolean overlaps(String a, String b) {
        return a.equals(b) || a.startsWith(b + "/") || b.startsWith(a + "/");
    }

    private static byte[] normalize(String text) {
        return (text == null ? "" : text.replace("\r", "")).getBytes(StandardCharsets.UTF_8);
    }

    private static IllegalArgumentException invalid(String message) {
        return new IllegalArgumentException(message);
    }
}
