package com.portfolio.deployops.service;

import java.io.*;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.*;
import java.util.zip.GZIPInputStream;
import tools.jackson.databind.ObjectMapper;

/** npm publish document protocol. 원본 tgz를 재포장하거나 lifecycle을 실행하지 않는다.
 * protocol 근거: npm/cli workspaces/libnpmpublish/lib/publish.js의 versions/dist/_attachments 계약.
 * 등록 뒤 version metadata와 실제 tarball을 다시 읽는다. redirect와 registry 밖 tarball은 거부한다. */
public final class NpmRegistryProtocolAdapter {
    public static final long MAX_TARBALL = 128L << 20;
    private static final long MAX_EXPANDED = 1L << 30;
    private static final HttpClient CLIENT = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private final URI registry;
    private final String authorization;
    private final ObjectMapper json = new ObjectMapper();

    public NpmRegistryProtocolAdapter(URI registry, String authorization) {
        if (registry == null || !Set.of("https", "http").contains(registry.getScheme()) || registry.getHost() == null
                || registry.getUserInfo() != null || registry.getQuery() != null || registry.getFragment() != null
                || !registry.getPath().endsWith("/")) throw new IllegalArgumentException("NPM_REGISTRY_URL");
        this.registry = registry; this.authorization = authorization == null ? "" : authorization;
    }

    public static void identity(String name, String version) {
        if (name == null || name.length() > 214 || !name.matches("(?:@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*")
                || version == null || version.length() > 255 || !version.matches("[0-9]+\\.[0-9]+\\.[0-9]+(?:-[A-Za-z0-9.-]+)?(?:\\+[A-Za-z0-9.-]+)?"))
            throw new IllegalArgumentException("NPM_PACKAGE_IDENTITY");
    }

    public static String packagePath(String name, String version) { identity(name,version); return name + "/" + version + "/package.tgz"; }
    public static String[] fromPath(String path) {
        int last = path == null ? -1 : path.lastIndexOf('/');
        int previous = last < 0 ? -1 : path.lastIndexOf('/', last - 1);
        if (previous < 0 || !path.substring(last + 1).equals("package.tgz")) throw new IllegalArgumentException("NPM_PACKAGE_PATH");
        String name = path.substring(0,previous), version = path.substring(previous+1,last);
        if (!packagePath(name,version).equals(path)) throw new IllegalArgumentException("NPM_PACKAGE_PATH");
        return new String[]{name,version};
    }

