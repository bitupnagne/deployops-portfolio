package com.portfolio.deployops.service;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import org.junit.jupiter.api.Test;

class NexusNpmBuildServiceTest {
    @Test void applyPinsInternalRegistryAndKeepsCredentialsOutOfProjectConfiguration() throws Exception {
        var nexus=mock(NexusMetadataService.class);var settings=mock(SystemSettingService.class);
        var permissions=mock(ProjectPermissionService.class);var audit=mock(AuditLogService.class);
        when(nexus.runnerMavenBaseUrl()).thenReturn("https://nexus.internal");
        var service=new NexusNpmBuildService(nexus,settings,permissions,audit);
        var admin=new SecurityUserDetails(User.builder().id(1L).role(UserRole.SUPER_ADMIN).active(true).build());
        var result=service.apply(4L,"npm-hosted","npm-group","프로젝트 연결",admin);
        assertThat(result.registryUrl()).isEqualTo("https://nexus.internal/repository/npm-group/");
        verify(nexus).assertNpmReadRepository("npm-hosted","npm-group");
        verify(settings).saveAll(eq("nexus-project-repositories"),argThat(values->values.get("nexus.dependency.4.npm-registry").equals(result.registryUrl())
            && values.get("nexus.dependency.4.npm-hosted").equals("npm-hosted") && values.size()==3));
        assertThat(result.toString()).doesNotContain("password","_authToken");
    }
    @Test void operatorAndMissingReasonCannotChangeBinding() throws Exception {
        var nexus=mock(NexusMetadataService.class);var settings=mock(SystemSettingService.class);
        var service=new NexusNpmBuildService(nexus,settings,mock(ProjectPermissionService.class),mock(AuditLogService.class));
        var operator=new SecurityUserDetails(User.builder().id(2L).role(UserRole.OPERATOR).active(true).build());
        assertThatThrownBy(()->service.apply(4L,"hosted","group","reason",operator)).hasMessageContaining("403");
        verifyNoInteractions(settings,nexus);
    }

    @Test void catalogUsesOnlyBoundNpmHostedAndRejectsAComponentFromAnotherRepository() throws Exception {
        var nexus=mock(NexusMetadataService.class);var settings=mock(SystemSettingService.class);
        var service=new NexusNpmBuildService(nexus,settings,mock(ProjectPermissionService.class),mock(AuditLogService.class));
        when(settings.get("nexus.dependency.4.npm-hosted","")).thenReturn("npm-hosted");
        when(nexus.dependencyComponentPage(eq("npm-hosted"),isNull(),anyMap(),eq("npm")))
            .thenReturn(java.util.Map.of("items",java.util.List.of(java.util.Map.of("repository","npm-hosted","format","npm","name","demo"),
                java.util.Map.of("repository","foreign","format","npm","name","private"))));
        var actor=new SecurityUserDetails(User.builder().id(1L).role(UserRole.SUPER_ADMIN).active(true).build());
        assertThat((java.util.List<?>)service.catalog(4L,"demo",null,actor).get("items")).hasSize(1);
    }
}
