package com.portfolio.deployops.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 운영 반입 뒤 동결된 V1과 순차 증분 마이그레이션의 계보를 검증한다. */
class MigrationLineageTest {

    private static final Path MIGRATIONS = Path.of("src", "main", "resources", "db", "migration");
    private static final String FROZEN_V1_SHA256 =
        "36438bef5576183d72fdf0d08cd6e3c4e8167c1c906143b729f44682c2e95462";

    /** 주석을 뺀 실행 SQL. 주석에 적힌 컬럼 이름이 오탐을 만들지 않게 한다. */
    private static String executableSql(Path file) throws Exception {
        return Files.readString(file).lines()
            .filter(line -> !line.stripLeading().startsWith("--"))
            .reduce("", (a, b) -> a + "\n" + b);
    }

    private static List<Path> versionedMigrationsAfterBaseline() throws Exception {
        try (var files = Files.list(MIGRATIONS)) {
            return files
                .filter(p -> p.getFileName().toString().matches("V\\d+__.*\\.sql"))
                .filter(p -> !p.getFileName().toString().startsWith("V1__"))
                .sorted()
                .toList();
        }
    }

    @Test
    @DisplayName("V1 에도 있는 컬럼을 추가하는 마이그레이션은 IF NOT EXISTS 를 쓴다")
    void migrationsThatMirrorBaselineColumnsMustBeIdempotent() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        List<String> offenders = new ArrayList<>();
        for (Path migration : versionedMigrationsAfterBaseline()) {
            unguardedBaselineColumns(baseline,executableSql(migration)).forEach(column ->
                offenders.add("%s: ADD COLUMN %s (같은 V1 테이블에도 있는데 IF NOT EXISTS 가 없다)"
                    .formatted(migration.getFileName(),column)));
        }

