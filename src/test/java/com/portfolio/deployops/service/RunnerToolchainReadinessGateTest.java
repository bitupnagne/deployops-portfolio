package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class RunnerToolchainReadinessGateTest {
    @Test
    void longRunnerPreparationRenewsTheOwnerLeaseBeforeAnotherWorkerCanEnter() throws Exception {
        var h = new ToolchainHarness();
        var actor = h.operator(10);
        var selection = h.selection("GRADLE", h.gradleMaterials("1.8.0_472"));
        var request = h.request(ToolchainHarness.PROJECT, selection, "slow-runner-pull", actor);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        h.runners = image -> {
            if (calls.getAndIncrement() == 0) {
                h.clock.advanceMinutes(3);
                String owner = h.catalogRepository.attempt(request.attemptId()).getLeaseOwner();
                h.provisioning.renewLease(request.attemptId(), owner);
                try {
                    assertThat(java.util.concurrent.CompletableFuture.supplyAsync(() -> h.provisioning.advance(request.attemptId()))
                        .get(5, java.util.concurrent.TimeUnit.SECONDS)).isFalse();
                } catch (Exception e) { throw new IllegalStateException(e); }
            }
            return new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "actual Runner proof");
        };
        h.provisioning.advance(request.attemptId());
        assertThat(h.provisioning.get(request.requestId(), actor).status()).isEqualTo("READY");
        assertThat(h.factory.triggers).hasValue(1);
    }
    @Test
    void unverifiedFactoryImageCannotBecomeReadyOrBind() throws Exception {
        var h = new ToolchainHarness();
        h.runners = image -> new RunnerToolchainPreparation.Result(
            RunnerToolchainPreparation.Status.UNVERIFIED, "Runner proof is missing");
        var actor = h.operator(10);
        var selection = h.selection("GRADLE", h.gradleMaterials("1.8.0_472"));
        var request = h.request(ToolchainHarness.PROJECT, selection, "unverified-01", actor);
        h.provisioning.advance(request.attemptId());

        var view = h.provisioning.get(request.requestId(), actor);
        assertThat(view.status()).isEqualTo("WAITING");
        assertThat(view.attemptStatus()).isEqualTo("PREPARING_RUNNERS");
        assertThat(h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD")).isNull();
    }

    @Test
    void reusedVerifiedImageMustRecheckRunnersWithoutAnotherFactoryBuild() throws Exception {
        var h = new ToolchainHarness();
        var actor = h.operator(10);
        var selection = h.selection("GRADLE", h.gradleMaterials("1.8.0_472"));
        h.runners = image -> new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "usable");
        var first = h.request(ToolchainHarness.PROJECT, selection, "prepared-first", actor);
        h.provisioning.advance(first.attemptId());
        assertThat(h.provisioning.get(first.requestId(), actor).status()).isEqualTo("READY");
        long generation = h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD").getGeneration();

        h.runners = image -> new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.UNVERIFIED, "cache removed");
        var reused = h.request(ToolchainHarness.PROJECT, selection, "reused-blocked", actor);
        assertThat(reused.status()).isEqualTo("WAITING");
        assertThat(reused.attemptId()).isNotNull();
        h.provisioning.advance(reused.attemptId());
        assertThat(h.provisioning.get(reused.requestId(), actor).status()).isEqualTo("WAITING");
        assertThat(h.catalogRepository.binding(ToolchainHarness.PROJECT, "*", "BUILD").getGeneration()).isEqualTo(generation);
        assertThat(h.factory.triggers).hasValue(1);

        h.runners = image -> new RunnerToolchainPreparation.Result(RunnerToolchainPreparation.Status.PREPARED, "restored");
        h.provisioning.advance(reused.attemptId());
        assertThat(h.provisioning.get(reused.requestId(), actor).status()).isEqualTo("READY");
        assertThat(h.factory.triggers).hasValue(1);
    }
}
