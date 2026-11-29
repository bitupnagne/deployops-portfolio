package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;

/**
 * 여러 프로젝트의 같은 조합 동시 요청 = 시도 1개·factory trigger 1회(DB UNIQUE active_spec_hash + lease CAS).
 * 기본은 H2. 실제 MariaDB 는 {@code -Dtoolchain.it.jdbcUrl=jdbc:mariadb://127.0.0.1:<port>/<db> -Dtoolchain.it.user=...
 * -Dtoolchain.it.password=...} 로 같은 시험을 돌린다(빈 시험용 schema 를 지정할 것: toolchain 표를 지우고 V60 을 적용한다).
 */
class ToolchainCatalogConcurrencyTest {

    @Test
    void concurrentRequestsAndWorkersProduceOneAttemptAndOneTrigger() throws Exception {
        ToolchainHarness h = new ToolchainHarness();
        var m = h.gradleMaterials("1.8.0_402");
        int projects = 8;
        var operators = new ArrayList<com.portfolio.deployops.config.SecurityUserDetails>();
        for (long p = 1; p <= projects; p++) operators.add(h.operator(100 + p, p));
        var plans = new ArrayList<ToolchainCatalogService.ToolchainPlan>();
        for (long p = 1; p <= projects; p++) plans.add(h.catalog.preview(p, h.selection("GRADLE", m), operators.get((int) p - 1)));

        ExecutorService pool = Executors.newFixedThreadPool(projects);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<ToolchainProvisioningService.ToolchainRequestView>> futures = new ArrayList<>();
        for (int i = 0; i < projects; i++) {
            final int index = i;
            futures.add(pool.submit(() -> {
                start.await();
                var plan = plans.get(index);
                return h.provisioning.request((long) index + 1, new ToolchainProvisioningService.RequestForm(h.selection("GRADLE", m),
                    plan.planHash(), plan.generation(), "concurrent-" + index + "-key", "동시 요청"), operators.get(index));
            }));
        }
        start.countDown();
        Set<String> attempts = new HashSet<>();
        for (var future : futures) attempts.add(future.get(60, TimeUnit.SECONDS).attemptId());
        assertThat(attempts).hasSize(1);
        assertThat(h.jdbc.queryForObject("SELECT COUNT(*) FROM toolchain_build_attempt", Integer.class)).isEqualTo(1);

        String attempt = attempts.iterator().next();
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Boolean>> workers = new ArrayList<>();
        for (int i = 0; i < 4; i++) workers.add(pool.submit(() -> { go.await(); return h.provisioning.advance(attempt); }));
        go.countDown();
        for (var worker : workers) worker.get(60, TimeUnit.SECONDS);
        h.provisioning.advance(attempt);   // lease 경쟁에서 진 worker 대신 남은 단계를 마무리
        pool.shutdownNow();

        assertThat(h.factory.triggers.get()).isEqualTo(1);
        assertThat(h.jdbc.queryForObject("SELECT COUNT(*) FROM toolchain_request WHERE status='READY'", Integer.class)).isEqualTo(projects);
        assertThat(h.jdbc.queryForObject("SELECT COUNT(*) FROM toolchain_image", Integer.class)).isEqualTo(1);
        assertThat(h.jdbc.queryForObject("SELECT COUNT(*) FROM project_toolchain_binding WHERE generation=1", Integer.class)).isEqualTo(projects);
    }
}
