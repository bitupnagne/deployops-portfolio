package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.RunnerToolchainPreparationService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/toolchain-runners")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
public class ToolchainRunnerApiController {
    private final RunnerToolchainPreparationService runners;

    @GetMapping
    public ApiResponse<?> bindings(@AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(runners.bindings(user));
    }

    /** 프로젝트·조합별 최근 Runner 준비 관찰(daemon·manager·검증 시각). 사용 가능 판정은 실행 직전 재확인이다. */
    @GetMapping("/observations")
    public ApiResponse<?> observations(@RequestParam Long projectId, @RequestParam String specHash,
                                       @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(runners.observations(projectId, specHash, user));
    }

    @PutMapping
    public ApiResponse<?> bind(@RequestBody List<RunnerToolchainPreparationService.RunnerBinding> bindings,
                              @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(runners.updateBindings(bindings, user));
    }
}