        assertThat(offenders)
            .as("신규 설치에서 ERROR 1060 으로 Flyway 가 멈춘다")
            .isEmpty();
    }

    private static List<String> unguardedBaselineColumns(String baseline,String migration) {
        Pattern tables=Pattern.compile("CREATE\\s+TABLE\\s+(?:IF\\s+NOT\\s+EXISTS\\s+)?`?([A-Za-z0-9_]+)`?\\s*\\((.*?);",
            Pattern.CASE_INSENSITIVE|Pattern.DOTALL);
        var definitions=new java.util.HashMap<String,String>();
        Matcher created=tables.matcher(baseline);
        while(created.find()) definitions.put(created.group(1).toLowerCase(java.util.Locale.ROOT),created.group(2));
        Pattern alter=Pattern.compile("ALTER\\s+TABLE\\s+`?([A-Za-z0-9_]+)`?(.*?);",
            Pattern.CASE_INSENSITIVE|Pattern.DOTALL);
        Pattern column=Pattern.compile("ADD\\s+COLUMN\\s+(IF\\s+NOT\\s+EXISTS\\s+)?`?([A-Za-z0-9_]+)`?",Pattern.CASE_INSENSITIVE);
        List<String> result=new ArrayList<>();
        Matcher changed=alter.matcher(migration);
        while(changed.find()) {
            String definition=definitions.getOrDefault(changed.group(1).toLowerCase(java.util.Locale.ROOT),"");
            Matcher added=column.matcher(changed.group(2));
            while(added.find()) {
                if(added.group(1)==null && Pattern.compile("(?m)^\\s*`"+Pattern.quote(added.group(2))+"`\\s+",
                    Pattern.CASE_INSENSITIVE).matcher(definition).find())
                    result.add(changed.group(1)+"."+added.group(2));
            }
        }
        return result;
    }

    @Test
    void baselineColumnGuardIsScopedToItsOwningTable() {
        String baseline="CREATE TABLE `project` (\n `approval_policy_id` BIGINT\n);\n"
            +"CREATE TABLE `server_group` (\n `id` BIGINT\n);";
        assertThat(unguardedBaselineColumns(baseline,"ALTER TABLE server_group ADD COLUMN approval_policy_id BIGINT;")).isEmpty();
        assertThat(unguardedBaselineColumns(baseline,"ALTER TABLE project ADD COLUMN approval_policy_id BIGINT;"))
            .containsExactly("project.approval_policy_id");
        assertThat(unguardedBaselineColumns(baseline,"ALTER TABLE project ADD COLUMN IF NOT EXISTS approval_policy_id BIGINT;")).isEmpty();
    }

    @Test
    @DisplayName("V1 에도 있는 인덱스를 만드는 마이그레이션은 IF NOT EXISTS 를 쓴다")
    void migrationsThatMirrorBaselineIndexesMustBeIdempotent() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        Pattern createIndex = Pattern.compile(
            "CREATE\\s+(?:UNIQUE\\s+)?INDEX\\s+(IF\\s+NOT\\s+EXISTS\\s+)?`?([A-Za-z0-9_]+)`?",
            Pattern.CASE_INSENSITIVE);

        List<String> offenders = new ArrayList<>();
        for (Path migration : versionedMigrationsAfterBaseline()) {
            Matcher matcher = createIndex.matcher(executableSql(migration));
            while (matcher.find()) {
                if (matcher.group(1) == null && baseline.contains(matcher.group(2))) {
                    offenders.add("%s: CREATE INDEX %s".formatted(
                        migration.getFileName(), matcher.group(2)));
                }
            }
        }

        assertThat(offenders).isEmpty();
    }

    @Test
    @DisplayName("승인 기록 사용자 중복 방지 제약은 V11에서 증분 적용한다")
    void approvalRecordUniquenessExistsInIncrementalMigration() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String incremental = executableSql(MIGRATIONS.resolve("V11__approval_policy_integrity.sql"));

        assertThat(baseline).doesNotContain("uk_approval_record_request_approver");
        assertThat(incremental)
            .contains("first_record.id < duplicate_record.id")
            .contains("CREATE UNIQUE INDEX IF NOT EXISTS `uk_approval_record_request_approver`")
            .contains("(`deploy_request_id`, `approver_id`)");
    }

    @Test
    @DisplayName("자동화 결정 출처와 다중 인스턴스 실행 잠금은 V13에서 증분 적용한다")
    void deploymentAutomationSchemaExistsInIncrementalMigration() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String incremental = executableSql(MIGRATIONS.resolve("V13__deployment_automation.sql"));

        assertThat(baseline)
            .doesNotContain("`approval_decision_source`")
            .doesNotContain("`execution_trigger`")
            .doesNotContain("deployment_execution_guard");
        assertThat(incremental)
            .contains("ADD COLUMN IF NOT EXISTS `approval_decision_source`")
            .contains("ADD COLUMN IF NOT EXISTS `execution_trigger`")
            .contains("CREATE TABLE IF NOT EXISTS `deployment_execution_guard`")
            .contains("CHECK (`id` = 1)")
            .contains("INSERT IGNORE INTO `deployment_execution_guard` (`id`) VALUES (1)");
    }

    @Test
    @DisplayName("검증 provenance와 자동 스캔 차단 필드는 V14에서만 증분 적용한다")
    void deploymentProvenanceExistsOnlyInV14() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String incremental = executableSql(
            MIGRATIONS.resolve("V14__deployment_provenance_and_project_guard.sql"));

        assertThat(baseline)
            .doesNotContain("`release_verification_status`")
            .doesNotContain("`release_verification_evidence_hash`")
            .doesNotContain("`auto_dispatch_blocked_at`");
        assertThat(incremental)
            .contains("ADD COLUMN IF NOT EXISTS `release_verification_status`")
            .contains("ADD COLUMN IF NOT EXISTS `release_verification_job_id`")
            .contains("ADD COLUMN IF NOT EXISTS `release_verification_evidence_hash`")
            .contains("ADD COLUMN IF NOT EXISTS `auto_dispatch_blocked_at`")
            .contains("CREATE INDEX IF NOT EXISTS `idx_deploy_request_auto_dispatch`");
    }

    @Test
    @DisplayName("HTTP 없는 PROC용 컨테이너 실행 상태는 V21에서 두 설정 테이블에 증분 적용한다")
    void containerRunningHealthModeExistsInV21() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String incremental = executableSql(MIGRATIONS.resolve("V21__container_running_health_mode.sql"));

        assertThat(baseline).doesNotContain("CONTAINER_RUNNING");
        assertThat(incremental)
            .contains("ALTER TABLE `project`")
            .contains("ALTER TABLE `deploy_component`")
            .contains("'CONTAINER_RUNNING'");
    }


    @Test
    @DisplayName("의존성 반입 batch(V58)·승인 삭제(V59)는 증분 migration 이며 권한 ENUM 순서를 보존한다")
    void dependencyImportAndDeleteSchemaExistOnlyInIncrementalMigrations() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String imports = executableSql(MIGRATIONS.resolve("V58__dependency_import_batches.sql"));
        String deletes = executableSql(MIGRATIONS.resolve("V59__dependency_delete_requests.sql"));
        assertThat(baseline).doesNotContain("nexus_dependency_import_batch").doesNotContain("nexus_dependency_delete_request");
        assertThat(imports)
            .contains("CREATE TABLE IF NOT EXISTS nexus_dependency_import_batch")
            .contains("CREATE TABLE IF NOT EXISTS nexus_dependency_import_item")
            .contains("UNIQUE KEY uk_dep_import_item_path (batch_id, path_sha256)")
            .contains("ADD COLUMN IF NOT EXISTS batch_id")
            .contains("'RUNTIME_CONFIG_MANAGE','RUNTIME_LOG_READ','DEPENDENCY_IMPORT_APPROVE') NOT NULL");
        assertThat(deletes)
            .contains("CREATE TABLE IF NOT EXISTS nexus_dependency_delete_request")
            .contains("contents_fingerprint CHAR(64) NOT NULL")
            .contains("'DEPENDENCY_IMPORT_APPROVE','DEPENDENCY_DELETE_APPROVE') NOT NULL");
        // Java enum order must match the stored ENUM order (ordinal-safe append only).
        var names = java.util.Arrays.stream(com.portfolio.deployops.domain.ProjectPermissionType.values()).map(Enum::name).toList();
        assertThat(names.subList(names.size() - 2, names.size())).containsExactly("DEPENDENCY_IMPORT_APPROVE", "DEPENDENCY_DELETE_APPROVE");
    }

    @Test
    @DisplayName("toolchain 카탈로그(V60)는 증분 migration 이며 spec 당 이미지 1개·진행 중 시도 1개를 DB UNIQUE 로 강제한다")
    void toolchainCatalogSchemaExistsOnlyInV60() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String catalog = executableSql(MIGRATIONS.resolve("V60__toolchain_catalog.sql"));
        assertThat(baseline).doesNotContain("toolchain_");
        assertThat(catalog)
            .contains("CREATE TABLE IF NOT EXISTS toolchain_material", "CREATE TABLE IF NOT EXISTS toolchain_image",
                "CREATE TABLE IF NOT EXISTS toolchain_build_attempt", "CREATE TABLE IF NOT EXISTS toolchain_request",
                "CREATE TABLE IF NOT EXISTS project_toolchain_binding")
            .contains("UNIQUE KEY uk_toolchain_image_spec (spec_hash)")
            .contains("UNIQUE KEY uk_toolchain_attempt_active_spec (active_spec_hash)")
            .contains("UNIQUE KEY uk_toolchain_material_revision (material_key, revision)")
            .contains("UNIQUE KEY uk_toolchain_material_live (live_key)")
            .contains("UNIQUE KEY uk_toolchain_request_idempotency (project_id, idempotency_key)")
            .contains("PRIMARY KEY (project_id, scope_key, kind)")
            .doesNotContainIgnoringCase("password").doesNotContainIgnoringCase("token");
    }

    @Test
    @DisplayName("빌드 설정 revision(V63)은 증분 migration 이며 내용 기준 UNIQUE·갱신 경로 없이 비밀값 열을 두지 않는다")
    void buildConfigurationRevisionSchemaExistsOnlyInV63() throws Exception {
        String baseline = executableSql(MIGRATIONS.resolve("V1__baseline.sql"));
        String revisions = executableSql(MIGRATIONS.resolve("V63__build_configuration_revision.sql"));
        assertThat(baseline).doesNotContain("build_configuration_revision");
        assertThat(revisions)
            .contains("CREATE TABLE IF NOT EXISTS build_configuration_revision")
            .contains("revision_id CHAR(64) NOT NULL PRIMARY KEY")
            .contains("UNIQUE KEY uk_build_configuration_revision_content (kind, content_sha256)")
            .doesNotContainIgnoringCase("password").doesNotContainIgnoringCase("token");
        String mapper = Files.readString(Path.of("src", "main", "java", "com", "portfolio", "deployops", "repository",
            "BuildConfigurationRevisionRepository.java"));
        assertThat(mapper).doesNotContain("@Update").contains("DELETE FROM build_configuration_revision WHERE revision_id = #{revisionId}");
    }

    @Test
    @DisplayName("운영 반입된 V1은 byte 단위로 동결한다")
    void baselineIsFrozen() throws Exception {
        byte[] baseline = Files.readAllBytes(MIGRATIONS.resolve("V1__baseline.sql"));
        String actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(baseline));

        assertThat(actual).isEqualTo(FROZEN_V1_SHA256);
    }

    @Test
    @DisplayName("Flyway repair는 기본 비활성이고 명시적 확인 문구 없이는 거부한다")
    void flywayRepairIsFailClosed() throws Exception {
        String config = Files.readString(Path.of(
            "src", "main", "java", "com", "portfolio", "deployops", "config", "FlywayConfig.java"));

        assertThat(config).contains("FlywayMigrationStrategy");
        assertThat(config).contains("${deploy.flyway.repair-on-migrate:false}");
        assertThat(config).contains("I_ACKNOWLEDGE_FLYWAY_CHECKSUM_REWRITE");
        assertThat(config).contains("flyway.repair()");
    }
}
