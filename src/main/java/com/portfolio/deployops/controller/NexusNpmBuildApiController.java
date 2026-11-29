package com.portfolio.deployops.controller;
import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.NexusNpmBuildService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/nexus/deploy-projects/{projectId}/dependencies/npm-build")
public class NexusNpmBuildApiController {
    private final NexusNpmBuildService service;
    public record Form(String hosted,String readRepository,String reason) {}
    @GetMapping public ApiResponse<?> get(@PathVariable Long projectId,@AuthenticationPrincipal SecurityUserDetails actor)throws Exception {
        return ApiResponse.ok(service.configuration(projectId,actor));
    }
    @GetMapping("/components") public ApiResponse<?> catalog(@PathVariable Long projectId,@RequestParam(required=false)String q,
            @RequestParam(required=false)String cursor,@AuthenticationPrincipal SecurityUserDetails actor)throws Exception {
        return ApiResponse.ok(service.catalog(projectId,q,cursor,actor));
    }
    @PostMapping("/apply") @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> apply(@PathVariable Long projectId,@RequestBody Form form,@AuthenticationPrincipal SecurityUserDetails actor)throws Exception {
        return ApiResponse.ok(service.apply(projectId,form.hosted(),form.readRepository(),form.reason(),actor));
    }
}
