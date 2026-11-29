package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.PipelineType;
import com.portfolio.deployops.domain.Project;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Base64;
import org.springframework.stereotype.Service;

/**
 * 프로젝트 설정으로 <code>.gitlab-ci.yml</code> 초안을 만든다.
 *
 * <p>파이프라인 타입(DOCKER/JAR/STATIC)이 무엇이든 실행·정적 산출물은 이미지로 전달한다.
 * 다중 배포 단위는 각 이미지를 빌드하고 같은 성공 job에서 전체 릴리스 명세를 내보낸다.
 *
 * <p>예전에는 DOCKER 가 아니면 예외를 던졌다. 그런데 배포 준비 판정은 CI 파일이 없으면
 * <b>차단</b>이라고 말한다. JAR 프로젝트를 만든 사람은 "CI 파일이 없어 빌드가 안 돕니다" 를 보고
 * 옆의 "권장 예시 보기" 를 눌렀다가 영어 오류만 받았다 — 막다른 길이었다.
 *
 * <p>주석을 한글로 넉넉히 단다. 이 파일을 처음 받는 사람은 GitLab CI 를 모르는 개발자이고,
 * 러너 태그·CI/CD 변수처럼 <b>저장소 바깥에서 준비해야 하는 것</b>은 파일만 봐서는 알 수 없다.
 */
@Service
public class GitlabCiTemplateService {

    private final DependencyCacheKeyService dependencyCache = new DependencyCacheKeyService();
    private final TomcatRuntimeService tomcatRuntime = new TomcatRuntimeService();

    public String generate(Project project) {
        validate(project);
        List<DeployComponent> artifacts = project.getComponents() == null ? List.of()
            : project.getComponents().stream().filter(DeployComponent::isActive)
                .filter(component -> component.getArtifactType() != ArtifactType.PROXY_RELOAD)
                .sorted(Comparator.comparing(DeployComponent::getCode, Comparator.nullsFirst(Comparator.naturalOrder()))).toList();
        if (artifacts.size() > 1 && tomcatRuntime.parseProfile(project.getWarRuntimeProfile()) != null)
            throw new IllegalArgumentException("WAR 실행 설정은 단일 배포 단위 프로젝트에서만 CI에 반영합니다. 배포 단위별 설정은 후속 지원입니다.");
        if (artifacts.size() > 1) return generateComponents(project, artifacts);
        if (artifacts.size() == 1 && !project.getImageRepository().trim().equals(
                valueOrDefault(artifacts.get(0).getImageRepository(), project.getImageRepository().trim()))) {
            throw new IllegalArgumentException(
                "CI를 생성하려면 단일 배포 단위의 이미지 저장소를 프로젝트 대표 이미지 저장소와 일치시켜 주세요.");
        }

        PipelineType pipelineType = project.getPipelineType() == null
            ? PipelineType.DOCKER : project.getPipelineType();
        String buildCommand = valueOrDefault(project.getBuildCommand(), defaultBuildCommand(project.getBuildTool()));
        String dockerfilePath = valueOrDefault(project.getDockerfilePath(), "Dockerfile");
        String dockerContextPath = valueOrDefault(project.getDockerContextPath(), ".");
        String imageRepository = project.getImageRepository().trim();
        String runnerTag = GitlabCiContract.runnerTag();
        String imageTagPattern = GitlabCiContract.imageTagPattern(project);

        StringBuilder yaml = new StringBuilder();
        appendHeader(yaml, pipelineType, runnerTag);
        yaml.append("workflow:\n");
        yaml.append("  rules:\n");
        yaml.append("    # DeployOps API가 요청한 빌드만 보호 변수와 이미지 push 권한을 사용합니다.\n");
        yaml.append("    - if: '$CI_PIPELINE_SOURCE == \"api\"'\n");
        yaml.append("      when: always\n");
        yaml.append("    - when: never\n\n");
        yaml.append("stages:\n");
        yaml.append("  - build\n");
        yaml.append("  - image\n\n");
        yaml.append("variables:\n");
        yaml.append("  IMAGE_REPOSITORY: \"").append(escapeYaml(imageRepository)).append("\"\n");
        // ${branch} 같은 계약 토큰을 GitLab/Runner가 환경변수로 먼저 확장하지 않게 원문을 보존한다.
        yaml.append("  DEPLOY_IMAGE_TAG_PATTERN:\n");
        yaml.append("    value: \"").append(escapeYaml(imageTagPattern)).append("\"\n");
        yaml.append("    expand: false\n");
        yaml.append("  DOCKERFILE_PATH: \"").append(escapeYaml(dockerfilePath)).append("\"\n");
        yaml.append("  DOCKER_CONTEXT_PATH: \"").append(escapeYaml(dockerContextPath)).append("\"\n\n");
        appendBuildJob(yaml, project, buildCommand, runnerTag);
        appendImageJob(yaml, project, pipelineType, runnerTag);
        return yaml.toString();
    }

    /**
     * 파일 맨 위에 "저장소 바깥에서 준비해야 하는 것" 을 적는다.
     *
     * <p>러너 태그와 CI/CD 변수는 이 파일을 아무리 들여다봐도 알 수 없고,
     * 준비가 안 되어 있으면 파이프라인이 <b>시작조차 하지 않거나</b>(태그 불일치)
     * 이미지 push 에서 인증 실패로 죽는다. 처음 쓰는 사람이 가장 오래 헤매는 두 자리다.
     */
    private void appendHeader(StringBuilder yaml, PipelineType pipelineType, String runnerTag) {
        yaml.append("# 배포시스템이 만든 초안입니다. 내용을 확인한 뒤 MR 로 올려 주세요.\n");
        yaml.append("# 이미지 빌드/푸시는 API로 생성한 파이프라인에서만 실행됩니다. API source 자체는 호출자를 식별하지 않습니다.\n");
        yaml.append("# 일반 push/MR 파이프라인은 보호된 Nexus 자격증명을 사용하지 않도록 제외됩니다.\n");
        yaml.append("#\n");
        yaml.append("# 이 파일이 돌기 전에 GitLab 에서 두 가지를 먼저 준비해야 합니다.\n");
        yaml.append("#  1) 러너 태그 '").append(runnerTag).append("' 를 가진 러너 1대\n");
        yaml.append("#     (Settings > CI/CD > Runners. 태그가 맞는 러너가 없으면 파이프라인이 계속 대기만 합니다)\n");
        yaml.append("#  2) CI/CD 변수 NEXUS_REGISTRY_USER, NEXUS_REGISTRY_PASSWORD\n");
        yaml.append("#     (Settings > CI/CD > Variables. 비밀번호는 'Masked' 로 두세요)\n");
        yaml.append("#\n");
        yaml.append("#  3) Maven 프로젝트: MAVEN_BUILD_IMAGE = 프로젝트가 요구하는 Maven + JDK 내부 이미지(@sha256 고정)\n");
        yaml.append("#     JDK 버전과 Node 필요 여부는 각 프로젝트의 빌드 설정에서 검증합니다.\n");
        yaml.append("#     기타 빌드: CI_BUILD_IMAGE = 해당 도구가 설치된 내부 이미지. DOCKER_BUILD_IMAGE = Docker CLI 이미지\n");
        yaml.append("#     이미지는 Runner에서 접근/인증 가능해야 합니다. 빈 image 오류는 위 변수를 먼저 등록하세요.\n");
        yaml.append("#  4) Maven: MAVEN_SETTINGS_FILE을 GitLab File 변수로 등록(mirrorOf=* 내부 Nexus).\n");
        yaml.append("#     settings의 server 인증은 ${env.NEXUS_MAVEN_USER}/${env.NEXUS_MAVEN_PASSWORD} 참조; 비밀번호는 Masked.\n");
        yaml.append("#     보호 변수 사용 시 브랜치/Runner 보호 범위도 일치시켜야 합니다. settings/비밀번호를 artifact에 넣지 마세요.\n");
        yaml.append("#  5) Dockerfile.release 또는 ARG RUNTIME_BASE_IMAGE를 쓰는 초안은 RUNTIME_BASE_IMAGE에 준비된 내부 런타임 이미지(@sha256)를 지정하세요.\n");
        yaml.append("# 파이프라인 타입: ").append(pipelineTypeNote(pipelineType)).append("\n");
        yaml.append("# 각 이미지 배포 단위의 결과물은 이미지입니다. 정적 파일도 이미지에서 추출합니다.\n");
    }

