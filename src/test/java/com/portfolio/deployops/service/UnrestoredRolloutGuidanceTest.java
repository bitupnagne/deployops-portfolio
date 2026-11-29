package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** r18 N6: "미복귀 롤링" 거절은 어느 요청에서 트래픽 복구를 해야 하는지 알려 주고, 화면은 그 요청으로 가는 버튼을 그린다. */
class UnrestoredRolloutGuidanceTest {
    @Test void theRefusalNamesTheRequestThatStillHoldsTheTraffic() {
        String agent = "이 정책에 미복귀 롤링이 있습니다(세대 r46-REQ-20261124-017). 기존 배포의 트래픽 복구를 먼저 수행하세요.";
        String guidance = RolloutTrafficService.unrestoredRolloutGuidance(agent);
        assertThat(guidance).startsWith("\n조치: 배포 요청 REQ-20261124-017(요청 ID 46)이 이 연결의 트래픽을 빼 둔 채 끝났습니다.")
            .contains("① 그 요청 상세에서 [트래픽 복구]를 실행합니다.", "② 복구가 끝나면 새 배포 요청을 만듭니다.", "아무것도 바꾸지 않고 실패했습니다");
        String reason = "WEB test-web-01의 프로젝트 트래픽 제외 실패: " + agent + guidance;
        assertThat(RolloutTrafficService.blockingRequestId(reason)).isEqualTo(46L);
    }

    @Test void olderWebAgentsStillGetTheOrderWithoutARequestNumber() {
        String agent = "이 정책에 미복귀 롤링이 있습니다. 기존 배포의 트래픽 복구를 먼저 수행하세요.";
        String guidance = RolloutTrafficService.unrestoredRolloutGuidance(agent);
        assertThat(guidance).contains("이전에 실패한 배포 요청", "[트래픽 복구]", "새 배포 요청");
        assertThat(RolloutTrafficService.blockingRequestId(agent + guidance)).isNull();
    }

    @Test void theUnknownGuidanceSaysWhereTheTrafficRecoveryBelongs() {
        // r18 5차: 자기 작업이 미확정이면 "이 요청", 다른 요청의 작업 때문에 거절됐으면 "트래픽을 빼 둔 요청".
        assertThat(AgentQueueService.UNKNOWN_GUIDANCE).contains("③ 이 요청 상세의 [트래픽 복구]를 실행합니다");
        assertThat(AgentQueueService.unknownGuidance("트래픽을 빼 둔 요청 상세의"))
            .contains("③ 트래픽을 빼 둔 요청 상세의 [트래픽 복구]를 실행합니다").doesNotContain("이 요청 상세의")
            .containsSubsequence("[미확정 작업 확정]", "[트래픽 복구]", "새 배포 요청");
        var holder = RolloutTrafficService.trafficHolder("…③ 트래픽을 빼 둔 요청(배포 요청 REQ-20261124-035(요청 ID 64)) 상세의 [트래픽 복구]…");
        assertThat(holder).containsEntry("id", 64L).containsEntry("reqNo", "REQ-20261124-035");
        assertThat(RolloutTrafficService.trafficHolder("원격 배포 명령이 실패했습니다.")).isNull();
        assertThat(RolloutTrafficService.trafficHolder(null)).isNull();
    }

    @Test void otherFailuresAreLeftAlone() {
        assertThat(RolloutTrafficService.unrestoredRolloutGuidance("승인 당시 nginx 설정과 현재 파일이 다릅니다.")).isEmpty();
        assertThat(RolloutTrafficService.unrestoredRolloutGuidance(null)).isEmpty();
        assertThat(RolloutTrafficService.blockingRequestId("원격 배포 명령이 실패했습니다. exit=1 (요청 ID 46)")).isNull();
        assertThat(RolloutTrafficService.blockingRequestId(null)).isNull();
        assertThat(RemoteDeployService.TARGET_NOT_STARTED).isEqualTo("rolling-target-not-started");
        assertThat(AgentQueueService.UNKNOWN_GUIDANCE).containsSubsequence("[미확정 작업 확정]", "[트래픽 복구]", "새 배포 요청");
    }
}
