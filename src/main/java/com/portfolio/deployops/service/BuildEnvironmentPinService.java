package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.BuildEnvironmentPin;
import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ProjectToolchainBinding;
import com.portfolio.deployops.domain.ToolchainImage;
import com.portfolio.deployops.domain.ToolchainSpec;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.function.Consumer;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

@Service
@RequiredArgsConstructor
public class BuildEnvironmentPinService {
    static final String ENABLED = "DEPLOYOPS_PINNED_BUILD";
    private static final String DIGEST_REFERENCE = "[a-z0-9][a-z0-9._:/-]*@sha256:[0-9a-f]{64}";
    private static final Pattern BUILD_WRAPPER = Pattern.compile("(?<![A-Za-z0-9_.-])(?:mvnw|gradlew)(?:\\.cmd|\\.bat)?(?![A-Za-z0-9_.-])");
    private final ToolchainCatalogRepository catalog;
    private final NexusDependencyUploadService uploads;
    private final SystemSettingService settings;
    private final NexusMetadataService nexus;
    private RunnerToolchainPreparation runners;
    private SharedDependencyCacheService sharedCaches;
    private BuildConfigurationRevisionService revisions;

    @org.springframework.beans.factory.annotation.Autowired
    void configureRevisions(BuildConfigurationRevisionService service) { this.revisions = service; }

    @org.springframework.beans.factory.annotation.Autowired
    void configureRunnerVerification(RunnerToolchainPreparation service) { this.runners = service; }

    @org.springframework.beans.factory.annotation.Autowired
    void configureSharedCaches(SharedDependencyCacheService service) { this.sharedCaches = service; }

    /** plan 의 {@code resolveForSnapshot}: 준비가 끝난(READY 로 적용된 binding) 환경만 고정하고 준비 중이면 거부한다. */
    BuildEnvironmentPin resolveForSnapshot(Project project, List<DeployComponent> components) {
        return capture(project, components);
    }

    BuildEnvironmentPin capture(Project project, List<DeployComponent> components) {
        var bindings = catalog.bindings(project.getId());
        boolean preparing = catalog.projectRequests(project.getId()).stream().anyMatch(r -> "WAITING".equals(r.getStatus()));
        if (bindings.isEmpty()) {
            if (preparing)
                throw conflict("이 프로젝트의 첫 빌드 환경을 준비 중입니다. Runner 준비 완료 후 요청을 생성해 주세요.");
            return null;
        }
        if (preparing)
            throw conflict("새로 선택한 빌드 환경을 준비 중입니다. 준비가 끝나 적용된 뒤 배포 요청을 생성해 주세요. 이전 환경으로 대신 빌드하지 않습니다.");
        var buildComponents = components.stream().filter(c -> c.getArtifactType() != ArtifactType.PROXY_RELOAD)
            .sorted(Comparator.comparing(DeployComponent::getCode, Comparator.nullsFirst(Comparator.naturalOrder()))).toList();
        var jobs = new ArrayList<BuildEnvironmentPin.Job>();
        if (buildComponents.size() <= 1) {
            Long componentId = buildComponents.isEmpty() ? null : buildComponents.getFirst().getId();
            jobs.add(captureJob(project, componentId, project.getBuildTool(), "build_app", project.getBuildFilePath(), project.getBuildCommand(), bindings));
        } else {
            for (var component : buildComponents) {
                var tool = component.getBuildTool() == null ? project.getBuildTool() : component.getBuildTool();
                String command = component.getBuildCommand() == null || component.getBuildCommand().isBlank()
                    ? project.getBuildCommand() : component.getBuildCommand();
                jobs.add(captureJob(project, component.getId(), tool, "build_app_" + component.getCode(),
                    nodeBuildFile(project, component), command, bindings));
            }
        }
        var pin = new BuildEnvironmentPin(jobs, project.getWarRuntimeProfile());
        if (project.getWarRuntimeProfile() != null && !project.getWarRuntimeProfile().isBlank()) {
            var profile = requireRevisions().store(BuildConfigurationRevisionService.WAR_RUNTIME_PROFILE, project.getWarRuntimeProfile());
            pin = pin.withProfileRevision(profile.revisionId(), profile.contentHash());
        }
        return pin;
    }