    private String pipelineTypeNote(PipelineType pipelineType) {
        return switch (pipelineType) {
            case DOCKER -> "Docker — 빌드 결과를 Dockerfile 로 이미지에 담습니다.";
            case JAR -> "JAR — 빌드한 jar 를 Dockerfile 로 이미지에 담아 컨테이너로 띄웁니다.";
            case STATIC -> "Static — 빌드한 정적 파일을 이미지에 담고, 배포할 때 그 안에서 꺼내 웹서버에 놓습니다.";
        };
    }

    private void appendBuildJob(StringBuilder yaml, Project project, String buildCommand, String runnerTag) {
        appendBuildJob(yaml, project, buildCommand, runnerTag, "build_app");
    }

    private void appendBuildJob(StringBuilder yaml, Project project, String buildCommand, String runnerTag, String jobName) {
        yaml.append(jobName).append(":\n");
        yaml.append("  stage: build\n");
        boolean maven = project.getBuildTool() == BuildToolType.MAVEN;
        boolean gradle = project.getBuildTool() == BuildToolType.GRADLE;
        boolean node = project.getBuildTool() == BuildToolType.NPM;
        boolean sharedCache = SharedDependencyCacheCi.supports(project.getBuildTool());
        String imageVariable = BuildEnvironmentPinService.key("BUILD_IMAGE", jobName);
        yaml.append("  image: \"$").append(imageVariable).append("\"\n");
        yaml.append("  tags:\n");
        yaml.append("    - ").append(runnerTag).append("\n");
        if (sharedCache) {
            yaml.append("  needs:\n    - job: ").append(SharedDependencyCacheCi.restoreJob(jobName))
                .append("\n      optional: true\n      artifacts: true\n");
        }
        if (gradle || maven) appendDependencyCache(yaml, project.getBuildTool(), jobName);
        else {
            if (node) appendNodeCache(yaml, jobName);
            yaml.append("  variables:\n");
            if (node) {
                yaml.append("    ").append(DependencyCacheKeyService.POLICY_VARIABLE).append(": \"pull\"\n");
                yaml.append("    ").append(BuildEnvironmentPinService.key("NODE_CACHE", jobName)).append(": \"node-unmanaged-")
                    .append(jobName).append("\"\n");
            }
        }
        yaml.append("    ").append(imageVariable).append(maven ? ": \"$MAVEN_BUILD_IMAGE\"\n" : ": \"$CI_BUILD_IMAGE\"\n");
        yaml.append("  before_script:\n");
        yaml.append("    - ").append(quoteScript(pinnedJobImageCheck(imageVariable))).append("\n");
        if (maven || gradle || node) {
            String destination = maven ? "MAVEN_SETTINGS_FILE" : gradle ? "GRADLE_INIT_SCRIPT_FILE" : "DEPLOYOPS_NODE_REGISTRY_FILE";
            yaml.append("    - ").append(quoteScript(pinnedRepositoryConfig(jobName, destination))).append("\n");
        }
        if (node) {
            yaml.append("    - ").append(quoteScript(nodeRegistrySetup(project.getBuildFilePath(), jobName))).append("\n");
        }
        if (gradle) {
            // 라이브러리 캐시는 job 작업 폴더 아래에 둔다. Nexus 연결 스크립트는 init.d에 두어 모든 Gradle 명령(gradle, ./gradlew)에 적용한다.
            // 프로젝트 CI/CD 변수 GRADLE_USER_HOME 은 YAML job 변수보다 우선한다. 변수로 두지 않고 job 셸에서 고정해
            // 캐시 경로·init.d 복사·정리가 항상 작업 폴더 안을 가리키게 한다.
            yaml.append("    - ").append(quoteScript("export GRADLE_USER_HOME=\"$CI_PROJECT_DIR/.gradle-home\"")).append("\n");
            // 실제 빌드 명령이 쓰는 실행 파일을 확인한다. wrapper 명령이면 ./gradlew, 아니면 빌드 이미지의 gradle.
            yaml.append("    - ").append(quoteScript(buildCommand.contains("gradlew")
                ? "test -x ./gradlew || { echo '빌드 명령이 ./gradlew를 사용하지만 저장소에 실행 가능한 gradlew가 없습니다.' >&2; exit 1; }"
                : "command -v gradle >/dev/null || { echo 'CI_BUILD_IMAGE에 Gradle을 설치하여 다시 반입하세요.' >&2; exit 1; }")).append("\n");
            yaml.append("    - ").append(quoteScript("command -v java >/dev/null || { echo 'CI_BUILD_IMAGE에 프로젝트용 JDK를 설치하여 다시 반입하세요.' >&2; exit 1; }")).append("\n");
            yaml.append("    - ").append(quoteScript("if test -f \"${GRADLE_INIT_SCRIPT_FILE:-}\"; then "
                + "test -n \"${NEXUS_MAVEN_USER:-}\" && test -n \"${NEXUS_MAVEN_PASSWORD:-}\" || { echo 'NEXUS_MAVEN_USER/PASSWORD 변수와 보호 브랜치 범위를 확인하세요.' >&2; exit 1; }; "
                + "mkdir -p \"$GRADLE_USER_HOME/init.d\" && cp \"$GRADLE_INIT_SCRIPT_FILE\" \"$GRADLE_USER_HOME/init.d/deploy-nexus.gradle\"; "
                + "else echo 'GRADLE_INIT_SCRIPT_FILE 미등록: build.gradle의 저장소를 그대로 사용합니다.' >&2; fi")).append("\n");
            yaml.append("    - ").append(quoteScript(dependencyCache.prepareScript(BuildToolType.GRADLE))).append("\n");
        }
        if (maven) {
            yaml.append("    - ").append(quoteScript("command -v mvn >/dev/null || { echo 'MAVEN_BUILD_IMAGE에 Maven을 설치하여 다시 반입하세요.' >&2; exit 1; }")).append("\n");
            yaml.append("    - ").append(quoteScript("command -v java >/dev/null || { echo 'MAVEN_BUILD_IMAGE에 프로젝트용 JDK를 설치하여 다시 반입하세요.' >&2; exit 1; }")).append("\n");
            yaml.append("    - ").append(quoteScript("test -f \"${MAVEN_SETTINGS_FILE:-}\" || { echo 'MAVEN_SETTINGS_FILE을 내부 Nexus용 GitLab File 변수로 등록하세요.' >&2; exit 1; }")).append("\n");
            yaml.append("    - ").append(quoteScript("test -n \"${NEXUS_MAVEN_USER:-}\" && test -n \"${NEXUS_MAVEN_PASSWORD:-}\" || { echo 'NEXUS_MAVEN_USER/PASSWORD 변수와 보호 브랜치 범위를 확인하세요.' >&2; exit 1; }")).append("\n");
            // 빌드 명령은 건드리지 않고 로컬 저장소만 작업 폴더(캐시 대상)로 옮긴다. 프로젝트의 MAVEN_OPTS는 보존한다.
            yaml.append("    - ").append(quoteScript("case \"$CI_PROJECT_DIR\" in *[[:space:]]*) "
                + "echo '작업 경로에 공백이 있어 Maven 의존성 캐시 경로를 지정하지 않습니다.' >&2;; "
                + "*) export MAVEN_OPTS=\"${MAVEN_OPTS:+$MAVEN_OPTS }-Dmaven.repo.local=$CI_PROJECT_DIR/.m2/repository\";; esac")).append("\n");
            yaml.append("    - ").append(quoteScript(dependencyCache.prepareScript(BuildToolType.MAVEN))).append("\n");
        }
        if (sharedCache) script(yaml, SharedDependencyCacheCi.seedScript(jobName, project.getBuildTool()));
        yaml.append("  script:\n");
        String command = node && defaultBuildCommand(BuildToolType.NPM).equals(buildCommand)
            ? "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ]; then (cd \"$DEPLOYOPS_NODE_ROOT\" && \"$DEPLOYOPS_NODE_MANAGER\" run build); else " + buildCommand + "; fi"
            : buildCommand;
        yaml.append("    - ").append(quoteScript(command)).append("\n");
        yaml.append("  after_script:\n");
        if (gradle || maven) {
            // GitLab은 after_script 다음에 캐시를 저장한다. 잠금·실패 표시·init script 사본을 남기지 않는다.
            yaml.append("    - ").append(quoteScript(dependencyCache.cleanupScript(project.getBuildTool()))).append("\n");
        }
        // 증적은 빌드 명령과 다른 셸(after_script)에서 마지막에 쓴다. 빌드 명령이 남긴 같은 이름 파일은 덮어쓴다.
        yaml.append("    - ").append(quoteScript(buildEnvironmentEvidence(jobName, maven || gradle || node))).append("\n");

        /*
          산출물을 다음 단계로 넘긴다. 예전에는 STATIC 을 빼고 있었는데,
          이미지 단계가 다른 러너에서 돌면 빌드 결과가 없어 docker build 가 빈 것을 담는다.
          정적이야말로 넘겨야 하는 쪽이다 — 이미지에 들어갈 내용이 그 파일들이다.
        */
        String artifactPath = trimToNull(project.getArtifactPath());
        if (artifactPath == null && maven) artifactPath = "target/*.jar";
        if (artifactPath != null) {
            yaml.append("  artifacts:\n");
            yaml.append("    expire_in: 1 day\n");
            if (maven) {
                yaml.append("    when: always\n");
                yaml.append("    reports:\n");
                yaml.append("      junit:\n");
                yaml.append("        - 'target/surefire-reports/TEST-*.xml'\n");
                yaml.append("        - 'target/failsafe-reports/TEST-*.xml'\n");
            }
            yaml.append("    paths:\n");
            yaml.append("      - ").append(quoteScript(artifactPath)).append("\n");
            yaml.append("      - ").append(GitlabCiContract.BUILD_ENVIRONMENT_FILE).append("\n");
            if (gradle || maven || node) {
                // **/*.war 같은 넓은 glob이 의존성 캐시 안의 JAR/WAR를 산출물로 담지 않게 한다.
                yaml.append("    exclude:\n");
                yaml.append("      - \".gradle-home/**\"\n");
                yaml.append("      - \".m2/**\"\n");
                if (node) yaml.append("      - \".npm/**\"\n      - \".yarn-download-cache/**\"\n      - \"**/node_modules/**\"\n");
            }
        } else {
            // 산출물이 없는 job 도 승인 빌드 환경 증적은 남긴다(고정 빌드가 아니면 파일이 없어 업로드할 것이 없다).
            yaml.append("  artifacts:\n    expire_in: 1 day\n    paths:\n      - ")
                .append(GitlabCiContract.BUILD_ENVIRONMENT_FILE).append("\n");
        }
        yaml.append("\n");
        if (sharedCache) appendSharedCacheRestoreJob(yaml, jobName, runnerTag);
    }

