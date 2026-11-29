package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.ToolchainSpec;
import com.portfolio.deployops.domain.ToolchainSpec.Family;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 중앙 factory 프로젝트의 고정 recipe 와 trigger 계약(spec 7.2).
 *
 * <p>factory 저장소 구조는 {@code installer/ci/toolchain-factory/assemble-factory-project.sh} 가 만든다:
 * {@code .gitlab-ci.yml}, {@code factory/build-toolchain.sh}, {@code factory/version-probe.sh},
 * {@code recipes/maven|gradle/Dockerfile.recipe}, {@code recipes/tomcat/*}(Task 12 recipe 그대로).
 * recipe revision 과 factory recipe hash 는 승인된 factory commit 에서 읽은 원문으로만 계산한다.
 *
 * <p>trigger 변수에는 재료 ID·hash·내부 저장소 상대위치·버전·specHash 만 넣는다. 자격 증명은 factory 프로젝트의
 * 보호·masked 변수에만 있고 Deploy 는 보내지 않는다.
 */
@Service
public class ToolchainFactoryTemplateService {
    public static final String CI_FILE = ".gitlab-ci.yml";
    public static final String BUILD_SCRIPT = "factory/build-toolchain.sh";
    public static final String PROBE_SCRIPT = "factory/version-probe.sh";
    /** 승인 commit 에 고정되는 위치·대상(Nexus URL·허용 RAW 저장소·push 대상). pipeline 변수로 바꿀 수 없다. */
    public static final String FACTORY_CONF = "factory/factory.conf";
    public static final String ATTESTATION_FILE = "toolchain-attestation.json";
    private static final Pattern COMMIT = Pattern.compile("[0-9a-f]{40}");
    private static final Pattern REF = Pattern.compile("[A-Za-z0-9._/-]{1,100}");
    private static final Pattern JOB = Pattern.compile("[A-Za-z0-9._-]{1,64}");

    private final SystemSettingService settings;
    private final ToolchainFactoryGateway gateway;
    private final ToolchainRemoteStore remote;
    private final AuditLogService audit;
    private final Map<String, String> recipeCache = new ConcurrentHashMap<>();

    public ToolchainFactoryTemplateService(SystemSettingService settings, ToolchainFactoryGateway gateway,
                                           ToolchainRemoteStore remote, AuditLogService audit) {
        this.settings = settings; this.gateway = gateway; this.remote = remote; this.audit = audit;
    }

    /** 최고 관리자가 정한 factory 관리 설정. commit 은 승인된 recipe 의 고정 commit 이다. */
    public record FactoryConfig(Long projectId, String ref, String commit, String jobName, String imageRepository) {
        public boolean complete() { return projectId != null && ref != null && commit != null && imageRepository != null; }
    }

    public FactoryConfig config() {
        String project = settings.get("toolchain.factory.project-id", "").trim();
        String ref = settings.get("toolchain.factory.ref", "").trim();
        String commit = settings.get("toolchain.factory.commit", "").trim();
        String job = settings.get("toolchain.factory.job-name", "toolchain-build").trim();
        String repository = settings.get("toolchain.registry.repository", "").trim();
        return new FactoryConfig(project.matches("[1-9][0-9]{0,18}") ? Long.valueOf(project) : null,
            REF.matcher(ref).matches() ? ref : null, COMMIT.matcher(commit).matches() ? commit : null,
            JOB.matcher(job).matches() ? job : "toolchain-build", repository.isBlank() ? null : repository);
    }

    /** factory 관리 설정 변경은 최고 관리자만. 감사 기록 실패 시 저장하지 않는다(같은 트랜잭션은 아니므로 감사를 먼저 남긴다). */
    public FactoryConfig updateConfig(Map<String, String> values, SecurityUserDetails actor) {
        if (actor == null || !"SUPER_ADMIN".equals(actor.getRole()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "factory 관리 설정은 최고 관리자만 바꿀 수 있습니다.");
        Map<String, String> clean = new LinkedHashMap<>();
        String project = values.getOrDefault("projectId", "").trim();
        String ref = values.getOrDefault("ref", "").trim();
        String commit = values.getOrDefault("commit", "").trim().toLowerCase(Locale.ROOT);
        String job = values.getOrDefault("jobName", "toolchain-build").trim();
        String repository = values.getOrDefault("imageRepository", "").trim();
        if (!project.matches("[1-9][0-9]{0,18}")) throw bad("factory GitLab 프로젝트 ID 를 숫자로 입력하세요.");
        if (!REF.matcher(ref).matches()) throw bad("factory 보호 branch 이름이 올바르지 않습니다.");
        if (!COMMIT.matcher(commit).matches()) throw bad("승인된 factory commit 은 40자리 SHA 로 입력하세요.");
        if (!JOB.matcher(job).matches()) throw bad("factory job 이름이 올바르지 않습니다.");
        try { remote.assertInternalRepository(repository); }
        catch (IllegalArgumentException | IllegalStateException e) { throw bad(e.getMessage()); }
        clean.put("toolchain.factory.project-id", project);
        clean.put("toolchain.factory.ref", ref);
        clean.put("toolchain.factory.commit", commit);
        clean.put("toolchain.factory.job-name", job);
        clean.put("toolchain.registry.repository", repository);
        audit.recordCurrentRequired("빌드 환경 factory 설정 변경", "ToolchainFactory", project,
            "ref=" + ref + " commit=" + commit + " job=" + job + " repository=" + repository, AuditResult.SUCCESS);
        settings.saveAll("toolchain", clean);
        return config();
    }

    // ---- recipe -------------------------------------------------------------------------------------------------

    public static List<String> recipeFiles(Family family) {
        List<String> files = new ArrayList<>(List.of(CI_FILE, BUILD_SCRIPT, FACTORY_CONF, PROBE_SCRIPT));
        switch (family) {
            case MAVEN -> files.add("recipes/maven/Dockerfile.recipe");
            case GRADLE -> files.add("recipes/gradle/Dockerfile.recipe");
            case TOMCAT_RUNTIME -> files.addAll(List.of("recipes/tomcat/Dockerfile.recipe", "recipes/tomcat/server.xml",
                "recipes/tomcat/setenv.sh"));
            case NODE -> files.add("recipes/node/Dockerfile.recipe");
            case JDK -> files.add("recipes/jdk/Dockerfile.recipe");
            case JAVA_RUNTIME -> files.add("recipes/java-runtime/Dockerfile.recipe");
        }
        Collections.sort(files);
        return files;
    }

    public record Recipe(Family family, String commit, Map<String, String> files, String recipeHash,
                         String recipeRevision, String configRevision) {}

    /** 승인 commit 의 recipe 원문을 읽는다(commit 이 불변이므로 commit 단위로 캐시). 파일이 빠지면 거절. */
    public Recipe recipe(FactoryConfig config, Family family) throws Exception {
        if (config == null || !config.complete()) throw new IllegalStateException("factory 관리 설정(프로젝트·branch·승인 commit·이미지 저장소)이 없습니다.");
        Map<String, String> files = new TreeMap<>();
        for (String path : recipeFiles(family)) {
            String key = config.projectId() + ":" + config.commit() + ":" + path;
            String content = recipeCache.get(key);
            if (content == null) {
                content = gateway.readFile(config.projectId(), config.commit(), path);
                if (content == null) throw new IllegalStateException("승인된 factory commit 에 " + path + " 가 없습니다.");
                recipeCache.put(key, content);
            }
            files.put(path, content);
        }
        return recipe(family, config.commit(), files);
    }

    public static Recipe recipe(Family family, String commit, Map<String, String> files) {
        String recipeRevision, configRevision = null;
        switch (family) {
            case MAVEN -> recipeRevision = DependencyCacheKeyService.sha256(normalize(files.get("recipes/maven/Dockerfile.recipe")));
            case GRADLE -> recipeRevision = DependencyCacheKeyService.sha256(normalize(files.get("recipes/gradle/Dockerfile.recipe")));
            case NODE -> recipeRevision = DependencyCacheKeyService.sha256(normalize(files.get("recipes/node/Dockerfile.recipe")));
            case JDK -> recipeRevision = DependencyCacheKeyService.sha256(normalize(files.get("recipes/jdk/Dockerfile.recipe")));
            case JAVA_RUNTIME -> recipeRevision = DependencyCacheKeyService.sha256(normalize(files.get("recipes/java-runtime/Dockerfile.recipe")));
            case TOMCAT_RUNTIME -> {
                TomcatRuntimeService tomcat = new TomcatRuntimeService();
                recipeRevision = tomcat.recipeRevision(files.get("recipes/tomcat/Dockerfile.recipe"));
                configRevision = tomcat.configRevision(files.get("recipes/tomcat/server.xml"), files.get("recipes/tomcat/setenv.sh"));
            }
            default -> throw new IllegalArgumentException("지원하지 않는 family 입니다.");
        }
        return new Recipe(family, commit, Map.copyOf(files), recipeHash(files), recipeRevision, configRevision);
    }

    /**
     * factory recipe hash: 정렬한 경로마다 "경로\n" + CR 제거 원문의 SHA-256 + "\n" 을 이어 붙인 값의 SHA-256.
     * factory/build-toolchain.sh 가 같은 규칙으로 계산해 attestation 에 기록한다.
     */
    public static String recipeHash(Map<String, String> files) {
        StringBuilder joined = new StringBuilder();
        new TreeMap<>(files).forEach((path, content) ->
            joined.append(path).append('\n').append(DependencyCacheKeyService.sha256(normalize(content))).append('\n'));
        return DependencyCacheKeyService.sha256(joined.toString().getBytes(StandardCharsets.UTF_8));
    }

    static byte[] normalize(String text) {
        if (text == null) throw new IllegalStateException("recipe 원문이 없습니다.");
        return text.replace("\r", "").getBytes(StandardCharsets.UTF_8);
    }

    // ---- trigger --------------------------------------------------------------------------------------------------

    /**
     * 이전 형식(spec 만). 같은 spec 을 다시 만들 때 ALLOW_ONCE registry 에서 TAG_CONFLICT 로 영구 차단될 수 있어
     * 새 trigger 에는 쓰지 않는다. {@link #imageTag(ToolchainSpec, String)} 를 쓴다.
     */
    @Deprecated
    public static String imageTag(ToolchainSpec spec) {
        return spec.family().name().toLowerCase(Locale.ROOT).replace('_', '-') + "-" + spec.specHash();
    }

    /**
     * 시도마다 다른 immutable tag: {@code <family>-<specHash>-<attemptId 앞 8자리>}. 카탈로그 정본은 specHash 이고 tag 는
     * 시도 식별용이다. 빌드가 재현되지 않아도 같은 spec 의 재생성이 앞 시도의 tag 와 충돌하지 않는다.
     */
    public static String imageTag(ToolchainSpec spec, String attemptId) {
        if (attemptId == null || !attemptId.matches("[0-9a-f]{8}-[0-9a-f-]{27}"))
            throw new IllegalArgumentException("attempt ID 형식이 올바르지 않습니다.");
        return imageTag(spec) + "-" + attemptId.substring(0, 8);
    }

    /** factory/factory.conf 를 허용 키만 엄격하게 읽는다(build-toolchain.sh 와 같은 규칙). 형식 오류는 IllegalArgumentException. */
    public static Map<String, String> parseFactoryConf(String text) {
        Map<String, String> values = new LinkedHashMap<>();
        Set<String> allowed = Set.of("TOOLCHAIN_NEXUS_URL", "TOOLCHAIN_RAW_REPOSITORIES", "TOOLCHAIN_REGISTRY_REPOSITORY",
            "TOOLCHAIN_REGISTRY_INSECURE");
        for (String raw : (text == null ? "" : text).split("\n")) {
            String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
            if (line.isEmpty() || line.startsWith("#")) continue;
            int eq = line.indexOf('=');
            if (eq <= 0 || !allowed.contains(line.substring(0, eq)))
                throw new IllegalArgumentException("factory.conf 에 알 수 없는 줄이 있습니다.");
            values.put(line.substring(0, eq), line.substring(eq + 1));
        }
        if (!values.keySet().containsAll(List.of("TOOLCHAIN_NEXUS_URL", "TOOLCHAIN_RAW_REPOSITORIES", "TOOLCHAIN_REGISTRY_REPOSITORY")))
            throw new IllegalArgumentException("factory.conf 에 필수 값이 없습니다.");
        return values;
    }

    /** trigger 변수. 비밀값 없음 — 재료는 ID·SHA-256·내부 저장소 상대위치만, registry 자격 증명은 factory 보호 변수. */
    public static Map<String, String> triggerVariables(String attemptId, ToolchainSpec spec, String recipeHash,
                                                       Map<String, ToolchainCatalogService.SelectedMaterial> materials) {
        return triggerVariables(attemptId, spec, recipeHash, materials, null);
    }

    /**
     * trigger 변수. factoryCommit(승인 commit)을 넣으면 factory job 이 CI_COMMIT_SHA 와 비교해 빌드 전에 멈춘다.
     * factory 스크립트는 TOOLCHAIN_FACTORY_COMMIT 이 없으면 실행하지 않으므로 호출자는 반드시 commit 을 넘긴다.
     */
    public static Map<String, String> triggerVariables(String attemptId, ToolchainSpec spec, String recipeHash,
                                                       Map<String, ToolchainCatalogService.SelectedMaterial> materials,
                                                       String factoryCommit) {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("TOOLCHAIN_ATTEMPT_ID", attemptId);
        variables.put("TOOLCHAIN_FAMILY", spec.family().name());
        variables.put("TOOLCHAIN_SPEC_HASH", spec.specHash());
        variables.put("TOOLCHAIN_RECIPE_HASH", recipeHash);
        variables.put("TOOLCHAIN_IMAGE_TAG", imageTag(spec, attemptId));
        if (factoryCommit != null) {
            if (!COMMIT.matcher(factoryCommit).matches()) throw new IllegalArgumentException("factory commit 형식이 올바르지 않습니다.");
            variables.put("TOOLCHAIN_FACTORY_COMMIT", factoryCommit);
        }
        variables.put("TOOLCHAIN_JDK_VENDOR", spec.jdkVendor());
        variables.put("TOOLCHAIN_JDK_VERSION", spec.jdkVersion());
        variables.put("TOOLCHAIN_TOOL_VERSION", spec.toolVersion());
        if (spec.family() == Family.NODE) variables.put("TOOLCHAIN_NODE_MANAGER", spec.nodeManager());
        variables.put("TOOLCHAIN_BASE_IMAGE", spec.baseImage());
        variables.put("TOOLCHAIN_OS", spec.os());
        variables.put("TOOLCHAIN_ARCH", spec.arch());
        for (String role : List.of("jdk", "tool")) {
            var material = materials.get(role);
            variables.put("TOOLCHAIN_" + role.toUpperCase(Locale.ROOT) + "_MATERIAL",
                material.id() + ":" + material.sha256() + ":" + material.rawRepository() + ":" + material.rawPath());
        }
        var base = materials.get("base");
        variables.put("TOOLCHAIN_BASE_MATERIAL", base.id() + ":" + base.sha256());
        return variables;
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
