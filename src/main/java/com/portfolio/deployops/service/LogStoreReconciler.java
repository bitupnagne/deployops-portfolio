package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.repository.LogSegmentRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;

/**
 * r18 기동 시 파일·DB 대조. DB(log_segment)가 기준이다.
 *
 * <ul>
 *   <li>파일 없음 → state=MISSING</li>
 *   <li>파일이 committed_length 보다 짧음 → DAMAGED</li>
 *   <li>미봉인인데 더 김(직전 실패 꼬리) → committed_length 로 자름</li>
 *   <li>봉인인데 길이 다름 → DAMAGED, 사이드카가 없으면 DB 해시가 맞을 때 다시 씀</li>
 *   <li>DB 행이 없는 세그먼트 파일(백업 복원으로 DB 가 과거로 돌아간 경우 등) → quarantine/ 로 옮김.
 *       에이전트가 되감긴 커서부터 다시 보내므로 같은 행이 두 번 저장되지 않는다.</li>
 * </ul>
 * 수집과 동시에 돌아도 되도록 세그먼트 잠금 안에서 판단한다.
 */
@Slf4j
@Service
public class LogStoreReconciler {
    private final LogSegmentRepository segments;
    private final LogStore store;
    private final boolean enabled;

    public LogStoreReconciler(LogSegmentRepository segments, LogStore store,
                              @Value("${deployops.logs.reconcile-on-start:true}") boolean enabled) {
        this.segments = segments; this.store = store; this.enabled = enabled;
    }

    public record Report(int checked, int missing, int damaged, int truncated, int quarantined, int staleSidecars) {
        public Report(int checked, int missing, int damaged, int truncated, int quarantined) { this(checked, missing, damaged, truncated, quarantined, 0); }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (!enabled) return;
        Thread worker = new Thread(() -> {
            try {
                Report report = reconcile();
                if (report.missing() + report.damaged() + report.truncated() + report.quarantined() + report.staleSidecars() > 0) log.warn("log store reconcile: {}", report);
            } catch (RuntimeException | IOException e) {
                log.warn("log store reconcile failed: {}", e.toString());
            }
        }, "log-store-reconcile");
        worker.setDaemon(true);
        worker.start();
    }

    public Report reconcile() throws IOException {
        int checked = 0, missing = 0, damaged = 0, truncated = 0, quarantined = 0, staleSidecars = 0;
        long after = 0;
        while (true) {
            List<LogSegment> page = segments.page(after, 1000);
            if (page.isEmpty()) break;
            for (LogSegment candidate : page) {
                after = candidate.id();
                ReentrantLock lock = store.lockFor(candidate.relPath());
                lock.lock();
                try {
                    LogSegment row = segments.findById(candidate.id()).orElse(null);
                    if (row == null) continue;
                    checked++;
                    long size;
                    try { size = store.size(row.relPath()); }
                    catch (IllegalArgumentException invalidPath) { segments.setState(row.id(), LogSegment.STATE_DAMAGED); damaged++; continue; }
                    if (size < 0) {
                        if (!LogSegment.STATE_MISSING.equals(row.state())) { segments.setState(row.id(), LogSegment.STATE_MISSING); missing++; }
                        continue;
                    }
                    if (size < row.committedLength() || row.sealed() && size != row.committedLength()) {
                        if (!LogSegment.STATE_DAMAGED.equals(row.state())) { segments.setState(row.id(), LogSegment.STATE_DAMAGED); damaged++; }
                        continue;
                    }
                    Path file = store.resolve(row.relPath());
                    if (!row.sealed()) {
                        if (size > row.committedLength()) { store.truncate(row.relPath(), row.committedLength()); truncated++; }
                        // 복원 등으로 미봉인 행에 사이드카가 남아 있으면 지운다(다음 append·봉인이 막히지 않게).
                        if (Files.deleteIfExists(store.sidecar(file))) staleSidecars++;
                    } else if (row.sha256() != null) {
                        // 봉인 세그먼트는 내용 해시를 DB 값과 대조한다. 다르면 DAMAGED(검색·다운로드는 건너뛰고 알린다).
                        if (!row.sha256().equals(LogStore.sha256(file))) {
                            if (!LogSegment.STATE_DAMAGED.equals(row.state())) { segments.setState(row.id(), LogSegment.STATE_DAMAGED); damaged++; }
                            continue;
                        }
                        Path side = store.sidecar(file);
                        boolean sideOk = Files.exists(side, LinkOption.NOFOLLOW_LINKS)
                            && Files.readString(side, java.nio.charset.StandardCharsets.US_ASCII).startsWith(row.sha256() + "  ");
                        if (!sideOk) store.seal(row.relPath(), row.committedLength());
                    }
                    if (!LogSegment.STATE_OK.equals(row.state()) && size == row.committedLength()) segments.setState(row.id(), LogSegment.STATE_OK);
                } finally {
                    lock.unlock();
                }
            }
        }
        quarantined = quarantineOrphans();
        return new Report(checked, missing, damaged, truncated, quarantined, staleSidecars);
    }

    private int quarantineOrphans() throws IOException {
        Path v1 = store.root().resolve("v1");
        if (!Files.isDirectory(v1, LinkOption.NOFOLLOW_LINKS)) return 0;
        int moved = 0;
        List<Path> leafDirectories;
        try (var walk = Files.walk(v1, 5)) {
            leafDirectories = walk.filter(p -> Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS) && v1.relativize(p).getNameCount() == 4).toList();
        }
        for (Path dir : leafDirectories) {
            String prefix = store.root().relativize(dir).toString().replace('\\', '/') + "/";
            Set<String> known = new HashSet<>(segments.pathsUnder(prefix));
            List<Path> files;
            try (var list = Files.list(dir)) { files = list.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList(); }
            for (Path file : files) {
                String name = file.getFileName().toString();
                String segmentName = name.endsWith(".sha256") ? name.substring(0, name.length() - 7) : name;
                String rel = prefix + segmentName;
                if (!LogStore.validRelPath(rel)) {
                    if (!name.endsWith(".tmp")) { store.quarantine(file); moved++; }
                    continue;
                }
                ReentrantLock lock = store.lockFor(rel);
                lock.lock();
                try {
                    if (known.contains(rel) || segments.findByPath(rel).isPresent()) continue;
                    if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) { store.quarantine(file); moved++; }
                } finally {
                    lock.unlock();
                }
            }
        }
        return moved;
    }
}
