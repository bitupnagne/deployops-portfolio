package com.portfolio.deployops.service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * 외부 PC 도구(tools/dependency-package/manifest.py) schemaVersion=1·format=maven2 계약의 서버 측 재검증.
 *
 * <p>클라이언트가 보낸 status·missingMetadata 를 믿지 않는다. inventory 의 경로·파일 이름·좌표·역할을 도구와 같은
 * 규칙으로 다시 해석하고, canonical inventory 로 manifestHash 를 같은 bytes 로 재계산하며 MISSING_POM 을 다시 셈한다.
 * reportHash 는 우발적 보고서 수정 탐지용으로만 대조한다(신뢰 근거 아님).
 */
@Service
public class NexusDependencyManifestService {
    public static final int SCHEMA_VERSION = 1;
    public static final String FORMAT = "maven2";
    public static final long MAX_MANIFEST_CHARS = 64L * 1024 * 1024;
    static final Set<String> ROLES = Set.of("POM", "MODULE", "ARTIFACT", "CLASSIFIED", "SIGNATURE");
    static final Set<String> ORIGINS = Set.of("maven", "gradle");
    static final Set<String> ITEM_KEYS = Set.of("path", "size", "sha256", "coordinates", "role", "origins");
    static final List<String> COORDINATE_KEYS = List.of("groupId", "artifactId", "version", "classifier", "extension");
    static final Set<String> OMISSION_KEYS = Set.of("source", "origin", "path", "reason", "blocking", "detail", "count");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SEGMENT = Pattern.compile("[A-Za-z0-9_+.,=@-]+");
    private static final Pattern EXTENSION_SEGMENT = Pattern.compile("[A-Za-z][A-Za-z0-9_+-]*");
    private static final Pattern LOCAL_METADATA = Pattern.compile("maven-metadata[^/]*\\.xml(?:\\.(?:sha1|md5|sha256|sha512))?");
    private static final List<String> CHECKSUM_EXTENSIONS = List.of("sha1", "md5", "sha256", "sha512");
    private static final List<String> MULTI_EXTENSIONS = List.of("tar.gz", "tar.bz2", "tar.xz");
    private static final Set<String> SECRET_NAMES = Set.of("settings.xml", "settings-security.xml", ".netrc",
        ".git-credentials", "credentials", ".credentials", "gradle.properties", "init.gradle");
    private static final List<String> SECRET_SUFFIXES = List.of(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".env");
    private static final Set<String> RESOLVER_STATE_NAMES = Set.of("_remote.repositories", "resolver-status.properties",
        "m2e-lastUpdated.properties", "_maven.repositories");
    private static final List<String> TEMP_SUFFIXES = List.of(".part", ".tmp", ".lock", ".temp", ".inprogress");

    private final JsonMapper mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build();

    public record Coordinates(String groupId, String artifactId, String version, String classifier, String extension) {}
    public record InventoryItem(String path, long size, String sha256, Coordinates coordinates, String role, List<String> origins) {}
    public record Limits(long maxFiles, long maxTotalBytes, long maxFileBytes) {
        public static Limits defaults() { return new Limits(20_000, 10L << 30, 2L << 30); }
    }
    public record ParsedManifest(String manifestHash, String reportHash, String collectorVersion, String clientStatus,
                                 String serverStatus, List<InventoryItem> inventory, long totalBytes,
                                 List<Map<String, Object>> missingMetadata, List<Map<String, Object>> blockingOmissions,
                                 long omissions, long unresolvedReferences, long warnings, boolean clientStatusDisagrees,
                                 String format, Map<String,String> integrities) {}

    /** 거부 사유 코드는 화면·감사에 그대로 쓴다. 메시지에는 PC 경로·자격 증명이 들어가지 않는다. */
    public static final class ManifestException extends RuntimeException {
        private final String code;
        public ManifestException(String code, String message) { super(message); this.code = code; }
        public String code() { return code; }
    }

