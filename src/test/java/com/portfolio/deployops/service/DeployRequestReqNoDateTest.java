package com.portfolio.deployops.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Instant;
import org.junit.jupiter.api.Test;

class DeployRequestReqNoDateTest {

    @Test
    void earlyMorningKstRequestGetsTheKstDateNotTheUtcDate() {
        // 2026-11-25 03:13 KST == 2026-11-24 18:13 UTC (랩에서 REQ-20261124-064 로 잘못 붙었던 시각)
        assertEquals("20261125", DeployRequestService.reqNoDate(Instant.parse("2026-11-24T18:13:00Z")));
    }

    @Test
    void kstMidnightBoundary() {
        assertEquals("20261124", DeployRequestService.reqNoDate(Instant.parse("2026-11-24T14:59:59Z")));
        assertEquals("20261125", DeployRequestService.reqNoDate(Instant.parse("2026-11-24T15:00:00Z")));
    }

    @Test
    void daytimeIsUnchanged() {
        assertEquals("20261125", DeployRequestService.reqNoDate(Instant.parse("2026-11-25T05:00:00Z")));
    }
}
