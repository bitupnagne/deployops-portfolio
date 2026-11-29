package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.NexusDependencyImportBatch;
import com.portfolio.deployops.domain.NexusDependencyImportItem;
import com.portfolio.deployops.repository.NexusDependencyImportRepository;
import java.util.*;
import org.springframework.stereotype.Service;

/**
 * 원격 사전검사. 각 경로를 실제로 GET 해 SHA-256 을 계산한다(HEAD·크기·이름만으로 같은 내용이라 판정하지 않는다).
 * NEW=원격 없음, SAME_CONTENT=원격 SHA-256 일치, CONFLICT=원격에 다른 내용. 읽기 전용이며 쓰기를 하지 않는다.
 */
@Service
public class NexusDependencyImportPreflightService {
    public static final String NEW = "NEW", SAME_CONTENT = "SAME_CONTENT", CONFLICT = "CONFLICT";
    private final NexusDependencyImportRepository imports;
    private final NexusMetadataService nexus;

    public NexusDependencyImportPreflightService(NexusDependencyImportRepository imports, NexusMetadataService nexus) {
        this.imports = imports; this.nexus = nexus;
    }

    public record Evidence(String itemId, String path, String action, String localSha256, String remoteSha256) {}
    public record ImportPreflight(String batchId, String preflightHash, List<Evidence> items, Map<String, Long> counts) {}

    /** 원격 상태 하나. 404 는 ABSENT, 내용이 다르면 DIFFERENT. 해시 계산 결과도 함께 돌려준다. */
    public record Remote(String state, Map<String, String> hashes) {
        public String sha256() { return hashes == null ? null : hashes.get("sha256"); }
    }

    public Remote remote(NexusDependencyImportBatch batch, String path, String expectedSha256, Runnable heartbeat) throws Exception {
        if ("npm".equals(batch.getRepositoryFormat())) {
            String[] identity=NpmRegistryProtocolAdapter.fromPath(path);
            Map<String,String> hashes=nexus.npmRegistry(batch.getNexusBaseUrl(),batch.getRepositoryName()).remote(identity[0],identity[1],heartbeat);
            return hashes==null?new Remote("ABSENT",null):new Remote(expectedSha256.equals(hashes.get("sha256"))?"SAME":"DIFFERENT",hashes);
        }
        Map<String, String> hashes = nexus.dependencyChecksums(batch.getNexusBaseUrl(), batch.getRepositoryName(), path, heartbeat);
        if (hashes == null) return new Remote("ABSENT", null);
        return new Remote(expectedSha256.equals(hashes.get("sha256")) ? "SAME" : "DIFFERENT", hashes);
    }

    public ImportPreflight preflight(String batchId) throws Exception {
        NexusDependencyImportBatch batch = imports.findBatch(batchId);
        if (batch == null) throw new IllegalArgumentException("반입 batch 를 찾을 수 없습니다.");
        if ("npm".equals(batch.getRepositoryFormat())) nexus.assertNpmRepository(batch.getRepositoryName());
        else nexus.assertDependencyRepository(batch.getRepositoryName(), batch.getRepositoryFormat());
        List<Evidence> evidence = new ArrayList<>();
        for (NexusDependencyImportItem item : imports.items(batchId)) {
            Remote remote = remote(batch, item.getTargetPath(), item.getSha256(), () -> {});
            String action = switch (remote.state()) { case "ABSENT" -> NEW; case "SAME" -> SAME_CONTENT; default -> CONFLICT; };
            item.setAction(action);
            item.setRemoteSha256(remote.sha256());
            item.setMessage(switch (action) {
                case NEW -> "원격 없음 · 새 파일";
                case SAME_CONTENT -> "원격 SHA-256 일치 · 다시 등록하지 않음";
                default -> "원격에 다른 내용이 있음 · 덮어쓰지 않음";
            });
            imports.saveItem(item);
            evidence.add(new Evidence(item.getId(), item.getTargetPath(), action, item.getSha256(), remote.sha256()));
        }
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String action : List.of(NEW, SAME_CONTENT, CONFLICT))
            counts.put(action, evidence.stream().filter(e -> e.action().equals(action)).count());
        return new ImportPreflight(batchId, hash(batch, evidence), evidence, counts);
    }

    /** 승인 결속 값: manifest·목적지 binding·경로별 판정·원격/로컬 SHA-256. 하나라도 바뀌면 다른 값이 된다. */
    static String hash(NexusDependencyImportBatch batch, List<Evidence> evidence) {
        StringBuilder text = new StringBuilder("preflight/v1\n").append(batch.getManifestHash()).append('\n')
            .append(batch.getBindingGeneration()).append('\n');
        evidence.stream().sorted(Comparator.comparing(Evidence::path)).forEach(e -> text.append(e.path()).append('|')
            .append(e.action()).append('|').append(e.localSha256()).append('|')
            .append(e.remoteSha256() == null ? "-" : e.remoteSha256()).append('\n'));
        return NexusDependencyManifestService.sha256(text.toString());
    }
}
