package com.portfolio.deployops.controller;

import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.ProjectMemoryCapacityService;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** r18 WP6: 등록·편집 화면의 컨테이너 메모리 합계 경고(차단하지 않음). 프로젝트 생성·수정과 같은 SUPER_ADMIN 전용. */
@RestController
@RequiredArgsConstructor
public class ProjectMemoryCapacityApiController {
    private final ProjectMemoryCapacityService capacity;

    @GetMapping("/api/v1/projects/memory-capacity")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> check(@RequestParam(required = false) List<Long> serverGroupIds,
                                @RequestParam(required = false) Integer memoryMiB,
                                @RequestParam(required = false) Long projectId) {
        return ApiResponse.ok(capacity.check(serverGroupIds, memoryMiB, projectId));
    }
}
