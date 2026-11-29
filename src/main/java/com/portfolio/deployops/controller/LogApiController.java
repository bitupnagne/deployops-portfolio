package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.service.AuditLogService;
import com.portfolio.deployops.service.LogQueryService;
import com.portfolio.deployops.service.LogSettingsService;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import jakarta.servlet.http.HttpServletResponse;

/**
 * r18 중앙 로그 조회 API. 권한은 {@link LogQueryService#scope}: 프로젝트 지정 시 프로젝트 조회 권한,
 * 그 밖(서버 전체·nginx)은 OPERATOR·SUPER_ADMIN. 설정은 SUPER_ADMIN.
 */
@RestController
@RequiredArgsConstructor
public class LogApiController {
    private final LogQueryService logs;
    private final LogSettingsService settings;
    private final AuditLogService audit;

    @GetMapping("/api/v1/logs/streams")
    public ApiResponse<?> streams(@RequestParam(required = false) Long projectId, @RequestParam(required = false) Long serverId,
                                  @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(logs.streams(projectId, serverId, user));
    }

    @GetMapping("/api/v1/logs/tail")
    public ApiResponse<?> tail(@RequestParam(required = false) Long projectId, @RequestParam Long serverId,
                               @RequestParam(required = false) String container, @RequestParam(required = false) String source,
                               @RequestParam(defaultValue = "0") long afterSeq, @RequestParam(required = false) String epoch,
                               @RequestParam(defaultValue = "300") int limit, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(logs.tail(projectId, serverId, blank(container), blank(source), afterSeq, blank(epoch), limit, user));
    }

    @GetMapping("/api/v1/logs/search")
    public ApiResponse<?> search(@RequestParam(required = false) Long projectId, @RequestParam(required = false) Long serverId,
                                 @RequestParam(required = false) String source, @RequestParam(required = false) String container,
                                 @RequestParam(required = false) String environment,
                                 @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                 @RequestParam(required = false) String q, @RequestParam(defaultValue = "false") boolean ignoreCase,
                                 @RequestParam(defaultValue = "500") int limit, @AuthenticationPrincipal SecurityUserDetails user) {
        return ApiResponse.ok(logs.search(new LogQueryService.SearchQuery(projectId, serverId, blank(source), blank(container),
            blank(environment), blank(from), blank(to), q, ignoreCase, limit), user));
    }

    @GetMapping("/api/v1/logs/download")
    public void download(@RequestParam(required = false) Long projectId, @RequestParam(required = false) Long serverId,
                                                          @RequestParam(required = false) String source, @RequestParam(required = false) String container,
                                                          @RequestParam(required = false) String environment,
                                                          @RequestParam(required = false) String from, @RequestParam(required = false) String to,
                                                          @RequestParam(required = false) String q, @RequestParam(defaultValue = "false") boolean ignoreCase,
                                                          @AuthenticationPrincipal SecurityUserDetails user,
                                                          HttpServletResponse response) throws java.io.IOException {
        // r18 review 1: 요청 스레드에서 동기로 쓴다(비동기 30초 제한·배포 실행 공용 풀을 쓰지 않음).
        logs.download(new LogQueryService.SearchQuery(projectId, serverId, blank(source), blank(container),
            blank(environment), blank(from), blank(to), q, ignoreCase, 0), user, fileName -> {
                response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
                response.setHeader(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + fileName + "\"");
                response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
                return response.getOutputStream();
            });
    }

    @GetMapping("/api/v1/settings/logs")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> getSettings() {
        return ApiResponse.ok(logs.settingsView());
    }

    public record LogSettingsForm(Integer retentionDays, Boolean ingestEnabled, Integer highWatermarkPercent,
                                  List<String> extraPatterns, Boolean piiMasking) { }

    @PutMapping("/api/v1/settings/logs")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    public ApiResponse<?> updateSettings(@RequestBody LogSettingsForm form) {
        var before = settings.current();
        var saved = settings.update(form.retentionDays(), form.ingestEnabled(), form.highWatermarkPercent(), form.extraPatterns(), form.piiMasking());
        audit.recordCurrentRequired("LOG_SETTINGS_UPDATE", "SYSTEM_SETTING", LogSettingsService.CATEGORY,
            "보존 " + before.retentionDays() + "→" + saved.retentionDays() + "일, 수집 " + before.ingestEnabled() + "→" + saved.ingestEnabled()
                + ", 고수위 " + before.highWatermarkPercent() + "→" + saved.highWatermarkPercent() + "%, 개인정보 마스킹 "
                + before.piiMasking() + "→" + saved.piiMasking() + ", 추가 정규식 " + before.extraPatterns().size() + "→" + saved.extraPatterns().size() + "개",
            AuditResult.SUCCESS);
        return ApiResponse.ok("로그 보관 설정을 저장했습니다.", logs.settingsView());
    }

    private static String blank(String value) { return value == null || value.isBlank() ? null : value.trim(); }

    @SuppressWarnings("unused")
    private static Map<String, Object> none() { return Map.of(); }
}
