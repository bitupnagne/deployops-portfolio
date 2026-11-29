package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.ProjectToolchainBinding;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import com.portfolio.deployops.service.SharedDependencyCacheService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
public class SharedDependencyCacheApiController {
    private final SharedDependencyCacheService caches;
    private final ToolchainCatalogRepository toolchains;

    @GetMapping("/deploy-projects/{id}/shared-dependency-cache")
    public ApiResponse<?> project(@PathVariable Long id, @RequestParam(required = false) Long componentId,
                                  @AuthenticationPrincipal SecurityUserDetails actor) {
        var choices = caches.listChoices(id, actor);
        String scope = ProjectToolchainBinding.scopeKey(componentId);
        var bindings = toolchains.bindings(id).stream().filter(b -> "BUILD".equals(b.getKind())).toList();
        var selection = bindings.stream().filter(b -> scope.equals(b.getScopeKey())).findFirst()
            .orElseGet(() -> bindings.stream().filter(b -> ProjectToolchainBinding.DEFAULT_SCOPE.equals(b.getScopeKey())).findFirst().orElse(null));
        if (selection == null) return ApiResponse.ok(Map.of("choices", choices));
        var builder = toolchains.image(selection.getImageId());
        if (builder == null) return ApiResponse.ok(Map.of("choices", choices));
        var plan = caches.plan(id, componentId, builder.reference(), builder.getPlatform());
        return ApiResponse.ok(plan == null ? Map.of("choices", choices) : Map.of("choices", choices, "plan", plan));
    }

    @PutMapping("/deploy-projects/{id}/shared-dependency-cache")
    public ApiResponse<?> bind(@PathVariable Long id, @RequestBody SharedDependencyCacheService.BindingForm form,
                               @AuthenticationPrincipal SecurityUserDetails actor) {
        return ApiResponse.ok(caches.bind(id, form, actor));
    }

    @GetMapping("/shared-dependency-cache/writer")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> writer() { return ApiResponse.ok(caches.writerConfig()); }

    @PutMapping("/shared-dependency-cache/writer")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> writer(@RequestBody Map<String, String> form, @AuthenticationPrincipal SecurityUserDetails actor) throws Exception {
        return ApiResponse.ok(caches.configureWriter(form, actor));
    }

    @PutMapping("/shared-dependency-cache/scopes")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> scope(@RequestBody SharedDependencyCacheService.ScopeForm form,
                                @AuthenticationPrincipal SecurityUserDetails actor) throws Exception {
        return ApiResponse.ok(caches.configureScope(form, actor));
    }

    @PostMapping("/shared-dependency-cache/scopes/{scopeId}/invalidate")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> invalidate(@PathVariable String scopeId, @RequestBody Map<String, String> form,
                                     @AuthenticationPrincipal SecurityUserDetails actor) {
        caches.invalidate(scopeId, form.get("reason"), actor);
        return ApiResponse.ok(Map.of("scopeId", scopeId));
    }
}
