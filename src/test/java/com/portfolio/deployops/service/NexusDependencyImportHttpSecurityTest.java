package com.portfolio.deployops.service;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.portfolio.deployops.config.*;
import com.portfolio.deployops.controller.GlobalExceptionHandler;
import com.portfolio.deployops.controller.NexusDependencyImportApiController;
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

/** 실제 SecurityConfig 필터 체인·CSRF·컨트롤러 경로. 권한·CAS 판단은 서비스 시험(H2)에서 검증한다. */
@ExtendWith(SpringExtension.class)
@WebAppConfiguration
@ContextConfiguration(classes = NexusDependencyImportHttpSecurityTest.App.class)
class NexusDependencyImportHttpSecurityTest {
    static final String ROOT = "/api/v1/nexus/deploy-projects/1/dependencies/imports";
    static final String BATCH = "11111111-1111-1111-1111-111111111111";
    @Autowired WebApplicationContext context;
    @Autowired NexusDependencyImportService imports;
    @Autowired NexusDependencyImportReconciler reconciler;
    @Autowired UserService users;
    MockMvc mvc;

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfig.class, NexusDependencyImportApiController.class, GlobalExceptionHandler.class})
    static class App {
        @Bean UserDetailsServiceImpl userDetailsService() { return mock(UserDetailsServiceImpl.class); }
        @Bean LoginAttemptService loginAttemptService() { return mock(LoginAttemptService.class); }
        @Bean SystemSettingService settings() { return mock(SystemSettingService.class); }
        @Bean UserService users() { return mock(UserService.class); }
        @Bean NexusDependencyImportService imports() { return mock(NexusDependencyImportService.class); }
        @Bean NexusDependencyImportReconciler reconciler() { return mock(NexusDependencyImportReconciler.class); }
    }

    @BeforeEach void setup() {
        reset(imports, reconciler, users);
        mvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    SecurityUserDetails actor(UserRole role, long id) {
        var user = new User();
        user.setId(id); user.setLoginId("qa-" + id); user.setName("QA"); user.setRole(role); user.setActive(true);
        user.setPassword("TEST_HASH_ONLY");
        when(users.findById(id)).thenReturn(user);
        return new SecurityUserDetails(user);
    }

    @Test void anonymousCannotReadOrCreate() throws Exception {
        mvc.perform(get(ROOT)).andExpect(status().is3xxRedirection());
        mvc.perform(post(ROOT).with(csrf()).contentType("application/json").content("{}")).andExpect(status().is3xxRedirection());
        verifyNoInteractions(imports);
    }

    @Test void missingCsrfBlocksApprovalBeforeTheService() throws Exception {
        mvc.perform(post(ROOT + "/" + BATCH + "/approve").with(user(actor(UserRole.APPROVER, 20)))
            .contentType("application/json").content("{\"expectedPreflightHash\":\"" + "a".repeat(64) + "\"}"))
            .andExpect(status().isForbidden());
        verifyNoInteractions(imports);
    }

    @Test void selfApprovalConflictAndPermissionRefusalReachTheClientAsJson() throws Exception {
        when(imports.approve(eq(1L), eq(BATCH), anyString(), any()))
            .thenThrow(new ResponseStatusException(HttpStatus.CONFLICT, "요청자 본인은 승인할 수 없습니다."));
        mvc.perform(post(ROOT + "/" + BATCH + "/approve").with(user(actor(UserRole.APPROVER, 10))).with(csrf())
            .contentType("application/json").content("{\"expectedPreflightHash\":\"" + "a".repeat(64) + "\"}"))
            .andExpect(status().isConflict()).andExpect(jsonPath("$.success").value(false));
        when(imports.create(eq(1L), anyString(), any()))
            .thenThrow(new ResponseStatusException(HttpStatus.FORBIDDEN, "운영자 역할과 프로젝트 CI 관리 권한이 필요합니다."));
        mvc.perform(post(ROOT).with(user(actor(UserRole.DEVELOPER, 30))).with(csrf())
            .contentType("application/json").content("{\"schemaVersion\":1}"))
            .andExpect(status().isForbidden());
    }

    @Test void manifestBodyIsPassedVerbatimForServerSideHashing() throws Exception {
        String manifest = "{\"schemaVersion\":1,\"format\":\"maven2\"}";
        mvc.perform(post(ROOT).with(user(actor(UserRole.OPERATOR, 10))).with(csrf()).contentType("application/json").content(manifest))
            .andExpect(status().isOk());
        verify(imports).create(eq(1L), eq(manifest), any());
    }

    @Test void reconcileRequiresRequestOrApprovePermissionAndProjectScope() throws Exception {
        mvc.perform(post(ROOT + "/" + BATCH + "/reconcile").with(user(actor(UserRole.DEVELOPER, 30))).with(csrf()))
            .andExpect(status().isForbidden());
        verifyNoInteractions(reconciler);
        when(imports.canRequest(any(), eq(1L))).thenReturn(true);
        when(imports.get(eq(1L), eq(BATCH), any())).thenThrow(new ResponseStatusException(HttpStatus.NOT_FOUND, "반입 batch 를 찾을 수 없습니다."));
        mvc.perform(post(ROOT + "/" + BATCH + "/reconcile").with(user(actor(UserRole.OPERATOR, 10))).with(csrf()))
            .andExpect(status().isNotFound());
        verifyNoInteractions(reconciler);
    }
}
