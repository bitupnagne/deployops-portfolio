package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.ProjectPermissionType;
import com.portfolio.deployops.dto.GitlabCiVariableForm;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * Gradle 프로젝트가 Maven과 같은 프로젝트 전용 Nexus group을 쓰도록 GitLab File 변수 GRADLE_INIT_SCRIPT_FILE을 관리한다.
 * Maven·Gradle 라이브러리는 같은 Maven 형식 저장소를 공유하므로 group 계산·검증은 {@link NexusMavenBuildService}를 그대로 쓴다.
 */
@Service
@RequiredArgsConstructor
public class NexusGradleBuildService {
    static final String VARIABLE = "GRADLE_INIT_SCRIPT_FILE";
    private static final String TEMPLATE_RESOURCE = "/ci/gradle/deploy-nexus.init.gradle";
    private static final String URL_TOKEN = "@DEPLOY_NEXUS_GROUP_URL@";

    private final NexusMavenBuildService maven;
    private final NexusMetadataService nexus;
    private final GitlabCiVariableService variables;
    private final ProjectPermissionService permissions;
    private final SystemSettingService settings;

    public record Plan(String uploadRepository, String commonRepository, String groupName,
                       String repositoryUrl, String initScript, String warning) {}
    public record Verification(boolean initScriptMatch, boolean credentialsConfigured, String message) {}

    public Plan preview(Long projectId, String common, SecurityUserDetails actor) throws Exception {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.CI_VARIABLE_MANAGE);
        var base = maven.preview(projectId, common, actor);
        String warning = "생성한 CI는 이 스크립트를 $GRADLE_USER_HOME/init.d에 복사해 모든 Gradle 명령(gradle, ./gradlew)에 적용합니다. "
            + "build.gradle·settings.gradle의 다른 저장소는 빌드 중에만 내부 Nexus로 대체되며 소스는 바뀌지 않습니다. "
            + "Gradle 배포본 자체(wrapper zip)는 라이브러리가 아니므로 빌드 이미지에 준비하세요. "
            + "이 작업은 기존 GRADLE_INIT_SCRIPT_FILE 전체를 교체합니다.";
        String connected = settings.get(commonKey(projectId), "");
        if (connected != null && !connected.isBlank() && !connected.equals(common))
            warning += " 주의: 이 프로젝트의 Maven 연결은 기존 저장소 '" + connected + "'를 사용 중입니다. Maven·Gradle은 같은 전용 group을 공유하므로 "
                + "적용하면 Maven 연결 기준도 '" + common + "'로 바뀌고 Maven 설정을 다시 적용해야 합니다.";
        return new Plan(base.uploadRepository(), base.commonRepository(), base.groupName(),
            base.mirrorUrl(), initScript(base.mirrorUrl()), warning);
    }

    public Verification apply(Long projectId, String common, String expectedUpload, String reason,
                              SecurityUserDetails actor, String ip) throws Exception {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.CI_VARIABLE_MANAGE);
        if (reason == null || reason.isBlank() || reason.length() > 200)
            throw new IllegalArgumentException("변경 사유는 1~200자로 입력하세요.");
        Plan plan = preview(projectId, common, actor);
        if (!plan.uploadRepository().equals(expectedUpload))
            throw new IllegalArgumentException("반입 저장소 연결이 변경됐습니다. 미리보기를 다시 확인하세요.");
        nexus.ensureProjectMavenGroup(plan.groupName(), plan.uploadRepository(), common);
        variables.put(projectId, VARIABLE, new GitlabCiVariableForm(plan.initScript(), reason), actor, ip);
        settings.saveAll("nexus-project-repositories", Map.of(commonKey(projectId), common));
        return verify(projectId, common, actor);
    }

    public Verification verify(Long projectId, String common, SecurityUserDetails actor) throws Exception {
        Plan plan = preview(projectId, common, actor);
        List<String> members = plan.uploadRepository().equals(common) ? List.of(common) : List.of(plan.uploadRepository(), common);
        nexus.assertProjectMavenGroup(plan.groupName(), members);
        boolean matches = variables.matchesFileVariable(projectId, VARIABLE, plan.initScript(), actor);
        var view = variables.list(projectId, actor);
        boolean credentials = List.of("NEXUS_MAVEN_USER", "NEXUS_MAVEN_PASSWORD").stream().allMatch(key ->
            view.variables().stream().anyMatch(value -> key.equals(value.key()) && value.configured()
                && value.protectedVariable() && "env_var".equals(value.variableType())));
        return new Verification(matches, credentials, matches && credentials
            ? "프로젝트 group과 GRADLE_INIT_SCRIPT_FILE·인증 변수 구성을 확인했습니다. 실제 의존성 해결은 승인된 CI 파이프라인 실행으로 확인하세요."
            : "Gradle 빌드 연결이 준비되지 않았습니다. GRADLE_INIT_SCRIPT_FILE 일치 여부와 NEXUS_MAVEN_USER / NEXUS_MAVEN_PASSWORD 등록을 확인하세요.");
    }

    private static String commonKey(Long projectId) { return "nexus.dependency." + projectId + ".maven-common"; }

    /** 저장소 URL만 치환한다. Groovy 문자열을 깨뜨릴 수 있는 값은 거부한다. */
    static String initScript(String repositoryUrl) {
        if (repositoryUrl == null || repositoryUrl.length() > 500
            || repositoryUrl.chars().anyMatch(c -> c == '\'' || c == '"' || c == '\\' || c == '$' || c < 0x21 || c > 0x7e))
            throw new IllegalArgumentException("Gradle 연결에 사용할 Nexus 주소가 올바르지 않습니다.");
        URI uri = URI.create(repositoryUrl);
        if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null || uri.getUserInfo() != null)
            throw new IllegalArgumentException("Gradle 연결에 사용할 Nexus 주소는 인증정보 없는 http(s) 주소여야 합니다.");
        return template().replace(URL_TOKEN, repositoryUrl);
    }

    private static String template() {
        try (InputStream in = NexusGradleBuildService.class.getResourceAsStream(TEMPLATE_RESOURCE)) {
            if (in == null) throw new IllegalStateException("Gradle 연결 스크립트 원본이 배포본에 없습니다.");
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }
}