    public ParsedManifest parse(String json, Limits limits) {
        if (json == null || json.isBlank()) throw fail("MANIFEST_EMPTY", "manifest.json 내용이 비어 있습니다.");
        if (json.length() > MAX_MANIFEST_CHARS) throw fail("MANIFEST_TOO_LARGE", "manifest.json 이 허용 크기를 넘습니다.");
        Object root;
        try { root = mapper.readValue(json, Object.class); }
        catch (Exception e) { throw fail("MANIFEST_PARSE", "manifest.json 을 해석할 수 없습니다. 도구가 만든 원본 파일인지 확인하세요."); }
        if (!(root instanceof Map<?, ?> data)) throw schema("manifest 최상위가 객체가 아닙니다.");
        if ("npm".equals(data.get("format"))) {
            if (!(data.get("lock") instanceof Map<?,?>)) throw fail("UNSUPPORTED_SCHEMA", "npm은 별도 lock 근거가 있는 패키지 형식으로 만들어야 합니다.");
            try { return NpmDependencyManifestService.parse(data, limits); }
            catch (IllegalArgumentException invalid) { throw fail("NPM_MANIFEST_SCHEMA", "npm 패키지 경로·좌표·URL을 확인하세요."); }
        }
        Object schemaVersion = data.get("schemaVersion");
        if (!(schemaVersion instanceof Integer version) || version != SCHEMA_VERSION || !FORMAT.equals(data.get("format")))
            throw fail("UNSUPPORTED_SCHEMA", "지원하지 않는 패키지 형식입니다. schemaVersion=1·format=maven2 만 받습니다.");
        if (!(data.get("collectorVersion") instanceof String collector) || collector.isEmpty() || collector.length() > 32)
            throw schema("collectorVersion 이 없습니다.");
        for (String key : List.of("inventory", "missingMetadata", "omissions", "unresolvedReferences", "warnings"))
            if (!(data.get(key) instanceof List<?>)) throw schema(key + " 형식이 올바르지 않습니다.");
        String declaredHash = hex(data.get("manifestHash"), "manifestHash");
        String declaredReport = hex(data.get("reportHash"), "reportHash");
        Object status = data.get("status");
        if (!"COMPLETE".equals(status) && !"INCOMPLETE".equals(status)) throw schema("status 값이 올바르지 않습니다.");
        if (!(data.get("counts") instanceof Map<?, ?> counts) || !(counts.get("omissionsByReason") instanceof Map<?, ?>)
                || !(counts.get("omissionsTruncated") instanceof Boolean))
            throw schema("counts 형식이 올바르지 않습니다.");

        List<?> rawInventory = (List<?>) data.get("inventory");
        if (rawInventory.isEmpty()) throw fail("MANIFEST_EMPTY", "반입할 파일이 없습니다.");
        if (rawInventory.size() > limits.maxFiles())
            throw fail("LIMIT_FILES", "파일 개수가 한도(" + limits.maxFiles() + "개)를 넘습니다.");
        List<InventoryItem> inventory = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<String, String> folded = new HashMap<>();
        long total = 0;
        for (Object raw : rawInventory) {
            InventoryItem item = item(raw, limits);
            if (!seen.add(item.path())) throw fail("DUPLICATE_PATH", "같은 경로가 두 번 있습니다: " + item.path());
            String previous = folded.putIfAbsent(item.path().toLowerCase(Locale.ROOT), item.path());
            if (previous != null) throw fail("CASE_CONFLICT", "대소문자만 다른 경로가 있습니다: " + item.path());
            total += item.size();
            if (total > limits.maxTotalBytes()) throw fail("LIMIT_TOTAL_BYTES", "전체 크기가 한도를 넘습니다.");
            inventory.add(item);
        }
        inventory.sort(Comparator.comparing(InventoryItem::path));
        checkDirectoryCase(inventory);
        String computed = manifestHash(inventory);
        if (!computed.equals(declaredHash))
            throw fail("MANIFEST_HASH_MISMATCH", "manifestHash 가 inventory 와 다릅니다. 패키지가 변경됐습니다. 도구로 다시 만드세요.");
        String report = reportHash(data, counts);
        if (!report.equals(declaredReport))
            throw fail("REPORT_HASH_MISMATCH", "보고서(reportHash)가 manifest 와 다릅니다. 패키지 보고서가 변경됐습니다.");

        for (Object entry : (List<?>) data.get("missingMetadata"))
            if (!(entry instanceof Map<?, ?> m) || !(m.get("code") instanceof String) || !(m.get("files") instanceof List<?>))
                throw schema("missingMetadata 항목 형식이 올바르지 않습니다.");
        List<Map<String, Object>> blocking = new ArrayList<>();
        long omissionCount = 0;
        for (Object entry : (List<?>) data.get("omissions")) {
            if (!(entry instanceof Map<?, ?> o) || !OMISSION_KEYS.containsAll(o.keySet())
                    || !List.of("source", "origin", "path", "reason", "detail").stream().allMatch(k -> o.get(k) instanceof String)
                    || !(o.get("blocking") instanceof Boolean)
                    || (o.containsKey("count") && !(o.get("count") instanceof Integer || o.get("count") instanceof Long)))
                throw schema("omissions 항목 형식이 올바르지 않습니다.");
            omissionCount++;
            if (Boolean.TRUE.equals(o.get("blocking"))) {
                Map<String, Object> kept = new LinkedHashMap<>();
                kept.put("reason", o.get("reason")); kept.put("origin", o.get("origin"));
                kept.put("path", o.get("path")); kept.put("detail", o.get("detail"));
                blocking.add(kept);
            }
        }
        for (Object entry : (List<?>) data.get("unresolvedReferences"))
            if (!(entry instanceof Map<?, ?> r) || !List.of("kind", "from", "target", "detail").stream().allMatch(k -> r.get(k) instanceof String))
                throw schema("unresolvedReferences 항목 형식이 올바르지 않습니다.");
        for (Object entry : (List<?>) data.get("warnings"))
            if (!(entry instanceof Map<?, ?> w) || !(w.get("code") instanceof String))
                throw schema("warnings 항목 형식이 올바르지 않습니다.");

        List<Map<String, Object>> missing = missingMetadata(inventory);
        String serverStatus = missing.isEmpty() && blocking.isEmpty() && "COMPLETE".equals(status) ? "COMPLETE" : "INCOMPLETE";
        long references = counts.get("unresolvedReferences") instanceof Number n ? n.longValue()
            : ((List<?>) data.get("unresolvedReferences")).size();
        return new ParsedManifest(computed, report, collector, (String) status, serverStatus, List.copyOf(inventory), total,
            missing, blocking, omissionCount, references, ((List<?>) data.get("warnings")).size(),
            "COMPLETE".equals(status) && !"COMPLETE".equals(serverStatus), "maven2", Map.of());
    }

