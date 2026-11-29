package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.domain.ToolchainSpec.Family;
import com.portfolio.deployops.repository.DeployComponentRepository;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import com.portfolio.deployops.repository.ToolchainMaterialRepository;
import java.util.*;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 승인 재료로 만들 수 있는 조합 옵션과 프로젝트별 준비 계획(preview). 승인된 재료만 옵션에 노출한다.
 * 계획은 specHash·선택 generation·재료 ID 에 결속된 planHash 를 돌려주고, 준비 요청은 같은 planHash 일 때만 받는다.
 */
@Service
public class ToolchainCatalogService {
    private final ToolchainMaterialRepository materials;
    private final ToolchainCatalogRepository catalog;
    private final ToolchainFactoryTemplateService factory;
    private final ProjectPermissionService permissions;
    private final DeployComponentRepository components;

    public ToolchainCatalogService(ToolchainMaterialRepository materials, ToolchainCatalogRepository catalog,
                                   ToolchainFactoryTemplateService factory, ProjectPermissionService permissions,
                                   DeployComponentRepository components) {
        this.materials = materials; this.catalog = catalog; this.factory = factory; this.permissions = permissions;
        this.components = components;
    }

    /** 선택에 쓰인 승인 재료(비밀값 없음). trigger 변수·attempt 기록에 그대로 쓴다. */
    public record SelectedMaterial(String role, Long id, String type, String sha256, String rawRepository, String rawPath,
                                   String registryReference, String vendor, String version) {}

    public record Selection(String family, Long componentId, Long jdkMaterialId, Long toolMaterialId, Long baseMaterialId) {}

    public record ToolchainPlan(Long projectId, String scopeKey, String family, String kind, String specHash, String displayName,
                                String canonicalSpec, long generation, String reuse, List<String> materialIssues,
                                String planHash, String existingImage, String activeAttemptId) {}

    /** family 별 재료 종류. Tomcat runtime 은 JRE 또는 JDK 를 받는다. */
    static Set<String> jdkTypes(Family family) {
        if (family == Family.NODE) return Set.of("NODE_DIST");
        return family == Family.TOMCAT_RUNTIME || family == Family.JAVA_RUNTIME ? Set.of("JRE", "JDK") : Set.of("JDK");
    }

    static String toolType(Family family) {
        return switch (family) {
            case MAVEN -> "MAVEN_DIST";
            case GRADLE -> "GRADLE_DIST";
            case TOMCAT_RUNTIME -> "TOMCAT_DIST";
            case NODE -> "NPM_DIST|YARN_DIST";
            case JDK -> "JDK";
            case JAVA_RUNTIME -> "JRE|JDK";
        };
    }

    /** 운영자·승인자·최고 관리자만 재료의 내부 RAW 위치·registry 참조를 본다. 그 밖의 사용자는 선택에 필요한 값만 받는다. */
    public static boolean canSeeLocations(SecurityUserDetails actor) {
        return actor != null && Set.of("OPERATOR", "APPROVER", "SUPER_ADMIN").contains(actor.getRole());
    }

    /** 이전 호출 호환: 위치를 숨긴 옵션. */
    public Map<String, Object> options() { return options(null); }

