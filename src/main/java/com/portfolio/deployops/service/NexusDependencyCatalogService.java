package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.domain.ProjectPermissionType;
import com.portfolio.deployops.repository.NexusDependencyImportRepository;
import com.portfolio.deployops.repository.ProjectRepository;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * 의존성 보관함(spec 4.1.1·6.1). Nexus 가 정본이며 목록을 DB 에 복제하지 않는다. Deploy 반입 이력은 별도 필드로만 붙인다.
 * 조회 범위는 프로젝트 PROJECT_VIEW + 프로젝트에 연결된 Maven2 hosted 하나. 사용자 입력 저장소로 범위를 넓히지 않는다.
 */
@Service
public class NexusDependencyCatalogService {
    public static final int DEFAULT_LIMIT = 50, MAX_LIMIT = 100;
    private static final Pattern QUERY = Pattern.compile("[A-Za-z0-9._:+-]{1,200}");
    static final String USAGE_NOTICE = "Deploy 는 모든 프로젝트·과거 승인 snapshot·외부 CI 의 전이 의존성 사용 관계를 수집하지 않습니다. "
        + "연결 프로젝트가 표시되지 않아도 '미사용'·'안전한 삭제'를 뜻하지 않습니다. 삭제는 다음 빌드와 과거 소스 재빌드에 영향을 줄 수 있습니다. "
        + "이미 만든 앱 이미지로의 롤백은 이미지가 보존돼 있으면 라이브러리를 다시 받지 않을 수 있지만, 과거 소스를 다시 빌드하는 복구는 삭제한 라이브러리가 필요할 수 있습니다.";

    private final NexusMetadataService nexus;
    private final NexusDependencyUploadService uploads;
    private final NexusDependencyImportRepository imports;
    private final ProjectPermissionService permissions;
    private final ProjectRepository projects;
    private final SystemSettingService settings;
    private final ObjectMapper json = new ObjectMapper();

    public NexusDependencyCatalogService(NexusMetadataService nexus, NexusDependencyUploadService uploads,
            NexusDependencyImportRepository imports, ProjectPermissionService permissions, ProjectRepository projects,
            SystemSettingService settings) {
        this.nexus = nexus; this.uploads = uploads; this.imports = imports; this.permissions = permissions;
        this.projects = projects; this.settings = settings;
    }

    public record CatalogQuery(String repository, String q, String cursor, Integer limit) {}
    public record AssetView(String assetId, String path, Long size, Map<String, String> checksums, String lastModified,
                            String blobCreated, boolean sizeKnown, boolean checksumKnown) {}
    public record ComponentView(String repository, String componentId, String groupId, String artifactId, String version,
                                List<AssetView> assets) {}
    public record DependencyComponentPage(String repository, List<ComponentView> items, String nextCursor, Instant observedAt,
                                          String source, String query, int limit) {}
    public record LinkedProject(Long projectId, String name, String relation) {}
    public record DependencyComponentDetail(ComponentView component, Instant observedAt, List<NexusDependencyImportRepository.HistoryRow> importHistory,
                                            boolean gradleEvidence, List<LinkedProject> linkedProjects, String usageNotice) {}

