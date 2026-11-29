package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.BuildConfigurationRevisionService;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** 실수로 저장된 빌드 설정 revision 삭제(최고 관리자·감사 기록·snapshot 미참조일 때만). */
@RestController
@RequestMapping("/api/v1/build-configuration-revisions")
@PreAuthorize("hasRole('SUPER_ADMIN')")
@RequiredArgsConstructor
public class BuildConfigurationRevisionApiController {
    private final BuildConfigurationRevisionService revisions;

    @DeleteMapping("/{revisionId}")
    public ApiResponse<?> purge(@PathVariable String revisionId, @RequestBody Map<String, String> body,
                                @AuthenticationPrincipal SecurityUserDetails user) {
        revisions.purge(revisionId, body == null ? null : body.get("reason"), user);
        return ApiResponse.ok("빌드 설정 revision 을 삭제했습니다.", Map.of("revisionId", revisionId));
    }
}
