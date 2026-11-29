package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.ProjectPermissionType;
import com.portfolio.deployops.dto.GitlabCiVariableForm;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class NexusGradleBuildServiceTest {
    private final NexusDependencyUploadService uploads = mock(NexusDependencyUploadService.class);
    private final NexusMetadataService nexus = mock(NexusMetadataService.class);
    private final GitlabCiVariableService variables = mock(GitlabCiVariableService.class);
    private final ProjectPermissionService permissions = mock(ProjectPermissionService.class);
    private final SystemSettingService settings = mock(SystemSettingService.class);
    private final SecurityUserDetails actor = mock(SecurityUserDetails.class);
    private final NexusMavenBuildService maven = new NexusMavenBuildService(uploads, nexus, variables, permissions, settings);
    private final NexusGradleBuildService service = new NexusGradleBuildService(maven, nexus, variables, permissions, settings);

    @BeforeEach void setup() throws Exception {
        when(uploads.binding(7L)).thenReturn(new NexusDependencyUploadService.Binding("project-hosted", "maven2", "com/acme"));
        when(nexus.listRepositories("maven2")).thenReturn(List.of(
            Map.of("name", "maven-public", "type", "group"), Map.of("name", "external-proxy", "type", "proxy")));
        when(nexus.runnerMavenBaseUrl()).thenReturn("http://192.0.2.240:8081");
        when(variables.list(7L, actor)).thenReturn(new GitlabCiVariableService.View(true, List.of(
            new GitlabCiVariableService.Metadata("NEXUS_MAVEN_USER", true, false, true, "env_var", "*"),
            new GitlabCiVariableService.Metadata("NEXUS_MAVEN_PASSWORD", true, true, true, "env_var", "*"))));
    }

    @Test void previewUsesSameProjectGroupAsMavenAndReplacesEveryRepositoryKind() throws Exception {
        var mavenPlan = maven.preview(7L, "maven-public", actor);
        var plan = service.preview(7L, "maven-public", actor);
        assertThat(plan.groupName()).isEqualTo(mavenPlan.groupName());
        assertThat(plan.repositoryUrl()).isEqualTo(mavenPlan.mirrorUrl());
        assertThat(plan.initScript())
            .contains("'" + plan.repositoryUrl() + "'")
            .contains("settingsEvaluated", "pluginManagement.repositories", "buildscript.repositories", "allprojects")
            .contains("System.getenv('NEXUS_MAVEN_USER')", "System.getenv('NEXUS_MAVEN_PASSWORD')")
            .doesNotContain("@DEPLOY_NEXUS_GROUP_URL@");
        verify(permissions, atLeastOnce()).assertPermission(actor, 7L, ProjectPermissionType.CI_VARIABLE_MANAGE);
        verify(nexus, never()).ensureProjectMavenGroup(anyString(), anyString(), anyString());
        verify(variables, never()).put(anyLong(), anyString(), any(), any(), anyString());
    }

    @Test void initScriptNeverContainsCredentialValues() throws Exception {
        String script = service.preview(7L, "maven-public", actor).initScript();
        assertThat(script).doesNotContainPattern("password\\s*=\\s*['\"]").doesNotContain("admin");
        assertThat(script).contains("DEPLOY_WAR_INCLUDE_PROVIDED");
    }

    @Test void applyCreatesGroupWritesGradleFileVariableOnlyAndVerifiesActualValue() throws Exception {
        when(variables.matchesFileVariable(eq(7L), eq("GRADLE_INIT_SCRIPT_FILE"), anyString(), eq(actor))).thenReturn(true);
        var result = service.apply(7L, "maven-public", "project-hosted", "Gradle Nexus 연결", actor, "192.0.2.10");
        assertThat(result.initScriptMatch()).isTrue();
        assertThat(result.credentialsConfigured()).isTrue();
        var order = inOrder(nexus, variables);
        order.verify(nexus).ensureProjectMavenGroup(startsWith("deploy-p7-"), eq("project-hosted"), eq("maven-public"));
        var form = ArgumentCaptor.forClass(GitlabCiVariableForm.class);
        order.verify(variables).put(eq(7L), eq("GRADLE_INIT_SCRIPT_FILE"), form.capture(), eq(actor), eq("192.0.2.10"));
        order.verify(nexus).assertProjectMavenGroup(startsWith("deploy-p7-"), eq(List.of("project-hosted", "maven-public")));
        order.verify(variables).matchesFileVariable(7L, "GRADLE_INIT_SCRIPT_FILE", form.getValue().value(), actor);
        verify(variables, never()).put(anyLong(), eq("MAVEN_SETTINGS_FILE"), any(), any(), anyString());
        assertThat(form.getValue().reason()).isEqualTo("Gradle Nexus 연결");
    }

    @Test void stalePreviewAndBadReasonAreRejectedBeforeAnyMutation() throws Exception {
        assertThatThrownBy(() -> service.apply(7L, "maven-public", "old-hosted", "change", actor, "ip"))
            .hasMessageContaining("변경됐습니다");
        assertThatThrownBy(() -> service.apply(7L, "maven-public", "project-hosted", " ", actor, "ip"))
            .hasMessageContaining("사유");
        verify(variables, never()).put(anyLong(), anyString(), any(), any(), anyString());
        verify(nexus, never()).ensureProjectMavenGroup(anyString(), anyString(), anyString());
    }

    @Test void mismatchOrMissingCredentialsIsNeverReportedReady() throws Exception {
        when(variables.matchesFileVariable(eq(7L), eq("GRADLE_INIT_SCRIPT_FILE"), anyString(), eq(actor))).thenReturn(false);
        assertThat(service.verify(7L, "maven-public", actor).message()).contains("준비되지 않았습니다");
        when(variables.matchesFileVariable(eq(7L), eq("GRADLE_INIT_SCRIPT_FILE"), anyString(), eq(actor))).thenReturn(true);
        when(variables.list(7L, actor)).thenReturn(new GitlabCiVariableService.View(true, List.of()));
        var result = service.verify(7L, "maven-public", actor);
        assertThat(result.credentialsConfigured()).isFalse();
        assertThat(result.message()).contains("준비되지 않았습니다");
    }

    @Test void unsafeRepositoryUrlCannotBeEmbeddedIntoScript() {
        assertThatThrownBy(() -> NexusGradleBuildService.initScript("http://x/'; println 'pwn"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NexusGradleBuildService.initScript("http://x/\nrepo"))
            .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> NexusGradleBuildService.initScript("file:/tmp/repo/"))
            .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void initScriptCoversSettingsPluginsResolutionManagementAndMatchesByUrlNotName() throws Exception {
        String script = service.preview(7L, "maven-public", actor).initScript();
        assertThat(script).contains("beforeSettings", "dependencyResolutionManagement", "repositoriesMode",
            "repo.url == deployNexusUri", "runtimeOnly", "implementation", "'org.apache.tomcat'");
        assertThat(script).doesNotContain("repo.name != 'deployNexus'");
    }

    @Test void previewWarnsWhenGradleWouldRepointExistingMavenConnection() throws Exception {
        when(settings.get("nexus.dependency.7.maven-common", "")).thenReturn("other-group");
        assertThat(service.preview(7L, "maven-public", actor).warning()).contains("other-group", "Maven 설정을 다시 적용");
        when(settings.get("nexus.dependency.7.maven-common", "")).thenReturn("maven-public");
        assertThat(service.preview(7L, "maven-public", actor).warning()).doesNotContain("주의");
    }
}