    static String nodeBuildFile(Project project, DeployComponent component) {
        if (component == null) return project.getBuildFilePath();
        String context = component.getDockerContextPath();
        return context == null || context.isBlank() || ".".equals(context) ? project.getBuildFilePath()
            : context.replaceAll("/+$", "") + "/package.json";
    }

    private BuildEnvironmentPin.Job captureJob(Project project, Long componentId, BuildToolType tool, String name, String buildFile, String command,
                                               List<ProjectToolchainBinding> bindings) {
        var builder = image(select(bindings, componentId, "BUILD"));
        var runtime = image(select(bindings, componentId, "RUNTIME"));
        var family = switch (tool == null ? BuildToolType.NONE : tool) {
            case MAVEN -> "MAVEN";
            case GRADLE -> "GRADLE";
            case NPM -> "NODE";
            case NONE -> builder == null ? null : "JDK";
            default -> null;
        };
        if (builder != null && family != null && !family.equals(builder.getFamily()))
            throw conflict("배포 단위에 선택한 빌드 환경이 빌드 도구와 일치하지 않습니다.");
        if (family != null && builder == null)
            throw conflict("배포 단위별 빌드 환경을 준비한 뒤 요청을 생성해 주세요.");
        if ((tool == BuildToolType.MAVEN || tool == BuildToolType.GRADLE) && command != null && BUILD_WRAPPER.matcher(command).find())
            throw conflict("관리형 빌드 환경에서는 승인된 이미지의 mvn 또는 gradle을 사용해 주세요. 프로젝트 wrapper가 선택한 도구는 별도 승인 대상입니다.");
        String runtimeRef = runtime == null ? project.getRuntimeBaseImage() : runtime.reference();
        if (runtimeRef != null && !runtimeRef.isBlank() && !runtimeRef.matches(DIGEST_REFERENCE))
            throw conflict("실행 이미지에는 저장소와 SHA-256 digest가 필요합니다.");
        String manager = null;
        String lockPath = null;
        if (tool == BuildToolType.NPM) {
            try { manager = ToolchainSpec.fromCanonicalJson(builder.getCanonicalSpec()).nodeManager(); }
            catch (RuntimeException e) { throw conflict("Node 빌드 환경의 패키지 관리자를 확인할 수 없습니다."); }
            if (!List.of("npm", "yarn").contains(manager)) throw conflict("지원하는 Node 패키지 관리자(npm 또는 Yarn)를 선택해 주세요.");
            String root = buildFile != null && buildFile.contains("/") ? buildFile.substring(0, buildFile.lastIndexOf('/') + 1) : "";
            lockPath = root + ("yarn".equals(manager) ? "yarn.lock" : "package-lock.json");
        }
        BuildEnvironmentPin.SharedCache cache = null;
        if (sharedCaches != null && builder != null && SharedDependencyCacheCi.supports(tool)) {
            var plan = sharedCaches.plan(project.getId(), componentId, builder.reference(), builder.getPlatform());
            if (plan != null && plan.cacheKey() != null) cache = new BuildEnvironmentPin.SharedCache(componentId, plan.cacheKey(), builder.getPlatform());
        }
        var buildBinding = select(bindings, componentId, "BUILD");
        var runtimeBinding = select(bindings, componentId, "RUNTIME");
        String content = config(project.getId(), tool);
        BuildConfigurationRevisionService.ConfigurationRevision revision = null;
        if (content != null) revision = requireRevisions().store(configurationKind(tool), content);
        return new BuildEnvironmentPin.Job(name, builder == null ? 0 : builder.getId(),
            builder == null ? null : builder.getSpecHash(), builder == null ? null : builder.reference(),
            runtime == null ? 0 : runtime.getId(), runtimeRef == null || runtimeRef.isBlank() ? null : runtimeRef,
            null, manager, lockPath, cache, componentId,
            buildBinding == null ? null : buildBinding.getGeneration(),
            runtime == null ? null : runtime.getSpecHash(),
            runtimeBinding == null ? null : runtimeBinding.getGeneration(),
            revision == null ? null : revision.kind(), revision == null ? null : revision.revisionId(),
            revision == null ? null : revision.contentHash());
    }

