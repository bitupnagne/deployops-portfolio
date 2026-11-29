package com.portfolio.deployops.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.thymeleaf.context.WebContext;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import org.thymeleaf.web.servlet.JakartaServletWebApplication;

class NexusInitialPanelRenderTest {
    @Test
    void administratorFirstPaintHasOnlyRepositoryPanelBeforeJavascript() {
        assertInitialPanel(render("SUPER_ADMIN", false), "repositories");
    }

    @Test
    void operatorFirstPaintHasOnlyDependenciesPanelBeforeJavascript() {
        assertInitialPanel(render("OPERATOR", false), "dependencies");
    }

    @Test
    void projectDependencyLinkStartsInDependenciesWithoutWaitingForJavascript() {
        assertInitialPanel(render("SUPER_ADMIN", true), "dependencies");
    }

    private static void assertInitialPanel(String html, String selected) {
        var matcher = Pattern.compile("<div[^>]*data-nx-panel=\"([^\"]+)\"[^>]*>").matcher(html);
        int count = 0;
        while (matcher.find()) {
            count++;
            assertThat(matcher.group().contains("hidden=\"hidden\""))
                .as("initial visibility of %s", matcher.group(1))
                .isEqualTo(!matcher.group(1).equals(selected));
        }
        assertThat(count).isEqualTo(6);
        assertThat(html).contains("data-initial-panel=\"" + selected + "\"");
        assertThat(Pattern.compile("aria-selected=\"true\"").matcher(html).results().count()).isEqualTo(1);
    }

    private static String render(String role, boolean dependencyLink) {
        var resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode("HTML");
        var engine = new SpringTemplateEngine();
        engine.setTemplateResolver(resolver);
        var servletContext = new MockServletContext();
        var request = new MockHttpServletRequest(servletContext);
        request.setRequestURI("/deploy/nexus-operations");
        if (dependencyLink) request.addParameter("dependencyProjectId", "7");
        var exchange = JakartaServletWebApplication.buildApplication(servletContext)
            .buildExchange(request, new MockHttpServletResponse());
        return engine.process("pages/nexus-operations", new WebContext(exchange, Locale.KOREAN,
            Map.of("projects", List.of(), "currentUser", Map.of("id", 1, "role", role))));
    }
}
