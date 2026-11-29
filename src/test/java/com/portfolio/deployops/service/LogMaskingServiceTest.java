package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class LogMaskingServiceTest {
    final LogMaskingService masking = new LogMaskingService(new SecretMaskingService());

    String pii(String line) { return masking.mask(line, true, List.of()); }

    @Test void residentRegistrationNumbersWithHyphenAreMasked() {
        assertThat(pii("주민번호 900101-1234567 확인")).isEqualTo("주민번호 ******-******* 확인");
        assertThat(pii("rrn:020315-4123456,")).isEqualTo("rrn:******-*******,");
    }

    @Test void residentRegistrationNumbersWithoutHyphenNeedAValidCheckDigit() {
        // 880101-123456x: 가중치 (2,3,4,5,6,7,8,9,2,3,4,5) 합 146 → (11-146%11)%10 = 8
        assertThat(LogMaskingService.maskPii("id 8801011234568 end")).isEqualTo("id ******-******* end");
        assertThat(pii("id 8801011234561 end")).isEqualTo("id 8801011234561 end");
    }

    @Test void timestampsIdsAndHashesAreNotMaskedAsResidentNumbers() {
        // epoch ms(13자리): 월 자리가 63 → 주민번호 아님
        assertThat(pii("at 1763860301123 ms")).isEqualTo("at 1763860301123 ms");
        // 날짜 형태지만 성별 자리가 9
        assertThat(pii("batch 901231-9234567")).isEqualTo("batch 901231-9234567");
        // 해시·UUID 의 일부(앞뒤가 영숫자)
        assertThat(pii("sha256 a900101-1234567b")).isEqualTo("sha256 a900101-1234567b");
        assertThat(pii("trace 123e4567-e89b-12d3-a456-426614174000")).isEqualTo("trace 123e4567-e89b-12d3-a456-426614174000");
        assertThat(pii("2026-11-23T10:00:00.123+09:00 INFO started")).isEqualTo("2026-11-23T10:00:00.123+09:00 INFO started");
        // 13월은 없다
        assertThat(pii("x 901301-1234567")).isEqualTo("x 901301-1234567");
    }

    @Test void cardNumbersNeedLuhnAndKeepLastFourDigits() {
        assertThat(pii("card 4111-1111-1111-1111 ok")).isEqualTo("card ****-****-****-1111 ok");
        assertThat(pii("card 5500 0000 0000 0004")).isEqualTo("card **** **** **** 0004");
        assertThat(pii("card 4111111111111111")).isEqualTo("card ************1111");
        assertThat(pii("amex 378282246310005")).isEqualTo("amex ***********0005");
        // Luhn 실패
        assertThat(pii("card 4111-1111-1111-1112")).isEqualTo("card 4111-1111-1111-1112");
        // epoch µs(16자리, 1로 시작)와 Luhn 을 통과하더라도 1로 시작하는 주문번호는 가리지 않는다
        assertThat(pii("ts 1763860301123456")).isEqualTo("ts 1763860301123456");
        // 19자리 snowflake ID 는 구분자 없는 카드 규칙(15~16자리) 밖
        assertThat(pii("id 7395027394810273648")).isEqualTo("id 7395027394810273648");
    }

    @Test void phoneNumbersAreMaskedKeepingPrefixAndLastFour() {
        assertThat(pii("tel 010-1234-5678")).isEqualTo("tel 010-****-5678");
        assertThat(pii("tel 01012345678")).isEqualTo("tel 010****5678");
        assertThat(pii("tel 02-123-4567")).isEqualTo("tel 02-****-4567");
        assertThat(pii("tel 031-1234-5678")).isEqualTo("tel 031-****-5678");
        assertThat(pii("tel +82-10-1234-5678")).isEqualTo("tel +82-10-****-5678");
        // 날짜·버전·포트는 전화번호가 아니다
        assertThat(pii("date 2026-11-23 v1.0.10 port 8080")).isEqualTo("date 2026-11-23 v1.0.10 port 8080");
        assertThat(pii("hash 9f0101234567890abc")).isEqualTo("hash 9f0101234567890abc");
    }

    @Test void piiOffStillMasksSecrets() {
        assertThat(masking.mask("password=abc 010-1234-5678", false, List.of())).isEqualTo("password=*** 010-1234-5678");
    }

    @Test void runawayAdminPatternMasksTheWholeLineInsteadOfHanging() {
        String line = "a".repeat(5000);
        assertThat(masking.mask(line, false, List.of(Pattern.compile("(a+)+b")))).isEqualTo(LogMaskingService.TIMEOUT_MASK);
    }
}