    static String configurationKind(BuildToolType tool) {
        return switch (tool) {
            case MAVEN -> BuildConfigurationRevisionService.MAVEN_SETTINGS;
            case GRADLE -> BuildConfigurationRevisionService.GRADLE_INIT_SCRIPT;
            case NPM -> BuildConfigurationRevisionService.NPM_REGISTRY;
            default -> throw new IllegalArgumentException("저장소 설정이 없는 빌드 도구입니다.");
        };
    }

    private BuildConfigurationRevisionService requireRevisions() {
        if (revisions == null) throw conflict("빌드 설정 revision 저장소를 사용할 수 없어 빌드 환경을 고정하지 못했습니다.");
        return revisions;
    }

    /**
     * 고정된 저장소 설정 원문. revision 으로 고정한 pin 은 승인 당시 원문을 hash 대조 후 돌려주고
     * 없거나 다르면 차단한다. revision 도입 전 pin 은 snapshot 안의 원문(snapshot hash 로 보호)을 쓴다.
     */
    String repositoryConfig(BuildEnvironmentPin.Job job) {
        if (job == null) return null;
        if (job.usesConfigurationRevision()) {
            String content = requireRevisions().resolve(job.repositoryConfigRevisionId(), job.repositoryConfigHash());
            if (job.repositoryConfigKind() == null || !BuildConfigurationRevisionService.revisionId(
                    job.repositoryConfigKind(), content).equals(job.repositoryConfigRevisionId()))
                throw conflict("승인된 빌드 설정 종류가 revision 과 다릅니다. 실행을 중단했습니다.");
            return content;
        }
        return job.repositoryConfig();
    }

    /** 고정된 저장소 설정 원문의 SHA-256(설정이 없으면 null). */
    static String repositoryConfigHash(BuildEnvironmentPin.Job job) {
        if (job == null) return null;
        if (job.repositoryConfigHash() != null) return job.repositoryConfigHash();
        return job.repositoryConfig() == null ? null : ToolchainSpec.sha256(job.repositoryConfig());
    }

    /** 고정된 WAR 실행 profile. revision 이 기록되어 있으면 revision 원문과 같아야 한다. */
    String warRuntimeProfile(BuildEnvironmentPin pin) {
        if (pin == null) return null;
        if (pin.warRuntimeProfileRevisionId() != null) {
            String content = requireRevisions().resolve(pin.warRuntimeProfileRevisionId(), pin.warRuntimeProfileHash());
            if (!content.equals(pin.warRuntimeProfile()))
                throw conflict("승인된 WAR 실행 설정이 revision 원문과 다릅니다. 실행을 중단했습니다.");
            return content;
        }
        return pin.warRuntimeProfile();
    }

    private ProjectToolchainBinding select(List<ProjectToolchainBinding> bindings, Long componentId, String kind) {
        var scope = ProjectToolchainBinding.scopeKey(componentId);
        return bindings.stream().filter(b -> kind.equals(b.getKind()) && scope.equals(b.getScopeKey())).findFirst()
            .orElseGet(() -> bindings.stream().filter(b -> kind.equals(b.getKind())
                && ProjectToolchainBinding.DEFAULT_SCOPE.equals(b.getScopeKey())).findFirst().orElse(null));
    }

    private ToolchainImage image(ProjectToolchainBinding binding) {
        if (binding == null) return null;
        var image = catalog.image(binding.getImageId());
        if (image == null || !Objects.equals(binding.getSpecHash(), image.getSpecHash())
                || !Objects.equals(binding.getKind(), image.getKind()) || !image.reference().matches(DIGEST_REFERENCE))
            throw conflict("빌드 환경 이미지의 고정 참조를 확인할 수 없습니다.");
        return image;
    }

