package com.portfolio.deployops.service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import tools.jackson.databind.ObjectMapper;

/**
 * Nexus 3 의 반입·보관함 API 를 흉내 내는 로컬 HTTP 서버. hosted 는 ALLOW_ONCE(기존 경로 PUT=400)이다.
 * 실제 Nexus 와 같은 응답 모양(components/search/assets, checksum·fileSize)을 쓰며 PUT·DELETE 횟수를 센다.
 */
final class FakeNexus implements AutoCloseable {
    enum PutFault { NONE, LOSE_RESPONSE_AFTER_STORE, FAIL_WITHOUT_STORE, DENY }
    final String repository;
    final Map<String, byte[]> assets = new ConcurrentHashMap<>();
    final Map<String, AtomicInteger> puts = new ConcurrentHashMap<>();
    final AtomicInteger deletes = new AtomicInteger();
    final AtomicInteger componentGets = new AtomicInteger();
    volatile Function<String, PutFault> putFault = path -> PutFault.NONE;
    volatile boolean loseDeleteResponse;
    /** path → 강제 응답 코드(예: 403·500). null 이면 정상. */
    volatile Function<String, Integer> getFault = path -> null;
    volatile java.util.function.Consumer<String> onGet = path -> {};
    volatile boolean listForbidden;
    volatile int pageSize = 50;
    volatile String writePolicy = "ALLOW_ONCE";
    final Map<String, String> lastModified = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final ObjectMapper json = new ObjectMapper();

    FakeNexus(String repository) throws Exception {
        this.repository = repository;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/repository/", this::content);
        server.createContext("/service/rest/v1/", this::rest);
        server.start();
    }

    String base() { return "http://127.0.0.1:" + server.getAddress().getPort(); }
    int puts(String path) { var c = puts.get(path); return c == null ? 0 : c.get(); }
    int totalPuts() { return puts.values().stream().mapToInt(AtomicInteger::get).sum(); }
    int bodyPuts() {
        return puts.entrySet().stream().filter(e -> !e.getKey().matches(".*\\.(sha1|md5|sha256)$")).mapToInt(e -> e.getValue().get()).sum();
    }
    void put(String path, byte[] bytes) { assets.put(path, bytes); lastModified.put(path, "2026-01-01T00:00:00.000+00:00"); }

