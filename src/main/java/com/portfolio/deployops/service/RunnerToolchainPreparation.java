package com.portfolio.deployops.service;

/**
 * 검증된 조합 이미지를 적격 Runner 의 실행 Docker daemon 에 digest 로 준비하는 단계(PREPARING_RUNNERS)의 연결점.
 * PREPARED만 binding/READY에 사용할 수 있다. 미확인·대기 결과는 준비 작업을 유지한다.
 */
public interface RunnerToolchainPreparation {

    enum Status { PREPARED, UNVERIFIED, PENDING, FAILED }

    /**
     * @param agentFailure Runner 호스트 Agent 가 실제로 확인을 실행했고 실패했다. 이때는 다음 확인을 늦춘다(r17 D5:
     *                     약 18초마다 Agent 작업이 끝없이 쌓였다). 연결 대기처럼 Agent 를 부르지 않은 미준비는 false.
     * @param code         호스트 도우미가 낸 고정 거부 코드(TOOLCHAIN_*). 거부가 아니면 null. note 에도 같은 코드가 들어 있다.
     */
    record Result(Status status, String note, boolean agentFailure, String code) {
        public Result(Status status, String note) { this(status, note, false, null); }
        public Result(Status status, String note, boolean agentFailure) { this(status, note, agentFailure, null); }
    }

    /** Runner 호스트에 승인 이미지(digest)가 없다는 고정 거부 코드. 실행 직전 재확인에서 이 코드면 한 번 다시 받는다(r18 R6). */
    String IMAGE_NOT_LOCAL = "TOOLCHAIN_IMAGE_NOT_LOCAL";

    Result prepare(ToolchainVerificationService.VerifiedToolchain image);

    /** 실제 프로젝트의 실행 가능한 Runner 전체를 확인한다. */
    default Result prepare(ToolchainVerificationService.VerifiedToolchain image, Long projectId) { return prepare(image); }

    /** 앱 실행 직전 확인. 운영 구현은 pull 없이 현재 daemon/cache를 새로 확인한다. */
    default Result verifyReady(ToolchainVerificationService.VerifiedToolchain image, Long projectId) {
        return prepare(image, projectId);
    }
}