    private String config(Long id, BuildToolType tool) {
        if (tool == BuildToolType.NPM) {
            String registry = settings.get("nexus.dependency." + id + ".npm-registry", "");
            if (registry == null || registry.isBlank()) throw conflict("프로젝트 npm 저장소를 연결해 주세요.");
            try {
                var uri = java.net.URI.create(registry);
                if (!List.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null
                    || !uri.getRawPath().matches("/repository/[A-Za-z0-9._-]+/?")) throw new IllegalArgumentException();
                return registry.endsWith("/") ? registry : registry + "/";
            } catch (IllegalArgumentException failure) { throw conflict("연결한 npm 저장소 주소를 확인해 주세요."); }
        }
        if (tool != BuildToolType.MAVEN && tool != BuildToolType.GRADLE) return null;
        String common = settings.get("nexus.dependency." + id + ".maven-common", "");
        var binding = uploads.binding(id);
        if (common == null || common.isBlank() || binding == null || !"maven2".equals(binding.format()))
            throw conflict("프로젝트의 Nexus Maven/Gradle 저장소를 연결해 주세요.");
        NexusDependencyPolicy.repository(common);
        NexusDependencyPolicy.repository(binding.repository());
        String group = "deploy-p" + id + "-" + ToolchainSpec.sha256(binding.repository() + "\n" + common).substring(0, 12);
        NexusDependencyPolicy.repository(group);
        String url = nexus.runnerMavenBaseUrl() + "/repository/" + group + "/";
        return tool == BuildToolType.MAVEN ? NexusMavenBuildService.settingsXml(url) : NexusGradleBuildService.initScript(url);
    }

    /**
     * trigger 변수. 저장소 설정은 승인 revision 원문을 hash 대조해 넣는다. 현재 GitLab File 변수나
     * 프로젝트 설정은 쓰지 않으며, revision 이 없으면 GitLab 호출 전에 차단한다.
     */
    Map<String, String> variables(BuildEnvironmentPin pin) {
        if (pin != null) warRuntimeProfile(pin);
        return pipelineVariables(pin, this::repositoryConfig);
    }

    void appendSharedCacheVariables(Long projectId, BuildEnvironmentPin pin, Map<String, String> variables, Consumer<String> log) {
        if (pin == null || sharedCaches == null) return;
        for (var job : pin.jobs()) {
            var cache = job.sharedCache();
            if (cache == null) continue;
            try {
                var plan = sharedCaches.plan(projectId, cache.componentId(), job.builderImage(), cache.platform());
                if (plan == null || !cache.key().equals(plan.cacheKey())) {
                    log.accept("[build] 공용 의존성 캐시 선택이 변경됐습니다. 고정된 Nexus 설정으로 빌드합니다.");
                    continue;
                }
                var prepared = sharedCaches.request(plan);
                if (prepared.descriptor() == null) {
                    log.accept("[build] 공용 의존성 캐시 " + prepared.state() + " · Nexus에서 빌드합니다.");
                    continue;
                }
                variables.put(SharedDependencyCacheCi.imageKey(job.name()), prepared.descriptor().reference());
                variables.put(SharedDependencyCacheCi.platformKey(job.name()), prepared.descriptor().platform());
                variables.computeIfAbsent(SharedDependencyCacheCi.NONCE, ignored -> java.util.UUID.randomUUID().toString().replace("-", ""));
                log.accept("[build] 공용 의존성 OCI 재사용 · " + prepared.descriptor().reference());
            } catch (RuntimeException unavailable) {
                log.accept("[build] 공용 의존성 캐시를 사용할 수 없어 Nexus에서 빌드합니다.");
            }
        }
    }

    void verifyReady(Long projectId, BuildEnvironmentPin pin) {
        if (pin == null) return;
        var checked = new java.util.HashSet<Long>();
        for (var job : pin.jobs()) {
            if (job.imageId() > 0 && checked.add(job.imageId())) verifyImage(projectId, job.imageId(), job.builderImage());
            if (job.runtimeImageId() > 0 && checked.add(job.runtimeImageId())) verifyImage(projectId, job.runtimeImageId(), job.runtimeImage());
        }
    }

