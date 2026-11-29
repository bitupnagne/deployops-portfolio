package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class NpmRegistryProtocolHttpTest {
    @TempDir Path temp;
    HttpServer server;
    String base;
    final ObjectMapper json = new ObjectMapper();
    final Map<String, Map<String,Object>> versions = new HashMap<>();
    final Map<String, byte[]> tarballs = new HashMap<>();
    final Map<String,String> tags = new HashMap<>();
    final AtomicInteger puts = new AtomicInteger();
    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        base = "http://127.0.0.1:" + server.getAddress().getPort() + "/repository/npm-hosted/";
        server.createContext("/repository/npm-hosted/", exchange -> {
            byte[] result; int status = 200;
            String path = exchange.getRequestURI().getRawPath().substring("/repository/npm-hosted/".length());
            if (exchange.getRequestMethod().equals("PUT")) {
                puts.incrementAndGet();
                Map<?,?> root = json.readValue(exchange.getRequestBody(), Map.class);
                if (!(root.get("dist-tags") instanceof Map<?,?> incomingTags) || incomingTags.isEmpty()) {
                    exchange.sendResponseHeaders(500,-1);exchange.close();return;
                }
                incomingTags.forEach((key,value)->tags.put(key.toString(),value.toString()));
                Map<?,?> submitted = (Map<?,?>) root.get("versions");
                for (var entry : submitted.entrySet()) versions.put(entry.getKey().toString(), (Map<String,Object>) entry.getValue());
                Map<?,?> attachments = (Map<?,?>) root.get("_attachments");
                for (var entry : attachments.entrySet()) tarballs.put(entry.getKey().toString(), Base64.getDecoder().decode((String)((Map<?,?>)entry.getValue()).get("data")));
                result = "{}".getBytes();
            } else if (path.contains("/-/")) {
                String file = URLDecoder.decode(path.substring(path.indexOf("/-/") + 3), StandardCharsets.UTF_8);
                result = tarballs.get(file);
                if (result == null) { status = 404; result = new byte[0]; }
            } else {
                result = json.writeValueAsBytes(Map.of("versions", versions));
            }
            exchange.sendResponseHeaders(status, result.length); exchange.getResponseBody().write(result); exchange.close();
        }); server.start();
    }
    @AfterEach void stop() { server.stop(0); }

    static byte[] tgz(String name, String version) throws Exception {
        return tgz(name,version,"package/package.json");
    }
    static byte[] tgz(String name,String version,String metadataPath) throws Exception {
        byte[] metadata = ("{\"name\":\"" + name + "\",\"version\":\"" + version + "\",\"scripts\":{\"postinstall\":\"exit 97\"}}").getBytes(StandardCharsets.UTF_8);
        byte[] header = new byte[512];
        byte[] filename = metadataPath.getBytes(StandardCharsets.US_ASCII); System.arraycopy(filename,0,header,0,filename.length);
        byte[] size = String.format("%011o", metadata.length).getBytes(StandardCharsets.US_ASCII); System.arraycopy(size,0,header,124,size.length);
        header[156] = '0'; Arrays.fill(header,148,156,(byte)' ');
        int checksum = 0; for (byte b:header) checksum += b & 255;
        byte[] sum = String.format("%06o\0 ",checksum).getBytes(StandardCharsets.US_ASCII); System.arraycopy(sum,0,header,148,8);
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        try (var gzip = new GZIPOutputStream(result)) { gzip.write(header); gzip.write(metadata); gzip.write(new byte[(512-metadata.length%512)%512 + 1024]); }
        return result.toByteArray();
    }

    @Test void scopedPublicationPreservesOriginalBytesAndOtherVersionsAndReadbackDetectsConflict() throws Exception {
        var client = new NpmRegistryProtocolAdapter(URI.create(base), "");
        var path = temp.resolve("input.tgz"); byte[] raw = tgz("@scope/demo", "1.0.0"); Files.write(path, raw);
        versions.put("0.9.0", Map.of("name","@scope/demo","version","0.9.0"));
        tags.put("latest","0.9.0");
        assertThat(client.remote("@scope/demo", "1.0.0", () -> {})).isNull();
        client.publish(path, "@scope/demo", "1.0.0", () -> {});
        assertThat(puts).hasValue(1);
        assertThat(versions).containsKeys("0.9.0", "1.0.0");
        assertThat(tags).containsEntry("latest","0.9.0").containsValue("1.0.0");
        assertThat(tarballs.values()).singleElement().isEqualTo(raw);
        assertThat(client.remote("@scope/demo", "1.0.0", () -> {}).get("sha256"))
            .isEqualTo(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)));
        assertThatThrownBy(() -> client.publish(path, "@scope/demo", "1.0.0", () -> {})).hasMessageContaining("ALREADY_EXISTS");
        assertThat(puts).hasValue(1);
        tarballs.replaceAll((key,value) -> new byte[]{1,2,3});
        assertThatThrownBy(() -> client.remote("@scope/demo", "1.0.0", () -> {})).hasMessageContaining("INTEGRITY");
    }

    @Test void identityMismatchAndForeignTarballUrlNeverPublishOrLeakAuthorization() throws Exception {
        var client = new NpmRegistryProtocolAdapter(URI.create(base), "Basic test-only");
        Path path = temp.resolve("input.tgz"); Files.write(path, tgz("demo", "1.0.0"));
        assertThatThrownBy(() -> client.publish(path, "other", "1.0.0", () -> {})).hasMessageContaining("IDENTITY");
        versions.put("1.0.0", Map.of("name","demo","version","1.0.0","dist",Map.of("tarball","http://example.invalid/leak")));
        assertThatThrownBy(() -> client.remote("demo", "1.0.0", () -> {})).hasMessageContaining("TARBALL_URL");
        assertThat(puts).hasValue(0);
    }

    @Test void legacyTypesSingleRootIsAcceptedButTraversalAndNestedMetadataAreRejected() throws Exception {
        Path path=temp.resolve("legacy.tgz");Files.write(path,tgz("@types/react","18.3.0","react v18.3/package.json"));
        assertThat(NpmRegistryProtocolAdapter.metadata(path).get("name")).isEqualTo("@types/react");
        Files.write(path,tgz("demo","1.0.0","package/./package.json"));
        assertThat(NpmRegistryProtocolAdapter.metadata(path).get("name")).isEqualTo("demo");
        for(String metadataPath:List.of("../package/package.json","/package/package.json","package/node_modules/other/package.json")) {
            Files.write(path,tgz("demo","1.0.0",metadataPath));
            assertThatThrownBy(()->NpmRegistryProtocolAdapter.metadata(path)).isInstanceOf(java.io.IOException.class);
        }
    }
}
