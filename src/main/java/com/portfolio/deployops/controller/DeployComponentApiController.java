package com.portfolio.deployops.controller;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.ArtifactType;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.BuildToolType;
import com.portfolio.deployops.domain.DeployComponent;
import com.portfolio.deployops.domain.DeployEnvironment;
import com.portfolio.deployops.domain.HealthCheckMode;
import com.portfolio.deployops.domain.ProjectPermissionType;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.ApiResponse;
import com.portfolio.deployops.dto.DeployComponentForm;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import com.portfolio.deployops.service.AuditLogService;
import com.portfolio.deployops.service.DeployComponentService;
import com.portfolio.deployops.service.ProjectPermissionService;
import java.util.Locale;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.transaction.annotation.Transactional;

/** 프로젝트별 배포 단위(SSR/CSR) 관리 API. */
@RestController
@RequestMapping("/api/v1/projects/{projectId}/components")
public class DeployComponentApiController {

    private final DeployComponentRepository deployComponentRepository;
    private final ProjectRepository projectRepository;
    private final ProjectPermissionService projectPermissionService;
    private final AuditLogService auditLogService;
    /** 입력 해석·검증 규칙(r18: 프로젝트 등록과 공유하려고 서비스로 옮김). */
    private final DeployComponentService componentRules;

    public DeployComponentApiController(DeployComponentRepository deployComponentRepository, ProjectRepository projectRepository,
                                        ProjectPermissionService projectPermissionService, AuditLogService auditLogService) {
        this.deployComponentRepository = deployComponentRepository;
        this.projectRepository = projectRepository;
        this.projectPermissionService = projectPermissionService;
        this.auditLogService = auditLogService;
        this.componentRules = new DeployComponentService(deployComponentRepository);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setWebPortGuard(com.portfolio.deployops.service.WebContainerPortGuard guard) { componentRules.setWebPortGuard(guard); }

    /**
     * 프로젝트의 배포 단위 목록.
     *
     * <p><b>프로젝트 조회 권한을 확인한다.</b> {@code /api/v1/projects/**} 는 SecurityConfig 의
     * 역할 매처에 없어 HTTP 레벨에서는 "인증만" 걸린다. 확인이 없으면 로그인한 아무나
     * 남의 프로젝트 이미지명·포트·레지스트리 경로를 열람할 수 있다.
     * 같은 프로젝트의 배포 로그({@code ProjectApiController#deployLogs})는 이미 이 검사를 하고 있어
     * 정책이 한쪽만 적용돼 있던 상태였다.
     */
    @GetMapping
    public ApiResponse<?> list(@PathVariable Long projectId,
                               @AuthenticationPrincipal SecurityUserDetails currentUser) {
        assertProjectView(currentUser, projectId);
        return ApiResponse.ok(deployComponentRepository.findByProjectId(projectId));
    }

    @PostMapping
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @Transactional
    public ResponseEntity<ApiResponse<?>> create(@PathVariable Long projectId,
                                                 @RequestBody DeployComponentForm form) {
        lockProject(projectId);
        DeployComponent candidate = componentRules.toComponent(projectId, null, form);
        componentRules.assertSingleActiveComponentPerRole(candidate);
        DeployComponent saved = deployComponentRepository.save(candidate);
        auditLogService.recordCurrentRequired("배포 단위 추가", "DeployComponent",
            String.valueOf(saved.getId()),
            "project=" + projectId + " code=" + saved.getCode(), AuditResult.SUCCESS);
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(ApiResponse.ok("배포 단위가 추가되었습니다.", Map.of("id", saved.getId(), "code", saved.getCode())));
    }

    private void assertProjectView(SecurityUserDetails currentUser, Long projectId) {
        if (currentUser == null
            || !projectPermissionService.hasPermission(
                   currentUser, projectId, ProjectPermissionType.PROJECT_VIEW,
                   (DeployEnvironment) null)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "이 프로젝트를 조회할 권한이 없습니다.");
        }
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @Transactional
    public ApiResponse<?> update(@PathVariable Long projectId,
                                 @PathVariable Long id,
                                 @RequestBody DeployComponentForm form) {
        lockProject(projectId);
        DeployComponent existing = deployComponentRepository.findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "배포 단위를 찾을 수 없습니다."));
        if (!projectId.equals(existing.getProjectId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이 프로젝트의 배포 단위가 아닙니다.");
        }
        DeployComponent candidate = componentRules.toComponent(projectId, existing, form);
        componentRules.assertSingleActiveComponentPerRole(candidate);
        deployComponentRepository.save(candidate);
        auditLogService.recordCurrentRequired("배포 단위 수정", "DeployComponent", String.valueOf(id),
            "project=" + projectId + " code=" + existing.getCode(), AuditResult.SUCCESS);
        return ApiResponse.ok("배포 단위가 수정되었습니다.", Map.of("id", id));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('SUPER_ADMIN')")
    @Transactional
    public ApiResponse<?> delete(@PathVariable Long projectId, @PathVariable Long id) {
        lockProject(projectId);
        DeployComponent existing = deployComponentRepository.findById(id)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "배포 단위를 찾을 수 없습니다."));
        if (!projectId.equals(existing.getProjectId())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "이 프로젝트의 배포 단위가 아닙니다.");
        }
        deployComponentRepository.deleteById(id);
        auditLogService.recordCurrentRequired("배포 단위 삭제", "DeployComponent", String.valueOf(id),
            "project=" + projectId + " code=" + existing.getCode(), AuditResult.SUCCESS);
        return ApiResponse.ok("배포 단위가 삭제되었습니다.", null);
    }

    private void lockProject(Long projectId) {
        if (projectId == null || projectRepository.lockById(projectId) == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "프로젝트를 찾을 수 없습니다.");
        }
    }

}