    public Map<String, Object> options(SecurityUserDetails actor) {
        boolean locations = canSeeLocations(actor);
        Map<String, List<ToolchainMaterialService.MaterialView>> byType = new TreeMap<>();
        for (ToolchainMaterial m : materials.approved()) {
            var view = ToolchainMaterialService.view(m);
            if (!locations) view = new ToolchainMaterialService.MaterialView(view.id(), view.materialKey(), view.revision(),
                view.materialType(), view.vendor(), view.version(), view.os(), view.arch(), view.sourceKind(), null, view.sha256(),
                view.sizeBytes(), null, view.status(), null, null, null, null, view.verifiedAt(), null, view.decidedAt());
            byType.computeIfAbsent(m.getMaterialType(), k -> new ArrayList<>()).add(view);
        }
        List<Map<String, Object>> families = new ArrayList<>();
        for (Family family : List.of(Family.MAVEN, Family.GRADLE, Family.TOMCAT_RUNTIME, Family.NODE, Family.JDK, Family.JAVA_RUNTIME)) {
            families.add(Map.of("family", family.name(), "kind", family.kind, "jdkTypes", jdkTypes(family),
                "toolType", toolType(family), "baseType", "BASE_IMAGE"));
        }
        List<Map<String, Object>> images = catalog.images().stream().map(ToolchainCatalogService::imageView).toList();
        var config = factory.config();
        return Map.of("families", families, "materials", byType, "images", images,
            "compatibility", List.of("Gradle 9 이상: 실행 JVM 17 이상", "Gradle 8.x: 실행 JVM 8~21", "Maven 4: 실행 JVM 17 이상",
                "Maven 3.9: 실행 JVM 8 이상", "Tomcat 9: javax(Spring Boot 2.x), Tomcat 10.1: jakarta(Spring Boot 3 이상)"),
            "factoryConfigured", config.complete(), "nodeSupported", true);
    }

