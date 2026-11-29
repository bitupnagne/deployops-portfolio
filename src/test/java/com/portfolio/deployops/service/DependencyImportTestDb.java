package com.portfolio.deployops.service;

import com.portfolio.deployops.repository.*;
import javax.sql.DataSource;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * H2(MySQL mode) + 실제 V44·V58·V59 migration + 실제 MyBatis mapper + Spring 트랜잭션.
 * 감사 실패 시 같은 트랜잭션의 CAS 가 실제로 롤백되는지 검증할 수 있다. MariaDB 실측을 대신하지 않는다.
 */
final class DependencyImportTestDb {
    final DataSource dataSource;
    final JdbcTemplate jdbc;
    final TransactionTemplate transaction;
    final NexusDependencyImportRepository imports;
    final NexusDependencyUploadRepository uploads;
    final NexusDependencyDeleteRequestRepository deletes;
    final ExecutionGuardRepository guard;

    DependencyImportTestDb(String name) throws Exception {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + name + System.nanoTime()
            + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000", "sa", "");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE deployment_execution_guard(id INT PRIMARY KEY, nexus_maintenance_request_id BIGINT NULL,"
            + " nexus_restore_request_id BIGINT NULL, nexus_promotion_request_id BIGINT NULL)");
        jdbc.execute("INSERT INTO deployment_execution_guard(id) VALUES(1)");
        jdbc.execute("CREATE TABLE nexus_cleanup_request(id BIGINT PRIMARY KEY, status VARCHAR(32))");
        jdbc.execute("CREATE TABLE project_user_permissions(id BIGINT PRIMARY KEY, permission ENUM('PROJECT_VIEW','DEPLOY_REQUEST','MR_REVIEW','MR_APPROVE','MR_MERGE','TEST_APPROVE','PROD_APPROVE','TEST_EXECUTE','PROD_EXECUTE','ROLLBACK_EXECUTE','CI_VARIABLE_MANAGE','RUNTIME_CONFIG_MANAGE','RUNTIME_LOG_READ') NOT NULL)");
        try (var connection = dataSource.getConnection()) {
            for (String migration : new String[]{"V44__nexus_dependency_upload_sessions.sql", "V58__dependency_import_batches.sql",
                    "V59__dependency_delete_requests.sql", "V60__toolchain_catalog.sql", "V62__shared_dependency_oci_cache.sql"})
                ScriptUtils.executeSqlScript(connection, new FileSystemResource("src/main/resources/db/migration/" + migration));
        }
        var bean = new SqlSessionFactoryBean();
        bean.setDataSource(dataSource);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        bean.setConfiguration(configuration);
        SqlSessionFactory factory = bean.getObject();
        for (Class<?> mapper : new Class<?>[]{NexusDependencyImportRepository.class, NexusDependencyUploadRepository.class,
                NexusDependencyDeleteRequestRepository.class, ExecutionGuardRepository.class})
            factory.getConfiguration().addMapper(mapper);
        var template = new SqlSessionTemplate(factory);
        imports = template.getMapper(NexusDependencyImportRepository.class);
        uploads = template.getMapper(NexusDependencyUploadRepository.class);
        deletes = template.getMapper(NexusDependencyDeleteRequestRepository.class);
        guard = template.getMapper(ExecutionGuardRepository.class);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
    }

    String batchStatus(String id) { return jdbc.queryForObject("SELECT status FROM nexus_dependency_import_batch WHERE id=?", String.class, id); }
    boolean findBatchRemoteStarted(String id) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT remote_started FROM nexus_dependency_import_batch WHERE id=?", Boolean.class, id));
    }
    String itemStatus(String batchId, String path) {
        return jdbc.queryForObject("SELECT status FROM nexus_dependency_import_item WHERE batch_id=? AND target_path=?", String.class, batchId, path);
    }
}
