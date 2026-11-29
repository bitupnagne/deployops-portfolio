package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.*;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * 빌드 환경 옵션·프로젝트별 준비 계획/요청/상태(spec 7.4). 권한·CAS 는 서비스가 판단한다(URL 은 인증만 요구).
 * 응답에는 비밀값이 없고 임의 URL·shell 인수를 받지 않는다.
 */
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class ToolchainApiController {
    private final ToolchainCatalogService catalog;
    private final ToolchainProvisioningService provisioning;
    private final ToolchainReconciliationService reconciliation;
    private final ToolchainFactoryTemplateService factory;

    @GetMapping("/toolchains/options")
    public ApiResponse<?> options(@AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(catalog.options(user));
    }

    @GetMapping("/toolchains/factory-config")
    public ApiResponse<?> factoryConfig(@AuthenticationPrincipal SecurityUserDetails user) {
        if (!ToolchainCatalogService.canSeeLocations(user))
            throw new org.springframework.web.server.ResponseStatusException(HttpStatus.FORBIDDEN, "factory 설정은 운영자·승인자·최고 관리자만 볼 수 있습니다.");
        return ApiResponse.ok(Map.of("config", factory.config(), "canEdit", "SUPER_ADMIN".equals(user.getRole())));
    }

    @PutMapping("/toolchains/factory-config")
    public ApiResponse<?> updateFactoryConfig(@RequestBody Map<String, String> body, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(factory.updateConfig(body, user));
    }

    @PostMapping("/deploy-projects/{projectId}/toolchain-plans")
    public ApiResponse<?> plan(@PathVariable Long projectId, @RequestBody ToolchainCatalogService.Selection selection,
                               @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(catalog.preview(projectId, selection, user));
    }

    @PostMapping("/deploy-projects/{projectId}/toolchain-requests")
    public ResponseEntity<ApiResponse<?>> request(@PathVariable Long projectId, @RequestBody ToolchainProvisioningService.RequestForm form,
                                                  @AuthenticationPrincipal SecurityUserDetails user) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(provisioning.request(projectId, form, user)));
    }

    @GetMapping("/deploy-projects/{projectId}/toolchain-requests")
    public ApiResponse<?> list(@PathVariable Long projectId, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(Map.of("requests", provisioning.list(projectId, user), "bindings", provisioning.bindings(projectId, user),
            "canRequest", provisioning.canRequest(user, projectId), "canCancel", user != null && "SUPER_ADMIN".equals(user.getRole())));
    }

    @GetMapping("/toolchain-requests/{requestId}")
    public ApiResponse<?> get(@PathVariable String requestId, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(provisioning.get(requestId, user));
    }

    public record CancelBody(String reason) {}

    /** 최고 관리자 취소(사유·감사 필수). 진행 중 GitLab pipeline 은 GitLab 에서 따로 확인·취소한다. */
    @PostMapping("/toolchain-attempts/{attemptId}/cancel")
    public ApiResponse<?> cancel(@PathVariable String attemptId, @RequestBody CancelBody body,
                                 @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(provisioning.cancel(attemptId, body == null ? null : body.reason(), user));
    }

    @PostMapping("/toolchain-requests/{requestId}/reconcile")
    public ResponseEntity<ApiResponse<?>> reconcile(@PathVariable String requestId, @AuthenticationPrincipal SecurityUserDetails user) {
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(ApiResponse.ok(reconciliation.reconcile(requestId, user)));
    }
}
