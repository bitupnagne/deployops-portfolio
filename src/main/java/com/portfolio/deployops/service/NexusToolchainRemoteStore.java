package com.portfolio.deployops.service;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 설정된 내부 Nexus(RAW)와 내부 registry 만 읽는다. 사용자 입력 URL 은 받지 않는다.
 * 모든 판정은 실제로 받은 bytes 를 다시 hash 한 값으로 한다(서버가 주는 checksum·digest header 만 믿지 않는다).
 */
@Component
public class NexusToolchainRemoteStore implements ToolchainRemoteStore {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    static final Pattern REPOSITORY_NAME = Pattern.compile("[A-Za-z0-9_-][A-Za-z0-9._-]{0,59}");
    static final Pattern RELATIVE_PATH = Pattern.compile("[A-Za-z0-9._+-]{1,128}(/[A-Za-z0-9._+-]{1,128}){0,15}");
    static final Pattern IMAGE_REPOSITORY = Pattern.compile("[a-z0-9-]+(\\.[a-z0-9-]+)*(:[0-9]{1,5})?(/[a-z0-9][a-z0-9._-]{0,63}){1,6}");
    private static final String MANIFEST_ACCEPT = "application/vnd.docker.distribution.manifest.v2+json,"
        + "application/vnd.oci.image.manifest.v1+json,application/vnd.docker.distribution.manifest.list.v2+json,"
        + "application/vnd.oci.image.index.v1+json";
    private static final long CONFIG_MAX = 1024 * 1024, MANIFEST_MAX = 1024 * 1024;
    private final SystemSettingService settings;
    private final ObjectMapper json = new ObjectMapper();

    public NexusToolchainRemoteStore(SystemSettingService settings) { this.settings = settings; }

    private String nexusUrl() {
        String url = settings.get("nexus.url", "").trim().replaceAll("/$", "");
        if (url.isBlank()) throw new IllegalStateException("통합설정에 Nexus URL 이 없습니다.");
        return url;
    }

