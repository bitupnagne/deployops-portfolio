package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

class SharedDependencyOciStoreTest {
    @TempDir Path root;
    HttpServer server;
    String origin;
    final Map<String,byte[]> blobs=new ConcurrentHashMap<>();
    final Map<String,byte[]> manifests=new ConcurrentHashMap<>();
    final AtomicInteger manifestPuts=new AtomicInteger();
    volatile boolean redirect;
    volatile boolean proxyNotFound;
    /** Nexus docker hosted 의 connector 응답. null 이면 이 서버 포트(= push origin)를 돌려준다. */
    volatile String dockerConnector;

    @BeforeEach void fixture() throws Exception {
        server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        origin="http://127.0.0.1:"+server.getAddress().getPort();
        server.createContext("/", exchange->{
            String path=exchange.getRequestURI().getPath(),method=exchange.getRequestMethod();byte[] output=null;int status=200;
            if(path.startsWith("/service/rest/"))output=("{\"name\":\"cache-hosted\",\"online\":true,\"storage\":{\"writePolicy\":\"ALLOW_ONCE\",\"strictContentTypeValidation\":true,\"latestPolicy\":false},"
                +"\"docker\":"+(dockerConnector==null?"{\"httpPort\":"+server.getAddress().getPort()+"}":dockerConnector)+"}").getBytes();
            else if(path.contains("/manifests/")) {
                if(method.equals("PUT")){manifestPuts.incrementAndGet();manifests.put(path,exchange.getRequestBody().readAllBytes());status=201;}
                else {
                    output=manifests.get(path);
                    if(output==null){
                        status=404;
                        output=(proxyNotFound?"<html>Not Found</html>":"{\"errors\":[{\"code\":\"MANIFEST_UNKNOWN\"}]}")
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    }
                }
            } else if(path.contains("/blobs/uploads/")) {
                if(method.equals("POST")) {status=202;exchange.getResponseHeaders().add("Location",redirect?"http://other.invalid/credentials":"/v2/cache-proof/blobs/uploads/proof");}
                else if(method.equals("PUT")) {String digest=exchange.getRequestURI().getQuery().substring("digest=".length());blobs.put(digest,exchange.getRequestBody().readAllBytes());status=201;}
            } else if(path.contains("/blobs/")) {output=blobs.get(path.substring(path.indexOf("/blobs/")+7));if(output==null)status=404;}
            else status=404;
            if(method.equals("HEAD")||output==null){exchange.sendResponseHeaders(status,-1);}else{exchange.sendResponseHeaders(status,output.length);exchange.getResponseBody().write(output);}
            exchange.close();
        });
        server.start();
    }
    @AfterEach void stop(){server.stop(0);}

    SharedDependencyOciStore client(String endpoint) {
        String host=URI.create(endpoint).getAuthority();
        var settings=mock(SystemSettingService.class);Map<String,String> values=Map.of(
            "nexus.registry",host,"nexus.registry.api-url",endpoint,"nexus.user","fixture-policy-read","nexus.pass","fixture-policy-secret",
            "dependency.cache.enabled","true","dependency.cache.registry.repository-prefix",host+"/cache-proof",
            "dependency.cache.registry.hosted-repository","cache-hosted","dependency.cache.registry.username","fixture-cache-writer",
            "dependency.cache.registry.password","fixture-writer-secret");
        when(settings.get(anyString(),anyString())).thenAnswer(i->values.getOrDefault(i.getArgument(0),i.getArgument(1)));
        var nexus=mock(NexusMetadataService.class);when(nexus.dependencyBaseUrl()).thenReturn(endpoint);
        try{when(nexus.listRepositories("docker")).thenReturn(List.of(Map.of("name","cache-hosted","type","hosted","format","docker")));}catch(Exception e){throw new IllegalStateException(e);}
        var boundary=mock(ToolchainRemoteStore.class);
        doAnswer(i->{if(!i.<String>getArgument(0).startsWith(host+"/"))throw new IllegalArgumentException("outside registry");return null;}).when(boundary).assertInternalRepository(anyString());
        return new SharedDependencyOciStore(settings,nexus,boundary);
    }
    SharedDependencyPack.Pack pack() throws Exception {
        Path input=root.resolve("approved.jar");Files.writeString(input,"original approved library bytes");
        return SharedDependencyPack.create(spec(),List.of(new SharedDependencyPack.SourceFile("com/acme/demo/1.0/demo-1.0.jar",
            Files.size(input),SharedDependencyPack.hash(input),input)),Files.createDirectory(root.resolve("pack")));
    }
    SharedDependencyPack.Spec spec(){return new SharedDependencyPack.Spec("approved-common",1,"maven2","registry.internal:5000/builders@sha256:"+"a".repeat(64),"linux/amd64");}