    /**
     * 승인 빌드 환경 증적(plan Task 7). GitLab 이 정한 job·pipeline·commit 과 배포 요청 번호, job 이 실제로
     * 실행된 이미지(CI_JOB_IMAGE)·before_script 에서 대조를 마친 저장소 설정 hash 를 기록한다. 비밀값은 없다.
     */
    private String buildEnvironmentEvidence(String job, boolean repositoryConfig) {
        String hash = repositoryConfig ? "${" + BuildEnvironmentPinService.key("REPOSITORY_SHA256", job) + ":--}" : "-";
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ] && [ \"${CI_JOB_STATUS:-}\" = success ]; then "
            + "printf 'JOB_NAME=%s\\nCI_JOB_ID=%s\\nCI_PIPELINE_ID=%s\\nCI_COMMIT_SHA=%s\\nDEPLOY_REQUEST_ID=%s\\nBUILD_IMAGE=%s\\nREPOSITORY_SHA256=%s\\n' "
            + "\"$CI_JOB_NAME\" \"$CI_JOB_ID\" \"$CI_PIPELINE_ID\" \"$CI_COMMIT_SHA\" \"${DEPLOY_REQUEST_ID:-}\" \"$CI_JOB_IMAGE\" \"" + hash + "\" "
            + "> \"$CI_PROJECT_DIR/" + GitlabCiContract.BUILD_ENVIRONMENT_FILE + "\" || exit 1; "
            // Node: CI 작업 복사본 lock 준비(normalization) 증적. 원본·준비 lock hash 와 주소 매핑 hash, revision.
            // after_script 는 script 와 다른 셸이라 export 변수가 없다(r17 D10) → before_script 가 정한 고정 경로에서 읽는다.
            + "if [ -f \"$CI_PROJECT_DIR/" + NODE_LOCK_EVIDENCE_FILE + "\" ]; then cat \"$CI_PROJECT_DIR/" + NODE_LOCK_EVIDENCE_FILE
            + "\" >> \"$CI_PROJECT_DIR/" + GitlabCiContract.BUILD_ENVIRONMENT_FILE + "\" || exit 1; fi; fi; "
            + "rm -f \"$CI_PROJECT_DIR/" + NODE_LOCK_EVIDENCE_FILE + "\"";
    }

    /** Node lock 준비 증적의 고정 경로(작업 폴더 기준). script·after_script 가 서로 다른 셸이라 변수로 넘길 수 없다. */
    static final String NODE_LOCK_EVIDENCE_FILE = ".deployops-node-lock.env";

