package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import static com.portfolio.deployops.service.DependencyImportHarness.*;

import com.portfolio.deployops.domain.UserRole;
import com.portfolio.deployops.service.NexusDependencyDeleteService.DeleteTargetForm;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/** npm 삭제도 실제 HTTP/H2/CAS를 거친다. component 부재만으로 metadata/tarball 잔존을 완료로 오인하지 않는다. */
class NexusNpmDeleteServiceTest {
    static final String REPO="npm-hosted",ID="npm-version-one",NAME="@scope/demo",VERSION="1.0.0";
    static final String ASSET="npm-asset-one",PATH="@scope/demo/-/demo-1.0.0.tgz";
    @TempDir Path temp;
    DependencyImportHarness h;
    HttpServer server;
    final ObjectMapper json=new ObjectMapper();
    final AtomicInteger deletes=new AtomicInteger();
    boolean componentPresent=true,versionPresent=true,assetPresent=true,readFailure=false,leaveOrphan=false;
    boolean missingChecksums=false;
    String metadataPath=PATH;
    Long reportedSize;
    String created="2026-01-01T00:00:00Z";
    byte[] raw;
    String base;
    @BeforeEach void setup()throws Exception{
        h=new DependencyImportHarness(temp);raw=NpmRegistryProtocolHttpTest.tgz(NAME,VERSION);
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);base="http://127.0.0.1:"+server.getAddress().getPort();
        server.createContext("/",exchange->{
            try{
                String path=exchange.getRequestURI().getPath();Object body=null;int status=200;
                if(path.equals("/service/rest/v1/repositories"))body=List.of(Map.of("name",REPO,"format","npm","type","hosted"));
                else if(path.equals("/service/rest/v1/repositories/npm/hosted/"+REPO))body=Map.of("name",REPO,"online",true,"storage",Map.of("writePolicy","ALLOW_ONCE"));
                else if(path.equals("/service/rest/v1/components"))body=Map.of("items",componentPresent?List.of(component()):List.of());
                else if(path.equals("/service/rest/v1/components/"+ID)){
                    if(exchange.getRequestMethod().equals("DELETE")){
                        deletes.incrementAndGet();componentPresent=false;
                        if(!leaveOrphan){versionPresent=false;assetPresent=false;}
                        exchange.sendResponseHeaders(204,-1);return;
                    }
                    if(readFailure)status=503;else if(!componentPresent)status=404;else body=component();
                }else if(path.equals("/service/rest/v1/assets/"+ASSET)){
                    if(readFailure)status=503;else if(!assetPresent)status=404;else body=asset();
                }else if(path.equals("/repository/"+REPO+"/"+PATH)){
                    if(readFailure)status=503;else if(!assetPresent)status=404;
                    if(exchange.getRequestMethod().equals("HEAD")){exchange.sendResponseHeaders(status,-1);return;}
                    byte[] bytes=status==200?raw:new byte[0];exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);return;
                }else if(path.equals("/repository/"+REPO+"/"+NAME)){
                    if(readFailure)status=503;
                    body=Map.of("name",NAME,"versions",versionPresent?Map.of(VERSION,Map.of("name",NAME,"version",VERSION,"dist",Map.of("tarball",base+"/repository/"+REPO+"/"+metadataPath,
                        "shasum",FakeNexus.digest("SHA-1",raw),"integrity","sha512-"+Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-512").digest(raw))))) : Map.of(),
                        "dist-tags",Map.of("latest","2.0.0"));
                }else status=404;
                byte[] bytes=body==null?new byte[0]:json.writeValueAsBytes(body);
                exchange.sendResponseHeaders(status,bytes.length);exchange.getResponseBody().write(bytes);
            }catch(Exception error){exchange.sendResponseHeaders(500,-1);}finally{exchange.close();}
        });server.start();
        h.settings.put("nexus.url",base);h.settings.put("nexus.dependency.1.npm-hosted",REPO);
        h.settings.put("nexus.dependency.1.npm-read-repository",REPO);
    }
    @AfterEach void close(){h.close();server.stop(0);}
    Map<String,Object> asset(){return Map.of("id",ASSET,"repository",REPO,"format","npm","path","/"+PATH,"fileSize",reportedSize==null?raw.length:reportedSize,
        "checksum",missingChecksums?Map.of("sha1",FakeNexus.digest("SHA-1",raw)):Map.of("sha1",FakeNexus.digest("SHA-1",raw),"sha256",FakeNexus.digest("SHA-256",raw)),"blobCreated",created);}
    Map<String,Object> component(){return Map.of("id",ID,"repository",REPO,"format","npm","group","@scope","name","demo","version",VERSION,"assets",List.of(asset()));}
    NexusDependencyDeleteService.DeleteRequestView request()throws Exception{
        return h.deletes.create(PROJECT,new DeleteTargetForm(REPO,ID,"NPM_VERSION",null,"사용 중단한 npm 버전 제거"),h.operator(10));
    }
    static int status(Throwable error){return ((ResponseStatusException)error).getStatusCode().value();}

    @Test void wholeNpmVersionRequiresAnotherApproverAndConfirmsMetadataAndTarballAbsence()throws Exception{
        var request=request();assertThat(request.targetKind()).isEqualTo("NPM_VERSION");
        assertThat(request.status()).isEqualTo("PENDING_APPROVAL");assertThat(deletes).hasValue(0);
        var completed=h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,h.approver(20));
        assertThat(completed.status()).isEqualTo("COMPLETED");assertThat(deletes).hasValue(1);
        assertThat(((Map<?,?>)completed.result()).get("npmVersionAbsent")).isEqualTo(true);
        assertThat(((Map<?,?>)completed.result()).get("npmAssetsAbsent")).isEqualTo(true);
        assertThat(versionPresent).isFalse();assertThat(assetPresent).isFalse();
        assertThat(h.deletes.list(PROJECT,h.operator(10))).extracting(NexusDependencyDeleteService.DeleteRequestView::targetKind).contains("NPM_VERSION");
    }
    @Test void missingNexusChecksumsUseExactBoundedTarballAndDetectSameSizeByteDrift()throws Exception{
        missingChecksums=true;var request=request();
        assertThat(request.inventory().toString()).contains(FakeNexus.digest("SHA-256",raw));
        raw=raw.clone();raw[raw.length-1]^=1;
        assertThat(h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,h.approver(20)).status()).isEqualTo("STALE");
        assertThat(deletes).hasValue(0);
    }
    @Test void missingChecksumFallbackRejectsOtherTarballPathSizeMismatchAndReadFailure()throws Exception{
        missingChecksums=true;metadataPath="another/-/another-1.0.0.tgz";
        assertThat(catchThrowable(this::request)).isNotNull();
        metadataPath=PATH;reportedSize=(long)raw.length-1;
        assertThat(catchThrowable(this::request)).isNotNull();
        reportedSize=null;readFailure=true;
        assertThat(catchThrowable(this::request)).isNotNull();assertThat(deletes).hasValue(0);
    }
    @Test void assetDeleteOtherRepositorySelfApprovalAndMissingPermissionNeverDelete()throws Exception{
        assertThat(status(catchThrowable(()->h.deletes.create(PROJECT,new DeleteTargetForm(REPO,ID,"ASSET",ASSET,"x"),h.operator(10))))).isIn(403,409);
        assertThat(status(catchThrowable(()->h.deletes.create(PROJECT,new DeleteTargetForm("other-hosted",ID,"NPM_VERSION",null,"x"),h.operator(10))))).isEqualTo(403);
        var request=request();h.grants.add("10:1:DEPENDENCY_DELETE_APPROVE");
        assertThat(status(catchThrowable(()->h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,user(10,UserRole.APPROVER))))).isEqualTo(409);
        assertThat(status(catchThrowable(()->h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,user(21,UserRole.APPROVER))))).isEqualTo(403);
        assertThat(status(catchThrowable(()->h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),false,h.approver(20))))).isEqualTo(400);
        assertThat(deletes).hasValue(0);
    }
    @Test void contentAndHostedBindingDriftAreStaleAndNeverDelete()throws Exception{
        var first=request();raw=NpmRegistryProtocolHttpTest.tgz(NAME,"1.0.1");
        assertThat(h.deletes.approve(PROJECT,first.id(),first.contentsFingerprint(),true,h.approver(20)).status()).isEqualTo("STALE");
        var second=request();h.settings.put("nexus.dependency.1.npm-hosted","another-hosted");
        assertThat(h.deletes.approve(PROJECT,second.id(),second.contentsFingerprint(),true,h.approver(20)).status()).isEqualTo("STALE");assertThat(deletes).hasValue(0);
    }
    @Test void orphanedNpmMetadataAndTarballCannotBeReportedAsCompleted()throws Exception{
        var request=request();leaveOrphan=true;
        var result=h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,h.approver(20));
        assertThat(result.status()).isEqualTo("VERIFY_REQUIRED");assertThat(deletes).hasValue(1);
        assertThat(h.deletes.verify(PROJECT,request.id(),h.operator(10)).status()).isEqualTo("VERIFY_REQUIRED");assertThat(deletes).hasValue(1);
        componentPresent=false;versionPresent=false;assetPresent=false;
        assertThat(h.deletes.verify(PROJECT,request.id(),h.operator(10)).status()).isEqualTo("COMPLETED");assertThat(deletes).hasValue(1);
    }
    @Test void graceAndSharedWriteGuardApplyToNpmAsToMaven()throws Exception{
        h.settings.put("nexus.dependency.delete.grace-days","1");created=java.time.Instant.now().toString();
        assertThat(catchThrowable(this::request)).hasMessageContaining("유예 기간");
        h.settings.put("nexus.dependency.delete.grace-days","0");var request=request();
        h.db.jdbc.update("UPDATE deployment_execution_guard SET nexus_maintenance_request_id=5 WHERE id=1");
        assertThat(status(catchThrowable(()->h.deletes.approve(PROJECT,request.id(),request.contentsFingerprint(),true,h.approver(20))))).isEqualTo(409);assertThat(deletes).hasValue(0);
    }
}
