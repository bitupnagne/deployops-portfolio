package com.portfolio.deployops.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.portfolio.deployops.config.*;
import com.portfolio.deployops.controller.GlobalExceptionHandler;
import com.portfolio.deployops.controller.NexusDependencyCatalogApiController;
import com.portfolio.deployops.controller.NexusDependencyDeleteApiController;
import com.portfolio.deployops.domain.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.junit.jupiter.SpringExtension;
import org.springframework.test.context.web.WebAppConfiguration;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

/** 실제 필터 체인·CSRF·경로. 일괄 삭제 경로가 없음을 확인한다. 권한·CAS 는 NexusDependencyDeleteServiceTest(H2) 에서 검증. */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = NexusDependencyDeleteHttpSecurityTest.App.class)
class NexusDependencyDeleteHttpSecurityTest {
    static final String ROOT = "/api/v1/nexus/deploy-projects/1/dependencies";
    static final String ID = "11111111-1111-1111-1111-111111111111";
    @Autowired WebApplicationContext context;
    @Autowired NexusDependencyDeleteService deletes;
    @Autowired NexusDependencyCatalogService catalog;
    @Autowired UserService users;
    MockMvc mvc;

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, NexusDependencyDeleteApiController.class, NexusDependencyCatalogApiController.class, GlobalExceptionHandler.class})
    static class App {
        @Bean UserDetailsServiceImpl userDetailsService() { return mock(UserDetailsServiceImpl.class); }
        @Bean LoginAttemptService loginAttemptService() { return mock(LoginAttemptService.class); }
        @Bean SystemSettingService settings() { return mock(SystemSettingService.class); }
        @Bean UserService users() { return mock(UserService.class); }
        @Bean NexusDependencyDeleteService deletes() { return mock(NexusDependencyDeleteService.class); }
        @Bean NexusDependencyCatalogService catalog() { return mock(NexusDependencyCatalogService.class); }
    }

    @BeforeEach void setup() {
        reset(deletes, catalog, users);
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    SecurityUserDetails actor(UserRole role, long id) {
        var user = new User();
        user.setId(id); user.setLoginId("qa-" + id); user.setName("QA"); user.setRole(role); user.setActive(true);
        user.setPassword("TEST_HASH_ONLY");
        when(users.findById(id)).thenReturn(user);
        return new SecurityUserDetails(user);
    }

    @Test void anonymousCannotBrowseOrDelete() throws Exception {
        mvc.perform(get(ROOT + "/components")).andExpect(status().is3xxRedirection());
        mvc.perform(post(ROOT + "/delete-requests").with(csrf()).contentType("application/json").content("{}")).andExpect(status().is3xxRedirection());
        verifyNoInteractions(deletes, catalog);
    }

    @Test void missingCsrfBlocksApproval() throws Exception {
        mvc.perform(post(ROOT + "/delete-requests/" + ID + "/approve").with(user(actor(UserRole.APPROVER, 20)))
            .contentType("application/json").content("{\"expectedFingerprint\":\"" + "a".repeat(64) + "\",\"acknowledgeUnknownUsage\":true}"))
            .andExpect(status().isForbidden());
        verifyNoInteractions(deletes);
    }

    @Test void approvalForwardsFingerprintAndAcknowledgementAndMapsSelfApprovalTo409() throws Exception {
        when(deletes.approve(eq(1L), eq(ID), anyString(), anyBoolean(), any()))
            .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "요청자 본인은 삭제를 승인할 수 없습니다."));
        mvc.perform(post(ROOT + "/delete-requests/" + ID + "/approve").with(user(actor(UserRole.APPROVER, 10))).with(csrf())
            .contentType("application/json").content("{\"expectedFingerprint\":\"" + "b".repeat(64) + "\",\"acknowledgeUnknownUsage\":true}"))
            .andExpect(status().isConflict());
        verify(deletes).approve(eq(1L), eq(ID), eq("b".repeat(64)), eq(true), any());
    }

    @Test void thereIsNoBulkOrSearchWideDeleteEndpoint() throws Exception {
        var operator = actor(UserRole.SUPER_ADMIN, 1);
        mvc.perform(delete(ROOT + "/components").with(user(operator)).with(csrf())).andExpect(status().is4xxClientError());
        mvc.perform(delete(ROOT + "/components/abc").with(user(operator)).with(csrf())).andExpect(status().is4xxClientError());
        mvc.perform(post(ROOT + "/delete-requests/bulk").with(user(operator)).with(csrf())).andExpect(status().is4xxClientError());
        verifyNoInteractions(deletes);
    }

    @Test void catalogPassesCursorAndLimitThroughUnchanged() throws Exception {
        mvc.perform(get(ROOT + "/components").param("repository", "dep-hosted").param("q", "com.acme:lib")
            .param("cursor", "abc").param("limit", "100").with(user(actor(UserRole.DEVELOPER, 30)))).andExpect(status().isOk());
        verify(catalog).list(eq(1L), eq(new NexusDependencyCatalogService.CatalogQuery("dep-hosted", "com.acme:lib", "abc", 100)), any());
    }
}