    @Test void registryRoundTripVerifiesManifestConfigLayerAndUsesOneImmutableTag() throws Exception {
        var client=client(origin);client.assertWriterPolicy();var pack=pack();String repository=URI.create(origin).getAuthority()+"/cache-proof";
        client.uploadBlobs(repository,pack,()->{});client.publishManifest(repository,pack.cacheKey(),pack,()->{});
        var descriptor=client.descriptor(spec(),repository,pack);
        assertThat(client.verify(descriptor,true,()->{})).isTrue();
        client.publishManifest(repository,pack.cacheKey(),pack,()->{});
        assertThat(manifestPuts).hasValue(1);
        blobs.put(pack.layerDigest(),"tampered".getBytes());
        assertThatThrownBy(()->client.verify(descriptor,true,()->{})).hasMessageContaining("digest mismatch");
    }

    @Test void writerPolicyMustBelongToTheConnectorThatReceivesThePush() throws Exception {
        var client=client(origin);
        client.assertWriterPolicy();
        dockerConnector="{\"httpPort\":1}";
        assertThatThrownBy(client::assertWriterPolicy).hasMessageContaining("connector");
        dockerConnector="{}";
        assertThatThrownBy(client::assertWriterPolicy).hasMessageContaining("connector");
        dockerConnector="{\"httpsPort\":"+server.getAddress().getPort()+"}";
        assertThatThrownBy(client::assertWriterPolicy).as("http origin 은 https connector 와 짝이 아니다").hasMessageContaining("connector");
    }

    @Test void uploadRedirectOutsideConfiguredRegistryIsRefusedBeforeSendingWriterCredential() throws Exception {
        redirect=true;var client=client(origin);var pack=pack();
        assertThatThrownBy(()->client.uploadBlobs(URI.create(origin).getAuthority()+"/cache-proof",pack,()->{}))
            .hasMessageContaining("outside configured boundary");
        assertThat(blobs).isEmpty();assertThat(manifestPuts).hasValue(0);
    }

    @Test void genericNotFoundDoesNotAuthorizeManifestPublication() throws Exception {
        proxyNotFound=true;
        var client=client(origin);var pack=pack();String repository=URI.create(origin).getAuthority()+"/cache-proof";
        var descriptor=client.descriptor(spec(),repository,pack);
        assertThatThrownBy(()->client.verify(descriptor,true,()->{})).isInstanceOf(Exception.class);
        assertThatThrownBy(()->client.publishManifest(repository,pack.cacheKey(),pack,()->{})).isInstanceOf(Exception.class);
        assertThat(manifestPuts).hasValue(0);
    }

    @Test void lostWriteLeaseBetweenRegistryReadAndPutCannotPublish() throws Exception {
        var client=client(origin);var pack=pack();String repository=URI.create(origin).getAuthority()+"/cache-proof";
        assertThatThrownBy(()->client.publishManifest(repository,pack.cacheKey(),pack,()->{
            throw new IllegalStateException("lease lost");
        })).hasMessage("lease lost");
        assertThat(manifestPuts).hasValue(0);
    }

    @Test void suppliedLocalRegistryRunsTheSamePayloadProtocolWithoutSkippingTheDefaultTest() throws Exception {
        String target=System.getProperty("dependency.cache.it.registry",origin);
        var client=client(target);var pack=pack();String repository=URI.create(target).getAuthority()+"/cache-proof";
        client.uploadBlobs(repository,pack,()->{});client.publishManifest(repository,pack.cacheKey(),pack,()->{});
        var descriptor=client.descriptor(spec(),repository,pack);
        assertThat(client.verify(descriptor,true,()->{})).isTrue();
        if(!target.equals(origin)) {
            Path evidence=Path.of("target/test-artifacts/shared-oci-registry-proof");Files.createDirectories(evidence);
            Files.writeString(evidence.resolve("descriptor.json"),new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(descriptor));
            Files.copy(pack.manifestFile(),evidence.resolve("manifest.json"),StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
