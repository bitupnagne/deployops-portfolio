package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.ContainerPortBindings;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ServerType;
import java.io.StringReader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

/** Reads declarative manifests only; never evaluates Gradle, npm scripts, XML entities or source code. */
public class SourceBuildProfileService {
    public enum SourceType {
        MAVEN_BOOT("Spring Boot · Maven"), GRADLE_BOOT("Spring Boot · Gradle"),
        WAR_TOMCAT("WAR · 외부 Tomcat"), REACT_STATIC("React 정적 화면"), VUE_STATIC("Vue 정적 화면"),
        STATIC("정적 파일"), JAVA_PROC("Java PROC"), C("C 프로그램"), UNKNOWN("직접 선택");
        final String label;
        SourceType(String label) { this.label = label; }
    }
    private record Candidate(SourceType type, String tool, String path, String javaVersion) {}
    private static final Pattern JAVA_MAIN = Pattern.compile("\\bstatic\\s+void\\s+main\\s*\\(");
    private static final Pattern JAVA_PACKAGE = Pattern.compile("(?m)^\\s*package\\s+([A-Za-z_$][A-Za-z0-9_$.]*)\\s*;");

    public Map<String, Object> inspect(Map<String, String> files, Project project, String requestedType) {
        List<String> evidence = new ArrayList<>(), warnings = new ArrayList<>();
        List<Candidate> found = new ArrayList<>();
        Map<String, String> scopedFiles = new LinkedHashMap<>();
        String configured = project == null ? null : project.getBuildFilePath();
        String context = project == null ? null : project.getDockerContextPath();
        for (var entry : files.entrySet()) {
            String path = entry.getKey(), text = entry.getValue();
            if (path == null || !path.matches("[A-Za-z0-9_./+-]+") || path.startsWith("/")
                    || path.startsWith("-") || Arrays.asList(path.split("/", -1)).contains("..")) {
                warnings.add("안전하게 분석할 수 없는 저장소 경로를 제외했습니다."); continue;
            }
            if (configured != null && !configured.isBlank() && !path.equals(configured)) continue;
            if ((configured == null || configured.isBlank()) && context != null && !context.isBlank()
                    && !context.equals(".") && !path.startsWith(context.replaceAll("/$", "") + "/")) continue;
            scopedFiles.put(path, text);
            if (path.equals("pom.xml") || path.endsWith("/pom.xml")) {
                try {
                    Document document = parsePom(text);
                    String packaging = tag(document, "packaging");
                    boolean boot = hasArtifact(document, "spring-boot-starter-parent")
                        || hasArtifact(document, "spring-boot-maven-plugin")
                        || hasBootStarter(document);
                    SourceType type = "war".equals(packaging) ? SourceType.WAR_TOMCAT
                        : boot ? SourceType.MAVEN_BOOT
                        : !tag(document, "mainClass").isBlank() ? SourceType.JAVA_PROC : SourceType.UNKNOWN;
                    String version = first(tag(document, "java.version"), tag(document, "maven.compiler.release"), tag(document, "maven.compiler.source"));
                    found.add(new Candidate(type, "MAVEN", path, version));
                    evidence.add(path + ": packaging=" + (packaging.isBlank() ? "jar(기본값)" : packaging)
                        + (boot ? ", Spring Boot 선언" : "") + (version.isBlank() ? "" : ", Java=" + version));
                } catch (Exception e) { warnings.add(path + ": XML을 안전하게 해석하지 못했습니다. 외부 엔티티·DOCTYPE는 허용하지 않습니다."); }
            } else if (path.endsWith("build.gradle") || path.endsWith("build.gradle.kts")) {
                String declarative = text.replaceAll("(?s)/\\*.*?\\*/", "").replaceAll("(?m)//.*$", "");
                boolean boot = declarative.contains("org.springframework.boot");
                boolean war = Pattern.compile("(?:id\\s*\\(?\\s*['\"]war['\"]|apply\\s+plugin\\s*:\\s*['\"]war['\"])").matcher(declarative).find();
                boolean application = Pattern.compile("(?:id\\s*\\(?\\s*['\"]application['\"]|mainClass(?:Name)?\\s*[=.])").matcher(declarative).find();
                SourceType type = war ? SourceType.WAR_TOMCAT : boot ? SourceType.GRADLE_BOOT
                    : application ? SourceType.JAVA_PROC : SourceType.UNKNOWN;
                found.add(new Candidate(type, "GRADLE", path, gradleJavaVersion(declarative)));
                evidence.add(path + ": " + (war ? "war 플러그인" : boot ? "Spring Boot 선언" : application ? "application/mainClass 선언" : "Gradle 파일만 확인")
                    + (gradleJavaVersion(declarative).isBlank() ? "" : ", Java=" + gradleJavaVersion(declarative)));
                warnings.add(path + ": Gradle 코드를 실행하지 않았습니다. 동적 플러그인·JDK toolchain·산출물은 빌드에서 확인하세요.");
            } else if (path.equals("package.json") || path.endsWith("/package.json")) {
                try {
                    var json = new ObjectMapper().readTree(text);
                    boolean react = json.path("dependencies").has("react") || json.path("devDependencies").has("react");
                    boolean vue = json.path("dependencies").has("vue") || json.path("devDependencies").has("vue");
                    boolean build = !json.path("scripts").path("build").asText("").isBlank();
                    found.add(new Candidate(react ? SourceType.REACT_STATIC : vue ? SourceType.VUE_STATIC : SourceType.UNKNOWN, "NPM", path, ""));
                    evidence.add(path + ": " + (react ? "React 의존성" : vue ? "Vue 의존성" : "Node manifest") + (build ? ", build script 존재" : ""));
                    if (!build) warnings.add(path + ": build script가 없습니다. 빌드 명령을 직접 확인하세요.");
                    if (react || vue) warnings.add("SSR 서버 실행 여부와 실제 정적 산출물 디렉터리는 자동 확정하지 않습니다.");
                } catch (Exception e) { warnings.add(path + ": package.json을 해석하지 못했습니다."); }
            }
        }
        if (found.isEmpty() && warnings.isEmpty() && scopedFiles.keySet().stream().anyMatch(p -> p.equals("index.html") || p.endsWith("/index.html"))) {
            found.add(new Candidate(SourceType.STATIC, "STATIC", "", "")); evidence.add("index.html 정적 진입 파일 존재");
        }
        if (found.isEmpty() && warnings.isEmpty() && scopedFiles.keySet().stream().filter(p -> p.endsWith(".c")).count() == 1) {
            found.add(new Candidate(SourceType.C, "C", scopedFiles.keySet().stream().filter(p -> p.endsWith(".c")).findFirst().orElseThrow(), ""));
            evidence.add("C 진입 소스 1개 존재");
        }
        if (found.isEmpty()) {
            scopedFiles.forEach((path, text) -> {
                if (path.matches("(?:[A-Za-z0-9_./+-]+/)?[A-Za-z_][A-Za-z0-9_]*\\.java") && JAVA_MAIN.matcher(text).find()) {
                    found.add(new Candidate(SourceType.JAVA_PROC, "NONE", path, ""));
                    evidence.add(path + ": Java main 진입점");
                }
            });
        }
        SourceType selected = null;
        if (requestedType != null && !requestedType.isBlank()) {
            try { selected = SourceType.valueOf(requestedType.trim()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("지원하는 프로젝트 유형을 선택해 주세요."); }
            if (selected == SourceType.UNKNOWN) selected = null;
        }
        boolean ambiguous = found.size() > 1;
        Candidate candidate = selected == null ? found.size() == 1 ? found.get(0) : null
            : found.stream().filter(c -> c.type == SourceType.valueOf(requestedType.trim())).findFirst().orElse(null);
        SourceType detected = candidate == null ? SourceType.UNKNOWN : candidate.type;
        SourceType effective = selected != null ? selected : detected;
        boolean required = selected == null && (ambiguous || effective == SourceType.UNKNOWN);
        if (ambiguous) warnings.add("빌드 진입 파일이 여러 개입니다. 프로젝트 유형과 저장된 빌드 파일·컨텍스트를 명시적으로 확인하세요.");
        if (selected != null && candidate == null) warnings.add("선택한 유형의 근거를 충분히 찾지 못했습니다. 명시적 선택에 따른 초안이며 실제 빌드 성공을 뜻하지 않습니다.");
        warnings.add("제안하는 기본 빌드 명령은 테스트를 건너뜁니다(-DskipTests / -x test). 테스트는 별도 단계에서 실행하세요.");
        warnings.add("반입된 빌더·런타임 이미지와 소스의 Java/Node 버전, 의존성·실행 형식은 별도 검증해야 합니다.");
        if (candidate == null || candidate.javaVersion.isBlank()) warnings.add("Java 버전은 확정하지 않았습니다. 임의의 JDK 21로 변경하지 않습니다.");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sourceType", detected.name()); result.put("selectedSourceType", selected == null ? null : selected.name());
        result.put("selectionRequired", required); result.put("recognition", selected != null ? "SELECTED" : ambiguous ? "AMBIGUOUS" : effective == SourceType.UNKNOWN ? "UNKNOWN" : "DETECTED");
        result.put("evidence", evidence); result.put("warnings", warnings); result.put("draftOnly", true);
        result.put("supportedSourceTypes", Arrays.stream(SourceType.values()).map(t -> Map.of("value", t.name(), "label", t.label)).toList());
        if (!required) {
            Map<String, String> settings = settings(effective, candidate, scopedFiles, context);
            DeployComponent webContainer = (nodeStatic(effective) || effective == SourceType.STATIC)
                ? selectedWebContainer(project) : null;
            if (webContainer != null) {
                // 배포 단위 산출물 경로를 비우면 프로젝트 값을 이어받는다(화면 안내와 같게, r17).
                String unitPath = blankToNull(webContainer.getArtifactPath());
                String inherited = unitPath != null ? unitPath : blankToNull(project.getArtifactPath());
                if (inherited != null) settings.put("artifactPath", inherited);
                else warnings.add("WEB 컨테이너 배포 단위와 프로젝트 모두 산출물 경로가 비어 있어 '" + settings.get("artifactPath")
                    + "' 를 예시로 넣었습니다. 실제 빌드 결과 폴더(예: build_dev)를 배포 단위 산출물 경로에 입력하세요.");
            }
            // A WEB container runs its own image behind OS nginx; it is not a /dist extraction bundle.
            if (webContainer != null) settings.put("pipelineType", "DOCKER");
            result.put("suggestions", settings);
            if (webContainer == null || webContainerPort(webContainer) >= 1024) {
                result.put("generatedDockerfile", dockerfile(effective, settings, project, webContainer));
            } else {
                warnings.add("정적 WEB 이미지 초안을 만들려면 헬스 포트와 짝을 이루는 컨테이너 포트를 1024 이상으로 설정하세요.");
            }
            if (webContainer != null) {
                warnings.add("이 WEB 초안은 내부 Nginx 베이스 이미지에서 정적 파일을 제공합니다. SSR은 저장소에 실행용 Dockerfile을 준비하세요.");
            }
            if (effective == SourceType.WAR_TOMCAT) {
                Map<String, Object> tomcat = new TomcatRuntimeService().suggestTomcat(scopedFiles);
                result.put("tomcatRuntime", tomcat);
                warnings.add(String.valueOf(tomcat.get("message")));
            }
            if (effective == SourceType.WAR_TOMCAT) warnings.add("RUNTIME_BASE_IMAGE는 Servlet(javax/jakarta)·Java 버전과 호환되는 내부 Tomcat 이미지여야 합니다. WAR의 상용 WAS 전용 기능도 확인하세요.");
            if (effective == SourceType.WAR_TOMCAT) warnings.add("COPY에 일치하는 WAR는 반드시 하나여야 합니다. Gradle war/bootWar·plain 분류 산출물이 함께 있으면 사용할 파일 경로를 직접 지정하세요.");
            if (effective == SourceType.JAVA_PROC) warnings.add("PROC 초안은 실행 가능한 JAR를 전제로 합니다. Main-Class·런타임 의존성 포함과 종료·중복 실행 제어를 확인하세요.");
            if (effective == SourceType.STATIC) warnings.add("dist 디렉터리는 예시입니다. 저장소의 실제 정적 파일 경로에 맞춰 빌드 명령·산출물·COPY 경로를 함께 검토하세요.");
            if (effective == SourceType.C) warnings.add("C 산출물은 준비된 내부 빌더에서 먼저 컴파일해야 합니다. 실행 권한·CPU 아키텍처·libc 호환성을 확인하세요.");
            warnings.add("Dockerfile의 RUNTIME_BASE_IMAGE에는 준비된 내부 이미지(@sha256)를 지정하세요. 초안에 외부 이미지를 자동 지정하지 않습니다.");
        } else result.put("suggestions", Map.of());
        return result;
    }

    private Map<String, String> settings(SourceType type, Candidate candidate, Map<String, String> scopedFiles, String context) {
        String root = candidate == null || !candidate.path.contains("/") ? "" : candidate.path.substring(0, candidate.path.lastIndexOf('/') + 1);
        String tool = candidate == null ? type == SourceType.GRADLE_BOOT ? "GRADLE" : nodeStatic(type) ? "NPM" : type == SourceType.STATIC ? "STATIC" : type == SourceType.C ? "C" : "MAVEN" : candidate.tool;
        String javaOutput = ".deploy-java";
        if ("NONE".equals(tool) && context != null && !context.isBlank() && !context.equals(".") && context.matches("[A-Za-z0-9_./+-]+")
            && !context.startsWith("/") && !context.startsWith("-") && !Arrays.asList(context.split("/")).contains("..")) {
            javaOutput = context.replaceAll("/+$", "") + "/.deploy-java";
        }
        String command = switch (tool) {
            case "MAVEN" -> "mvn -B -ntp --settings \"$MAVEN_SETTINGS_FILE\"" + (root.isEmpty() ? "" : " -f '" + root + "pom.xml'") + " clean verify -DskipTests";
            case "GRADLE" -> "gradle --no-daemon" + (root.isEmpty() ? "" : " -p '" + root.substring(0, root.length() - 1) + "'") + (type == SourceType.GRADLE_BOOT ? " clean bootJar -x test" : " clean build -x test");
            case "NPM" -> nodeCommand(root, candidate == null ? null : scopedFiles.get(candidate.path));
            case "NONE" -> plainJavaCommand(candidate.path, scopedFiles.get(candidate.path), javaOutput);
            case "STATIC" -> "test -d dist";
            default -> "gcc -O2 -Wall -Wextra -o " + root + "app " + (candidate == null ? "main.c" : candidate.path);
        };
        String artifact = "NONE".equals(tool) ? javaOutput + "/app.jar" : type == SourceType.C ? root + "app" : type == SourceType.STATIC || nodeStatic(type) ? root + "dist"
            : root + (tool.equals("GRADLE") ? "build/libs/*" : "target/*") + (type == SourceType.WAR_TOMCAT ? ".war" : ".jar");
        Map<String, String> result = new LinkedHashMap<>();
        result.put("buildTool", tool); result.put("buildCommand", command); result.put("artifactPath", artifact);
        result.put("pipelineType", type == SourceType.STATIC || nodeStatic(type) ? "STATIC" : "DOCKER");
        if (candidate != null && !candidate.path.isBlank()) result.put("buildFilePath", candidate.path);
        return result;
    }

    private static final Pattern GRADLE_JAVA_VERSION = Pattern.compile(
        "JavaLanguageVersion\\.of\\(\\s*['\"]?(\\d{1,2})['\"]?\\s*\\)"
        + "|(?:sourceCompatibility|targetCompatibility|jvmTarget)\\s*[=:]?\\s*(?:JavaVersion\\.VERSION_(\\d+(?:_\\d+)?)|['\"]?(1\\.\\d|\\d{1,2})['\"]?)"
        + "|JavaVersion\\.toVersion\\(\\s*['\"]?(1\\.\\d|\\d{1,2})['\"]?\\s*\\)");

    /** Gradle 소스의 Java 선언을 읽는다(toolchain, source/targetCompatibility). 없으면 빈 문자열. */
    static String gradleJavaVersion(String declarative) {
        var matcher = GRADLE_JAVA_VERSION.matcher(declarative);
        while (matcher.find()) {
            for (int group = 1; group <= 4; group++) {
                String value = matcher.group(group);
                if (value != null) return value.replace('_', '.');
            }
        }
        return "";
    }

    private String nodeCommand(String root, String manifest) {
        String script = "build";
        String manager = "npm";
        if (manifest != null) {
            try {
                var json = new ObjectMapper().readTree(manifest);
                if (json.path("packageManager").asText().startsWith("yarn@")) manager = "yarn";
                var scripts = json.path("scripts");
                if (scripts.path(script).asText("").isBlank() && !scripts.path("build:local").asText("").isBlank()) script = "build:local";
            } catch (JacksonException ignored) {
                // Invalid manifests were already reported by inspection.
            }
        }
        String install = manager.equals("yarn") ? "yarn install --frozen-lockfile" : "npm ci";
        String legacy = install + " && " + manager + " run " + script;
        if (!root.isEmpty()) legacy = "(cd '" + root + "' && " + legacy + ")";
        return "if [ -n \"${DEPLOYOPS_NODE_MANAGER:-}\" ]; then (cd \"$DEPLOYOPS_NODE_ROOT\" && \"$DEPLOYOPS_NODE_MANAGER\" run "
            + script + "); else " + legacy + "; fi";
    }

    private String plainJavaCommand(String source, String contents, String output) {
        var namespace = JAVA_PACKAGE.matcher(contents);
        String name = source.substring(source.lastIndexOf('/') + 1, source.length() - ".java".length());
        String main = namespace.find() ? namespace.group(1) + "." + name : name;
        return "mkdir -p '" + output + "/classes' && javac -encoding UTF-8 -d '" + output + "/classes' '" + source
            + "' && jar cfe '" + output + "/app.jar' '" + main + "' -C '" + output + "/classes' .";
    }

    private String dockerfile(SourceType type, Map<String, String> settings, Project project, DeployComponent webContainer) {
        String artifact = settings.get("artifactPath");
        String context = project == null || project.getDockerContextPath() == null ? "." : project.getDockerContextPath();
        if (!context.equals(".") && artifact.startsWith(context + "/")) artifact = artifact.substring(context.length() + 1);
        if (!artifact.matches("[A-Za-z0-9_./*+-]+") || Arrays.asList(artifact.split("/")).contains("..")) throw new IllegalArgumentException("산출물 경로를 확인해 주세요.");
        String header = "# 검토용 초안: CI에서 빌드한 산출물을 이미지에 넣습니다.\nARG RUNTIME_BASE_IMAGE\nFROM ${RUNTIME_BASE_IMAGE}\n";
        if (type == SourceType.C) return header + "WORKDIR /opt/app\nCOPY " + artifact + " /opt/app/app\nUSER 10001:10001\nENTRYPOINT [\"/opt/app/app\"]\n";
        if (type == SourceType.WAR_TOMCAT) return header + "# 내부 Tomcat 이미지의 webapps 경로·Servlet/Java 호환성을 확인하세요.\nCOPY " + artifact + " /usr/local/tomcat/webapps/ROOT.war\nCMD [\"catalina.sh\",\"run\"]\n";
        if (webContainer != null) {
            String directory = artifact.replaceFirst("/+$", "");
            String missing = nodeStatic(type) ? "/index.html" : "=404";
            int port = webContainerPort(webContainer);
            // OS nginx 가 TLS·도메인을 맡고 이 이미지는 127.0.0.1 로 게시된 포트에서 정적 파일만 제공한다.
            // 비root(101:101) nginx 가 1024 이상 포트에서 /usr/share/nginx/html 을 제공한다(SPA는 index.html 대체).
            // r18 N3: SPA 대체(try_files … /index.html) 때문에 없는 경로도 200 이라 상태 확인 경로가 무의미했다.
            //         항상 200 "ok" 만 돌려주는 고정 경로 /healthz 를 둔다(접근 로그 없음). 새 WEB 컨테이너 단위의 기본 상태 확인 경로다.
            return header + """
                USER 0:0
                RUN printf '%%s\\n' 'pid /tmp/nginx.pid;' 'error_log /dev/stderr notice;' 'events {}' \\
                    'http {' '  include /etc/nginx/mime.types;' '  access_log /dev/stdout;' '  server_tokens off;' \\
                    '  client_body_temp_path /tmp/client_body;' '  proxy_temp_path /tmp/proxy;' \\
                    '  fastcgi_temp_path /tmp/fastcgi;' '  uwsgi_temp_path /tmp/uwsgi;' '  scgi_temp_path /tmp/scgi;' \\
                    '  server { listen %d; root /usr/share/nginx/html; index index.html;' \\
                    '    location = %s { access_log off; default_type text/plain; return 200 "ok"; }' \\
                    '    location / { try_files $uri $uri/ %s; } }' \\
                    '}' > /etc/nginx/deploy-web.conf \\
                 && rm -rf /usr/share/nginx/html && mkdir -p /usr/share/nginx/html
                COPY %s/ /usr/share/nginx/html/
                RUN chmod -R a+rX /usr/share/nginx/html
                USER 101:101
                EXPOSE %d
                HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 \\
                  CMD wget -q -O /dev/null http://127.0.0.1:%d%s || curl -fsS -o /dev/null http://127.0.0.1:%d%s || exit 1
                ENTRYPOINT ["nginx","-c","/etc/nginx/deploy-web.conf","-g","daemon off;"]
                """.formatted(port, DeployComponentService.WEB_CONTAINER_HEALTH_PATH, missing, directory, port,
                    port, DeployComponentService.WEB_CONTAINER_HEALTH_PATH, port, DeployComponentService.WEB_CONTAINER_HEALTH_PATH);
        }
        if (nodeStatic(type) || type == SourceType.STATIC) return header + "# STATIC_BUNDLE 배포는 /dist에서 파일을 꺼냅니다. 실제 산출물 경로를 확인하세요.\nCOPY " + artifact + "/ /dist/\n";
        // 관리 로그 볼륨이 /app/logs 에 마운트되므로 WORKDIR 도 /app 이다(상대 경로 ./logs 를 비root 로 쓸 수 있어야 한다).
        return header + "WORKDIR /app\nCOPY --chown=10001:10001 " + artifact + " /app/app.jar\nUSER 10001:10001\nENTRYPOINT [\"java\",\"-jar\",\"/app/app.jar\"]\n";
    }

    private DeployComponent selectedWebContainer(Project project) {
        if (project == null || project.getComponents() == null || project.getComponents().size() != 1) return null;
        DeployComponent component = project.getComponents().getFirst();
        return component.isActive() && component.getRole() == ServerType.WEB
            && component.getArtifactType() == ArtifactType.CONTAINER ? component : null;
    }

    private int webContainerPort(DeployComponent component) {
        return ContainerPortBindings.bindings(component.getContainerPorts()).stream()
            .filter(binding -> binding.startsWith(component.getHealthCheckPort() + ":"))
            .mapToInt(binding -> Integer.parseInt(binding.substring(binding.indexOf(':') + 1)))
            .findFirst().orElse(0);
    }

    private static String blankToNull(String value) { return value == null || value.isBlank() ? null : value.trim(); }

    private boolean nodeStatic(SourceType type) { return type == SourceType.REACT_STATIC || type == SourceType.VUE_STATIC; }

    private Document parsePom(String text) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        f.setFeature("http://xml.org/sax/features/external-general-entities", false);
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, ""); f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
        f.setXIncludeAware(false); f.setExpandEntityReferences(false);
        var builder = f.newDocumentBuilder();
        builder.setEntityResolver((a, b) -> { throw new SAXException("External entity refused"); });
        builder.setErrorHandler(new DefaultHandler() { @Override public void fatalError(org.xml.sax.SAXParseException e) throws SAXException { throw e; } });
        return builder.parse(new InputSource(new StringReader(text)));
    }
    private String tag(Document d, String name) { var nodes = d.getElementsByTagName(name); return nodes.getLength() == 0 ? "" : nodes.item(0).getTextContent().trim(); }
    private boolean hasArtifact(Document d, String name) { var nodes = d.getElementsByTagName("artifactId"); for (int i = 0; i < nodes.getLength(); i++) if (name.equals(nodes.item(i).getTextContent().trim())) return true; return false; }
    private boolean hasBootStarter(Document d) { var nodes = d.getElementsByTagName("artifactId"); for (int i = 0; i < nodes.getLength(); i++) if (nodes.item(i).getTextContent().trim().startsWith("spring-boot-starter")) return true; return false; }
    private String first(String... values) { return Arrays.stream(values).filter(v -> !v.isBlank()).findFirst().orElse(""); }
}