    private void content(HttpExchange exchange) throws java.io.IOException {
        try {
            String prefix = "/repository/" + repository + "/";
            String raw = exchange.getRequestURI().getRawPath();
            if (!raw.startsWith(prefix)) { exchange.sendResponseHeaders(404, -1); return; }
            String path = URLDecoder.decode(raw.substring(prefix.length()), StandardCharsets.UTF_8);
            switch (exchange.getRequestMethod()) {
                case "PUT" -> {
                    puts.computeIfAbsent(path, k -> new AtomicInteger()).incrementAndGet();
                    byte[] body = exchange.getRequestBody().readAllBytes();
                    PutFault fault = putFault.apply(path);
                    if (fault == PutFault.FAIL_WITHOUT_STORE) { exchange.sendResponseHeaders(500, -1); return; }
                    if (fault == PutFault.DENY) { exchange.sendResponseHeaders(403, -1); return; }
                    if (assets.containsKey(path) && "ALLOW_ONCE".equals(writePolicy)) { exchange.sendResponseHeaders(400, -1); return; }
                    put(path, body);
                    exchange.sendResponseHeaders(fault == PutFault.LOSE_RESPONSE_AFTER_STORE ? 502 : 201, -1);
                }
                case "HEAD" -> exchange.sendResponseHeaders(assets.containsKey(path) ? 200 : 404, -1);
                case "GET" -> {
                    onGet.accept(path);
                    Integer forced = getFault.apply(path);
                    if (forced != null) { exchange.sendResponseHeaders(forced, -1); return; }
                    byte[] bytes = assets.get(path);
                    if (bytes == null) { exchange.sendResponseHeaders(404, -1); return; }
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var out = exchange.getResponseBody()) { out.write(bytes); }
                }
                default -> exchange.sendResponseHeaders(405, -1);
            }
        } finally { exchange.close(); }
    }

    private void rest(HttpExchange exchange) throws java.io.IOException {
        try {
            String path = exchange.getRequestURI().getPath().substring("/service/rest/v1/".length());
            Map<String, String> query = query(exchange.getRequestURI().getRawQuery());
            Object body;
            int status = 200;
            if (path.equals("repositories")) {
                body = List.of(Map.of("name", repository, "format", "maven2", "type", "hosted", "url", base() + "/repository/" + repository));
            } else if (path.equals("repositories/maven/hosted/" + repository)) {
                body = Map.of("name", repository, "online", true, "storage", Map.of("writePolicy", writePolicy),
                    "maven", Map.of("versionPolicy", "RELEASE"));
            } else if (path.equals("components") || path.equals("search")) {
                if (listForbidden) { exchange.sendResponseHeaders(403, -1); return; }
                if (!repository.equals(query.get("repository"))) { body = Map.of("items", List.of(), "continuationToken", ""); }
                else {
                    List<Map<String, Object>> all = components().stream().filter(c -> matches(c, query)).toList();
                    int start = query.containsKey("continuationToken") ? Integer.parseInt(query.get("continuationToken")) : 0;
                    int end = Math.min(all.size(), start + pageSize);
                    Map<String, Object> page = new LinkedHashMap<>();
                    page.put("items", all.subList(Math.min(start, all.size()), end));
                    page.put("continuationToken", end < all.size() ? String.valueOf(end) : null);
                    body = page;
                }
            } else if (path.startsWith("components/")) {
                String id = path.substring("components/".length());
                componentGets.incrementAndGet();
                var match = components().stream().filter(c -> id.equals(c.get("id"))).findFirst();
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    deletes.incrementAndGet();
                    if (match.isEmpty()) { exchange.sendResponseHeaders(404, -1); return; }
                    for (Object asset : (List<?>) match.get().get("assets")) assets.remove(((String) ((Map<?, ?>) asset).get("path")).substring(1));
                    exchange.sendResponseHeaders(loseDeleteResponse ? 502 : 204, -1); return;
                }
                if (match.isEmpty()) { exchange.sendResponseHeaders(404, -1); return; }
                body = match.get();
            } else if (path.startsWith("assets/")) {
                String id = path.substring("assets/".length());
                String assetPath = new String(Base64.getUrlDecoder().decode(id), StandardCharsets.UTF_8);
                if ("DELETE".equals(exchange.getRequestMethod())) {
                    deletes.incrementAndGet();
                    if (assets.remove(assetPath) == null) { exchange.sendResponseHeaders(404, -1); return; }
                    exchange.sendResponseHeaders(loseDeleteResponse ? 502 : 204, -1); return;
                }
                if (!assets.containsKey(assetPath)) { exchange.sendResponseHeaders(404, -1); return; }
                body = asset(assetPath);
            } else { exchange.sendResponseHeaders(404, -1); return; }
            byte[] bytes = json.writeValueAsBytes(body);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) { out.write(bytes); }
        } catch (Exception e) {
            exchange.sendResponseHeaders(500, -1);
        } finally { exchange.close(); }
    }

    private boolean matches(Map<String, Object> component, Map<String, String> query) {
        if (query.containsKey("group") && !query.get("group").equals(component.get("group"))) return false;
        if (query.containsKey("name") && !query.get("name").equals(component.get("name"))) return false;
        if (query.containsKey("version") && !query.get("version").equals(component.get("version"))) return false;
        if (query.containsKey("q")) {
            String q = query.get("q");
            return q.equals(component.get("group")) || q.equals(component.get("name")) || q.equals(component.get("version"));
        }
        return true;
    }

    List<Map<String, Object>> components() {
        TreeMap<String, List<String>> byVersion = new TreeMap<>();
        for (String path : assets.keySet()) {
            String[] parts = path.split("/");
            if (parts.length < 4 || parts[parts.length - 1].startsWith("maven-metadata")) continue;
            byVersion.computeIfAbsent(path.substring(0, path.lastIndexOf('/')), k -> new ArrayList<>()).add(path);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        byVersion.forEach((directory, paths) -> {
            String[] parts = directory.split("/");
            String version = parts[parts.length - 1], name = parts[parts.length - 2];
            String group = String.join(".", Arrays.copyOfRange(parts, 0, parts.length - 2));
            Map<String, Object> component = new LinkedHashMap<>();
            component.put("id", id(repository + ":" + directory));
            component.put("repository", repository); component.put("format", "maven2");
            component.put("group", group); component.put("name", name); component.put("version", version);
            component.put("assets", paths.stream().sorted().map(this::asset).toList());
            out.add(component);
        });
        return out;
    }

    Map<String, Object> asset(String path) {
        byte[] bytes = assets.get(path);
        Map<String, Object> asset = new LinkedHashMap<>();
        asset.put("downloadUrl", base() + "/repository/" + repository + "/" + path);
        asset.put("path", "/" + path);
        asset.put("id", Base64.getUrlEncoder().withoutPadding().encodeToString(path.getBytes(StandardCharsets.UTF_8)));
        asset.put("repository", repository); asset.put("format", "maven2");
        asset.put("checksum", Map.of("sha256", digest("SHA-256", bytes), "sha1", digest("SHA-1", bytes), "md5", digest("MD5", bytes)));
        asset.put("fileSize", bytes.length);
        asset.put("lastModified", lastModified.getOrDefault(path, "2026-01-01T00:00:00.000+00:00"));
        asset.put("blobCreated", lastModified.getOrDefault(path, "2026-01-01T00:00:00.000+00:00"));
        return asset;
    }

    static String id(String text) { return Base64.getUrlEncoder().withoutPadding().encodeToString(("c:" + text).getBytes(StandardCharsets.UTF_8)); }

    static String digest(String algorithm, byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(bytes)); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null) return out;
        for (String part : raw.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0) out.put(URLDecoder.decode(part.substring(0, eq), StandardCharsets.UTF_8), URLDecoder.decode(part.substring(eq + 1), StandardCharsets.UTF_8));
        }
        return out;
    }

    @Override public void close() { server.stop(0); }
}
