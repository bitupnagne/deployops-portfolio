package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.NexusDependencyCatalogService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 의존성 보관함 조회. Nexus 정본을 그대로 보여 주며 cursor 는 project/repository/query 에 결속된다. */
@RestController
@RequestMapping("/api/v1/nexus/deploy-projects/{projectId}/dependencies")
@RequiredArgsConstructor
public class NexusDependencyCatalogApiController {
    private final NexusDependencyCatalogService catalog;

    @GetMapping("/components")
    public ApiResponse<?> list(@PathVariable Long projectId, @RequestParam(required = false) String repository,
                               @RequestParam(required = false) String q, @RequestParam(required = false) String cursor,
                               @RequestParam(required = false) Integer limit,
                               @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(catalog.list(projectId, new NexusDependencyCatalogService.CatalogQuery(repository, q, cursor, limit), user));
    }

    @GetMapping("/components/{componentId}")
    public ApiResponse<?> detail(@PathVariable Long projectId, @PathVariable String componentId,
                                 @RequestParam(required = false) String repository,
                                 @AuthenticationPrincipal SecurityUserDetails user) throws Exception {
        return ApiResponse.ok(catalog.detail(projectId, repository, componentId, user));
    }
}
