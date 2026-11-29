package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.LogSegment;
import com.portfolio.deployops.repository.LogGapRepository;
import com.portfolio.deployops.repository.LogSegmentRepository;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * r18 세그먼트 봉인과 보존 기간 정리.
 *
 * <ul>
 *   <li>봉인(1분마다): 시간 버킷이 끝나고 10분 지난 미봉인 세그먼트를 committed_length 로 자르고 sha256 사이드카를 쓴다.
 *       같은 키의 앞 봉인 세그먼트 해시를 prev_sha256 에 남긴다(선택적 해시 체인).</li>
 *   <li>보존(매일 03:40): logs.retention-days 보다 오래된 봉인·손상·누락 세그먼트의 파일과 행, log_gap,
 *       quarantine 파일을 지운다. 저장소 배타 잠금(.store.lock) 안에서만 지운다. 보존 기간 안의 데이터는 고수위여도 지우지 않는다.</li>
 * </ul>
 */
@Slf4j
@Service
public class LogRetentionService {
    static final Duration SEAL_DELAY = Duration.ofMinutes(10);
    private static final int BATCH = 500;
    private final LogSegmentRepository segments;
    private final LogGapRepository gaps;
    private final LogStore store;
    private final LogSettingsService settings;
    private Clock clock = Clock.systemUTC();

    public LogRetentionService(LogSegmentRepository segments, LogGapRepository gaps, LogStore store, LogSettingsService settings) {
        this.segments = segments; this.gaps = gaps; this.store = store; this.settings = settings;
    }

    void setClock(Clock clock) { this.clock = clock; }

    private LocalDateTime nowUtc() { return LocalDateTime.now(clock.withZone(ZoneOffset.UTC)); }

    @Scheduled(fixedDelay = 60_000, initialDelay = 90_000)
    public void scheduledSeal() {
        try { sealDue(); } catch (RuntimeException e) { log.warn("log segment sealing failed: {}", e.toString()); }
    }

    /** @return 봉인한 세그먼트 수 */
    public int sealDue() {
        // hour_start + 1h + 10분 < now  ⇔  hour_start < now - 70분
        LocalDateTime cutoff = nowUtc().minus(SEAL_DELAY).minusHours(1);
        int sealed = 0;
        for (LogSegment candidate : segments.findUnsealedBefore(cutoff, BATCH)) {
            ReentrantLock lock = store.lockFor(candidate.relPath());
            lock.lock();
            try {
                LogSegment row = segments.findById(candidate.id()).orElse(null);
                if (row == null || row.sealed() || !LogSegment.STATE_OK.equals(row.state())) continue;
                String sha;
                try {
                    sha = store.seal(row.relPath(), row.committedLength());
                } catch (NoSuchFileException missing) {
                    segments.setState(row.id(), LogSegment.STATE_MISSING);
                    continue;
                } catch (IOException damaged) {
                    log.warn("log segment seal failed {}: {}", row.relPath(), damaged.getMessage());
                    segments.setState(row.id(), LogSegment.STATE_DAMAGED);
                    continue;
                }
                String prev = segments.findPreviousSealed(row).map(LogSegment::sha256).orElse(null);
                if (segments.markSealed(row.id(), row.committedLength(), sha, prev, nowUtc().truncatedTo(ChronoUnit.MILLIS)) == 1) sealed++;
            } finally {
                lock.unlock();
            }
        }
        return sealed;
    }

    /** 기본은 매일 03:40. 시험·점검 때는 deployops.logs.retention-cron(환경변수 DEPLOYOPS_LOGS_RETENTION_CRON)으로 주기를 바꿀 수 있다. */
    @Scheduled(cron = "${deployops.logs.retention-cron:0 40 3 * * *}")
    public void scheduledPurge() {
        try {
            int removed = purgeExpired();
            if (removed > 0) log.info("log retention removed {} segments", removed);
        } catch (IOException | RuntimeException e) {
            log.warn("log retention failed: {}", e.toString());
        }
    }

    /** @return 지운 세그먼트 수 */
    public int purgeExpired() throws IOException {
        int days = settings.current().retentionDays();
        LocalDateTime cutoff = cutoff(nowUtc(), days);
        return store.withStoreLock(() -> {
            int removed = 0;
            while (true) {
                List<LogSegment> expired = segments.findExpired(cutoff, BATCH);
                if (expired.isEmpty()) break;
                for (LogSegment row : expired) {
                    ReentrantLock lock = store.lockFor(row.relPath());
                    lock.lock();
                    try {
                        store.delete(row.relPath());
                        segments.delete(row.id());
                        removed++;
                    } catch (IOException e) {
                        log.warn("log segment delete failed {}: {}", row.relPath(), e.getMessage());
                        return removed;
                    } finally {
                        lock.unlock();
                    }
                }
                if (expired.size() < BATCH) break;
            }
            gaps.deleteBefore(cutoff);
            purgeQuarantine(cutoff);
            return removed;
        });
    }

    /** 예약 실행이 정각보다 조금 일찍 시작해도 그 정각의 기준을 쓰게 하는 여유. */
    static final Duration BOUNDARY_TOLERANCE = Duration.ofSeconds(5);

    /**
     * 보관 기준 시각(이 시각보다 앞선 시간대의 세그먼트를 지운다) = (지금을 시 단위로 내림) − 보관 일수.
     * 스케줄러는 정각 실행을 몇 밀리초 일찍 시작할 수 있다(00:59:59.99x). 그대로 내림하면 한 시간 전 기준이 되어
     * 그 실행에서는 새로 만료된 시간대를 지우지 못한다. 정각 직전 {@link #BOUNDARY_TOLERANCE} 안이면 그 정각으로 본다.
     */
    static LocalDateTime cutoff(LocalDateTime nowUtc, int retentionDays) {
        return nowUtc.plus(BOUNDARY_TOLERANCE).truncatedTo(ChronoUnit.HOURS).minusDays(retentionDays);
    }

    private void purgeQuarantine(LocalDateTime cutoff) throws IOException {
        Path quarantine = store.root().resolve("quarantine");
        if (!Files.isDirectory(quarantine, LinkOption.NOFOLLOW_LINKS)) return;
        long cutoffMillis = cutoff.toInstant(ZoneOffset.UTC).toEpochMilli();
        try (var files = Files.walk(quarantine)) {
            for (Path file : files.filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)).toList()) {
                if (Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis() < cutoffMillis) Files.deleteIfExists(file);
            }
        }
    }
}
