package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.NexusDependencyImportReconciler;
import com.portfolio.deployops.service.NexusDependencyImportService;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

/**
 * 의존성 패키지 승인 반입. 파일 bytes 는 기존 {@code /uploads/{id}/chunk} 청크 전송을 그대로 쓰고,
 * 세션은 item 에 결속된다. 권한·자기 승인·CAS 는 서비스가 판단한다(URL 매처는 인증만 요구).
 */
@RestController
@RequestMapping("/api/v1/nexus/deploy-projects/{projectId}/dependencies/imports")
@RequiredArgsConstructor
public class NexusDependencyImportApiController {
    private final NexusDependencyImportService imports;
    private final NexusDependencyImportReconciler reconciler;

    public record ApprovalRequest(String manifestHash, String reason) {}
    public record Approval(String expectedPreflightHash) {}
    public record Decision(String reason) {}
    public record Retry(List<String> itemIds) {}

    @GetMapping
    public ApiResponse<?> list(@PathVariable Long projectId, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(Map.of("batches", imports.list(projectId, user),
            "canRequest", imports.canRequest(user, projectId), "canApprove", imports.canApprove(user, projectId),
            "userId", user.getId(), "superAdmin", "SUPER_ADMIN".equals(user.getRole())));
    }

    @PostMapping(consumes = "application/json")
    public ApiResponse<?> create(@PathVariable Long projectId, @RequestBody String manifest,
                                 @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(imports.create(projectId, manifest, user));
    }

    @GetMapping("/{batchId}")
    public ApiResponse<?> get(@PathVariable Long projectId, @PathVariable String batchId,
                              @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.get(projectId, batchId, user));
    }

    @GetMapping("/{batchId}/report")
    public ApiResponse<?> report(@PathVariable Long projectId, @PathVariable String batchId,
                                 @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.report(projectId, batchId, user));
    }

    @PostMapping("/{batchId}/items/{itemId}/upload")
    public ApiResponse<?> itemUpload(@PathVariable Long projectId, @PathVariable String batchId, @PathVariable String itemId,
                                     @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(imports.itemUpload(projectId, batchId, itemId, user));
    }

    @PostMapping("/{batchId}/finalize")
    public ApiResponse<?> finalizeReception(@PathVariable Long projectId, @PathVariable String batchId,
                                           @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.startFinalize(projectId, batchId, user));
    }

    @PostMapping("/{batchId}/request-approval")
    public ApiResponse<?> requestApproval(@PathVariable Long projectId, @PathVariable String batchId,
                                          @RequestBody ApprovalRequest body, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.requestApproval(projectId, batchId, body.manifestHash(), body.reason(), user));
    }

    @PostMapping("/{batchId}/approve")
    public ApiResponse<?> approve(@PathVariable Long projectId, @PathVariable String batchId, @RequestBody Approval body,
                                  @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.approve(projectId, batchId, body.expectedPreflightHash(), user));
    }

    @PostMapping("/{batchId}/reject")
    public ApiResponse<?> reject(@PathVariable Long projectId, @PathVariable String batchId, @RequestBody Decision body,
                                 @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.reject(projectId, batchId, body.reason(), user));
    }

    @PostMapping("/{batchId}/cancel")
    public ApiResponse<?> cancel(@PathVariable Long projectId, @PathVariable String batchId,
                                 @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.cancel(projectId, batchId, user));
    }

    @PostMapping("/{batchId}/reconcile")
    public ApiResponse<?> reconcile(@PathVariable Long projectId, @PathVariable String batchId,
                                    @AuthenticationPrincipal SecurityUserDetails user) {
        if (!imports.canRequest(user, projectId) && !imports.canApprove(user, projectId))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "반입 요청 또는 승인 권한이 필요합니다.");
        imports.get(projectId, batchId, user);   // project scope (404 for another project's batch)
        reconciler.reconcile(batchId);
        return ApiResponse.ok(imports.get(projectId, batchId, user));
    }

    @PostMapping("/{batchId}/close")
    public ApiResponse<?> close(@PathVariable Long projectId, @PathVariable String batchId, @RequestBody Decision body,
                                @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.closeUnresolved(projectId, batchId, body.reason(), user));
    }

    @PostMapping("/{batchId}/retry")
    public ApiResponse<?> retry(@PathVariable Long projectId, @PathVariable String batchId, @RequestBody Retry body,
                                @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(imports.retrySelected(projectId, batchId, body.itemIds(), user));
    }
}