    private void verifyImage(Long projectId, long imageId, String reference) {
        var image = catalog.image(imageId);
        if (image == null || !image.reference().equals(reference))
            throw conflict("승인된 빌드 환경 이미지가 카탈로그에 없습니다.");
        var verified = new ToolchainVerificationService.VerifiedToolchain(image.getSpecHash(), image.getFamily(),
            image.getImageRepository(), image.getImageTag(), image.getManifestDigest(), image.getConfigDigest(),
            image.getPlatform(), image.getMaterialHash(), image.getRecipeHash(), Map.of(),
            image.getPipelineId() == null ? 0 : image.getPipelineId(), image.getJobId() == null ? 0 : image.getJobId(), image.getFactoryCommit());
        if (runners == null) throw conflict(RUNNER_NOT_READY);
        RunnerToolchainPreparation.Result result = runners.verifyReady(verified, projectId);
        // r18 R6: 승인 이미지가 Runner 호스트에서 지워졌으면(정리·디스크 확보) 기존 준비 경로로 digest 를 한 번 다시 받는다.
        //         그래도 준비되지 않으면 그 결과의 코드와 조치를 실패 원인으로 남긴다.
        if (result != null && result.status() != RunnerToolchainPreparation.Status.PREPARED
                && RunnerToolchainPreparation.IMAGE_NOT_LOCAL.equals(result.code())) {
            RunnerToolchainPreparation.Result retried = runners.prepare(verified, projectId);
            if (retried != null) result = retried;
        }
        if (result == null || result.status() != RunnerToolchainPreparation.Status.PREPARED)
            throw conflict(runnerNotReady(result));
    }

    static final String RUNNER_NOT_READY = "승인된 이미지가 프로젝트 Runner에 준비되어 있는지 확인하지 못했습니다.";

    /** Runner 재확인 실패 사유. 호스트 도우미의 고정 코드가 있으면 "Runner #N 준비 확인 실패(CODE): 조치" 를 그대로 붙인다(r17 D5 와 같은 형식). */
    static String runnerNotReady(RunnerToolchainPreparation.Result result) {
        String note = result == null || result.note() == null ? "" : result.note().strip();
        if (note.isEmpty()) return RUNNER_NOT_READY;
        return RUNNER_NOT_READY + " " + (note.length() > 600 ? note.substring(0, 600) : note);
    }

    /** revision 도입 전 형식(원문 내장) pin 전용. revision 을 쓰는 pin 은 {@link #variables} 로만 만든다. */
    static Map<String, String> pipelineVariables(BuildEnvironmentPin pin) {
        return pipelineVariables(pin, job -> {
            if (job.usesConfigurationRevision())
                throw conflict("빌드 설정 revision 을 확인하지 않고 실행 변수를 만들 수 없습니다.");
            return job.repositoryConfig();
        });
    }

    static Map<String, String> pipelineVariables(BuildEnvironmentPin pin,
                                                 java.util.function.Function<BuildEnvironmentPin.Job, String> configuration) {
        if (pin == null) return Map.of();
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put(ENABLED, "1");
        for (var job : pin.jobs()) {
            if (job.builderImage() != null) variables.put(key("BUILD_IMAGE", job.name()), job.builderImage());
            if (job.runtimeImage() != null) variables.put(key("RUNTIME_IMAGE", job.name()), job.runtimeImage());
            if (job.nodeManager() != null) variables.put(key("NODE_MANAGER", job.name()), job.nodeManager());
            if (job.hasRepositoryConfig()) {
                String content = configuration.apply(job);
                if (content == null) throw conflict("승인된 빌드 설정 원문을 확인할 수 없습니다.");
                String hash = ToolchainSpec.sha256(content);
                if (job.repositoryConfigHash() != null && !job.repositoryConfigHash().equals(hash))
                    throw conflict("승인된 빌드 설정 원문이 승인 당시 hash 와 다릅니다. 실행을 중단했습니다.");
                byte[] bytes = content.getBytes(StandardCharsets.UTF_8);
                String value = Base64.getEncoder().encodeToString(bytes);
                if (value.length() > 10_000) throw conflict("승인 빌드 설정이 GitLab 실행 변수 한도를 초과합니다.");
                variables.put(key("REPOSITORY_CONFIG", job.name()), value);
                variables.put(key("REPOSITORY_SHA256", job.name()), hash);
            }
        }
        return variables;
    }

    static String ciHash(String text) { return ToolchainSpec.sha256(text.replace("\r\n", "\n").stripTrailing()); }

    static String key(String purpose, String job) {
        if (job == null || !job.matches("build_app(?:_[a-z][a-z0-9_-]{0,63})?"))
            throw new IllegalArgumentException("빌드 작업 이름이 올바르지 않습니다.");
        String suffix = "build_app".equals(job) ? "BUILD_APP" : "COMPONENT_"
            + java.util.HexFormat.of().withUpperCase().formatHex(job.getBytes(StandardCharsets.US_ASCII));
        return ("DEPLOYOPS_" + purpose + "_" + suffix).toUpperCase(Locale.ROOT);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
