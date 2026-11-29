package com.portfolio.deployops.service;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import tools.jackson.databind.ObjectMapper;
/** Deterministic Docker/OCI-compatible scratch image containing regular /repository files only. */
public final class SharedDependencyPack {
    public static final String ADAPTER = "maven-layout-v1";
    public static final String MANIFEST_TYPE = "application/vnd.docker.distribution.manifest.v2+json";
    private static final ObjectMapper JSON = new ObjectMapper();
    public record Spec(String scopeId, long scopeGeneration, String format, String builderReference, String platform) {
        public Spec {
            if (scopeId == null || !scopeId.matches("[A-Za-z0-9._-]{1,80}") || scopeGeneration < 1
            || !"maven2".equals(format) || builderReference == null
            || !builderReference.matches("[a-z0-9][a-z0-9.:/_-]*@sha256:[0-9a-f]{64}")
            || !Set.of("linux/amd64","linux/arm64").contains(platform)) throw new IllegalArgumentException("Unsupported cache specification");
        }
    }
    public record SourceFile(String path, long size, String sha256, Path source) {
    }
    public record Pack(String cacheKey, String contentHash, String inventoryHash, Path manifestFile, String manifestDigest,
    Path configFile, String configDigest, Path layerFile, String layerDigest, List<SourceFile> inventory) {
    }
    public static String contentHash(List<SourceFile> files) {
        Set<String> paths = new HashSet<>();
        StringBuilder value = new StringBuilder("approved-dependency-inventory/v1\n");
        files.stream().sorted(Comparator.comparing(SourceFile::path)).forEach(file -> {
            path(file.path());
            if (!paths.add(file.path().toLowerCase(Locale.ROOT)) || file.size() <= 0 || file.sha256() == null
            || !file.sha256().matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid dependency inventory");
            value.append(file.path()).append('\t').append(file.size()).append('\t').append(file.sha256()).append('\n');
        }
        );
        if (paths.isEmpty()) throw new IllegalArgumentException("Dependency inventory is empty");
        return digest(value.toString().getBytes(StandardCharsets.UTF_8));
    }
    public static String key(Spec spec, String contentHash) {
        return digest(("shared-dependency-cache/v1\n"+spec.scopeId()+"\n"+spec.scopeGeneration()+"\n"+spec.format()+"\n"
        +contentHash+"\n"+spec.builderReference()+"\n"+spec.platform()+"\n"+ADAPTER+"\n").getBytes(StandardCharsets.UTF_8));
    }
    public static Pack create(Spec spec, List<SourceFile> input, Path output) throws Exception {
        String content = contentHash(input), key = key(spec, content);
        List<SourceFile> files = input.stream().sorted(Comparator.comparing(SourceFile::path)).toList();
        for (var file : files) {
            if (file.source() == null || !Files.isRegularFile(file.source(), LinkOption.NOFOLLOW_LINKS)
            || Files.isSymbolicLink(file.source()) || Files.size(file.source()) != file.size()
            || !hash(file.source()).equals(file.sha256())) throw new IllegalArgumentException("Approved dependency bytes changed");
        }
        Files.createDirectories(output);
        Path layer = output.resolve("layer.tar.gz");
        var diff = MessageDigest.getInstance("SHA-256");
        try (var gzip = new GZIPOutputStream(Files.newOutputStream(layer));
        var tar = new DigestOutputStream(gzip, diff)) {
            Set<String> directories = new TreeSet<>();
            directories.add("repository/");
            for (var file : files) {
                String name = "repository/" + file.path();
                for (int slash = name.indexOf('/');
                slash >= 0;
                slash = name.indexOf('/', slash+1)) directories.add(name.substring(0,slash+1));
            }
            for (String directory : directories) header(tar, directory, 0, true);
            byte[] buffer = new byte[65536];
            for (var file : files) {
                header(tar, "repository/"+file.path(), file.size(), false);
                var actual = MessageDigest.getInstance("SHA-256");
                long size = 0;
                try (InputStream in = Files.newInputStream(file.source(), LinkOption.NOFOLLOW_LINKS)) {
                    for (int read;
                    (read=in.read(buffer))!=-1;
                    ) {
                        size+=read;
                        if(size>file.size())throw new IllegalArgumentException("Dependency changed while packing");
                        tar.write(buffer,0,read);
                        actual.update(buffer,0,read);
                    }
                }
                if(size!=file.size() || !HexFormat.of().formatHex(actual.digest()).equals(file.sha256()))
                throw new IllegalArgumentException("Dependency changed while packing");
                tar.write(new byte[(int)((512-size%512)%512)]);
            }
            tar.write(new byte[1024]);
        }
        String[] platform=spec.platform().split("/");
        Map<String,Object> config = Map.of("architecture",platform[1],"os",platform[0],
        "rootfs",Map.of("type","layers","diff_ids",List.of("sha256:"+HexFormat.of().formatHex(diff.digest()))),
        "config",Map.of("Labels",Map.of("deploy.cache.key",key,"deploy.cache.scope",spec.scopeId(),
        "deploy.cache.inventory",content,"deploy.cache.adapter",ADAPTER)));
        Path configFile=output.resolve("config.json");
        Files.write(configFile,canonical(config));
        String configDigest="sha256:"+hash(configFile),layerDigest="sha256:"+hash(layer);
        Map<String,Object> manifest=Map.of("schemaVersion",2,"mediaType",MANIFEST_TYPE,
        "config",Map.of("mediaType","application/vnd.docker.container.image.v1+json","size",Files.size(configFile),"digest",configDigest),
        "layers",List.of(Map.of("mediaType","application/vnd.docker.image.rootfs.diff.tar.gzip","size",Files.size(layer),"digest",layerDigest)));
        Path manifestFile=output.resolve("manifest.json");
        Files.write(manifestFile,canonical(manifest));
        return new Pack(key,content,content,manifestFile,"sha256:"+hash(manifestFile),configFile,configDigest,layer,layerDigest,files);
    }
    private static void path(String path) {
        if(path==null || !path.matches("[A-Za-z0-9_+./-]{1,1000}") || path.startsWith("/")
        || Arrays.stream(path.split("/",-1)).anyMatch(p->p.isEmpty()||p.equals(".")||p.equals("..")||p.startsWith(".wh.")))
        throw new IllegalArgumentException("Unsafe dependency path");
    }
    private static void header(OutputStream out,String name,long size,boolean directory) throws IOException {
        byte[] h=new byte[512];
        String leaf=name,prefix="";
        if(name.getBytes(StandardCharsets.US_ASCII).length>100){
            int split=name.lastIndexOf('/',name.length()-2);
            if(split<0)throw new IllegalArgumentException("Cache path exceeds portable tar limits");
            prefix=name.substring(0,split);
            leaf=name.substring(split+1);
        }
        if(leaf.length()>100||prefix.length()>155)throw new IllegalArgumentException("Cache path exceeds portable tar limits");
        put(h,0,100,leaf);
        oct(h,100,8,directory?0755:0644);
        oct(h,108,8,0);
        oct(h,116,8,0);
        oct(h,124,12,size);
        oct(h,136,12,0);
        Arrays.fill(h,148,156,(byte)' ');
        h[156]=(byte)(directory?'5':'0');
        put(h,257,6,"ustar");
        put(h,263,2,"00");
        put(h,345,155,prefix);
        long sum=0;
        for(byte b:h)sum+=Byte.toUnsignedInt(b);
        String check=String.format(Locale.ROOT,"%06o",sum);
        put(h,148,6,check);
        h[154]=0;
        h[155]=' ';
        out.write(h);
    }
    private static void put(byte[] h,int offset,int size,String value){
        byte[] b=value.getBytes(StandardCharsets.US_ASCII);
        if(b.length>size)throw new IllegalArgumentException();
        System.arraycopy(b,0,h,offset,b.length);
    }
    private static void oct(byte[] h,int offset,int length,long value){
        String text=Long.toOctalString(value);
        if(text.length()>=length)throw new IllegalArgumentException("Cache file too large");
        put(h,offset,length,String.format(Locale.ROOT,"%"+(length-1)+"s",text).replace(' ','0'));
    }
    public static byte[] canonical(Object value){
        return JSON.writeValueAsBytes(sorted(value));
    }
    private static Object sorted(Object value){
        if(value instanceof Map<?,?> map){
            var result=new TreeMap<String,Object>();
            map.forEach((k,v)->result.put(k.toString(),sorted(v)));
            return result;
        }
        if(value instanceof List<?> list)return list.stream().map(SharedDependencyPack::sorted).toList();
        return value;
    }
    public static String hash(Path path) throws IOException {
        try(InputStream in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)){
            var d=MessageDigest.getInstance("SHA-256");
            byte[] b=new byte[65536];
            for(int n;
            (n=in.read(b))!=-1;
            )d.update(b,0,n);
            return HexFormat.of().formatHex(d.digest());
        }
        catch(NoSuchAlgorithmException e){
            throw new IllegalStateException(e);
        }
    }
    static String digest(byte[] data){
        try{
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        }
        catch(NoSuchAlgorithmException e){
            throw new IllegalStateException(e);
        }
    }
    private SharedDependencyPack() {
    }
}