    public static Map<String, Object> imageView(ToolchainImage image) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", image.getId()); view.put("specHash", image.getSpecHash()); view.put("family", image.getFamily());
        view.put("kind", image.getKind()); view.put("displayName", image.getDisplayName()); view.put("reference", image.reference());
        view.put("configDigest", image.getConfigDigest()); view.put("platform", image.getPlatform());
        view.put("attestedVersions", image.getAttestedVersions()); view.put("verifiedAt", image.getVerifiedAt());
        view.put("registryVerified", true);
        view.put("runnerReadiness", "REQUIRES_PROJECT_CHECK");
        return view;
    }

    public void assertView(SecurityUserDetails actor, Long projectId) {
        if (actor == null || !permissions.hasPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "프로젝트 조회 권한이 없습니다.");
    }

    public ToolchainPlan preview(Long projectId, Selection selection, SecurityUserDetails actor) {
        assertView(actor, projectId);
        return plan(projectId, selection);
    }

    /** 권한 확인 뒤 호출. 재료·factory 설정이 부족하면 reuse=BLOCKED 와 사유 목록을 돌려준다(예외 아님). */
    ToolchainPlan plan(Long projectId, Selection selection) {
        if (selection == null || selection.family() == null) throw bad("family 를 선택하세요.");
        Family family;
        try { family = Family.valueOf(selection.family()); } catch (IllegalArgumentException e) { throw bad("지원하지 않는 family 입니다."); }
        if (selection.componentId() != null) {
            var component = components.findById(selection.componentId());
            if (component.isEmpty() || !projectId.equals(component.get().getProjectId()))
                throw new ResponseStatusException(HttpStatus.NOT_FOUND, "프로젝트의 배포 단위를 찾을 수 없습니다.");
        }
        String scopeKey = ProjectToolchainBinding.scopeKey(selection.componentId());
        ProjectToolchainBinding binding = catalog.binding(projectId, scopeKey, family.kind);
        long generation = binding == null ? 0 : binding.getGeneration();
        List<String> issues = new ArrayList<>();
        Map<String, SelectedMaterial> selected = resolve(family, selection, issues);
        ToolchainSpec spec = null;
        if (issues.isEmpty()) {
            try {
                var recipe = factory.recipe(factory.config(), family);
                var jdk = selected.get("jdk"); var tool = selected.get("tool"); var base = selected.get("base");
                spec = new ToolchainSpec(family, jdk.vendor(), jdk.version(), jdk.sha256(), tool.version(), tool.sha256(),
                    base.registryReference(), "linux", archOf(selected), recipe.recipeRevision(), recipe.configRevision(),
                    family == Family.NODE ? ("NPM_DIST".equals(tool.type()) ? "npm" : "yarn") : null);
            } catch (IllegalArgumentException e) {
                issues.add(e.getMessage());
            } catch (Exception e) {
                issues.add("factory recipe 를 확인할 수 없습니다: " + e.getMessage());
            }
        }
        if (spec == null)
            return new ToolchainPlan(projectId, scopeKey, family.name(), family.kind, null, null, null, generation, "BLOCKED",
                issues, null, null, null);
        ToolchainImage image = catalog.imageBySpec(spec.specHash());
        ToolchainBuildAttempt active = image == null ? catalog.activeAttempt(spec.specHash()) : null;
        String reuse = image != null ? "REUSE" : active != null ? "JOIN" : "BUILD";
        String planHash = planHash(projectId, scopeKey, family.kind, spec.specHash(), generation, selected);
        return new ToolchainPlan(projectId, scopeKey, family.name(), family.kind, spec.specHash(), spec.displayName(),
            spec.canonicalJson(), generation, reuse, List.of(), planHash, image == null ? null : image.reference(),
            active == null ? null : active.getId());
    }

    Map<String, SelectedMaterial> resolve(Family family, Selection selection, List<String> issues) {
        Map<String, SelectedMaterial> selected = new LinkedHashMap<>();
        pick("jdk", selection.jdkMaterialId(), jdkTypes(family), selected, issues);
        pick("tool", family.jdkOnly() ? selection.jdkMaterialId() : selection.toolMaterialId(),
            family == Family.NODE ? Set.of("NPM_DIST", "YARN_DIST") : family == Family.JAVA_RUNTIME ? Set.of("JRE", "JDK") : Set.of(toolType(family)), selected, issues);
        pick("base", selection.baseMaterialId(), Set.of("BASE_IMAGE"), selected, issues);
        if (issues.isEmpty()) {
            Set<String> arches = new HashSet<>();
            for (Long id : List.of(selection.jdkMaterialId(), family.jdkOnly() ? selection.jdkMaterialId() : selection.toolMaterialId(), selection.baseMaterialId()))
                arches.add(materials.find(id).getArch());
            if (arches.size() != 1) issues.add("재료의 CPU 아키텍처가 서로 다릅니다: " + arches);
        }
        return selected;
    }

    private void pick(String role, Long id, Set<String> types, Map<String, SelectedMaterial> selected, List<String> issues) {
        String label = switch (role) { case "jdk" -> "JDK/JRE"; case "tool" -> "도구 배포본"; default -> "base 이미지"; };
        if (id == null) { issues.add(label + " 재료를 선택하세요. 없으면 재료 등록·승인이 먼저 필요합니다."); return; }
        ToolchainMaterial m = materials.find(id);
        if (m == null) { issues.add(label + " 재료 #" + id + " 를 찾을 수 없습니다."); return; }
        if (!"APPROVED".equals(m.getStatus())) { issues.add(label + " 재료 #" + id + " 가 승인되지 않았습니다(" + m.getStatus() + ")."); return; }
        if (!types.contains(m.getMaterialType())) { issues.add(label + " 자리에 " + m.getMaterialType() + " 재료는 쓸 수 없습니다."); return; }
        if (!"linux".equals(m.getOs())) { issues.add(label + " 재료가 Linux 용이 아닙니다."); return; }
        selected.put(role, new SelectedMaterial(role, m.getId(), m.getMaterialType(), m.getSha256(), m.getRawRepository(),
            m.getRawPath(), m.getRegistryReference(), m.getVendor(), m.getVersion()));
    }

    private String archOf(Map<String, SelectedMaterial> selected) {
        return materials.find(selected.get("base").id()).getArch();
    }

    static String planHash(Long projectId, String scopeKey, String kind, String specHash, long generation,
                           Map<String, SelectedMaterial> selected) {
        StringBuilder text = new StringBuilder("toolchain-plan-v1\n").append(projectId).append('\n').append(scopeKey).append('\n')
            .append(kind).append('\n').append(specHash).append('\n').append(generation).append('\n');
        new TreeMap<>(selected).forEach((role, m) -> text.append(role).append('=').append(m.id()).append(':').append(m.sha256()).append('\n'));
        return ToolchainSpec.sha256(text.toString());
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