    public DependencyComponentPage list(Long projectId, CatalogQuery query, SecurityUserDetails actor) throws Exception {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW);
        String repository = allowedRepository(projectId, query.repository());
        int limit = query.limit() == null ? DEFAULT_LIMIT : query.limit();
        if (limit < 1 || limit > MAX_LIMIT) throw bad("limit 은 1~" + MAX_LIMIT + " 사이여야 합니다.");
        String q = query.q() == null ? "" : query.q().trim();
        if (!q.isEmpty() && !QUERY.matcher(q).matches()) throw bad("검색어는 영문·숫자와 . _ - + : 만 사용할 수 있습니다.");
        Map<String, String> search = search(q);
        String token = null; int offset = 0;
        if (query.cursor() != null && !query.cursor().isBlank()) {
            Map<?, ?> cursor = decode(query.cursor());
            if (!String.valueOf(projectId).equals(String.valueOf(cursor.get("p"))) || !repository.equals(cursor.get("r"))
                    || !q.equals(cursor.get("q")))
                throw bad("다른 프로젝트·저장소·검색어의 다음 목록 표시는 사용할 수 없습니다. 처음부터 다시 조회하세요.");
            token = cursor.get("t") instanceof String t && !t.isEmpty() ? t : null;
            offset = cursor.get("o") instanceof Number n ? n.intValue() : 0;
            if (offset < 0) throw bad("다음 목록 표시가 올바르지 않습니다.");
        }
        Instant observed = Instant.now();
        String namespace = namespace(projectId);
        List<ComponentView> items = new ArrayList<>();
        String nextCursor = null;
        for (int pages = 0; pages < 20; pages++) {
            Map<String, Object> page = nexus.dependencyComponentPage(repository, token, search);
            List<?> rows = page.get("items") instanceof List<?> l ? l : List.of();
            String next = page.get("continuationToken") instanceof String s && !s.isBlank() ? s : null;
            int index = offset;
            while (index < rows.size() && items.size() < limit) {
                ComponentView view = component(rows.get(index++));
                // group 결과라도 원본 hosted 재확인, 공유 hosted 는 프로젝트 경로(namespace) 안만 보인다.
                if (view != null && repository.equals(view.repository()) && inNamespace(namespace, view.groupId(), view.artifactId())) items.add(view);
            }
            if (items.size() >= limit) {
                if (index < rows.size()) nextCursor = encode(projectId, repository, q, token, index);
                else if (next != null) nextCursor = encode(projectId, repository, q, next, 0);
                break;
            }
            if (next == null) break;
            token = next; offset = 0;
        }
        return new DependencyComponentPage(repository, items, nextCursor, observed, "NEXUS", q, limit);
    }

    public DependencyComponentDetail detail(Long projectId, String repository, String componentId, SecurityUserDetails actor) throws Exception {
        permissions.assertPermission(actor, projectId, ProjectPermissionType.PROJECT_VIEW);
        String allowed = allowedRepository(projectId, repository);
        ComponentView component = current(allowed, componentId);
        if (component == null || !inNamespace(projectId, component.groupId(), component.artifactId()))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Nexus 에 해당 구성요소가 없습니다. 목록을 새로고침하세요.");
        List<String> paths = component.assets().stream().map(AssetView::path).toList();
        var history = paths.isEmpty() ? List.<NexusDependencyImportRepository.HistoryRow>of() : imports.history(projectId, allowed, paths);
        // 같은 경로라도 현재 Nexus 내용과 SHA-256 이 같은 이력만 연결한다(추정 연결 금지).
        Map<String, String> currentSha = new HashMap<>();
        component.assets().forEach(a -> { if (a.checksums().get("sha256") != null) currentSha.put(a.path(), a.checksums().get("sha256")); });
        var matching = history.stream().filter(h -> h.getSha256().equals(currentSha.get(h.getPath()))).toList();
        boolean gradle = matching.stream().anyMatch(h -> h.getOrigins() != null && h.getOrigins().contains("gradle"));
        return new DependencyComponentDetail(component, Instant.now(), matching, gradle, linkedProjects(allowed), USAGE_NOTICE);
    }

    /** 실제 ID 로 현재 Nexus 내용을 다시 읽는다. 다른 저장소·형식의 ID 이면 없음으로 본다. */
    public ComponentView current(String repository, String componentId) throws Exception {
        return current(repository,componentId,"maven2");
    }

    ComponentView current(String repository,String componentId,String format) throws Exception {
        try { NexusMetadataService.requireNexusId(componentId); }
        catch (IllegalArgumentException e) { throw bad("구성요소 ID 형식이 올바르지 않습니다."); }
        Map<String, Object> raw = nexus.dependencyComponent(componentId);
        if (raw == null) return null;
        ComponentView view = component(raw);
        if (view == null || !repository.equals(view.repository()) || !format.equals(raw.get("format"))) return null;
        return view;
    }

    public String allowedNpmRepository(Long projectId,String requested) throws Exception {
        String bound=uploads.importBinding(projectId,"npm").repository();
        if(bound==null||bound.isBlank())throw new ResponseStatusException(HttpStatus.CONFLICT,"프로젝트에 npm hosted 저장소가 연결되어 있지 않습니다.");
        String repository=requested==null||requested.isBlank()?bound:requested;
        if(!bound.equals(repository))throw new ResponseStatusException(HttpStatus.FORBIDDEN,"프로젝트에 연결된 npm hosted 저장소만 사용할 수 있습니다.");
        nexus.assertNpmRepository(repository);return repository;
    }

    static String npmName(ComponentView component) {
        String name=component.artifactId(),group=component.groupId();
        if(name!=null&&!name.startsWith("@")&&group!=null&&!group.isBlank())name=(group.startsWith("@")?group:"@"+group)+"/"+name;
        NpmRegistryProtocolAdapter.identity(name,component.version());return name;
    }

    /** 프로젝트에 연결된 Maven2 hosted 만 허용한다. group·proxy·다른 프로젝트 저장소는 거부한다. */
    public String allowedRepository(Long projectId, String requested) throws Exception {
        var binding = uploads.binding(projectId);
        if (!"maven2".equals(binding.format()) || binding.repository() == null || binding.repository().isBlank())
            throw new ResponseStatusException(HttpStatus.CONFLICT, "프로젝트에 Maven2 hosted 저장소가 연결되어 있지 않습니다.");
        String repository = requested == null || requested.isBlank() ? binding.repository() : requested;
        if (!binding.repository().equals(repository))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "프로젝트에 연결된 저장소만 조회할 수 있습니다.");
        boolean hosted = nexus.listRepositories("maven2").stream()
            .anyMatch(r -> repository.equals(r.get("name")) && "hosted".equals(r.get("type")));
        if (!hosted) throw new ResponseStatusException(HttpStatus.CONFLICT, "연결 저장소가 Nexus 의 Maven2 hosted 저장소가 아닙니다.");
        return repository;
    }

    String namespace(Long projectId) {
        String namespace = uploads.binding(projectId).namespace();
        return namespace == null ? "" : namespace.trim();
    }

    /** 공유 hosted 를 프로젝트 경로로 나눈 경우 그 경로(groupId 경로 접두) 안의 구성요소만 프로젝트 범위다. */
    public boolean inNamespace(Long projectId, String groupId, String artifactId) {
        return inNamespace(namespace(projectId), groupId, artifactId);
    }

    static boolean inNamespace(String namespace, String groupId, String artifactId) {
        if (namespace == null || namespace.isEmpty()) return true;
        String path = (groupId == null ? "" : groupId.replace('.', '/')) + "/" + (artifactId == null ? "" : artifactId) + "/";
        return path.startsWith(namespace + "/");
    }

    /** 확인 가능한 범위: 같은 hosted 를 반입 저장소로 연결한 프로젝트. 공용 group·외부 CI 사용은 확인하지 않는다. */
    public List<LinkedProject> linkedProjects(String repository) {
        Map<String, String> bindings = settings.getCategory("nexus-project-repositories");
        Map<Long, String> names = new HashMap<>();
        for (Project project : projects.findAll()) names.put(project.getId(), project.getName());
        List<LinkedProject> linked = new ArrayList<>();
        bindings.forEach((key, value) -> {
            var m = Pattern.compile("nexus\\.dependency\\.(\\d+)\\.(repository|npm-hosted|npm-read-repository)").matcher(key);
            if (m.matches() && repository.equals(value)) {
                long id = Long.parseLong(m.group(1));
                String relation="npm-read-repository".equals(m.group(2))?"npm 읽기 저장소 연결":"npm-hosted".equals(m.group(2))?"npm 반입 저장소 연결":"반입 저장소 연결";
                linked.add(new LinkedProject(id, names.getOrDefault(id, "#" + id), relation));
            }
        });
        linked.sort(Comparator.comparing(LinkedProject::projectId));
        return linked;
    }

    static Map<String, String> search(String q) {
        if (q.isEmpty()) return Map.of();
        if (!q.contains(":")) return Map.of("q", q);
        String[] parts = q.split(":", -1);
        if (parts.length > 3) throw bad("좌표 검색은 groupId:artifactId:version 형식입니다.");
        Map<String, String> search = new LinkedHashMap<>();
        String[] keys = {"group", "name", "version"};
        for (int i = 0; i < parts.length; i++) if (!parts[i].isEmpty()) search.put(keys[i], parts[i]);
        if (search.isEmpty()) throw bad("좌표 검색어가 비어 있습니다.");
        return search;
    }

    static ComponentView component(Object raw) {
        if (!(raw instanceof Map<?, ?> c) || !(c.get("id") instanceof String id)) return null;
        List<AssetView> assets = new ArrayList<>();
        if (c.get("assets") instanceof List<?> list) for (Object a : list) {
            if (!(a instanceof Map<?, ?> asset) || !(asset.get("id") instanceof String assetId) || !(asset.get("path") instanceof String path)) continue;
            Map<String, String> checksums = new TreeMap<>();
            if (asset.get("checksum") instanceof Map<?, ?> sums)
                for (String algorithm : List.of("sha1", "sha256", "md5"))
                    if (sums.get(algorithm) instanceof String value && value.matches("[0-9a-f]{32,64}")) checksums.put(algorithm, value);
            Long size = asset.get("fileSize") instanceof Number n && n.longValue() >= 0 ? n.longValue() : null;
            String clean = path.startsWith("/") ? path.substring(1) : path;
            assets.add(new AssetView(assetId, clean, size, checksums, str(asset.get("lastModified")), str(asset.get("blobCreated")),
                size != null, checksums.containsKey("sha256") && checksums.containsKey("sha1")));
        }
        assets.sort(Comparator.comparing(AssetView::path));
        return new ComponentView(str(c.get("repository")), id, str(c.get("group")), str(c.get("name")), str(c.get("version")), assets);
    }

    private static String str(Object value) { return value == null ? null : String.valueOf(value); }

    private String encode(Long projectId, String repository, String q, String token, int offset) {
        Map<String, Object> cursor = new LinkedHashMap<>();
        cursor.put("v", 1); cursor.put("p", projectId); cursor.put("r", repository); cursor.put("q", q);
        cursor.put("t", token == null ? "" : token); cursor.put("o", offset);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(json.writeValueAsString(cursor).getBytes(StandardCharsets.UTF_8));
    }

    private Map<?, ?> decode(String cursor) {
        try {
            if (cursor.length() > 2048) throw new IllegalArgumentException();
            return json.readValue(new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8), Map.class);
        } catch (Exception e) { throw bad("다음 목록 표시가 올바르지 않습니다. 처음부터 다시 조회하세요."); }
    }

    private static ResponseStatusException bad(String message) { return new ResponseStatusException(HttpStatus.BAD_REQUEST, message); }
}