    private InventoryItem item(Object raw, Limits limits) {
        if (!(raw instanceof Map<?, ?> item) || !item.keySet().equals(ITEM_KEYS)) throw schema("inventory 항목의 키가 계약과 다릅니다.");
        if (!(item.get("path") instanceof String path)) throw schema("inventory path 는 문자열이어야 합니다.");
        checkPath(path);
        Object size = item.get("size");
        if (!(size instanceof Integer || size instanceof Long) || ((Number) size).longValue() < 0)
            throw schema("size 가 올바르지 않습니다: " + path);
        long bytes = ((Number) size).longValue();
        if (bytes == 0) throw fail("EMPTY_FILE_NOT_SUPPORTED", "빈 파일은 반입하지 않습니다: " + path);
        if (bytes > limits.maxFileBytes()) throw fail("LIMIT_FILE_BYTES", "단일 파일 크기 한도를 넘습니다: " + path);
        if (!(item.get("sha256") instanceof String sha) || !SHA256.matcher(sha).matches()) throw schema("sha256 이 올바르지 않습니다: " + path);
        if (!(item.get("role") instanceof String role) || !ROLES.contains(role)) throw schema("role 이 올바르지 않습니다: " + path);
        if (!(item.get("origins") instanceof List<?> origins) || origins.isEmpty()
                || !origins.stream().allMatch(o -> o instanceof String s && ORIGINS.contains(s))
                || new HashSet<>(origins).size() != origins.size())
            throw schema("origins 가 올바르지 않습니다: " + path);
        if (!(item.get("coordinates") instanceof Map<?, ?> c) || !c.keySet().equals(new HashSet<>(COORDINATE_KEYS))
                || !c.values().stream().allMatch(v -> v instanceof String))
            throw schema("coordinates 가 올바르지 않습니다: " + path);
        Coordinates declared = new Coordinates((String) c.get("groupId"), (String) c.get("artifactId"), (String) c.get("version"),
            (String) c.get("classifier"), (String) c.get("extension"));
        if (declared.groupId().length() > 500 || declared.artifactId().length() > 255 || declared.version().length() > 255
                || declared.classifier().length() > 255 || declared.extension().length() > 64)
            throw fail("COORDINATE_TOO_LONG", "groupId 500자·artifactId/version/classifier 255자·확장자 64자를 넘는 좌표는 반입할 수 없습니다: " + path);
        if (isSnapshot(declared.version())) throw fail("SNAPSHOT_NOT_SUPPORTED", "SNAPSHOT 은 반입할 수 없습니다: " + path);
        Classification derived = classifyPath(path);
        if (derived.coordinates() == null)
            throw fail("UNSUPPORTED_FILE", "Maven 좌표로 해석할 수 없는 파일입니다(" + derived.reason() + "): " + path);
        if (!derived.coordinates().equals(declared) || !derived.role().equals(role))
            throw fail("COORDINATE_MISMATCH", "경로와 좌표·역할이 일치하지 않습니다: " + path);
        List<String> sortedOrigins = origins.stream().map(String.class::cast).sorted().toList();
        return new InventoryItem(path, bytes, sha, declared, role, sortedOrigins);
    }

