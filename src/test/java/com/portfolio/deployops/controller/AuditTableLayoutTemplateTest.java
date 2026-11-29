package com.portfolio.deployops.controller;

import static org.assertj.core.api.Assertions.assertThat;
import com.portfolio.deployops.domain.AuditLog;
import com.portfolio.deployops.domain.AuditResult;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

class AuditTableLayoutTemplateTest {
    private String render(List<AuditLog> logs) {
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/"); resolver.setSuffix(".html"); resolver.setTemplateMode("HTML");
        var engine = new SpringTemplateEngine(); engine.setTemplateResolver(resolver);
        var sc = new MockServletContext(); var request = new MockHttpServletRequest(sc);
        request.setRequestURI("/deploy/audit");
        var exchange = JakartaServletWebApplication.buildApplication(sc).buildExchange(request, new MockHttpServletResponse());
        return engine.process("pages/audit", new WebContext(exchange, Locale.KOREAN,
            Map.of("auditLogs", new PageImpl<>(logs, PageRequest.of(0, 20), logs.isEmpty() ? 0 : 40), "filterActor", "", "filterFrom", "", "filterTo", "")));
    }
    @Test void longTargetRemainsEscapedAndExportableInScrollableTable() throws Exception {
        String target = "TLS 정책 devweb1 qa-relay-admin localhost:443 upstream=10.0.1.11:9090 certificate=qa-localhost <img src=x onerror=alert(1)>";
        var log = AuditLog.builder().actor("qa-admin").action("NGINX_TLS_POLICY_APPLY").targetType("NginxChangeRequest")
            .targetId("12").targetDesc(target).result(AuditResult.SUCCESS).ipAddress("10.0.0.10")
            .createdAt(LocalDateTime.of(2026,10,8,12,0)).build();
        String html=render(List.of(log));
        assertThat(html).contains("role=\"region\"", "tabindex=\"0\"", "가로로 스크롤", "width:100%;min-width:960px;table-layout:fixed", "word-break:normal;overflow-wrap:anywhere", "audit-log-table");
        var columns = java.util.regex.Pattern.compile("<col[^>]*style=\"width:(\\d+)px\"[^>]*>").matcher(html);
        var widths = new java.util.ArrayList<Integer>();
        while (columns.find()) widths.add(Integer.parseInt(columns.group(1)));
        // 고정 폭 합(776)이 1440 화면의 표 영역(1110)보다 작다: "대상" 열(폭 미지정)이 나머지를 쓰고 IP 열이 영역 안에 남는다.
        assertThat(widths).containsExactly(118, 110, 190, 150, 84, 124);
        assertThat(widths.stream().mapToInt(Integer::intValue).sum()).isLessThan(960);
        assertThat(html).doesNotContain("min-width:1280px");
        // 등록된 행위 코드는 한글 이름으로 보이고 코드는 보조로 남는다. 등록되지 않은 값은 그대로다.
        var settle = AuditLog.builder().actor("관리자").action("AGENT_UNKNOWN_SETTLE").targetType("Server").targetId("2")
            .result(AuditResult.SUCCESS).createdAt(LocalDateTime.of(2026,11,24,4,0)).build();
        var login = AuditLog.builder().actor("admin").action("로그인").targetType("User").targetId("1")
            .result(AuditResult.SUCCESS).createdAt(LocalDateTime.of(2026,11,24,4,1)).build();
        String labelled = render(List.of(settle, login));
        assertThat(labelled).contains(">미확정 작업 확정</span>", "audit-action-code\">AGENT_UNKNOWN_SETTLE</span>", ">로그인</span>");
        assertThat(labelled.split("audit-action-code", -1)).hasSize(2);
        assertThat(com.portfolio.deployops.view.AuditActionLabel.label("LOG_SEARCH")).isEqualTo("로그 검색");
        assertThat(com.portfolio.deployops.view.AuditActionLabel.label("LOG_TAIL")).isEqualTo("최근 로그 조회");
        assertThat(com.portfolio.deployops.view.AuditActionLabel.code("로그인")).isNull();
        assertThat(html).contains("NginxChangeRequest");
        assertThat(html).contains("&lt;img src=x onerror=alert(1)&gt;", "NGINX_TLS_POLICY_APPLY", "id=\"audit-table\"", "data-row=\"1\"");
        assertThat(html).contains("onclick=\"navigateAuditPage(1)\"");
        assertThat(html).doesNotContain("<img src=x", "text-overflow:ellipsis", "word-break:break-all");
        java.nio.file.Path path=java.nio.file.Path.of("target/test-artifacts/audit-layout-author-fixture.html");
        java.nio.file.Files.createDirectories(path.getParent());
        java.nio.file.Files.writeString(path,"<html><head><link rel=\"stylesheet\" href=\"file:///C:/work/deployops/src/main/resources/static/css/styles.css\"></head><body><main style=\"width:680px;margin:20px\">"+html+"</main></body></html>");
    }
    @Test void emptyStateAndSevenColumnsRemain() {
        String html=render(List.of());
        assertThat(html).contains("조건에 맞는 기록이 없습니다.", "colspan=\"7\"", "현재 페이지 CSV");
        assertThat(html.split("scope=\"col\"",-1)).hasSize(8);
    }
}
