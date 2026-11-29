package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.repository.ToolchainCatalogRepository;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * durable polling 이 정본인 재조정(spec 7.2: webhook 은 힌트). 서버 재시작·lease 만료·응답 유실 뒤에도
 * 끝나지 않은 시도를 주기적으로 다시 진행시킨다. 여러 서버가 돌아도 lease CAS 로 한 worker 만 단계를 진행한다.
 */
@Slf4j
@Service
public class ToolchainReconciliationService {
    private final ToolchainCatalogRepository catalog;
    private final ToolchainProvisioningService provisioning;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "toolchain-provisioning");
        thread.setDaemon(true);
        return thread;
    });

    public ToolchainReconciliationService(ToolchainCatalogRepository catalog, ToolchainProvisioningService provisioning) {
        this.catalog = catalog; this.provisioning = provisioning;
    }

    @PostConstruct
    void connect() { provisioning.setKick(id -> worker.submit(() -> provisioning.advance(id))); }

    @PreDestroy
    void stop() { worker.shutdownNow(); }

    @Scheduled(fixedDelayString = "${deployops.toolchain.poll-ms:15000}")
    public void poll() {
        try {
            for (String id : catalog.dueAttempts(LocalDateTime.now())) provisioning.advance(id);
        } catch (RuntimeException e) {
            log.warn("toolchain reconciliation failed: {}", e.toString());
        }
    }

    static final long RECONCILE_INTERVAL_SECONDS = 10;
    private final java.util.Map<String, java.time.Instant> lastReconcile = new java.util.concurrent.ConcurrentHashMap<>();
    private java.time.Clock clock = java.time.Clock.systemUTC();
    /** 시험에서 동기 실행으로 바꿀 수 있다. 운영은 단일 worker 스레드에서 비동기로 진행한다. */
    private java.util.function.Consumer<Runnable> async = task -> worker.submit(task);

    void setClock(java.time.Clock clock) { this.clock = clock; }
    void setAsync(java.util.function.Consumer<Runnable> async) { this.async = async; }

    /**
     * 요청 하나의 시도를 다시 확인하도록 예약한다(GitLab pipeline·registry 재조회는 worker 가 비동기로 한다).
     * 요청 프로젝트의 OPERATOR/SUPER_ADMIN + CI_VARIABLE_MANAGE 만, 같은 시도는 10초에 한 번만 받는다.
     */
    public ToolchainProvisioningService.ToolchainRequestView reconcile(String requestId, SecurityUserDetails actor) {
        var view = provisioning.get(requestId, actor);   // 조회 권한 없으면 404
        if (!provisioning.canRequest(actor, view.projectId()))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.FORBIDDEN,
                "재확인은 운영자 역할과 프로젝트 CI 관리 권한(CI_VARIABLE_MANAGE)이 있어야 요청할 수 있습니다.");
        if (view.attemptId() == null) return view;
        java.time.Instant now = clock.instant();
        java.time.Instant previous = lastReconcile.get(view.attemptId());
        if (previous != null && previous.plusSeconds(RECONCILE_INTERVAL_SECONDS).isAfter(now))
            throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.TOO_MANY_REQUESTS,
                "방금 재확인을 요청했습니다. " + RECONCILE_INTERVAL_SECONDS + "초 뒤에 다시 시도하세요.");
        lastReconcile.put(view.attemptId(), now);
        if (lastReconcile.size() > 10_000) lastReconcile.entrySet().removeIf(e -> e.getValue().plusSeconds(RECONCILE_INTERVAL_SECONDS).isBefore(now));
        String attemptId = view.attemptId();
        async.accept(() -> provisioning.advance(attemptId));
        return view;
    }
}
