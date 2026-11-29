package com.portfolio.deployops.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * r18 실시간 tail 링버퍼. 수집이 커밋된 뒤 넣는다. 키(서버·소스·컨테이너)당 최근 2,000행, 메시지 합계 2 MiB.
 *
 * <p>컨테이너 이름은 에이전트가 정하므로 전체 상한을 둔다(r18 review 2): 링 개수 최대 {@value #MAX_RINGS},
 * 서버당 {@value #MAX_RINGS_PER_SERVER}, 전체 메시지 문자 {@value #MAX_TOTAL_CHARS}. 넘으면 가장 오래 쓰지 않은 링부터 버린다(LRU).
 * 링버퍼는 화면용 사본이라 버려도 세그먼트 파일·검색에는 영향이 없다(재기동 직후처럼 최신 세그먼트로 대체).
 * seq 는 JVM 안에서 단조 증가하며, 재기동하면 epoch 가 바뀐다. 단일 인스턴스 전제.
 */
@Component
public class LogTailBuffer {
    public static final int MAX_LINES = 2000;
    static final long MAX_CHARS = 2L * 1024 * 1024;
    static final int MAX_RINGS = 1024;
    static final int MAX_RINGS_PER_SERVER = 128;
    static final long MAX_TOTAL_CHARS = 64L * 1024 * 1024;
    private static final long IDLE_EVICT_MS = 24L * 3600 * 1000;

    public record TailLine(long seq, long serverId, String source, String containerName, Long projectId,
                           long tsMicros, String stream, String message) { }

    private static final class Ring {
        final long serverId;
        final Deque<TailLine> lines = new ArrayDeque<>();
        long chars;
        volatile long touchedAt = System.nanoTime();
        volatile boolean evicted;
        Ring(long serverId) { this.serverId = serverId; }
    }

    private final String epoch = UUID.randomUUID().toString().substring(0, 8);
    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong totalChars = new AtomicLong();
    private final Map<String, Ring> rings = new ConcurrentHashMap<>();
    private final long maxTotalChars;
    private final int maxRings;
    private final int maxRingsPerServer;

    public LogTailBuffer() { this(MAX_TOTAL_CHARS, MAX_RINGS, MAX_RINGS_PER_SERVER); }

    LogTailBuffer(long maxTotalChars, int maxRings, int maxRingsPerServer) {
        this.maxTotalChars = maxTotalChars; this.maxRings = maxRings; this.maxRingsPerServer = maxRingsPerServer;
    }

    public String epoch() { return epoch; }
    public long lastSeq() { return seq.get(); }
    int ringCount() { return rings.size(); }
    long totalChars() { return totalChars.get(); }

    static String key(long serverId, String source, String containerName) {
        return serverId + "|" + source + "|" + (containerName == null ? "-" : containerName);
    }

    public void add(long serverId, String source, String containerName, Long projectId, List<LogStore.StoredLine> lines) {
        if (lines.isEmpty()) return;
        String key = key(serverId, source, containerName);
        Ring ring = rings.get(key);
        if (ring == null) {
            synchronized (this) {
                ring = rings.get(key);
                if (ring == null) {
                    // 새 링을 만들기 전에 서버당·전체 개수 상한을 지킨다.
                    while (countForServer(serverId) >= maxRingsPerServer && evictLru(r -> r.serverId == serverId, null)) { }
                    while (rings.size() >= maxRings && evictLru(r -> true, null)) { }
                    ring = new Ring(serverId);
                    rings.put(key, ring);
                }
            }
        }
        synchronized (ring) {
            if (ring.evicted) return;
            for (LogStore.StoredLine line : lines) {
                TailLine row = new TailLine(seq.incrementAndGet(), serverId, source, containerName, projectId,
                    line.tsMicros(), line.stream(), line.message());
                ring.lines.addLast(row);
                ring.chars += line.message().length();
                totalChars.addAndGet(line.message().length());
                while (ring.lines.size() > MAX_LINES || ring.chars > MAX_CHARS && ring.lines.size() > 1) {
                    long removed = ring.lines.removeFirst().message().length();
                    ring.chars -= removed;
                    totalChars.addAndGet(-removed);
                }
            }
            ring.touchedAt = System.nanoTime();
        }
        if (totalChars.get() > maxTotalChars) {
            synchronized (this) {
                Ring current = ring;
                while (totalChars.get() > maxTotalChars && evictLru(r -> true, current)) { }
            }
        }
    }

    private int countForServer(long serverId) {
        int n = 0;
        for (Ring ring : rings.values()) if (ring.serverId == serverId) n++;
        return n;
    }

    /** 조건에 맞는 링 중 가장 오래 쓰지 않은 것을 버린다(keep 은 제외). @return 버렸으면 true */
    private boolean evictLru(Predicate<Ring> match, Ring keep) {
        Map.Entry<String, Ring> oldest = null;
        for (Map.Entry<String, Ring> entry : rings.entrySet()) {
            Ring ring = entry.getValue();
            if (ring == keep || !match.test(ring)) continue;
            if (oldest == null || ring.touchedAt < oldest.getValue().touchedAt) oldest = entry;
        }
        if (oldest == null) return false;
        remove(oldest.getKey(), oldest.getValue());
        return true;
    }

    private void remove(String key, Ring ring) {
        if (!rings.remove(key, ring)) return;
        synchronized (ring) {
            ring.evicted = true;
            totalChars.addAndGet(-ring.chars);
            ring.chars = 0;
            ring.lines.clear();
        }
    }

    /** afterSeq 다음 행들(최대 limit, 오래된 것부터). afterSeq 가 0 이면 마지막 limit 행. */
    public List<TailLine> tail(long serverId, String source, Predicate<TailLine> filter, long afterSeq, int limit) {
        String prefix = serverId + "|" + source + "|";
        List<TailLine> out = new ArrayList<>();
        for (Map.Entry<String, Ring> entry : rings.entrySet()) {
            if (!entry.getKey().startsWith(prefix)) continue;
            Ring ring = entry.getValue();
            synchronized (ring) {
                for (TailLine line : ring.lines) if (line.seq() > afterSeq && filter.test(line)) out.add(line);
            }
        }
        out.sort(Comparator.comparingLong(TailLine::seq));
        return out.size() > limit ? List.copyOf(out.subList(out.size() - limit, out.size())) : out;
    }

    @Scheduled(fixedDelay = 600_000)
    public void evictIdle() {
        long cutoff = System.nanoTime() - IDLE_EVICT_MS * 1_000_000L;
        for (Map.Entry<String, Ring> entry : rings.entrySet()) {
            if (entry.getValue().touchedAt < cutoff) {
                synchronized (this) { remove(entry.getKey(), entry.getValue()); }
            }
        }
    }
}
