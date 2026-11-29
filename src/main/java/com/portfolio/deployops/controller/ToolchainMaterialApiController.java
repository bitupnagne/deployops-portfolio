package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.ToolchainMaterialService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/**
 * 빌드 환경 재료 등록·재확인·승인·반려(spec 7.4). 내부 RAW 저장소 + 상대경로 또는 허용 registry digest 만 받는다.
 * 역할·자기 승인 금지는 서비스가 판단한다.
 */
@RestController
@RequestMapping("/api/v1/toolchain-materials")
@RequiredArgsConstructor
public class ToolchainMaterialApiController {
    private final ToolchainMaterialService materials;

    public record Decision(String reason) {}

    @GetMapping
    public ApiResponse<?> list(@AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(Map.of("materials", materials.list(user), "canRegister", materials.canRegister(user),
            "canApprove", materials.canApprove(user), "userId", user.getId()));
    }

    @PostMapping
    public ApiResponse<?> register(@RequestBody ToolchainMaterialService.MaterialForm form,
                                   @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(materials.register(form, user));
    }

    @PostMapping("/{id}/verify")
    public ApiResponse<?> verify(@PathVariable Long id, @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(materials.verify(id, user));
    }

    @PostMapping("/{id}/approve")
    public ApiResponse<?> approve(@PathVariable Long id, @RequestBody Decision body,
                                  @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(materials.approve(id, body == null ? null : body.reason(), user));
    }

    @PostMapping("/{id}/reject")
    public ApiResponse<?> reject(@PathVariable Long id, @RequestBody Decision body, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(materials.reject(id, body == null ? null : body.reason(), user));
    }
}