    private URI packageUri(String name) { return registry.resolve(URLEncoder.encode(name,StandardCharsets.UTF_8).replace("+","%20")); }
    private HttpRequest.Builder request(URI uri) {
        if (!Objects.equals(uri.getScheme(),registry.getScheme()) || !Objects.equals(uri.getRawAuthority(),registry.getRawAuthority())
                || !uri.getPath().startsWith(registry.getPath()) || uri.getUserInfo()!=null || uri.getQuery()!=null || uri.getFragment()!=null
                || uri.getPath().contains("/../") || !uri.normalize().equals(uri)) throw new IllegalArgumentException("NPM_TARBALL_URL");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).header("Accept-Encoding","identity");
        if (!authorization.isBlank()) request.header("Authorization",authorization);
        return request;
    }

    private Map<?,?> packument(String name) throws Exception {
        var response=CLIENT.send(request(packageUri(name)).GET().build(),HttpResponse.BodyHandlers.ofInputStream());
        try(var input=response.body()) {
            if(response.statusCode()==404) return Map.of();
            if(response.statusCode()!=200) throw new IOException("NPM_METADATA_HTTP_"+response.statusCode());
            byte[] bytes=input.readNBytes((16<<20)+1);
            if(bytes.length>16<<20) throw new IOException("NPM_METADATA_LIMIT");
            return json.readValue(bytes,Map.class);
        }
    }

    /** null=version absent. Metadata와 실제 tgz SHA/SRI를 함께 확인한 경우에만 hashes를 반환한다. */
    public Map<String,String> remote(String name,String version,Runnable heartbeat) throws Exception {
        return remote(name,version,null,-1,heartbeat);
    }

    /** 삭제 증적 보완은 component가 제공한 정확한 asset 경로·크기를 상한으로 고정한다. */
    public Map<String,String> remote(String name,String version,String expectedPath,long expectedSize,Runnable heartbeat) throws Exception {
        identity(name,version);
        if(expectedPath!=null&&(expectedSize<0||expectedSize>MAX_TARBALL))throw new IOException("NPM_TARBALL_LIMIT");
        Object versions=packument(name).get("versions");
        Object entry=versions instanceof Map<?,?> map ? map.get(version):null;
        if(entry==null) return null;
        if(!(entry instanceof Map<?,?> metadata) || !name.equals(metadata.get("name")) || !version.equals(metadata.get("version"))
                || !(metadata.get("dist") instanceof Map<?,?> dist) || !(dist.get("tarball") instanceof String url))
            throw new IOException("NPM_VERSION_METADATA");
        URI tarball=URI.create(url);
        var target=request(tarball);
        String assetPath=tarball.getPath().substring(registry.getPath().length());
        if(expectedPath!=null&&!expectedPath.equals(assetPath))throw new IOException("NPM_TARBALL_ASSET_MISMATCH");
        var response=CLIENT.send(target.GET().build(),HttpResponse.BodyHandlers.ofInputStream());
        try(var input=response.body()) {
            if(response.statusCode()!=200) throw new IOException("NPM_TARBALL_HTTP_"+response.statusCode());
            var sha256=MessageDigest.getInstance("SHA-256"); var sha512=MessageDigest.getInstance("SHA-512"); var sha1=MessageDigest.getInstance("SHA-1");
            byte[] buffer=new byte[64<<10]; long bytes=0;
            for(int n;(n=input.read(buffer))!=-1;) {
                if((bytes+=n)>(expectedPath==null?MAX_TARBALL:expectedSize)) throw new IOException("NPM_TARBALL_LIMIT");
                sha256.update(buffer,0,n); sha512.update(buffer,0,n); sha1.update(buffer,0,n); heartbeat.run();
            }
            String hash=HexFormat.of().formatHex(sha256.digest()), legacy=HexFormat.of().formatHex(sha1.digest());
            String integrity="sha512-"+Base64.getEncoder().encodeToString(sha512.digest());
            if(expectedPath!=null&&bytes!=expectedSize)throw new IOException("NPM_TARBALL_SIZE_MISMATCH");
            if(dist.get("integrity") instanceof String expected && !expected.equals(integrity)) throw new IOException("NPM_REMOTE_INTEGRITY");
            if(!(dist.get("integrity") instanceof String) && !(dist.get("shasum") instanceof String)) throw new IOException("NPM_MISSING_INTEGRITY");
            if(dist.get("shasum") instanceof String expected && !expected.equalsIgnoreCase(legacy)) throw new IOException("NPM_REMOTE_INTEGRITY");
            return Map.of("sha256",hash,"sha1",legacy,"integrity",integrity,"size",Long.toString(bytes),"path",assetPath);
        }
    }

    /** bounded tar header reader. Files are never extracted. package/package.json is the only parsed member. */
    public static Map<String,Object> metadata(Path tarball) throws Exception {
        if(Files.size(tarball)>MAX_TARBALL || Files.isSymbolicLink(tarball)) throw new IOException("NPM_TARBALL_LIMIT");
        Map<String,Object> found=null; long expanded=0;Set<String> roots=new HashSet<>();
        try(var input=new GZIPInputStream(Files.newInputStream(tarball,LinkOption.NOFOLLOW_LINKS))) {
            for(int entries=0;entries<100_000;entries++) {
                byte[] header=input.readNBytes(512);
                if(header.length!=512) throw new IOException("NPM_TAR_TRUNCATED");
                if(Arrays.equals(header,new byte[512])) return found==null ? missing():found;
                String filename=field(header,0,100),prefix=field(header,345,155);
                if(!prefix.isEmpty()) filename=prefix+"/"+filename;
                if(filename.startsWith("./"))filename=filename.substring(2);
                filename=filename.replaceFirst("/+$","");
                if(filename.startsWith("/")||filename.contains("\\")||filename.contains(":"))throw new IOException("NPM_TAR_PATH");
                String[] rawParts=filename.split("/",-1);
                if(Arrays.stream(rawParts).anyMatch(part->part.isEmpty()||part.equals("..")))throw new IOException("NPM_TAR_PATH");
                String[] parts=Arrays.stream(rawParts).filter(part->!part.equals(".")).toArray(String[]::new);
                if(parts.length==0)throw new IOException("NPM_TAR_PATH");
                roots.add(parts[0]);if(roots.size()>1||parts[0].equals("node_modules"))throw new IOException("NPM_TAR_ROOT");
                String sizeText=field(header,124,12).trim(); long size;
                try { size=Long.parseLong(sizeText,8); } catch(NumberFormatException e) { throw new IOException("NPM_TAR_SIZE"); }
                if(size<0 || (expanded+=size)>MAX_EXPANDED) throw new IOException("NPM_TAR_EXPANSION");
                if(parts.length==2 && parts[1].equals("package.json")) {
                    if(found!=null || size>1<<20 || (header[156]!=0 && header[156]!='0')) throw new IOException("NPM_PACKAGE_METADATA");
                    byte[] bytes=input.readNBytes((int)size);
                    if(bytes.length!=size) throw new IOException("NPM_TAR_TRUNCATED");
                    found=new ObjectMapper().readValue(bytes,Map.class);
                } else skip(input,size);
                skip(input,(512-size%512)%512);
            }
        }
        throw new IOException("NPM_TAR_ENTRIES_LIMIT");
    }
    private static Map<String,Object> missing() throws IOException { throw new IOException("NPM_MISSING_PACKAGE_METADATA"); }
    private static String field(byte[] header,int start,int size) { int end=start;while(end<start+size && header[end]!=0)end++;return new String(header,start,end-start,StandardCharsets.UTF_8); }
    private static void skip(InputStream input,long size) throws IOException { while(size>0) { long n=input.skip(size);if(n==0) {if(input.read()<0)throw new IOException("NPM_TAR_TRUNCATED");n=1;}size-=n;} }

    public void publish(Path tarball,String name,String version,Runnable heartbeat) throws Exception {
        identity(name,version); Map<String,Object> metadata=metadata(tarball);
        if(!name.equals(metadata.get("name")) || !version.equals(metadata.get("version"))) throw new IOException("NPM_PACKAGE_IDENTITY");
        if(remote(name,version,heartbeat)!=null) throw new IOException("NPM_VERSION_ALREADY_EXISTS");
        Path encoded=Files.createTempFile(tarball.getParent(),"npm-publish-",".base64");
        try {
            var sha1=MessageDigest.getInstance("SHA-1");var sha512=MessageDigest.getInstance("SHA-512");
            try(var input=Files.newInputStream(tarball,LinkOption.NOFOLLOW_LINKS);var output=Base64.getEncoder().wrap(Files.newOutputStream(encoded))) {
                byte[] buffer=new byte[64<<10];for(int n;(n=input.read(buffer))!=-1;){sha1.update(buffer,0,n);sha512.update(buffer,0,n);output.write(buffer,0,n);heartbeat.run();}
            }
            String attachment=name+"-"+version+".tgz";
            String tarballPath=name+"/-/"+attachment;
            metadata.put("dist",Map.of("shasum",HexFormat.of().formatHex(sha1.digest()),"integrity","sha512-"+Base64.getEncoder().encodeToString(sha512.digest()),
                "tarball",registry.resolve(tarballPath).toString()));
            metadata.put("_id",name+"@"+version);
            Map<String,Object> body=new LinkedHashMap<>();body.put("_id",name);body.put("name",name);body.put("versions",Map.of(version,metadata));
            // Nexus 3.76 publish parser는 적어도 한 dist-tag가 필요하다. latest는 보존하고 버전별 전용 태그만 추가한다.
            String importTag="deployops-import-"+HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(version.getBytes(StandardCharsets.UTF_8)));
            body.put("dist-tags",Map.of(importTag,version));
            String prefix=json.writeValueAsString(body);prefix=prefix.substring(0,prefix.length()-1)+",\"_attachments\":{"+json.writeValueAsString(attachment)
                +":{\"content_type\":\"application/octet-stream\",\"length\":"+Files.size(tarball)+",\"data\":\"";
            var publisher=HttpRequest.BodyPublishers.concat(HttpRequest.BodyPublishers.ofString(prefix),HttpRequest.BodyPublishers.ofFile(encoded),HttpRequest.BodyPublishers.ofString("\"}}}"));
            var response=CLIENT.send(request(packageUri(name)).header("Content-Type","application/json").PUT(publisher).build(),HttpResponse.BodyHandlers.discarding());
            if(response.statusCode()/100!=2) throw new IOException("NPM_PUBLISH_HTTP_"+response.statusCode());
        } finally { Files.deleteIfExists(encoded); }
    }
}
