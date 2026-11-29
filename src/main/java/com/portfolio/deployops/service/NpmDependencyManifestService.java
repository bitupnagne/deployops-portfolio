package com.portfolio.deployops.service;

import com.portfolio.deployops.service.NexusDependencyManifestService.*;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/** format=npm 별도 계약. Maven 좌표/RELEASE 검증은 변경하지 않는다. */
final class NpmDependencyManifestService {
    private static final Set<String> KEYS=Set.of("path","name","version","size","sha256","integrity","resolved","lockEntries");
    static ParsedManifest parse(Map<?,?> data,Limits limits) {
        if(!Integer.valueOf(1).equals(data.get("schemaVersion")) || !(data.get("inventory") instanceof List<?> items)
                || !(data.get("lock") instanceof Map<?,?> lock) || !(data.get("issues") instanceof List<?> issues)
                || !(data.get("omissions") instanceof List<?> omissions) || !(data.get("target") instanceof String target)
                || !Set.of("linux-x64-glibc","linux-arm64-glibc","linux-x64-musl").contains(target)) throw invalid("NPM_MANIFEST_SCHEMA");
        if(!(lock.get("manager") instanceof String manager) || !manager.matches("(?:npm@[0-9]+\\.[0-9]+\\.[0-9]+|yarn@1\\.22\\.[0-9]+)")
                || !(lock.get("sha256") instanceof String lockHash) || !lockHash.matches("[0-9a-f]{64}")
                || !Set.of("yarn.lock","package-lock.json").contains(lock.get("file"))) throw invalid("UNSUPPORTED_MANAGER_OR_LOCK");
        if(items.isEmpty() || items.size()>limits.maxFiles()) throw invalid("LIMIT_FILES");
        List<InventoryItem> inventory=new ArrayList<>();Map<String,String> integrities=new TreeMap<>();long total=0;
        for(Object object:items) {
            if(!(object instanceof Map<?,?> item) || !item.keySet().equals(KEYS)) throw invalid("NPM_INVENTORY_SCHEMA");
            String name=string(item,"name"),version=string(item,"version"),path=string(item,"path");
            if(!NpmRegistryProtocolAdapter.packagePath(name,version).equals(path)) throw invalid("NPM_PACKAGE_PATH");
            NexusDependencyManifestService.checkPath(path);
            if(!(item.get("size") instanceof Number size) || !(size instanceof Integer || size instanceof Long)
                    || size.longValue()<=0 || size.longValue()>Math.min(limits.maxFileBytes(),NpmRegistryProtocolAdapter.MAX_TARBALL)) throw invalid("LIMIT_FILE_BYTES");
            total=Math.addExact(total,size.longValue());if(total>limits.maxTotalBytes())throw invalid("LIMIT_TOTAL_BYTES");
            String sha=string(item,"sha256"),integrity=string(item,"integrity");
            if(!sha.matches("[0-9a-f]{64}") || integrity.length()>1000 || strongest(integrity).isEmpty()) throw invalid("NPM_INTEGRITY");
            URI source=URI.create(string(item,"resolved"));
            if(!"https".equals(source.getScheme()) || source.getHost()==null || source.getUserInfo()!=null || source.getQuery()!=null || source.getFragment()!=null
                    || !source.getPath().endsWith(".tgz")) throw invalid("UNSUPPORTED_SOURCE");
            if(!(item.get("lockEntries") instanceof List<?> entries) || entries.isEmpty()
                    || entries.stream().anyMatch(e->!(e instanceof String s)||s.length()>1000))throw invalid("NPM_LOCK_ENTRIES");
            if(integrities.putIfAbsent(path,integrity)!=null)throw invalid("DUPLICATE_PATH");
            inventory.add(new InventoryItem(path,size.longValue(),sha,new Coordinates("",name,version,"","tgz"),"NPM",List.of("npm")));
        }
        inventory.sort(Comparator.comparing(InventoryItem::path));
        List<?> sorted=items.stream().sorted(Comparator.comparing(item->((Map<?,?>)item).get("path").toString())).toList();
        if(!items.equals(sorted))throw invalid("NPM_INVENTORY_ORDER");
        Map<String,Object> canonical=new TreeMap<>();
        for(String key:List.of("schemaVersion","format","lock","target","inventory","issues","omissions"))canonical.put(key,data.get(key));
        String hash=NexusDependencyManifestService.sha256(NexusDependencyManifestService.pythonJson(canonical));
        if(!hash.equals(data.get("manifestHash")))throw invalid("MANIFEST_HASH_MISMATCH");
        if(!(data.get("collectorVersion") instanceof String collector)||collector.length()>32)throw invalid("NPM_COLLECTOR_VERSION");
        // r17: Yarn Classic(yarn@1)은 lock 의 모든 OS·CPU optional 패키지를 먼저 받은 뒤 설치 단계에서 건너뛴다.
        // 한 플랫폼 것만 모은 묶음(PLATFORM_OPTIONAL 제외)은 "충돌 0"으로 승인돼도 빌드에서 404 로 실패했다 → 반입 단계에서 막는다.
        List<Map<String,Object>> problems=new ArrayList<>(issues.stream()
            .map(issue->Map.<String,Object>of("reason","NPM_PACKAGE_INCOMPLETE","detail",String.valueOf(issue))).toList());
        if(manager.startsWith("yarn@")) {
            long omittedOptional=omissions.stream().filter(o->o instanceof Map<?,?> m && "PLATFORM_OPTIONAL".equals(m.get("code"))).count();
            if(omittedOptional>0) problems.add(Map.of("reason","YARN_OPTIONAL_PLATFORM_OMITTED","detail",
                "Yarn Classic 은 모든 OS·CPU 의 optional 패키지를 받습니다. 다른 플랫폼 optional 패키지 "+omittedOptional
                    +"개가 빠져 있어 빌드가 실패합니다. 수집 도구 최신판으로 yarn.lock 전체(모든 플랫폼 optional 포함)를 다시 수집하세요."));
        }
        String status=problems.isEmpty()?"COMPLETE":"INCOMPLETE";
        return new ParsedManifest(hash,hash,collector,string(data,"status"),status,List.copyOf(inventory),total,
            List.of(),List.copyOf(problems),
            omissions.size(),0,0,false,"npm",Map.copyOf(integrities));
    }
    static void validate(Path file,String path,String integrity) throws Exception {
        String[] identity=NpmRegistryProtocolAdapter.fromPath(path);var metadata=NpmRegistryProtocolAdapter.metadata(file);
        if(!identity[0].equals(metadata.get("name"))||!identity[1].equals(metadata.get("version")))throw invalid("NPM_PACKAGE_IDENTITY");
        List<String> expected=strongest(integrity);
        if(expected.isEmpty())throw invalid("NPM_INTEGRITY");
        String algorithm=expected.getFirst().substring(0,expected.getFirst().indexOf('-'));
        var digest=MessageDigest.getInstance(algorithm.replace("sha","SHA-"));
        try(var input=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)){byte[] buffer=new byte[64<<10];for(int n;(n=input.read(buffer))!=-1;)digest.update(buffer,0,n);}
        String actual=algorithm+"-"+Base64.getEncoder().encodeToString(digest.digest());
        if(!expected.contains(actual))throw invalid("NPM_INTEGRITY_MISMATCH");
    }

    /**
     * SRI 문자열(공백으로 구분한 여러 값 가능, 예: "sha512-… sha1-…")에서 가장 강한 알고리즘의 값들.
     * npm·ssri 와 같이 가장 강한 알고리즘 하나로 대조한다. 형식·길이가 틀린 값이 있으면 빈 목록(거부).
     */
    static List<String> strongest(String integrity) {
        Map<String,Integer> lengths=Map.of("sha512",64,"sha384",48,"sha256",32,"sha1",20);
        Map<String,List<String>> byAlgorithm=new HashMap<>();
        String[] tokens=integrity==null?new String[0]:integrity.trim().split("\\s+");
        for(String token:tokens) {
            var match=java.util.regex.Pattern.compile("(sha512|sha384|sha256|sha1)-([A-Za-z0-9+/]+={0,2})").matcher(token);
            if(!match.matches())return List.of();
            byte[] decoded;
            try{decoded=Base64.getDecoder().decode(match.group(2));}catch(IllegalArgumentException e){return List.of();}
            if(decoded.length!=lengths.get(match.group(1)))return List.of();
            byAlgorithm.computeIfAbsent(match.group(1),k->new ArrayList<>()).add(token);
        }
        for(String algorithm:List.of("sha512","sha384","sha256","sha1"))
            if(byAlgorithm.containsKey(algorithm))return List.copyOf(byAlgorithm.get(algorithm));
        return List.of();
    }
    private static String string(Map<?,?> map,String key){if(!(map.get(key)instanceof String value))throw invalid("NPM_MANIFEST_SCHEMA");return value;}
    private static ManifestException invalid(String code){return new ManifestException(code,"npm 패키지를 확인할 수 없습니다: "+code);}
}
