package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.NexusDependencyDeleteService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 의존성 승인 삭제. 요청 1건 = 실제 ID 하나(component 또는 asset). 일괄 삭제 API 는 없다. */
@RestController
@RequestMapping("/api/v1/nexus/deploy-projects/{projectId}/dependencies/delete-requests")
@RequiredArgsConstructor
public class NexusDependencyDeleteApiController {
    private final NexusDependencyDeleteService deletes;

    public record Approval(String expectedFingerprint, boolean acknowledgeUnknownUsage) {}
    public record Decision(String reason) {}

    @GetMapping
    public ApiResponse<?> list(@PathVariable Long projectId, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(Map.of("requests", deletes.list(projectId, user), "canRequest", deletes.canRequest(user, projectId),
            "canApprove", deletes.canApprove(user, projectId), "userId", user.getId()));
    }

    @PostMapping
    public ApiResponse<?> create(@PathVariable Long projectId, @RequestBody NexusDependencyDeleteService.DeleteTargetForm form,
                                 @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(deletes.create(projectId, form, user));
    }

    @PostMapping("/{id}/approve")
    public ApiResponse<?> approve(@PathVariable Long projectId, @PathVariable String id, @RequestBody Approval body,
                                  @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(deletes.approve(projectId, id, body.expectedFingerprint(), body.acknowledgeUnknownUsage(), user));
    }

    @PostMapping("/{id}/reject")
    public ApiResponse<?> reject(@PathVariable Long projectId, @PathVariable String id, @RequestBody Decision body,
                                 @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(deletes.reject(projectId, id, body.reason(), user));
    }

    @PostMapping("/{id}/cancel")
    public ApiResponse<?> cancel(@PathVariable Long projectId, @PathVariable String id, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(deletes.cancel(projectId, id, user));
    }

    @PostMapping("/{id}/verify")
    public ApiResponse<?> verify(@PathVariable Long projectId, @PathVariable String id, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(deletes.verify(projectId, id, user));
    }
}
