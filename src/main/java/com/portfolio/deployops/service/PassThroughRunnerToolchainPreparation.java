package com.portfolio.deployops.service;

/**
 * 테스트/명시적 미연결 환경의 fail-closed 구현. 운영 bean은 실제 Agent 검증 서비스다.
 */
public class PassThroughRunnerToolchainPreparation implements RunnerToolchainPreparation {
    @Override
    public Result prepare(ToolchainVerificationService.VerifiedToolchain image) {
        return new Result(Status.UNVERIFIED, "Runner digest 준비 확인은 아직 연결되지 않았습니다(Task 6).");
    }
}
