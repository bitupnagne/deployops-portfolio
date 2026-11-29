package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.*;
import org.junit.jupiter.api.Test;

class GitlabCiVariablePolicyGradleTest {
    @Test void gradleInitScriptIsSupportedMultilineFileVariable() {
        assertThat(GitlabCiVariablePolicy.KEYS).contains("GRADLE_INIT_SCRIPT_FILE");
        assertThat(GitlabCiVariablePolicy.variableType("GRADLE_INIT_SCRIPT_FILE")).isEqualTo("file");
        assertThat(GitlabCiVariablePolicy.masked("GRADLE_INIT_SCRIPT_FILE")).isFalse();
        assertThatCode(() -> GitlabCiVariablePolicy.validateValue("GRADLE_INIT_SCRIPT_FILE", "line1\nline2"))
            .doesNotThrowAnyException();
        assertThat(GitlabCiVariablePolicy.variableType("MAVEN_SETTINGS_FILE")).isEqualTo("file");
        assertThat(GitlabCiVariablePolicy.variableType("CI_BUILD_IMAGE")).isEqualTo("env_var");
    }
}