    /**
     * 고정 빌드에서 job 이 실제로 실행된 이미지(CI_JOB_IMAGE)가 승인 이미지와 같은지 확인한다. registry 표기 차이
     * (대소문자·docker.io/library 축약)만 허용하고 digest 는 정확히 같아야 한다. GitLab 이 변수를 펼치지 않은 값이면
     * 다른 것으로 보고 멈춘다. 이전 실행이 남긴 증적 파일은 지운다.
     */
    private String pinnedJobImageCheck(String imageVariable) {
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ]; then "
            + "deployops_image() { printf '%s' \"$1\" | tr 'A-Z' 'a-z' | sed -e 's#^[a-z][a-z0-9+.-]*://##' "
            + "-e 's#^index\\.docker\\.io/##' -e 's#^registry-1\\.docker\\.io/##' -e 's#^docker\\.io/##' -e 's#^library/##'; }; "
            + "case \"$" + imageVariable + "\" in *@sha256:*) ;; *) echo '승인된 빌드 이미지는 digest 로 고정되어야 합니다.' >&2; exit 1;; esac; "
            + "test \"$(deployops_image \"$CI_JOB_IMAGE\")\" = \"$(deployops_image \"$" + imageVariable + "\")\" "
            + "|| { echo '승인된 빌드 이미지와 실행 이미지가 다릅니다(CI_JOB_IMAGE).' >&2; exit 1; }; "
            + "rm -f \"$CI_PROJECT_DIR/" + GitlabCiContract.BUILD_ENVIRONMENT_FILE + "\"; fi";
    }

    /**
     * 고정 실행 이미지가 있으면 만든 앱 이미지가 그 위에 쌓였는지 layer 로 확인한다(저장소 Dockerfile 이
     * ARG 를 무시하거나 다른 FROM 을 써도 증적만 통과하는 일을 막는다). 실행 이미지의 RootFS layer 목록이
     * 앱 이미지 layer 목록의 앞부분과 같아야 한다.
     */
    private String runtimeLayerCheck(String imageReference) {
        // BuildKit(Docker 23+)은 FROM 이미지를 빌드 캐시로만 받아 daemon 이미지 목록에 남기지 않는다(r17 D7).
        // 승인 실행 이미지는 digest 로 고정돼 있으므로 이미 로그인한 내부 registry 에서 같은 digest 를 받아 layer 를 읽는다.
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ] && [ -n \"${RUNTIME_BASE_IMAGE:-}\" ]; then "
            + "case \"$RUNTIME_BASE_IMAGE\" in *@sha256:*) ;; *) echo '승인된 실행 이미지는 digest 로 고정되어야 합니다(RUNTIME_BASE_IMAGE).' >&2; exit 1;; esac; "
            + "docker image inspect \"$RUNTIME_BASE_IMAGE\" >/dev/null 2>&1 || docker pull -q \"$RUNTIME_BASE_IMAGE\" >/dev/null "
            + "|| { echo '승인된 실행 이미지를 내부 registry 에서 받지 못했습니다(RUNTIME_BASE_IMAGE). registry 로그인 계정의 읽기 권한을 확인하세요.' >&2; exit 1; }; "
            + "BASE_LAYERS=$(docker image inspect --format '{{json .RootFS.Layers}}' \"$RUNTIME_BASE_IMAGE\") "
            + "&& APP_LAYERS=$(docker image inspect --format '{{json .RootFS.Layers}}' " + imageReference + ") "
            + "|| { echo '실행 이미지 layer 를 확인할 수 없습니다.' >&2; exit 1; }; "
            + "case \"$BASE_LAYERS\" in '[\"sha256:'*) ;; *) echo '실행 이미지 layer 목록이 비어 있습니다.' >&2; exit 1;; esac; "
            + "case \"$APP_LAYERS\" in \"${BASE_LAYERS%]}\"*) ;; "
            + "*) echo '앱 이미지가 승인된 실행 이미지 위에 만들어지지 않았습니다. Dockerfile 의 FROM 이 RUNTIME_BASE_IMAGE 를 써야 합니다.' >&2; exit 1;; esac; fi";
    }

    /** 이미지 job 의 증적 머리글. job별 실제 RUNTIME_BASE_IMAGE 는 {@link #runtimeEnvironmentEvidence} 가 덧붙인다. */
    private String runtimeEnvironmentHeader() {
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ]; then "
            + "printf 'CI_JOB_ID=%s\\nCI_PIPELINE_ID=%s\\nCI_COMMIT_SHA=%s\\nDEPLOY_REQUEST_ID=%s\\n' "
            + "\"$CI_JOB_ID\" \"$CI_PIPELINE_ID\" \"$CI_COMMIT_SHA\" \"${DEPLOY_REQUEST_ID:-}\" "
            + "> \"$CI_PROJECT_DIR/" + GitlabCiContract.RUNTIME_ENVIRONMENT_FILE + "\" || exit 1; fi";
    }

    private String runtimeEnvironmentEvidence(String job) {
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ]; then "
            + "printf '%s=%s\\n' " + BuildEnvironmentPinService.key("RUNTIME_IMAGE", job) + " \"${RUNTIME_BASE_IMAGE:--}\" "
            + ">> \"$CI_PROJECT_DIR/" + GitlabCiContract.RUNTIME_ENVIRONMENT_FILE + "\" || exit 1; fi";
    }

    private String pinnedRepositoryConfig(String job, String destination) {
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ]; then "
            // mktemp 는 0600 으로 만든다. job 셸에 umask 077 을 걸면 빌드 산출물(정적 파일)까지 0600 이 된다(r17 D11).
            + "DEPLOYOPS_CONFIG_FILE=$(mktemp) || exit 1; trap 'rm -f \"$DEPLOYOPS_CONFIG_FILE\"' 0; "
            + "printf '%s' \"$" + BuildEnvironmentPinService.key("REPOSITORY_CONFIG", job)
            + "\" | base64 -d > \"$DEPLOYOPS_CONFIG_FILE\" || exit 1; "
            + "test \"$(sha256sum \"$DEPLOYOPS_CONFIG_FILE\" | cut -d ' ' -f 1)\" = \"$"
            + BuildEnvironmentPinService.key("REPOSITORY_SHA256", job) + "\" || exit 1; "
            + "export " + destination + "=\"$DEPLOYOPS_CONFIG_FILE\"; fi";
    }

    private void appendNodeCache(StringBuilder yaml, String job) {
        appendDependencyCacheRules(yaml);
        yaml.append("  cache:\n    key: \"$").append(BuildEnvironmentPinService.key("NODE_CACHE", job)).append("\"\n")
            .append("    paths:\n      - .npm/\n      - .yarn-download-cache/\n")
            .append("    policy: \"$").append(DependencyCacheKeyService.POLICY_VARIABLE).append("\"\n    when: on_success\n");
    }

    private String nodeRegistrySetup(String buildFilePath, String job) {
        String path = valueOrDefault(buildFilePath, "package.json");
        path = relativePath(path, false);
        if (!"package.json".equals(path) && !path.endsWith("/package.json"))
            throw new IllegalArgumentException("Node 빌드 파일은 package.json을 지정해 주세요.");
        String directory = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : ".";
        // lock 증적은 after_script(다른 셸)가 읽으므로 trap 삭제 대상이 아닌 작업 폴더 고정 경로에 쓴다(r17 D10).
        return "rm -f \"$CI_PROJECT_DIR/" + NODE_LOCK_EVIDENCE_FILE + "\"; "
            + "if [ -n \"${DEPLOYOPS_NODE_REGISTRY_FILE:-}\" ]; then "
            + "DEPLOYOPS_NODE_ROOT=\"$CI_PROJECT_DIR\"/" + shell(directory) + "; export DEPLOYOPS_NODE_ROOT; "
            + "DEPLOYOPS_NODE_LOCK_EVIDENCE=\"$CI_PROJECT_DIR/" + NODE_LOCK_EVIDENCE_FILE + "\"; "
            + "DEPLOYOPS_NODE_HELPER=$(mktemp) && NPM_CONFIG_USERCONFIG=$(mktemp) || exit 1; "
            + "export NPM_CONFIG_USERCONFIG; "
            + "trap 'rm -f \"$DEPLOYOPS_CONFIG_FILE\" \"$DEPLOYOPS_NODE_HELPER\" \"$NPM_CONFIG_USERCONFIG\"' 0; "
            + "printf '%s' '" + encodedNodeHelper() + "' | base64 -d > \"$DEPLOYOPS_NODE_HELPER\" || exit 1; "
            + "export NPM_CONFIG_REGISTRY=\"$(cat \"$DEPLOYOPS_NODE_REGISTRY_FILE\")\"; "
            + "export YARN_REGISTRY=\"$NPM_CONFIG_REGISTRY\" YARN_IGNORE_PATH=1; "
            + "export NPM_CONFIG_CACHE=\"$CI_PROJECT_DIR/.npm\" NPM_CONFIG_ENGINE_STRICT=true; "
            + "export YARN_CACHE_FOLDER=\"$CI_PROJECT_DIR/.yarn-download-cache\"; "
            + "export YARN_YARN_OFFLINE_MIRROR=\"$YARN_CACHE_FOLDER/mirror\" YARN_YARN_OFFLINE_MIRROR_PRUNING=false; "
            + "DEPLOYOPS_NODE_MANAGER=$(node \"$DEPLOYOPS_NODE_HELPER\" \"$DEPLOYOPS_NODE_ROOT\" \"$NPM_CONFIG_REGISTRY\" \"${"
            + BuildEnvironmentPinService.key("NODE_MANAGER", job) + ":-}\" \"$NPM_CONFIG_USERCONFIG\" \"$DEPLOYOPS_NODE_LOCK_EVIDENCE\") || exit 1; export DEPLOYOPS_NODE_MANAGER; "
            + "case \"$DEPLOYOPS_NODE_MANAGER\" in yarn) mkdir -p \"$YARN_YARN_OFFLINE_MIRROR\" "
            + "&& (cd \"$DEPLOYOPS_NODE_ROOT\" && yarn install --registry \"$YARN_REGISTRY\" --frozen-lockfile --non-interactive --production=false) || exit 1;; "
            + "npm) (cd \"$DEPLOYOPS_NODE_ROOT\" && npm ci --include=dev --prefer-offline --no-audit --no-fund) || exit 1;; *) exit 1;; esac; "
            + "fi";
    }

    private String encodedNodeHelper() {
        try (var stream = GitlabCiTemplateService.class.getResourceAsStream("/ci/node/prepare-node.cjs")) {
            if (stream == null) throw new IllegalStateException("Node CI 설정 도구가 배포본에 없습니다.");
            return Base64.getEncoder().encodeToString(stream.readAllBytes());
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    private void appendSharedCacheRestoreJob(StringBuilder yaml, String job, String runnerTag) {
        yaml.append('\n').append(SharedDependencyCacheCi.restoreJob(job)).append(":\n  stage: .pre\n")
            .append("  image: \"$DOCKER_BUILD_IMAGE\"\n  tags:\n    - ").append(runnerTag).append('\n')
            .append("  allow_failure: true\n  variables:\n    GIT_STRATEGY: empty\n  rules:\n")
            .append("    - if: '$DEPLOYOPS_PINNED_BUILD == \"1\" && $CI_COMMIT_REF_PROTECTED == \"true\" && $")
            .append(SharedDependencyCacheCi.imageKey(job)).append("'\n")
            .append("  script:\n");
        script(yaml, SharedDependencyCacheCi.restoreScript(job));
        yaml.append("  artifacts:\n    access: maintainer\n    expire_in: 1 hour\n    paths:\n      - ")
            .append(quoteScript(SharedDependencyCacheCi.artifactPath(job))).append("\n\n");
    }

    /**
     * 의존성 재사용 캐시(spec 8.1). 키 계산은 job 안에서 {@link DependencyCacheKeyService#prepareScript}가 하고,
     * GitLab cache slot은 도구·job·수동 generation으로 고정한다. 보호 ref만 저장(pull-push), 나머지는 읽기만 한다.
     * 캐시가 없거나 손상되어도 내부 Nexus에서 받아 성공해야 한다.
     */
    private void appendDependencyCache(StringBuilder yaml, BuildToolType tool, String jobName) {
        appendDependencyCacheRules(yaml);
        yaml.append("  cache:\n");
        yaml.append("    key: \"").append(dependencyCache.cacheSlot(tool, jobName)).append("\"\n");
        yaml.append("    paths:\n");
        yaml.append("      - \"").append(dependencyCache.cachePath(tool)).append("\"\n");
        yaml.append("    policy: \"$").append(DependencyCacheKeyService.POLICY_VARIABLE).append("\"\n");
        yaml.append("    when: on_success\n");
        yaml.append("  variables:\n");
        yaml.append("    ").append(DependencyCacheKeyService.POLICY_VARIABLE).append(": \"pull\"\n");
        // 프로젝트 CI/CD 변수로 값을 바꾸면 새 캐시를 강제한다("의존성 캐시 다시 받기").
        yaml.append("    ").append(DependencyCacheKeyService.GENERATION_VARIABLE).append(": \"0\"\n");
    }

    private void appendDependencyCacheRules(StringBuilder yaml) {
        yaml.append("  rules:\n");
        yaml.append("    - if: '$CI_COMMIT_REF_PROTECTED == \"true\"'\n");
        yaml.append("      variables:\n");
        yaml.append("        ").append(DependencyCacheKeyService.POLICY_VARIABLE).append(": \"pull-push\"\n");
        yaml.append("    - when: on_success\n");
        yaml.append("      variables:\n");
        yaml.append("        ").append(DependencyCacheKeyService.POLICY_VARIABLE).append(": \"pull\"\n");
    }

    /**
     * CI always builds the complete frozen component set. Deployment scope is applied by
     * the deployment engine, never by dropping artifacts from the CI release manifest.
     */
    private String generateComponents(Project project, List<DeployComponent> components) {
        List<ComponentBuild> builds = componentBuilds(project, components);
        String runnerTag = GitlabCiContract.runnerTag();
        StringBuilder yaml = new StringBuilder();
        appendHeader(yaml, project.getPipelineType() == null ? PipelineType.DOCKER : project.getPipelineType(), runnerTag);
        yaml.append("# 다중 배포 단위: 각 빌드 결과를 같은 성공 이미지 job의 전체 릴리스 명세로 결속합니다.\n");
        yaml.append("# 실제 배포 범위가 일부 역할이어도 CI는 등록된 이미지 배포 단위를 모두 빌드합니다.\n");
        yaml.append("# STATIC_BUNDLE 이미지는 /dist(실행 설정으로 변경 가능)에 정적 파일을 넣습니다.\n");
        yaml.append("workflow:\n  rules:\n    - if: '$CI_PIPELINE_SOURCE == \"api\"'\n      when: always\n    - when: never\n\n");
        yaml.append("stages:\n  - build\n  - image\n\nvariables:\n");
        yaml.append("  DEPLOY_IMAGE_TAG_PATTERN:\n    value: ").append(quoteScript(GitlabCiContract.imageTagPattern(project)))
            .append("\n    expand: false\n\n");
        for (ComponentBuild build : builds) {
            Project view = Project.builder().buildTool(build.tool()).artifactPath(build.artifact())
                .buildFilePath(build.buildFilePath()).build();
            appendBuildJob(yaml, view, build.command(), runnerTag, build.job());
        }
        yaml.append(GitlabCiContract.IMAGE_JOB_NAME).append(":\n  stage: image\n  image: \"$DOCKER_BUILD_IMAGE\"\n");
        yaml.append("  tags:\n    - ").append(runnerTag).append("\n  needs:\n");
        builds.forEach(build -> yaml.append("    - ").append(build.job()).append("\n"));
        yaml.append("  script:\n");
        script(yaml, "IMAGE_TAG=$(printf '%s' \"$DEPLOY_IMAGE_TAG_PATTERN\""
            + " | sed -e \"s|\\${branch}|${CI_COMMIT_REF_SLUG}|g\""
            + " -e \"s|\\${shortSha}|${CI_COMMIT_SHORT_SHA}|g\""
            + " -e \"s|\\${commitSha}|${CI_COMMIT_SHA}|g\""
            + " -e \"s|\\${pipelineId}|${CI_PIPELINE_ID}|g\")");
        script(yaml, "test \"$IMAGE_TAG\" != latest && printf '%s' \"$IMAGE_TAG\" | grep -Eq '"
            + GitlabCiContract.IMAGE_TAG_REGEX + "' || { echo '릴리스 이미지 태그가 올바르지 않습니다.' >&2; exit 1; }");
        script(yaml, "printf '%s' \"$CI_PIPELINE_ID\" | grep -Eq '^[1-9][0-9]*$' && "
            + "printf '%s' \"$CI_COMMIT_SHA\" | grep -Eq '^[0-9a-fA-F]{40,64}$' || exit 1");
        // umask 는 이 파일에만 적용한다. job 셸 전체에 걸면 이후 만드는 이미지 재료가 0600 이 된다(r17 D11).
        script(yaml, "(umask 077; printf '{\"schemaVersion\":1,\"pipelineId\":%s,\"commitSha\":\"%s\",\"components\":[' "
            + "\"$CI_PIPELINE_ID\" \"$CI_COMMIT_SHA\" > " + GitlabCiContract.RELEASE_ARTIFACT_FILE + ") || exit 1");
        script(yaml, runtimeEnvironmentHeader());
        HashSet<String> registries = new HashSet<>();
        for (int i = 0; i < builds.size(); i++) {
            ComponentBuild build = builds.get(i);
            String registry = build.repository().substring(0, build.repository().indexOf('/'));
            if (registries.add(registry)) {
                script(yaml, "printf '%s' \"$NEXUS_REGISTRY_PASSWORD\" | docker login " + shell(registry)
                    + " --username \"$NEXUS_REGISTRY_USER\" --password-stdin");
            }
            script(yaml, "COMPONENT_REPOSITORY=" + shell(build.repository()) + "; DOCKERFILE_PATH="
                + shell(build.dockerfile()) + "; DOCKER_CONTEXT_PATH=" + shell(build.context()));
            script(yaml, pinnedRuntime(build.job()));
            script(yaml, componentDockerBuild(build));
            script(yaml, runtimeLayerCheck("\"$COMPONENT_REPOSITORY:$IMAGE_TAG\""));
            script(yaml, runtimeEnvironmentEvidence(build.job()));
            script(yaml, "docker push \"$COMPONENT_REPOSITORY:$IMAGE_TAG\"");
            // Select this exact repository, rather than assuming RepoDigests[0] belongs to it.
            script(yaml, "COMPONENT_DIGEST=$(docker inspect --format='{{range .RepoDigests}}{{println .}}{{end}}' "
                + "\"$COMPONENT_REPOSITORY:$IMAGE_TAG\" | while IFS= read -r ref; do "
                + "case \"$ref\" in \"$COMPONENT_REPOSITORY\"@sha256:*) printf '%s\\n' \"${ref#*@}\";; esac; done); "
                + "printf '%s' \"$COMPONENT_DIGEST\" | grep -Eq '^sha256:[0-9a-f]{64}$' && "
                + "test \"${#COMPONENT_DIGEST}\" -eq 71 || { echo '이미지 저장소의 단일 digest를 확인할 수 없습니다.' >&2; exit 1; }");
            String prefix = i == 0 ? "" : ",";
            script(yaml, "printf '" + prefix + "{\"code\":\"%s\",\"repository\":\"%s\",\"tag\":\"%s\",\"digest\":\"%s\"}' "
                + shell(build.code()) + " \"$COMPONENT_REPOSITORY\" \"$IMAGE_TAG\" \"$COMPONENT_DIGEST\" >> "
                + GitlabCiContract.RELEASE_ARTIFACT_FILE);
            if (build.repository().equals(project.getImageRepository().trim())) {
                script(yaml, "printf 'IMAGE_REPOSITORY=%s\\nIMAGE_TAG=%s\\nIMAGE_DIGEST=%s\\nCI_COMMIT_SHA=%s\\nCI_PIPELINE_ID=%s\\n' "
                    + "\"$COMPONENT_REPOSITORY\" \"$IMAGE_TAG\" \"$COMPONENT_DIGEST\" \"$CI_COMMIT_SHA\" \"$CI_PIPELINE_ID\" > "
                    + GitlabCiContract.ARTIFACT_FILE);
            }
        }
        script(yaml, "printf ']}\\n' >> " + GitlabCiContract.RELEASE_ARTIFACT_FILE
            + "; test -s " + GitlabCiContract.ARTIFACT_FILE);
        yaml.append("  artifacts:\n    when: on_success\n    paths:\n      - ").append(GitlabCiContract.ARTIFACT_FILE)
            .append("\n      - ").append(GitlabCiContract.RELEASE_ARTIFACT_FILE)
            .append("\n      - ").append(GitlabCiContract.RUNTIME_ENVIRONMENT_FILE)
            .append("\n    reports:\n      dotenv: ").append(GitlabCiContract.ARTIFACT_FILE)
            .append("\n    expire_in: 7 days\n");
        return yaml.toString();
    }

    private List<ComponentBuild> componentBuilds(Project project, List<DeployComponent> components) {
        List<ComponentBuild> result = new ArrayList<>();
        HashSet<String> codes = new HashSet<>(), repositories = new HashSet<>();
        for (DeployComponent component : components) {
            String code = trimToNull(component.getCode());
            if (code == null || !code.matches("[a-z][a-z0-9_-]{0,63}") || !codes.add(code))
                throw new IllegalArgumentException("다중 CI 배포 단위 코드는 중복 없는 영문 소문자·숫자·밑줄·하이픈이어야 합니다.");
            String repository = valueOrDefault(component.getImageRepository(), project.getImageRepository().trim());
            if (!repository.matches("[a-z0-9][a-z0-9.:-]*(/[a-z0-9][a-z0-9._-]*)+")
                    || !repositories.add(repository))
                throw new IllegalArgumentException("다중 CI 배포 단위마다 서로 다른 올바른 이미지 저장소가 필요합니다.");
            BuildToolType tool = component.getBuildTool() == null ? project.getBuildTool() : component.getBuildTool();
            String command = valueOrDefault(component.getBuildCommand(),
                valueOrDefault(project.getBuildCommand(), defaultBuildCommand(tool)));
            if (command.length() > 500 || command.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("배포 단위 빌드 명령은 제어 문자가 없는 500자 이내 한 줄로 입력하세요.");
            String dockerfile = relativePath(valueOrDefault(component.getDockerfilePath(),
                valueOrDefault(project.getDockerfilePath(), "Dockerfile")), false);
            String context = relativePath(valueOrDefault(component.getDockerContextPath(),
                valueOrDefault(project.getDockerContextPath(), ".")), false);
            String artifact = relativePath(valueOrDefault(component.getArtifactPath(),
                valueOrDefault(project.getArtifactPath(), tool == BuildToolType.MAVEN ? "target/*.jar" : null)), true);
            String root = artifactRoot(artifact);
            for (ComponentBuild previous : result) {
                String previousRoot = artifactRoot(previous.artifact());
                if (root.equals(previousRoot) || root.startsWith(previousRoot + "/") || previousRoot.startsWith(root + "/"))
                    throw new IllegalArgumentException("다중 CI의 산출물 경로가 겹칩니다. 배포 단위별로 별도 디렉터리를 사용하세요.");
            }
            result.add(new ComponentBuild(code, repository, tool, command, artifact, dockerfile, context,
                BuildEnvironmentPinService.nodeBuildFile(project, component)));
        }
        if (!repositories.contains(project.getImageRepository().trim()))
            throw new IllegalArgumentException("프로젝트 대표 이미지 저장소와 일치하는 배포 단위가 하나 필요합니다.");
        return result;
    }

    private String relativePath(String value, boolean glob) {
        if (value == null || value.length() > 500 || value.startsWith("/") || value.startsWith("-")
                || value.contains("\\") || value.contains(":") || (glob && value.contains("$"))
                || value.chars().anyMatch(Character::isISOControl)
                || java.util.Arrays.asList(value.split("/", -1)).contains("..")
                || (!glob && (value.contains("*") || value.contains("?") || value.contains("[")))) {
            throw new IllegalArgumentException("Dockerfile·컨텍스트·산출물은 저장소 안의 상대 경로로 입력하세요. 산출물에만 glob을 사용할 수 있습니다.");
        }
        String normalized = java.util.Arrays.stream(value.split("/"))
            .filter(segment -> !segment.isEmpty() && !segment.equals("."))
            .collect(java.util.stream.Collectors.joining("/"));
        return normalized.isEmpty() ? "." : normalized;
    }

    private String artifactRoot(String path) {
        int end = path.length();
        for (char wildcard : new char[]{'*', '?', '['}) {
            int index = path.indexOf(wildcard);
            if (index >= 0) end = Math.min(end, index);
        }
        String prefix = path.substring(0, end);
        if (end < path.length()) prefix = prefix.substring(0, Math.max(0, prefix.lastIndexOf('/')));
        while (prefix.endsWith("/")) prefix = prefix.substring(0, prefix.length() - 1);
        if (prefix.isBlank() || prefix.equals("."))
            throw new IllegalArgumentException("다중 CI 산출물은 배포 단위별 하위 디렉터리를 지정하세요.");
        return prefix;
    }

    private String componentDockerBuild(ComponentBuild build) {
        String command = "docker build --network=none --pull=false ";
        if (build.tool() == BuildToolType.MAVEN && (build.dockerfile().equals("Dockerfile.release")
                || build.dockerfile().endsWith("/Dockerfile.release"))) {
            return "printf '%s' \"${RUNTIME_BASE_IMAGE:-}\" | grep -Eq '^.+@sha256:[0-9a-f]{64}$' || exit 1; "
                + "set -- \"$DOCKER_CONTEXT_PATH\"/target/*.jar; test \"$#\" -eq 1 && test -f \"$1\" || exit 1; "
                + "JAR_SHA256=$(sha256sum \"$1\" | cut -d ' ' -f 1); " + command
                + "--build-arg RUNTIME_BASE_IMAGE=\"$RUNTIME_BASE_IMAGE\" --build-arg JAR_SHA256=\"$JAR_SHA256\" "
                + "-f \"$DOCKERFILE_PATH\" -t \"$COMPONENT_REPOSITORY:$IMAGE_TAG\" \"$DOCKER_CONTEXT_PATH\"";
        }
        return "set --; if [ -n \"${RUNTIME_BASE_IMAGE:-}\" ]; then "
            + "printf '%s' \"$RUNTIME_BASE_IMAGE\" | grep -Eq '^.+@sha256:[0-9a-f]{64}$' || exit 1; "
            + "set -- --build-arg \"RUNTIME_BASE_IMAGE=$RUNTIME_BASE_IMAGE\"; fi; "
            + command + "\"$@\" -f \"$DOCKERFILE_PATH\" -t \"$COMPONENT_REPOSITORY:$IMAGE_TAG\" \"$DOCKER_CONTEXT_PATH\"";
    }

    private void script(StringBuilder yaml, String command) {
        yaml.append("    - ").append(quoteScript(command)).append("\n");
    }

    private String shell(String value) { return "'" + value.replace("'", "'\"'\"'") + "'"; }

    private record ComponentBuild(String code, String repository, BuildToolType tool, String command,
                                  String artifact, String dockerfile, String context, String buildFilePath) {
        String job() { return "build_app_" + code; }
    }

    private void appendImageJob(StringBuilder yaml, Project project, PipelineType pipelineType, String runnerTag) {
        yaml.append("build_and_push_image:\n");
        if (pipelineType == PipelineType.STATIC) {
            /*
              배포할 때 이미지 안의 정해진 경로에서 정적 파일을 꺼낸다
              (RemoteDeployService, 기본 /dist — 시스템 설정 deploy.static.image-path).
              Dockerfile 이 다른 곳에 두면 배포는 성공했다고 하면서 빈 화면이 나간다.
            */
            yaml.append("  # Dockerfile 에서 정적 파일을 이미지의 /dist 에 두어야 합니다.\n");
            yaml.append("  # 배포할 때 그 경로에서 꺼내 갑니다(시스템 설정 deploy.static.image-path 로 바꿀 수 있음).\n");
        }
        yaml.append("  stage: image\n");
        yaml.append("  image: \"$DOCKER_BUILD_IMAGE\"\n");
        yaml.append("  tags:\n");
        yaml.append("    - ").append(runnerTag).append("\n");
        yaml.append("  needs:\n");
        yaml.append("    - build_app\n");
        yaml.append("  script:\n");
        yaml.append("    - ").append(quoteScript(
            "IMAGE_TAG=$(printf '%s' \"$DEPLOY_IMAGE_TAG_PATTERN\""
                + " | sed -e \"s|\\${branch}|${CI_COMMIT_REF_SLUG}|g\""
                + " -e \"s|\\${shortSha}|${CI_COMMIT_SHORT_SHA}|g\""
                + " -e \"s|\\${commitSha}|${CI_COMMIT_SHA}|g\""
                + " -e \"s|\\${pipelineId}|${CI_PIPELINE_ID}|g\")"
        )).append("\n");
        yaml.append("    - test -n \"$IMAGE_TAG\"\n");
        yaml.append("    - test \"$IMAGE_TAG\" != \"latest\"\n");
        yaml.append("    - ").append(quoteScript(
            "printf '%s' \"$IMAGE_TAG\" | grep -Eq '" + GitlabCiContract.IMAGE_TAG_REGEX
                + "' || { echo 'IMAGE_TAG가 Docker tag 규칙에 맞지 않거나 ${...} 토큰이 남았습니다.' >&2; exit 1; }"
        )).append("\n");
        yaml.append("    - echo \"$NEXUS_REGISTRY_PASSWORD\" | docker login \"${IMAGE_REPOSITORY%%/*}\" --username \"$NEXUS_REGISTRY_USER\" --password-stdin\n");
        script(yaml, pinnedRuntime("build_app"));
        script(yaml, runtimeEnvironmentHeader());
        TomcatRuntimeService.WarRuntimeProfile war = tomcatRuntime.parseProfile(project.getWarRuntimeProfile());
        if (war != null) {
            yaml.append("  # WAR on Tomcat: 저장소 Dockerfile 대신 배포시스템 실행 설정으로 만든 Dockerfile을 씁니다(runtime digest + WAR 1개).\n");
            yaml.append("    - ").append(quoteScript(warImageBuild(project, war))).append("\n");
        } else {
            yaml.append("    - ").append(quoteScript(repositoryDockerfileBuild())).append("\n");
        }
        script(yaml, runtimeLayerCheck("\"$IMAGE_REPOSITORY:$IMAGE_TAG\""));
        script(yaml, runtimeEnvironmentEvidence("build_app"));
        yaml.append("    - docker push \"$IMAGE_REPOSITORY:$IMAGE_TAG\"\n");
        yaml.append("    - IMAGE_DIGEST=$(docker inspect --format='{{index .RepoDigests 0}}' \"$IMAGE_REPOSITORY:$IMAGE_TAG\" | sed 's#^.*@##')\n");
        appendImageJobTail(yaml);
    }

    private String pinnedRuntime(String job) {
        return "if [ \"${DEPLOYOPS_PINNED_BUILD:-}\" = 1 ]; then export RUNTIME_BASE_IMAGE=\"${"
            + BuildEnvironmentPinService.key("RUNTIME_IMAGE", job) + ":-}\"; fi";
    }

    /** 저장소 Dockerfile 빌드. Dockerfile.release 는 runtime digest·실행 JAR 1개·JAR_SHA256 를 강제한다. */
    String repositoryDockerfileBuild() {
        return "if [ \"${DOCKERFILE_PATH##*/}\" = Dockerfile.release ]; then "
            + "printf '%s' \"${RUNTIME_BASE_IMAGE:-}\" | grep -Eq '^.+@sha256:[0-9a-f]{64}$' || { echo 'RUNTIME_BASE_IMAGE에 준비된 내부 런타임 digest를 지정하세요.' >&2; exit 1; }; "
            + "set -- \"$DOCKER_CONTEXT_PATH\"/target/*.jar; test \"$#\" -eq 1 && test -f \"$1\" || { echo 'release 빌드에는 target의 검증된 실행 JAR 한 개가 필요합니다.' >&2; exit 1; }; "
            + "JAR_SHA256=$(sha256sum \"$1\" | cut -d ' ' -f 1); "
            + "docker build --network=none --pull=false --build-arg RUNTIME_BASE_IMAGE=\"$RUNTIME_BASE_IMAGE\" --build-arg JAR_SHA256=\"$JAR_SHA256\" -f \"$DOCKERFILE_PATH\" -t \"$IMAGE_REPOSITORY:$IMAGE_TAG\" \"$DOCKER_CONTEXT_PATH\"; "
            + "else set --; if [ -n \"${RUNTIME_BASE_IMAGE:-}\" ]; then "
            + "printf '%s' \"$RUNTIME_BASE_IMAGE\" | grep -Eq '^.+@sha256:[0-9a-f]{64}$' || exit 1; "
            + "set -- --build-arg \"RUNTIME_BASE_IMAGE=$RUNTIME_BASE_IMAGE\"; fi; "
            + "docker build --network=none --pull=false \"$@\" -f \"$DOCKERFILE_PATH\" -t \"$IMAGE_REPOSITORY:$IMAGE_TAG\" \"$DOCKER_CONTEXT_PATH\"; fi";
    }

    private void appendImageJobTail(StringBuilder yaml) {
        yaml.append("    - printf '%s' \"$IMAGE_DIGEST\" | grep -Eq '^sha256:[0-9a-fA-F]{64}$'\n");
        yaml.append("    - printf 'IMAGE_REPOSITORY=%s\\nIMAGE_TAG=%s\\nIMAGE_DIGEST=%s\\nCI_COMMIT_SHA=%s\\nCI_PIPELINE_ID=%s\\n' \"$IMAGE_REPOSITORY\" \"$IMAGE_TAG\" \"$IMAGE_DIGEST\" \"$CI_COMMIT_SHA\" \"$CI_PIPELINE_ID\" > ")
            .append(GitlabCiContract.ARTIFACT_FILE).append("\n");
        yaml.append("  artifacts:\n");
        yaml.append("    paths:\n");
        yaml.append("      - ").append(GitlabCiContract.ARTIFACT_FILE).append("\n");
        yaml.append("      - ").append(GitlabCiContract.RUNTIME_ENVIRONMENT_FILE).append("\n");
        yaml.append("    reports:\n");
        yaml.append("      dotenv: ").append(GitlabCiContract.ARTIFACT_FILE).append("\n");
        yaml.append("    expire_in: 7 days\n");
    }

    /**
     * WAR on Tomcat 앱 이미지(spec 7.3). 빈 임시 context 에 WAR 한 개와 생성 Dockerfile 만 두고
     * {@code FROM <runtime>@sha256} 위에 복사한다. 저장소의 다른 파일·Dockerfile 은 이미지에 들어가지 않는다.
     */
    private String warImageBuild(Project project, TomcatRuntimeService.WarRuntimeProfile war) {
        // Maven(target/*.war)·Gradle(build/libs/*.war)·모듈 경로가 모두 달라 기본값을 짐작하지 않는다.
        if (trimToNull(project.getArtifactPath()) == null)
            throw new IllegalArgumentException("WAR 실행 설정을 쓰려면 프로젝트의 산출물 경로(.war)를 직접 입력하세요.");
        String artifact = relativePath(project.getArtifactPath().trim(), true);
        if (!artifact.matches("[A-Za-z0-9_./*?-]+") || !artifact.endsWith(".war"))
            throw new IllegalArgumentException("WAR 실행 설정을 쓰려면 산출물 경로를 공백 없는 .war 경로(glob 가능)로 입력하세요.");
        StringBuilder printf = new StringBuilder("printf '%s\\n'");
        for (String line : tomcatRuntime.appDockerfile(war).split("\n")) printf.append(' ').append(shell(line));
        return "printf '%s' \"${RUNTIME_BASE_IMAGE:-}\" | grep -Eq '^.+@sha256:[0-9a-f]{64}$' || "
            + "{ echo 'RUNTIME_BASE_IMAGE에 준비된 Tomcat runtime 이미지(@sha256)를 지정하세요.' >&2; exit 1; }; "
            + "set -- " + artifact + "; test \"$#\" -eq 1 && test -f \"$1\" || "
            + "{ echo 'WAR 산출물은 정확히 하나여야 합니다. 프로젝트의 산출물 경로를 확인하세요.' >&2; exit 1; }; "
            // set -e 는 && 목록 중간의 실패로 job 을 멈추지 않는다. 묶음 전체 실패를 명시적으로 종료한다.
            + "{ WAR_BUILD_DIR=$(mktemp -d) && cp \"$1\" \"$WAR_BUILD_DIR/app.war\" && "
            + "WAR_SHA256=$(sha256sum \"$WAR_BUILD_DIR/app.war\" | cut -d ' ' -f 1) && "
            + "printf '%s' \"$WAR_SHA256\" | grep -Eq '^[0-9a-f]{64}$' && "
            + printf + " > \"$WAR_BUILD_DIR/Dockerfile.deploy-war\" && "
            + "docker build --network=none --pull=false --build-arg RUNTIME_BASE_IMAGE=\"$RUNTIME_BASE_IMAGE\" "
            + "--build-arg WAR_SHA256=\"$WAR_SHA256\" -f \"$WAR_BUILD_DIR/Dockerfile.deploy-war\" "
            + "-t \"$IMAGE_REPOSITORY:$IMAGE_TAG\" \"$WAR_BUILD_DIR\"; } || "
            + "{ echo 'WAR 앱 이미지 생성에 실패했습니다. 위 오류를 확인하세요.' >&2; exit 1; }";
    }

    /*
      막을 것만 막는다. 여기서 던지는 문장은 화면에 그대로 뜨므로
      "무엇이 없다" 가 아니라 <b>어디 가서 무엇을 채우면 되는지</b>까지 적는다.
      파이프라인 타입은 더 이상 막지 않는다 — 세 타입 모두 같은 모양으로 만들 수 있다.
    */
    private void validate(Project project) {
        if (project == null || project.getId() == null) {
            throw new IllegalArgumentException("프로젝트 정보를 읽을 수 없습니다.");
        }
        if (project.getGitlabProjectId() == null) {
            throw new IllegalArgumentException(
                "GitLab 저장소가 연결되어 있지 않아 예시를 만들 수 없습니다. "
                    + "프로젝트 상세 > GitLab 설정에서 저장소를 먼저 연결해 주세요.");
        }
        if (trimToNull(project.getImageRepository()) == null) {
            throw new IllegalArgumentException(
                "이미지 저장소가 비어 있어 예시를 만들 수 없습니다. "
                    + "프로젝트 상세 > CI/CD 설정에서 이미지 저장소를 먼저 지정해 주세요.");
        }
    }

    /**
     * 빌드 명령을 정해 두지 않았을 때 쓰는 기본값.
     *
     * <p>빌드 도구를 고르지 않았으면 <b>일부러 실패하는 명령</b>을 넣는다. 예전에는 {@code echo} 였는데,
     * 그러면 빌드 단계가 초록색으로 통과하고 이미지 단계에서 "담을 게 없다" 로 죽는다.
     * 원인에서 먼 자리에서 터지는 셈이라, 채워야 할 칸을 그 자리에서 말해 주는 편이 낫다.
     */
    private String defaultBuildCommand(BuildToolType buildTool) {
        if (buildTool == null || buildTool == BuildToolType.NONE) {
            return unsetBuildCommand();
        }
        return switch (buildTool) {
            case MAVEN -> "mvn -B -ntp --settings \"$MAVEN_SETTINGS_FILE\" clean verify";
            case GRADLE -> "gradle --no-daemon clean build";
            case NPM -> "npm ci && npm run build";
            case C -> "gcc -O2 -Wall -Wextra -o app main.c";
            case STATIC, NONE -> unsetBuildCommand();
        };
    }

    private String unsetBuildCommand() {
        return "echo '빌드 명령이 정해져 있지 않습니다. "
            + "프로젝트 상세 > CI/CD 설정의 빌드 명령을 채우고 이 줄을 바꿔 주세요.'; exit 1";
    }

    private String quoteScript(String command) {
        return "\"" + escapeYaml(command) + "\"";
    }

    private String escapeYaml(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private String valueOrDefault(String value, String defaultValue) {
        String normalized = trimToNull(value);
        return normalized != null ? normalized : defaultValue;
    }

    private String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
