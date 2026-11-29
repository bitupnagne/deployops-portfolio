package com.portfolio.deployops.service;
import com.portfolio.deployops.domain.*;
import java.io.*;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;
/** Trusted server writer. App jobs receive immutable refs and read-only credentials, never this credential. */
@Component
public class SharedDependencyOciStore {
    static final class ManifestConflict extends IllegalStateException {
        ManifestConflict(){super("CACHE_TAG_CONFLICT");}
    }
    private static final HttpClient HTTP=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final SystemSettingService settings;
    private final NexusMetadataService nexus;
    private final ToolchainRemoteStore boundary;
    private final ObjectMapper json=new ObjectMapper();
    public SharedDependencyOciStore(SystemSettingService settings,NexusMetadataService nexus,ToolchainRemoteStore boundary){
        this.settings=settings;
        this.nexus=nexus;
        this.boundary=boundary;
    }
    public record WriterConfig(boolean enabled,boolean configured,String repositoryPrefix,String hostedRepository,boolean usernameConfigured,boolean passwordConfigured){
    }
    public WriterConfig writerConfig(){
        String prefix=settings.get("dependency.cache.registry.repository-prefix",""),hosted=settings.get("dependency.cache.registry.hosted-repository","");
        boolean user=!settings.get("dependency.cache.registry.username","").isBlank(),pass=!settings.get("dependency.cache.registry.password","").isBlank(),enabled=Boolean.parseBoolean(settings.get("dependency.cache.enabled","false"));
        return new WriterConfig(enabled,enabled&&!prefix.isBlank()&&!hosted.isBlank()&&user&&pass,prefix,hosted,user,pass);
    }
    public String repository(String scope){
        var config=writerConfig();
        if(!config.configured())throw new IllegalStateException("공유 캐시 writer 설정이 없습니다.");
        boundary.assertInternalRepository(config.repositoryPrefix());
        return config.repositoryPrefix()+"/s-"+ToolchainSpec.sha256(scope).substring(0,24);
    }
    private URI origin(){
        String configured=settings.get("nexus.registry.api-url","").trim();
        if(configured.isBlank()){
            String registry=settings.get("nexus.registry","").replaceAll("^https?://","").replaceAll("/$","");
            configured=(nexus.dependencyBaseUrl().startsWith("http://")?"http://":"https://")+registry;
        }
        else if(!configured.contains("://"))configured=(nexus.dependencyBaseUrl().startsWith("http://")?"http://":"https://")+configured;
        URI value=URI.create(configured.replaceAll("/$",""));
        if(!Set.of("http","https").contains(value.getScheme())||value.getHost()==null||value.getUserInfo()!=null||value.getRawQuery()!=null||value.getRawFragment()!=null||!Set.of("","/").contains(value.getPath()))throw new IllegalStateException("설정된 내부 Registry origin을 확인하세요.");
        return value;
    }
    private String api(String repository){
        boundary.assertInternalRepository(repository);
        return origin()+"/v2/"+repository.substring(repository.indexOf('/')+1);
    }
    private HttpRequest.Builder authorized(URI target,boolean writer){
        String user=settings.get(writer?"dependency.cache.registry.username":"nexus.user",""),pass=settings.get(writer?"dependency.cache.registry.password":"nexus.pass","");
        var request=HttpRequest.newBuilder(target).timeout(Duration.ofMinutes(15));
        if(!user.isBlank()&&!pass.isBlank())request.header("Authorization","Basic "+Base64.getEncoder().encodeToString((user+":"+pass).getBytes(StandardCharsets.UTF_8)));
        return request;
    }
    public void assertWriterPolicy() throws Exception {
        var config=writerConfig();
        if(!config.configured())throw new IllegalStateException("공유 캐시 writer 설정이 없습니다.");
        boundary.assertInternalRepository(config.repositoryPrefix());
        NexusDependencyPolicy.repository(config.hostedRepository());
        URI policy=URI.create(nexus.dependencyBaseUrl()+"/service/rest/v1/repositories/docker/hosted/"+config.hostedRepository());
        var response=HTTP.send(authorized(policy,false).GET().build(),HttpResponse.BodyHandlers.ofString());
        if(response.statusCode()!=200)throw new IllegalStateException("Docker cache repository 정책을 확인하지 못했습니다.");
        var body=json.readTree(response.body());
        var storage=body.path("storage");
        boolean hosted=nexus.listRepositories("docker").stream().anyMatch(r->config.hostedRepository().equals(r.get("name"))&&"hosted".equals(r.get("type"))&&"docker".equals(r.get("format")));
        if(!hosted||!body.path("online").asBoolean()
        ||!"ALLOW_ONCE".equals(storage.path("writePolicy").asText())||!storage.path("strictContentTypeValidation").asBoolean()
        ||body.path("storage").path("latestPolicy").asBoolean())throw new IllegalStateException("캐시 Docker hosted는 online/ALLOW_ONCE/strict/latest 덮어쓰기 금지가 필요합니다.");
        assertPushTargetIsThisHosted(body.path("docker"));
    }
    /**
     * 정책을 확인한 hosted 가 실제 push origin 을 받는 저장소인지 묶는다. Nexus Docker 는 저장소별 connector(포트)
     * 또는 subdomain 으로 라우팅하므로 origin 의 scheme·포트가 이 hosted 의 http/https connector 와 같아야 한다.
     * reverse proxy 로 포트를 바꾸는 환경은 관리자가 그 proxy 가 넘기는 connector 포트를
     * dependency.cache.registry.connector-port 로 명시해야 한다(명시 값도 이 hosted 의 connector 와 같아야 함).
     */
    private void assertPushTargetIsThisHosted(tools.jackson.databind.JsonNode docker){
        URI target=origin();
        int port=target.getPort()>0?target.getPort():"https".equals(target.getScheme())?443:80;
        String connectorKey="https".equals(target.getScheme())?"httpsPort":"httpPort";
        int connector=docker.path(connectorKey).asInt(0);
        String subdomain=docker.path("subdomain").asText("");
        if(!subdomain.isBlank()&&target.getHost()!=null&&target.getHost().startsWith(subdomain+"."))return;
        String declared=settings.get("dependency.cache.registry.connector-port","").trim();
        int expected=declared.matches("[0-9]{1,5}")?Integer.parseInt(declared):port;
        if(connector<=0||connector!=expected)
            throw new IllegalStateException("캐시 Docker hosted 의 "+connectorKey+" connector 가 push origin("+target.getScheme()+" "+port+")과 다릅니다. 정책을 확인한 저장소로만 게시합니다.");
    }
    public void download(NexusDependencyImportBatch batch,NexusDependencyImportItem item,Path destination,Runnable heartbeat)throws Exception{
        if(!nexus.dependencyBaseUrl().equals(batch.getNexusBaseUrl()))throw new IllegalStateException("Nexus source 변경");
        NexusDependencyPolicy.repository(batch.getRepositoryName());
        NexusDependencyPolicy.path(item.getTargetPath());
        String suffix=Arrays.stream(item.getTargetPath().split("/")).map(s->URLEncoder.encode(s,StandardCharsets.UTF_8).replace("+","%20")).collect(java.util.stream.Collectors.joining("/"));
        var response=HTTP.send(authorized(URI.create(batch.getNexusBaseUrl()+"/repository/"+batch.getRepositoryName()+"/"+suffix),false).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
        try(InputStream in=response.body()){
            if(response.statusCode()!=200)throw new IllegalStateException("승인 원본 파일 없음/읽기 실패");
            var hash=MessageDigest.getInstance("SHA-256");
            long size=0;
            byte[] buffer=new byte[65536];
            try(OutputStream out=Files.newOutputStream(destination,StandardOpenOption.CREATE_NEW)){
                for(int n;
                (n=in.read(buffer))!=-1;
                ){
                    size+=n;
                    if(size>item.getSizeBytes())throw new IllegalStateException("승인 원본 크기 변경");
                    hash.update(buffer,0,n);
                    out.write(buffer,0,n);
                    heartbeat.run();
                }
            }
            if(size!=item.getSizeBytes()||!HexFormat.of().formatHex(hash.digest()).equals(item.getSha256()))throw new IllegalStateException("승인 원본 SHA-256 변경");
        }
    }
    public SharedDependencyCacheDescriptor descriptor(SharedDependencyPack.Spec spec,String repository,SharedDependencyPack.Pack pack){
        return new SharedDependencyCacheDescriptor(1,pack.cacheKey(),spec.scopeId(),pack.contentHash(),spec.builderReference(),spec.platform(),repository,pack.manifestDigest(),pack.configDigest(),pack.layerDigest(),pack.inventoryHash(),SharedDependencyPack.ADAPTER);
    }
    public void uploadBlobs(String repository,SharedDependencyPack.Pack pack,Runnable authorizeWrite)throws Exception{
        blob(repository,pack.configFile(),pack.configDigest(),authorizeWrite);
        blob(repository,pack.layerFile(),pack.layerDigest(),authorizeWrite);
    }
    private void blob(String repository,Path file,String digest,Runnable authorizeWrite)throws Exception{
        if(!("sha256:"+SharedDependencyPack.hash(file)).equals(digest))throw new IllegalStateException("OCI blob bytes changed");
        String base=api(repository);
        var exists=HTTP.send(authorized(URI.create(base+"/blobs/"+digest),true).method("HEAD",HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
        if(exists.statusCode()==200)return;
        if(exists.statusCode()!=404)throw new IllegalStateException("Cache blob preflight failed");
        authorizeWrite.run();
        var created=HTTP.send(authorized(URI.create(base+"/blobs/uploads/"),true).POST(HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.discarding());
        if(created.statusCode()!=202)throw new IllegalStateException("Cache blob upload refused");
        URI upload=URI.create(base+"/blobs/uploads/").resolve(created.headers().firstValue("Location").orElseThrow());
        URI expected=origin();
        if(!Objects.equals(upload.getScheme(),expected.getScheme())||!Objects.equals(upload.getAuthority(),expected.getAuthority())||upload.getUserInfo()!=null||upload.getFragment()!=null||!upload.getPath().startsWith(URI.create(base).getPath()+"/blobs/uploads/"))throw new IllegalStateException("Registry upload redirect outside configured boundary");
        String target=upload+(upload.getRawQuery()==null?"?":"&")+"digest="+URLEncoder.encode(digest,StandardCharsets.UTF_8);
        authorizeWrite.run();
        var response=HTTP.send(authorized(URI.create(target),true).header("Content-Type","application/octet-stream").PUT(HttpRequest.BodyPublishers.ofFile(file)).build(),HttpResponse.BodyHandlers.discarding());
        if(response.statusCode()!=201)throw new IllegalStateException("Cache blob upload outcome unavailable");
    }
    public void publishManifest(String repository,String key,SharedDependencyPack.Pack pack,Runnable authorizeWrite)throws Exception{
        // Caller has durably recorded PUBLISHING before this single manifest PUT.
        var existing=readManifest(repository,"deps-"+key);
        if(existing!=null){
            if(!("sha256:"+SharedDependencyPack.digest(existing)).equals(pack.manifestDigest()))throw new ManifestConflict();
            return;
        }
        authorizeWrite.run();
        var response=HTTP.send(authorized(URI.create(api(repository)+"/manifests/deps-"+key),true)
            .timeout(Duration.ofSeconds(45)).header("Content-Type",SharedDependencyPack.MANIFEST_TYPE)
            .PUT(HttpRequest.BodyPublishers.ofFile(pack.manifestFile())).build(),HttpResponse.BodyHandlers.discarding());
        if(response.statusCode()!=201&&response.statusCode()!=202)throw new IOException("Cache manifest publish result requires verification");
    }
    private byte[] readManifest(String repository,String reference)throws Exception{
        var response=HTTP.send(authorized(URI.create(api(repository)+"/manifests/"+reference),true).header("Accept",SharedDependencyPack.MANIFEST_TYPE).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
        try(InputStream in=response.body()){
            if(response.statusCode()==404){
                byte[] body=in.readNBytes(8193);
                if(body.length>0&&body.length<=8192){
                    var errors=json.readTree(body).path("errors");
                    if(errors.isArray()&&!errors.isEmpty()){
                        boolean missing=true;
                        for(var error:errors){
                            String code=error.path("code").asText();
                            missing=missing&&("MANIFEST_UNKNOWN".equals(code)||"NAME_UNKNOWN".equals(code));
                        }
                        if(missing)return null;
                    }
                }
                throw new IOException("Registry cache absence was not confirmed");
            }
            if(response.statusCode()!=200)throw new IOException("Registry cache read failed");
            byte[] bytes=in.readNBytes(1_048_577);
            if(bytes.length>1_048_576)throw new IOException("Manifest limit");
            return bytes;
        }
    }
    public boolean verify(SharedDependencyCacheDescriptor descriptor,boolean full,Runnable heartbeat)throws Exception{
        var manifest=readManifest(descriptor.repository(),"deps-"+descriptor.cacheKey());
        if(manifest==null)return false;
        if(!("sha256:"+SharedDependencyPack.digest(manifest)).equals(descriptor.manifestDigest()))throw new ManifestConflict();
        var value=json.readTree(manifest);
        if(value.has("manifests")||value.path("layers").size()!=1||!descriptor.configDigest().equals(value.path("config").path("digest").asText())
        ||!descriptor.layerDigest().equals(value.path("layers").path(0).path("digest").asText()))throw new IllegalStateException("Cache manifest identity mismatch");
        if(full){
            verifyBlob(descriptor.repository(),descriptor.configDigest(),1_048_576,heartbeat);
            verifyBlob(descriptor.repository(),descriptor.layerDigest(),11L*1024*1024*1024,heartbeat);
        }
        return true;
    }
    private void verifyBlob(String repository,String digest,long limit,Runnable heartbeat)throws Exception{
        var response=HTTP.send(authorized(URI.create(api(repository)+"/blobs/"+digest),true).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
        try(InputStream in=response.body()){
            if(response.statusCode()!=200)throw new IOException("Cache blob unavailable");
            var d=MessageDigest.getInstance("SHA-256");
            byte[] b=new byte[65536];
            long total=0;
            for(int n;
            (n=in.read(b))!=-1;
            ){
                total+=n;
                if(total>limit)throw new IOException("Cache blob limit");
                d.update(b,0,n);
                heartbeat.run();
            }
            if(!("sha256:"+HexFormat.of().formatHex(d.digest())).equals(digest))throw new IllegalStateException("Cache blob digest mismatch");
        }
    }
}
