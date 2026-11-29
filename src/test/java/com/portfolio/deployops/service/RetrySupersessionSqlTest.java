package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.portfolio.deployops.repository.DeployRequestRepository;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.scripting.xmltags.XMLLanguageDriver;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class RetrySupersessionSqlTest {
    @Test
    void actualMapperSqlUsesAttemptTimeOverlapProjectAndEnvironmentNotRequestIdOrder() throws Exception {
        String script = String.join(" ", DeployRequestRepository.class.getMethod("countSupersedingTargetAttempts",
            Long.class, Long.class, String.class, List.class, LocalDateTime.class).getAnnotation(Select.class).value());
        Map<String, Object> params = Map.of("requestId", 20L, "projectId", 3L, "environment", "PROD",
            "targetIds", List.of(11L, 12L), "since", LocalDateTime.of(2026, 10, 8, 2, 30));
        var bound = new XMLLanguageDriver().createSqlSource(new Configuration(), script, Map.class).getBoundSql(params);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:retry_supersession;MODE=MySQL")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE deploy_request (id BIGINT PRIMARY KEY, project_id BIGINT, environment VARCHAR(20))");
                statement.execute("CREATE TABLE remote_command_log (id BIGINT PRIMARY KEY, deploy_request_id BIGINT, server_id BIGINT, created_at TIMESTAMP, command_display VARCHAR(500), target_attempt_id BIGINT)");
                statement.execute("CREATE TABLE target_deployment_attempt (id BIGINT PRIMARY KEY, deploy_request_id BIGINT, server_id BIGINT, created_at TIMESTAMP)");
                statement.execute("INSERT INTO deploy_request VALUES (20,3,'PROD'),(10,3,'PROD'),(30,4,'PROD'),(40,3,'TEST'),(50,3,'PROD')");
                statement.execute("INSERT INTO remote_command_log(id,deploy_request_id,server_id,created_at) VALUES (1,20,11,'2026-10-08 02:31:00'),(2,30,11,'2026-10-08 02:32:00'),(3,40,11,'2026-10-08 02:32:00'),(4,50,99,'2026-10-08 02:32:00'),(5,10,11,'2026-10-08 02:29:00')");
            }
            try (var statement = connection.prepareStatement(bound.getSql())) {
                int index = 1;
                for (var parameter : bound.getParameterMappings()) {
                    Object value = bound.hasAdditionalParameter(parameter.getProperty())
                        ? bound.getAdditionalParameter(parameter.getProperty()) : params.get(parameter.getProperty());
                    statement.setObject(index++, value);
                }
                try (var result = statement.executeQuery()) { result.next(); assertThat(result.getLong(1)).isZero(); }
                try (var insert = connection.createStatement()) {
                    insert.execute("UPDATE remote_command_log SET created_at='2026-10-08 02:32:00' WHERE id=5");
                }
                try (var result = statement.executeQuery()) { result.next(); assertThat(result.getLong(1)).isEqualTo(1L); }
                try (var change = connection.createStatement()) {
                    change.execute("DELETE FROM remote_command_log WHERE id=5");
                    change.execute("INSERT INTO target_deployment_attempt VALUES (100,10,12,'2026-10-08 02:32:00')");
                }
                try (var result = statement.executeQuery()) { result.next(); assertThat(result.getLong(1)).isEqualTo(1L); }
            }
        }
    }

    @Test
    void anAttemptThatWasRefusedBeforeChangingAnythingDoesNotSupersedeTheFailedRequest() throws Exception {
        // r18 N6: 미복귀 롤링 때문에 첫 트래픽 제외에서 거절된 새 요청은 "이후 실행된 다른 배포"가 아니다.
        String script = String.join(" ", DeployRequestRepository.class.getMethod("countSupersedingTargetAttempts",
            Long.class, Long.class, String.class, List.class, LocalDateTime.class).getAnnotation(Select.class).value());
        Map<String, Object> params = Map.of("requestId", 46L, "projectId", 1L, "environment", "TEST",
            "targetIds", List.of(11L, 12L), "since", LocalDateTime.of(2026, 11, 24, 2, 0));
        var bound = new XMLLanguageDriver().createSqlSource(new Configuration(), script, Map.class).getBoundSql(params);
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:retry_supersession_refused;MODE=MySQL")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE deploy_request (id BIGINT PRIMARY KEY, project_id BIGINT, environment VARCHAR(20))");
                statement.execute("CREATE TABLE remote_command_log (id BIGINT PRIMARY KEY, deploy_request_id BIGINT, server_id BIGINT, created_at TIMESTAMP, command_display VARCHAR(500), target_attempt_id BIGINT)");
                statement.execute("CREATE TABLE target_deployment_attempt (id BIGINT PRIMARY KEY, deploy_request_id BIGINT, server_id BIGINT, created_at TIMESTAMP)");
                statement.execute("INSERT INTO deploy_request VALUES (46,1,'TEST'),(47,1,'TEST'),(48,1,'TEST')");
                // 요청 47: 대상 11 의 시도 1건, 첫 트래픽 제외에서 거절(아무것도 바꾸지 않음).
                statement.execute("INSERT INTO target_deployment_attempt VALUES (1,47,11,'2026-11-24 02:10:00')");
                statement.execute("INSERT INTO remote_command_log VALUES (1,47,11,'2026-11-24 02:10:01','rolling-target-not-started',1)");
            }
            java.util.function.LongSupplier count = () -> {
                try (var statement = connection.prepareStatement(bound.getSql())) {
                    int index = 1;
                    for (var parameter : bound.getParameterMappings()) {
                        Object value = bound.hasAdditionalParameter(parameter.getProperty())
                            ? bound.getAdditionalParameter(parameter.getProperty()) : params.get(parameter.getProperty());
                        statement.setObject(index++, value);
                    }
                    try (var result = statement.executeQuery()) { result.next(); return result.getLong(1); }
                } catch (java.sql.SQLException error) { throw new IllegalStateException(error); }
            };
            assertThat(count.getAsLong()).isZero();
            try (var statement = connection.createStatement()) {
                // 요청 48: 실제로 실행된 시도(교체 도중 실패) — 예전처럼 막는다.
                statement.execute("INSERT INTO target_deployment_attempt VALUES (2,48,12,'2026-11-24 02:20:00')");
                statement.execute("INSERT INTO remote_command_log VALUES (2,48,12,'2026-11-24 02:20:05','rolling-target-incomplete',2)");
            }
            assertThat(count.getAsLong()).isEqualTo(2);
            try (var statement = connection.createStatement()) {
                statement.execute("DELETE FROM remote_command_log WHERE id=2");
                statement.execute("DELETE FROM target_deployment_attempt WHERE id=2");
                // 기록 없이 끊긴 시도(결과 불명)도 실행된 것으로 본다.
                statement.execute("INSERT INTO target_deployment_attempt VALUES (3,48,12,'2026-11-24 02:30:00')");
            }
            assertThat(count.getAsLong()).isEqualTo(1);
        }
    }

    @Test
    void onlyAttemptsThatActuallyStartedCountAsPossiblyHoldingTraffic() throws Exception {
        // r18 5차: 트래픽 복구 접수 전에 "이 요청이 대상에서 무엇인가 시작했는가"를 센다.
        String sql = String.join(" ", DeployRequestRepository.class.getMethod("countStartedTargetAttempts", Long.class)
            .getAnnotation(Select.class).value()).replace("#{requestId}", "?");
        try (var connection = DriverManager.getConnection("jdbc:h2:mem:started_attempts;MODE=MySQL")) {
            try (var statement = connection.createStatement()) {
                statement.execute("CREATE TABLE remote_command_log (id BIGINT PRIMARY KEY, deploy_request_id BIGINT, server_id BIGINT, created_at TIMESTAMP, command_display VARCHAR(500), target_attempt_id BIGINT)");
                statement.execute("CREATE TABLE target_deployment_attempt (id BIGINT PRIMARY KEY, deploy_request_id BIGINT, server_id BIGINT, created_at TIMESTAMP)");
                // 64: 교체 도중 끊긴 시도(트래픽을 뺐을 수 있다). 66: 미복귀 롤링으로 거절. 67: 시도 기록 없음.
                statement.execute("INSERT INTO target_deployment_attempt VALUES (1,64,11,'2026-11-24 04:12:00'),(2,66,11,'2026-11-24 04:20:00'),(3,66,12,'2026-11-24 04:20:01')");
                statement.execute("INSERT INTO remote_command_log VALUES (1,64,11,'2026-11-24 04:12:30','rolling-target-incomplete',1),"
                    + "(2,66,11,'2026-11-24 04:20:00','rolling-target-not-started',2),(3,66,12,'2026-11-24 04:20:01','rolling-target-not-started',3)");
            }
            java.util.function.LongUnaryOperator count = id -> {
                try (var statement = connection.prepareStatement(sql)) {
                    statement.setLong(1, id);
                    try (var result = statement.executeQuery()) { result.next(); return result.getLong(1); }
                } catch (java.sql.SQLException error) { throw new IllegalStateException(error); }
            };
            assertThat(count.applyAsLong(64)).isEqualTo(1);
            assertThat(count.applyAsLong(66)).isZero();
            assertThat(count.applyAsLong(67)).isZero();
        }
    }
}