    /** 다른 상위 폴더 대소문자로 같은 위치를 가리키는 경로(도구의 TARGET_CONFLICT)를 거부한다. */
    private static void checkDirectoryCase(List<InventoryItem> inventory) {
        Map<String, String> directories = new HashMap<>();
        for (InventoryItem item : inventory) {
            String path = item.path();
            for (int i = path.indexOf('/'); i > 0; i = path.indexOf('/', i + 1)) {
                String directory = path.substring(0, i);
                String previous = directories.putIfAbsent(directory.toLowerCase(Locale.ROOT), directory);
                if (previous != null && !previous.equals(directory))
                    throw fail("CASE_CONFLICT", "대소문자만 다른 폴더가 있습니다: " + directory);
            }
        }
    }

    public static void checkPath(String path) {
        if (path == null || path.isEmpty() || path.length() > 1000 || path.startsWith("/") || path.endsWith("/")
                || path.contains("\\") || path.contains("%"))
            throw fail("UNSUPPORTED_PATH", "저장소 경로 규칙에 맞지 않습니다.");
        for (String part : path.split("/", -1))
            if (part.equals(".") || part.equals("..") || !SEGMENT.matcher(part).matches())
                throw fail("UNSUPPORTED_PATH", "저장소 경로 규칙에 맞지 않습니다: " + path);
    }

    static boolean isSnapshot(String version) { return version.toUpperCase(Locale.ROOT).contains("SNAPSHOT"); }

    record Classification(Coordinates coordinates, String role, String reason) {}

    /** {@code <group dirs>/<artifact>/<version>/<file>} 경로를 도구 adapters.classify 와 같은 규칙으로 해석한다. */
    static Classification classifyPath(String path) {
        String[] parts = path.split("/");
        if (parts.length < 4) return new Classification(null, "", "UNRECOGNIZED_LAYOUT");
        for (int i = 0; i < parts.length - 3; i++)
            if (parts[i].contains(".")) return new Classification(null, "", "UNSUPPORTED_PATH");
        String group = String.join(".", Arrays.copyOfRange(parts, 0, parts.length - 3));
        return classify(group, parts[parts.length - 3], parts[parts.length - 2], parts[parts.length - 1]);
    }

