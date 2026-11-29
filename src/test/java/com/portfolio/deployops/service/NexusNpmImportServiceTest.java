package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayInputStream;
import java.net.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class NexusNpmImportServiceTest {
    @TempDir Path temp;
    DependencyImportHarness h;
    HttpServer npm;
    final ObjectMapper json=new ObjectMapper();
    final Map<String,Object> versions=new HashMap<>();
    final Map<String,byte[]> tarballs=new HashMap<>();
    final AtomicInteger puts=new AtomicInteger();
    volatile boolean loseResponse;
    byte[] raw;
    String base;
    @BeforeEach void setup() throws Exception {
        h=new DependencyImportHarness(temp); raw=NpmRegistryProtocolHttpTest.tgz("@scope/demo","1.0.0");
        npm=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);base="http://127.0.0.1:"+npm.getAddress().getPort();
        npm.createContext("/",exchange->{
            String path=exchange.getRequestURI().getPath();Object body;int status=200;
            if(path.equals("/service/rest/v1/repositories")) body=List.of(Map.of("name","npm-hosted","format","npm","type","hosted"));
            else if(path.equals("/service/rest/v1/repositories/npm/hosted/npm-hosted")) body=Map.of("name","npm-hosted","online",true,"storage",Map.of("writePolicy","ALLOW_ONCE"));
            else if(path.equals("/service/rest/v1/components")) body=Map.of("items",List.of());
            else if(exchange.getRequestMethod().equals("PUT")) {
                puts.incrementAndGet(); Map<?,?> submitted=json.readValue(exchange.getRequestBody(),Map.class);
                ((Map<?,?>)submitted.get("versions")).forEach((key,value)->versions.put(key.toString(),value));
                ((Map<?,?>)submitted.get("_attachments")).forEach((key,value)->tarballs.put(key.toString(),Base64.getDecoder().decode(((Map<?,?>)value).get("data").toString())));
                if(loseResponse){exchange.sendResponseHeaders(502,-1);exchange.close();return;}
                body=Map.of();
            } else if(path.contains("/-/")) {
                byte[] bytes=tarballs.get(path.substring(path.indexOf("/-/")+3));
                if(bytes==null){status=404;bytes=new byte[0];}
                exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();return;
            } else body=Map.of("versions",versions);
            byte[] bytes=json.writeValueAsBytes(body);exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);exchange.close();
        });npm.start();
        h.settings.put("nexus.url",base);h.settings.put("nexus.dependency.1.npm-hosted","npm-hosted");
    }
    @AfterEach void close(){h.close();npm.stop(0);}
    static String sri(String algorithm,byte[] bytes) throws Exception {
        return algorithm.toLowerCase().replace("-","")+"-"+Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance(algorithm).digest(bytes));
    }
    String manifest(byte[] bytes) throws Exception { return manifest(bytes,sri("SHA-512",bytes)); }
    String manifest(byte[] bytes,String integrity) throws Exception {
        var item=Map.of("path","@scope/demo/1.0.0/package.tgz","name","@scope/demo","version","1.0.0","size",bytes.length,
            "sha256",FakeNexus.digest("SHA-256",bytes),"integrity",integrity,
            "resolved","https://registry.npmjs.org/@scope/demo/-/demo-1.0.0.tgz","lockEntries",List.of("node_modules/@scope/demo"));
        Map<String,Object> data=new LinkedHashMap<>();data.put("schemaVersion",1);data.put("format","npm");
        data.put("lock",Map.of("file","package-lock.json","manager","npm@10.9.2","sha256","a".repeat(64)));data.put("target","linux-x64-glibc");
        data.put("inventory",List.of(item));data.put("issues",List.of());data.put("omissions",List.of());
        String hash=NexusDependencyManifestService.sha256(NexusDependencyManifestService.pythonJson(data));
        data.put("manifestHash",hash);data.put("collectorVersion","1.0.0");data.put("status","COMPLETE");return json.writeValueAsString(data);
    }
    String receive(byte[] bytes) throws Exception { return receive(bytes,manifest(bytes)); }
    String receive(byte[] bytes,String manifest) throws Exception {
        var requester=h.operator(10);var view=h.service.create(1L,manifest,requester);
        var item=h.db.imports.items(view.batchId()).getFirst();var session=h.service.itemUpload(1L,view.batchId(),item.getId(),requester);
        h.uploads.chunk(session.getId(),1L,10L,0,bytes.length,new ByteArrayInputStream(bytes));
        return view.batchId();
    }
    @Test void npmUsesExistingApprovalAndChunkPipelineThenSkipsIdenticalReimport() throws Exception {
        for(int attempt=0;attempt<2;attempt++) {
            String id=receive(raw);var requester=h.operator(10);var report=h.service.finalizeReception(1L,id,requester);
            assertThat(report.batch().status()).isEqualTo("READY_FOR_APPROVAL");assertThat(puts).hasValue(attempt==0?0:1);
            h.service.requestApproval(1L,id,report.batch().manifestHash(),"npm 반입",requester);
            assertThatThrownBy(()->h.service.approve(1L,id,report.batch().preflightHash(),requester)).hasMessageContaining("403");
            h.approveWithoutRunning(id,h.approver(20));h.executor.executeApproved(id);
            assertThat(h.db.batchStatus(id)).isEqualTo("COMPLETED");assertThat(puts).hasValue(1);
        }
        assertThat(tarballs.values()).singleElement().isEqualTo(raw);
    }
    @Test void packageJsonIdentityMismatchCannotBecomeApprovable() throws Exception {
        byte[] wrong=NpmRegistryProtocolHttpTest.tgz("other","1.0.0");
        String id=receive(wrong);var report=h.service.finalizeReception(1L,id,h.operator(10));
        assertThat(report.batch().status()).isEqualTo("BLOCKED");assertThat(puts).hasValue(0);
    }
    // --- Task 10 보완(2026-11-22) ---

    /** 다른 bytes 가 이미 같은 name@version 으로 있으면 사전검사에서 멈추고 PUT 하지 않는다. */
    @Test void sameVersionWithDifferentBytesStopsAtPreflightWithoutPublishing() throws Exception {
        byte[] other=NpmRegistryProtocolHttpTest.tgz("@scope/demo","1.0.0","package/./package.json");
        assertThat(other).isNotEqualTo(raw);
        tarballs.put("demo-1.0.0.tgz",other);
        versions.put("1.0.0",Map.of("name","@scope/demo","version","1.0.0","dist",Map.of(
            "tarball",base+"/repository/npm-hosted/@scope/demo/-/demo-1.0.0.tgz","integrity",sri("SHA-512",other))));
        String id=receive(raw);var report=h.service.finalizeReception(1L,id,h.operator(10));
        assertThat(report.batch().status()).isEqualTo("BLOCKED");
        assertThat(h.db.imports.items(id)).singleElement().satisfies(item->assertThat(item.getAction()).isEqualTo("CONFLICT"));
        assertThat(puts).hasValue(0);assertThat(tarballs.get("demo-1.0.0.tgz")).isEqualTo(other);
    }

    /** 게시 응답 유실 → VERIFY_REQUIRED → 결과 확인은 조회만 하고 재 PUT 없이 완료로 확정한다. */
    @Test void lostPublishResponseIsReconciledByReadbackWithoutSecondPut() throws Exception {
        loseResponse=true;
        String id=receive(raw);var requester=h.operator(10);var report=h.service.finalizeReception(1L,id,requester);
        h.service.requestApproval(1L,id,report.batch().manifestHash(),"npm 반입",requester);
        h.approveWithoutRunning(id,h.approver(20));h.executor.executeApproved(id);
        assertThat(h.db.batchStatus(id)).isEqualTo("VERIFY_REQUIRED");assertThat(puts).hasValue(1);
        loseResponse=false;
        h.reconciler.reconcile(id);
        assertThat(h.db.batchStatus(id)).isEqualTo("COMPLETED");assertThat(puts).hasValue(1);
        assertThat(tarballs.values()).singleElement().isEqualTo(raw);
    }

    /** package-lock 에는 "sha512-… sha1-…" 처럼 여러 SRI 가 올 수 있다. 가장 강한 값으로 대조한다. */
    @Test void multipleIntegrityTokensAreAcceptedAndTheStrongestMustMatch() throws Exception {
        String id=receive(raw,manifest(raw,sri("SHA-512",raw)+" "+sri("SHA-1",raw)));
        assertThat(h.service.finalizeReception(1L,id,h.operator(10)).batch().status()).isEqualTo("READY_FOR_APPROVAL");
        byte[] other=NpmRegistryProtocolHttpTest.tgz("@scope/demo","1.0.0","package/./package.json");
        String bad=receive(raw,manifest(raw,sri("SHA-512",other)+" "+sri("SHA-1",raw)));
        assertThat(h.service.finalizeReception(1L,bad,h.operator(10)).batch().status()).isEqualTo("BLOCKED");
        assertThat(puts).hasValue(0);
    }
}