    private HttpRequest.Builder authorized(String url, int seconds) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(seconds));
        String user = settings.get("nexus.user", "").trim(), pass = settings.get("nexus.pass", "");
        if (!user.isBlank() && pass != null && !pass.isBlank())
            builder.header("Authorization", "Basic " + Base64.getEncoder()
                .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8)));
        return builder;
    }

    static void assertRawLocation(String repository, String path) {
        if (repository == null || !REPOSITORY_NAME.matcher(repository).matches() || repository.equals(".") || repository.equals(".."))
            throw new IllegalArgumentException("RAW 저장소 이름이 올바르지 않습니다.");
        if (path == null || !RELATIVE_PATH.matcher(path).matches() || Arrays.stream(path.split("/")).anyMatch(s -> s.equals(".") || s.equals("..")))
            throw new IllegalArgumentException("RAW 상대경로가 올바르지 않습니다(영문·숫자·._+- 와 / 만, .. 금지).");
    }

    @Override
    public RawReadback readRaw(String repository, String path) throws Exception {
        assertRawLocation(repository, path);
        String suffix = String.join("/", Arrays.stream(path.split("/"))
            .map(s -> URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20")).toList());
        HttpResponse<InputStream> response = HTTP.send(authorized(nexusUrl() + "/repository/" + repository + "/" + suffix, 600)
            .GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200) throw new IllegalStateException("RAW 재료 조회 실패: HTTP " + response.statusCode());
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            long size = 0;
            int read;
            while ((read = in.read(buffer)) != -1) { digest.update(buffer, 0, read); size += read; }
            return new RawReadback(HexFormat.of().formatHex(digest.digest()), size);
        }
    }

    /** "host[:port]" — nexus.registry 의 host·port. 다른 registry 는 허용하지 않는다. */
    private String allowedRegistry() {
        String registry = settings.get("nexus.registry", "").trim().replaceAll("^https?://", "").replaceAll("/$", "");
        if (registry.isBlank()) throw new IllegalStateException("연동 설정에 Nexus Registry 주소가 없습니다.");
        return registry.toLowerCase(Locale.ROOT);
    }

    @Override
    public void assertInternalRepository(String repository) {
        if (repository == null || !IMAGE_REPOSITORY.matcher(repository).matches())
            throw new IllegalArgumentException("이미지 저장소 이름이 올바르지 않습니다(registry host/경로).");
        String host = repository.substring(0, repository.indexOf('/'));
        if (!host.equals(allowedRegistry()))
            throw new IllegalArgumentException("허용된 내부 registry(" + allowedRegistry() + ")의 이미지만 사용할 수 있습니다.");
    }

    private String registryApi(String repository) {
        assertInternalRepository(repository);
        String override = settings.get("nexus.registry.api-url", "").trim().replaceAll("/$", "");
        String scheme = nexusUrl().startsWith("http://") ? "http" : "https";
        String base = override.isBlank() ? scheme + "://" + allowedRegistry() : (override.contains("://") ? override : scheme + "://" + override);
        return base + "/v2/" + repository.substring(repository.indexOf('/') + 1);
    }

    @Override
    public String tagDigest(String repository, String tag) throws Exception {
        if (tag == null || !tag.matches("[A-Za-z0-9_][A-Za-z0-9._-]{0,127}")) throw new IllegalArgumentException("이미지 tag 가 올바르지 않습니다.");
        HttpResponse<Void> response = HTTP.send(authorized(registryApi(repository) + "/manifests/" + tag, 20)
            .method("HEAD", HttpRequest.BodyPublishers.noBody()).header("Accept", MANIFEST_ACCEPT).build(),
            HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() == 404) return null;
        if (response.statusCode() != 200) throw new IllegalStateException("registry tag 조회 실패: HTTP " + response.statusCode());
        String digest = response.headers().firstValue("Docker-Content-Digest").orElse("");
        if (!digest.matches("sha256:[0-9a-f]{64}")) throw new IllegalStateException("registry 가 검증 가능한 digest 를 주지 않았습니다.");
        return digest;
    }

    @Override
    public ManifestInfo inspect(String repository, String manifestDigest) throws Exception {
        if (manifestDigest == null || !manifestDigest.matches("sha256:[0-9a-f]{64}")) throw new IllegalArgumentException("manifest digest 형식이 올바르지 않습니다.");
        String api = registryApi(repository);
        HttpResponse<InputStream> response = HTTP.send(authorized(api + "/manifests/" + manifestDigest, 30)
            .header("Accept", MANIFEST_ACCEPT).GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        byte[] manifestBytes;
        try (InputStream in = response.body()) {
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200) throw new IllegalStateException("registry manifest 조회 실패: HTTP " + response.statusCode());
            manifestBytes = in.readNBytes((int) MANIFEST_MAX + 1);
        }
        if (manifestBytes.length > MANIFEST_MAX) throw new IllegalStateException("manifest 가 너무 큽니다.");
        if (!("sha256:" + sha256(manifestBytes)).equals(manifestDigest)) throw new IllegalStateException("manifest 내용이 digest 와 다릅니다.");
        JsonNode manifest = json.readTree(manifestBytes);
        String mediaType = manifest.path("mediaType").asString("");
        if (manifest.has("manifests")) throw new MultiPlatformIndexException();
        String configDigest = manifest.path("config").path("digest").asString("");
        if (!configDigest.matches("sha256:[0-9a-f]{64}")) throw new IllegalStateException("manifest 에 config digest 가 없습니다.");
        HttpResponse<InputStream> blob = HTTP.send(authorized(api + "/blobs/" + configDigest, 30).GET().build(),
            HttpResponse.BodyHandlers.ofInputStream());
        byte[] config;
        try (InputStream in = blob.body()) {
            if (blob.statusCode() != 200) throw new IllegalStateException("registry config 조회 실패: HTTP " + blob.statusCode());
            config = in.readNBytes((int) CONFIG_MAX + 1);
        }
        if (config.length > CONFIG_MAX) throw new IllegalStateException("image config 가 너무 큽니다.");
        if (!("sha256:" + sha256(config)).equals(configDigest)) throw new IllegalStateException("image config 내용이 digest 와 다릅니다.");
        JsonNode node = json.readTree(config);
        Map<String, String> labels = new TreeMap<>();
        JsonNode labelNode = node.path("config").path("Labels");
        if (labelNode.isObject()) labelNode.properties().forEach(e -> labels.put(e.getKey(), e.getValue().asString("")));
        return new ManifestInfo(manifestDigest, mediaType, configDigest, node.path("os").asString(""),
            node.path("architecture").asString(""), labels);
    }

    static String sha256(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