    static Classification classify(String group, String artifact, String version, String name) {
        String excluded = secretOrState(name);
        if (excluded != null) return new Classification(null, "", excluded);
        if (name.startsWith(".")) return new Classification(null, "", "SECRET_OR_SETTINGS");
        if (isSnapshot(version)) return new Classification(null, "", "SNAPSHOT_NOT_SUPPORTED");
        for (String algorithm : CHECKSUM_EXTENSIONS)
            if (name.endsWith("." + algorithm)) return new Classification(null, "", "CHECKSUM_SIDECAR");
        String prefix = artifact + "-" + version;
        if (!name.startsWith(prefix)) return new Classification(null, "", "UNRECOGNIZED_FILE");
        String rest = name.substring(prefix.length());
        boolean signature = rest.endsWith(".asc");
        if (signature) rest = rest.substring(0, rest.length() - 4);
        String classifier, extension;
        if (rest.startsWith("-")) {
            String[] split = splitExtension(rest.substring(1));
            if (split == null || split[0].isEmpty()) return new Classification(null, "", "UNRECOGNIZED_FILE");
            classifier = split[0]; extension = split[1];
        } else if (rest.startsWith(".")) {
            String[] split = splitExtension(rest);
            if (split == null || !split[0].isEmpty()) return new Classification(null, "", "UNRECOGNIZED_FILE");
            classifier = ""; extension = split[1];
        } else return new Classification(null, "", "UNRECOGNIZED_FILE");
        String role;
        if (signature) { role = "SIGNATURE"; extension += ".asc"; }
        else if (!classifier.isEmpty()) role = "CLASSIFIED";
        else if (extension.equals("pom")) role = "POM";
        else if (extension.equals("module")) role = "MODULE";
        else role = "ARTIFACT";
        return new Classification(new Coordinates(group, artifact, version, classifier, extension), role, "");
    }

    private static String[] splitExtension(String body) {
        for (String multi : MULTI_EXTENSIONS)
            if (body.endsWith("." + multi)) return new String[]{body.substring(0, body.length() - multi.length() - 1), multi};
        int dot = body.lastIndexOf('.');
        if (dot < 0) return null;
        String extension = body.substring(dot + 1);
        if (!EXTENSION_SEGMENT.matcher(extension).matches()) return null;
        return new String[]{body.substring(0, dot), extension};
    }

    private static String secretOrState(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (SECRET_NAMES.contains(lower) || SECRET_SUFFIXES.stream().anyMatch(lower::endsWith) || lower.startsWith(".env"))
            return "SECRET_OR_SETTINGS";
        if (RESOLVER_STATE_NAMES.contains(lower) || lower.endsWith(".lastupdated")) return "LOCAL_RESOLVER_STATE";
        if (TEMP_SUFFIXES.stream().anyMatch(lower::endsWith)) return "TEMP_OR_LOCK";
        if (LOCAL_METADATA.matcher(name).matches()) return "LOCAL_METADATA";
        return null;
    }

    /** 버전 폴더마다 원본 POM 이 있어야 한다. 빈 POM 을 합성하지 않는다(도구 compute_missing_metadata 와 동일). */
    public static List<Map<String, Object>> missingMetadata(List<InventoryItem> inventory) {
        TreeMap<String, List<InventoryItem>> groups = new TreeMap<>();
        for (InventoryItem item : inventory)
            groups.computeIfAbsent(item.path().substring(0, item.path().lastIndexOf('/')), k -> new ArrayList<>()).add(item);
        List<Map<String, Object>> missing = new ArrayList<>();
        groups.forEach((directory, items) -> {
            if (items.stream().anyMatch(i -> i.role().equals("POM"))) return;
            Coordinates c = items.getFirst().coordinates();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("code", "MISSING_POM");
            entry.put("coordinates", Map.of("groupId", c.groupId(), "artifactId", c.artifactId(), "version", c.version()));
            entry.put("directory", directory);
            entry.put("files", items.stream().map(InventoryItem::path).sorted().toList());
            entry.put("detail", items.stream().anyMatch(i -> i.role().equals("MODULE"))
                ? "Gradle .module 은 있으나 원본 POM 이 없습니다" : "원본 POM 없이 파일만 있습니다(JAR-only). 빈 POM 을 만들지 않습니다");
            missing.add(entry);
        });
        return missing;
    }

    /** manifest.py canonical_bytes 와 같은 bytes: sort_keys, (",",":"), ensure_ascii. */
    public static String manifestHash(List<InventoryItem> inventory) {
        List<Object> items = new ArrayList<>();
        inventory.stream().sorted(Comparator.comparing(InventoryItem::path)).forEach(i -> {
            Map<String, Object> coordinates = new LinkedHashMap<>();
            coordinates.put("groupId", i.coordinates().groupId());
            coordinates.put("artifactId", i.coordinates().artifactId());
            coordinates.put("version", i.coordinates().version());
            coordinates.put("classifier", i.coordinates().classifier());
            coordinates.put("extension", i.coordinates().extension());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("path", i.path()); item.put("size", i.size()); item.put("sha256", i.sha256());
            item.put("coordinates", coordinates); item.put("role", i.role()); item.put("origins", i.origins());
            items.add(item);
        });
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("schemaVersion", SCHEMA_VERSION); body.put("format", FORMAT); body.put("inventory", items);
        return sha256(pythonJson(body));
    }

    private static String reportHash(Map<?, ?> data, Map<?, ?> counts) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("manifestHash", data.get("manifestHash"));
        body.put("status", data.get("status"));
        body.put("missingMetadata", data.get("missingMetadata"));
        body.put("omissions", data.get("omissions"));
        body.put("omissionsByReason", counts.get("omissionsByReason"));
        body.put("omissionsTruncated", counts.get("omissionsTruncated"));
        body.put("unresolvedReferences", data.get("unresolvedReferences"));
        body.put("unresolvedReferencesTotal", counts.get("unresolvedReferences"));
        return sha256(pythonJson(body));
    }

    /** Python {@code json.dumps(v, sort_keys=True, separators=(",",":"), ensure_ascii=True)} 와 같은 문자열. */
    static String pythonJson(Object value) {
        StringBuilder out = new StringBuilder();
        write(out, value);
        return out.toString();
    }

    private static void write(StringBuilder out, Object value) {
        if (value == null) out.append("null");
        else if (value instanceof Boolean b) out.append(b ? "true" : "false");
        else if (value instanceof Integer || value instanceof Long || value instanceof BigInteger || value instanceof Short)
            out.append(value);
        else if (value instanceof Number) throw schema("manifest 에 실수 값이 있습니다. 도구가 만든 원본이 아닙니다.");
        else if (value instanceof String s) quote(out, s);
        else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) { if (i > 0) out.append(','); write(out, list.get(i)); }
            out.append(']');
        } else if (value instanceof Map<?, ?> map) {
            TreeMap<String, Object> sorted = new TreeMap<>();
            map.forEach((k, v) -> {
                if (!(k instanceof String key)) throw schema("manifest 객체 키가 문자열이 아닙니다.");
                sorted.put(key, v);
            });
            out.append('{');
            boolean first = true;
            for (var entry : sorted.entrySet()) {
                if (!first) out.append(',');
                first = false;
                quote(out, entry.getKey()); out.append(':'); write(out, entry.getValue());
            }
            out.append('}');
        } else throw schema("manifest 값 형식이 올바르지 않습니다.");
    }

    private static void quote(StringBuilder out, String s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\b' -> out.append("\\b");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20 || c > 0x7e) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static String hex(Object value, String name) {
        if (!(value instanceof String s) || !SHA256.matcher(s).matches()) throw schema(name + " 이 없거나 형식이 올바르지 않습니다.");
        return s;
    }

    private static ManifestException schema(String message) { return new ManifestException("VERIFY_SCHEMA", message); }
    private static ManifestException fail(String code, String message) { return new ManifestException(code, message); }
}
