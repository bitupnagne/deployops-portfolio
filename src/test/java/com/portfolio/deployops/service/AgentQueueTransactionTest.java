package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.*;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.ServerRepository;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Exercises the shipped migration and broker SQL with actual transaction proxies and concurrent connections. */
class AgentQueueTransactionTest {
    JdbcTemplate jdbc;
    DriverManagerDataSource dataSource;
    DataSourceTransactionManager transactions;
    AgentQueueService queue;
    AgentQueueService target;
    ServerRepository servers;
    @TempDir Path files;

    @BeforeEach void prepareDatabase() throws Exception {
        dataSource=new DriverManagerDataSource("jdbc:h2:mem:agent_"+UUID.randomUUID()+";MODE=MariaDB;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000","sa","");
        jdbc=new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE server(id BIGINT PRIMARY KEY,name VARCHAR(255),server_type VARCHAR(16))");
        try(var connection=dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V53__outbound_server_agents.sql"));
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V65__agent_runtime_snapshots.sql"));
        }
        jdbc.update("INSERT INTO server(id,name,server_type,control_mode) VALUES(7,'WAS7','WAS','AGENT'),(8,'WEB8','WEB','AGENT')");
        servers=mock(ServerRepository.class);
        when(servers.findById(anyLong())).thenAnswer(call-> {
            long id=call.getArgument(0);
            var rows=jdbc.query("SELECT id,name,server_type,control_mode,agent_binding_id FROM server WHERE id=?",
                (r,n)->Server.builder().id(r.getLong(1)).name(r.getString(2)).serverType(ServerType.valueOf(r.getString(3)))
                    .controlMode(ServerControlMode.valueOf(r.getString(4))).agentBindingId(r.getString(5)).build(),id);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
        });
        transactions=new DataSourceTransactionManager(dataSource);
        target=spy(new AgentQueueService(jdbc,servers,new SecretCryptoService("transaction-test-key"),JsonMapper.builder().build()));
        var proxy=new ProxyFactory(target);
        proxy.setProxyTargetClass(true);
        proxy.addAdvice(new TransactionInterceptor(transactions,new AnnotationTransactionAttributeSource()));
        queue=(AgentQueueService)proxy.getProxy();
    }
    @AfterEach void closeDatabase() { if(jdbc!=null) jdbc.execute("DROP ALL OBJECTS"); }
    Server server(long id) { return servers.findById(id).orElseThrow(); }

    @Test void runtimeSnapshotsStayBoundToApprovedRegistrationAndExpire() {
        String auth = activeAgent(8L, "WEB");
        byte[] valid = ("""
            {"dockerAvailable":true,"nginxActive":true,"nginxConfigOk":true,"truncated":false,
             "containers":[{"projectId":6,"name":"portal","imageId":"sha256:%s","state":"running","restartCount":1,
             "cpuPercent":1.25,"memory":"28MiB / 128MiB","ports":[{"hostAddress":"127.0.0.1","hostPort":9080,"containerPort":8080,"protocol":"tcp"}]}]}
            """.formatted("a".repeat(64))).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        assertNull(queue.runtime(8L).snapshot());
        assertEquals(true, queue.recordRuntime(auth, valid).get("accepted"));
        var observed = queue.runtime(8L);
        assertFalse(observed.stale());
        assertEquals(9080, observed.snapshot().containers().getFirst().ports().getFirst().hostPort());
        assertEquals(413, assertThrows(ResponseStatusException.class,
            () -> queue.recordRuntime(auth, new byte[AgentQueueService.RUNTIME_BYTES + 1])).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> queue.recordRuntime(auth, new byte[]{(byte) 0xff})).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class,
            () -> queue.recordRuntime(auth, new String(valid, java.nio.charset.StandardCharsets.UTF_8)
                .replace("9080", "65536").getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value());
        assertEquals(observed.observedAt(), queue.runtime(8L).observedAt());

        jdbc.update("UPDATE server_agent_runtime_snapshot SET observed_at=? WHERE server_id=8", LocalDateTime.now().minusMinutes(2));
        assertTrue(queue.runtime(8L).stale());
        queue.revoke(8L);
        assertNull(queue.runtime(8L).snapshot());
        assertEquals(401, assertThrows(ResponseStatusException.class,
            () -> queue.recordRuntime(auth, valid)).getStatusCode().value());
        activeAgent(8L, "WEB");
        assertNull(queue.runtime(8L).snapshot());
        jdbc.update("UPDATE server_agent_runtime_snapshot SET observed_at=? WHERE server_id=8", LocalDateTime.now().minusHours(25));
        queue.pruneRuntime();
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM server_agent_runtime_snapshot", Integer.class));
    }

    @Test void runtimeSnapshotDisksAndListenersAreBoundedAndValidated() {
        String auth = activeAgent(7L, "WAS");
        String base = """
            {"dockerAvailable":true,"truncated":false,"containers":[],
             "disks":[{"mount":"/","usedPercent":41,"totalMiB":40000,"availableMiB":23000},{"mount":"/var/lib/docker","usedPercent":12,"totalMiB":100,"availableMiB":88}],
             "listeners":[{"address":"0.0.0.0","port":22},{"address":"127.0.0.1","port":9080},{"address":"::","port":80}]}
            """;
        assertEquals(true, queue.recordRuntime(auth, base.getBytes(java.nio.charset.StandardCharsets.UTF_8)).get("accepted"));
        var stored = queue.runtime(7L).snapshot();
        assertEquals(2, stored.disks().size());
        assertEquals(9080, stored.listeners().get(1).port());
        for (String invalid : List.of(base.replace("\"usedPercent\":41", "\"usedPercent\":101"),
                base.replace("\"mount\":\"/\"", "\"mount\":\"../etc\""),
                base.replace("\"availableMiB\":88", "\"availableMiB\":101"),
                base.replace("\"port\":22", "\"port\":0"),
                base.replace("\"address\":\"0.0.0.0\"", "\"address\":\"<script>\""),
                base.replace("\"nginxActive\"", "\"x\"").replace("\"truncated\":false", "\"truncated\":false,\"nginxActive\":true"))) {
            assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> queue.recordRuntime(auth, invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value(), invalid);
        }
    }

    @Test void runtimeSnapshotCarriesInspectFailureAndWebSelinuxState() {
        String web = activeAgent(8L, "WEB");
        String base = """
            {"dockerAvailable":true,"nginxActive":true,"nginxConfigOk":true,"truncated":false,"containerQueryFailed":true,
             "containers":[],"webGuardOk":true,"selinux":{"mode":"Enforcing","proxyAllowed":false}}
            """;
        assertEquals(true, queue.recordRuntime(web, base.getBytes(java.nio.charset.StandardCharsets.UTF_8)).get("accepted"));
        var stored = queue.runtime(8L).snapshot();
        assertTrue(stored.containerQueryFailed());
        assertEquals("Enforcing", stored.selinux().mode());
        assertFalse(stored.selinux().proxyAllowed());
        for (String invalid : List.of(base.replace("Enforcing", "Weird"),
                base.replace("\"mode\":\"Enforcing\",\"proxyAllowed\":false", "\"mode\":\"Disabled\",\"proxyAllowed\":true"),
                base.replace("\"containers\":[]", "\"containers\":[{\"projectId\":6,\"name\":\"p\",\"imageId\":\"sha256:" + "a".repeat(64)
                    + "\",\"state\":\"running\",\"restartCount\":0,\"ports\":[]}]"))) {
            assertEquals(400, assertThrows(ResponseStatusException.class,
                () -> queue.recordRuntime(web, invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value(), invalid);
        }
        String was = activeAgent(7L, "WAS");
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> queue.recordRuntime(was,
            "{\"dockerAvailable\":true,\"truncated\":false,\"containers\":[],\"selinux\":{\"mode\":\"Absent\"}}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value());
    }

    @Test void runtimeSnapshotCarriesNginxLogRotationStateForWebOnly() {
        // r18: logrotate 나 켜진 deploy-nginx-logrotate.timer 가 없으면 WEB agent 가 false 를 보낸다. 예전 agent 는 필드가 없다(null).
        String web = activeAgent(8L, "WEB");
        String base = "{\"dockerAvailable\":true,\"nginxActive\":true,\"nginxConfigOk\":true,\"truncated\":false,\"containers\":[],\"webGuardOk\":true%s}";
        queue.recordRuntime(web, String.format(base, ",\"nginxLogRotationOk\":false").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(Boolean.FALSE, queue.runtime(8L).snapshot().nginxLogRotationOk());
        queue.recordRuntime(web, String.format(base, ",\"nginxLogRotationOk\":true").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(Boolean.TRUE, queue.runtime(8L).snapshot().nginxLogRotationOk());
        assertEquals(null, queue.runtime(8L).snapshot().nginxLogRotationLastRunAgeSec());
        // r18 타이머 방식: 마지막 logrotate 실행이 몇 초 전인지 함께 온다. 음수는 거절한다.
        queue.recordRuntime(web, String.format(base, ",\"nginxLogRotationOk\":true,\"nginxLogRotationLastRunAgeSec\":7200")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(7200L, queue.runtime(8L).snapshot().nginxLogRotationLastRunAgeSec());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> queue.recordRuntime(web,
            String.format(base, ",\"nginxLogRotationOk\":true,\"nginxLogRotationLastRunAgeSec\":-1")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value());
        queue.recordRuntime(web, String.format(base, "").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(null, queue.runtime(8L).snapshot().nginxLogRotationOk());
        String was = activeAgent(7L, "WAS");
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> queue.recordRuntime(was,
            "{\"dockerAvailable\":true,\"truncated\":false,\"containers\":[],\"nginxLogRotationOk\":true}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value());
        queue.recordRuntime(was, "{\"dockerAvailable\":true,\"truncated\":false,\"containers\":[],\"nginxLogRotationOk\":null}"
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> queue.recordRuntime(was,
            "{\"dockerAvailable\":true,\"truncated\":false,\"containers\":[],\"nginxLogRotationLastRunAgeSec\":60}"
                .getBytes(java.nio.charset.StandardCharsets.UTF_8))).getStatusCode().value());
    }

    String activeAgent(long id,String role) {
        String code=String.valueOf(queue.issueCode(id).get("enrollmentCode"));
        String credential=String.valueOf(queue.enroll(new AgentProtocol.Enrollment(id,code,role,"machine-"+id,"host-"+id,"1.0.0")).get("credential"));
        queue.approve(id);
        queue.heartbeat("Bearer "+credential,new AgentProtocol.Heartbeat("host-"+id,"1.0.0",Map.of("ready",true,"role",role)));
        return "Bearer "+credential;
    }
    AgentQueueService.Task enqueueExec(boolean sensitive) {
        Map<String,Object> payload=new LinkedHashMap<>(); payload.put("argv",List.of("/usr/local/deploy/bin/deploy-agent-probe"));
        payload.put("stdinBase64",Base64.getEncoder().encodeToString("transaction-secret".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        return queue.enqueue(server(7),"EXEC",payload,sensitive,30,null,null,null);
    }
    String claim(String auth) {
        var raw=queue.poll(auth).get("task"); assertInstanceOf(Map.class,raw);
        return String.valueOf(((Map<?,?>)raw).get("id"));
    }

    @Test void enrollmentIsOneTimePendingCannotPollAndApprovalRotatesPinnedBinding() {
        var issued=queue.issueCode(7); String before=server(7).getAgentBindingId();
        String code=String.valueOf(issued.get("enrollmentCode"));
        var enrolled=queue.enroll(new AgentProtocol.Enrollment(7L,code,"WAS","machine7","was7","1.0.0"));
        String auth="Bearer "+enrolled.get("credential");
        assertEquals("PENDING",enrolled.get("state"));
        assertEquals(401,assertThrows(ResponseStatusException.class,()->queue.poll(auth)).getStatusCode().value());
        assertEquals(401,assertThrows(ResponseStatusException.class,()->queue.enroll(new AgentProtocol.Enrollment(7L,code,"WAS","machine7","was7","1.0.0"))).getStatusCode().value());
        var beat=queue.heartbeat(auth,new AgentProtocol.Heartbeat("was7","1.0.0",Map.of("ready",true,"protocol",1)));
        assertEquals("PENDING",beat.get("state"));
        // r19 버전 짝: 응답에 Deploy 판과 받아들이는 에이전트 프로토콜 범위가 있다(예전 에이전트는 이 키를 읽지 않는다).
        assertEquals(AgentProtocol.DEPLOY_RELEASE,beat.get("deployRelease"));
        assertEquals(Map.of("min",AgentProtocol.AGENT_PROTOCOL_MIN,"max",AgentProtocol.AGENT_PROTOCOL_MAX),beat.get("agentProtocol"));
        assertTrue(jdbc.queryForObject("SELECT readiness_json FROM server_agent WHERE server_id=7",String.class).contains("\"protocol\":1"));
        assertNotEquals(enrolled.get("credential"),jdbc.queryForObject("SELECT credential_hash FROM server_agent WHERE server_id=7",String.class));
        assertNull(jdbc.queryForObject("SELECT enrollment_hash FROM server_agent WHERE server_id=7",String.class));
        queue.approve(7);
        assertNotEquals(before,server(7).getAgentBindingId());
        assertNull(queue.poll(auth).get("task"));
        assertThrows(ResponseStatusException.class,()->queue.issueCode(7));
    }

    @Test void taskLifecycleEncryptsInputsRedactsSensitiveOutputsAndKeepsOnlyMetadataInHistory() {
        String auth=activeAgent(7,"WAS"); var task=enqueueExec(true);
        String encrypted=jdbc.queryForObject("SELECT payload_encrypted FROM server_agent_task WHERE id=?",String.class,task.id());
        assertTrue(encrypted.startsWith("enc:v2:")); assertFalse(encrypted.contains("transaction-secret"));
        assertFalse(encrypted.contains("dHJhbnNhY3Rpb24tc2VjcmV0"));
        assertEquals(task.id(),claim(auth)); assertEquals("CLAIMED",queue.task(task.id(),false).state());
        assertEquals(task.id(),claim(auth));
        queue.started(auth,task.id()); assertEquals("RUNNING",queue.task(task.id(),false).state());
        queue.result(auth,task.id(),new AgentProtocol.Result("SUCCEEDED",0,"secret-output","secret-error",5L));
        var completed=queue.task(task.id(),false);
        assertEquals("SUCCEEDED",completed.state()); assertEquals("",completed.stdout()); assertEquals("",completed.stderr());
        assertNull(queue.poll(auth).get("task"));
        var history=(List<?>)queue.status(7).get("recentTasks"); assertEquals(1,history.size());
        var item=(Map<?,?>)history.getFirst();
        assertEquals(Set.of("id","kind","state","createdAt","finishedAt","exitCode"),item.keySet());
        assertThrows(DataIntegrityViolationException.class,()->jdbc.update("DELETE FROM server WHERE id=7"));
    }

    @Test void taskCommitAndCompletionRemainVisibleInsideAnOuterRepeatableReadTransaction() throws Exception {
        String auth=activeAgent(7,"WAS");
        var outer=new TransactionTemplate(transactions); outer.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        var executor=Executors.newSingleThreadExecutor();
        try {
            outer.executeWithoutResult(status-> {
                assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM server_agent_task",Integer.class));
                var task=enqueueExec(false);
                Future<?> worker=executor.submit(()-> {
                    assertEquals(task.id(),claim(auth)); queue.started(auth,task.id());
                    queue.result(auth,task.id(),new AgentProtocol.Result("SUCCEEDED",0,"worker-visible","",9L));
                });
                try { worker.get(5,TimeUnit.SECONDS); } catch(Exception e) { throw new AssertionError(e); }
                assertEquals("SUCCEEDED",queue.task(task.id(),false).state());
                status.setRollbackOnly();
            });
            assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM server_agent_task WHERE state='SUCCEEDED'",Integer.class));
        } finally { executor.shutdownNow(); }
    }

    @Test void conflictingConcurrentResultsHaveExactlyOneWinnerAndNeverOverwriteIt() throws Exception {
        String auth=activeAgent(7,"WAS"); var task=enqueueExec(false); claim(auth); queue.started(auth,task.id());
        var executor=Executors.newFixedThreadPool(2); var barrier=new CyclicBarrier(2);
        try {
            Callable<String> success=()-> { barrier.await(); try { queue.result(auth,task.id(),new AgentProtocol.Result("SUCCEEDED",0,"winner-success","",1L)); return "accepted"; } catch(ResponseStatusException e) { return "rejected-"+e.getStatusCode().value(); } };
            Callable<String> failed=()-> { barrier.await(); try { queue.result(auth,task.id(),new AgentProtocol.Result("FAILED",7,"","winner-failed",2L)); return "accepted"; } catch(ResponseStatusException e) { return "rejected-"+e.getStatusCode().value(); } };
            var first=executor.submit(success); var second=executor.submit(failed);
            var outcomes=List.of(first.get(8,TimeUnit.SECONDS),second.get(8,TimeUnit.SECONDS));
            assertEquals(1,Collections.frequency(outcomes,"accepted")); assertEquals(1,Collections.frequency(outcomes,"rejected-409"));
            var finalTask=queue.task(task.id(),false);
            if("SUCCEEDED".equals(finalTask.state())) { assertEquals("winner-success",finalTask.stdout()); assertEquals(0,finalTask.exitCode()); }
            else { assertEquals("FAILED",finalTask.state()); assertEquals("winner-failed",finalTask.stderr()); assertEquals(7,finalTask.exitCode()); }
        } finally { executor.shutdownNow(); }
    }

    @Test void unknownOutcomeBlocksNewTasksButLateAuthoritativeResultReconcilesDurably() {
        String auth=activeAgent(7,"WAS"); var task=enqueueExec(false); claim(auth); queue.started(auth,task.id());
        queue.markUnknown(task.id());
        assertThrows(AgentOutcomeUnknownException.class,()->enqueueExec(false)); assertNull(queue.poll(auth).get("task"));
        queue.result(auth,task.id(),new AgentProtocol.Result("SUCCEEDED",0,"late-result","",500L));
        assertEquals("SUCCEEDED",queue.task(task.id(),false).state());
        assertEquals("late-result",queue.task(task.id(),false).stdout());
        assertDoesNotThrow(()->enqueueExec(false));
    }

    @Test void aTaskTheAgentNeverClaimedIsClosedAsNotStartedAndDoesNotBlockTheServer() {
        // r18 N10: 에이전트가 꺼져 있는 동안 내려간 작업. 받아 간 적이 없으므로 결과 불명이 아니다.
        String auth = activeAgent(7, "WAS");
        var task = enqueueExec(false);
        queue.markUnknown(task.id());
        var closed = queue.task(task.id(), false);
        assertEquals("FAILED", closed.state());
        assertEquals(AgentQueueService.NOT_DELIVERED_EXIT, closed.exitCode());
        assertNull(closed.resultHash()); assertNull(closed.startedAt()); assertNotNull(closed.finishedAt());
        assertTrue(closed.stderr().startsWith("NOT_DELIVERED: "));
        assertTrue(AgentQueueService.notDelivered(closed));
        // 미확정이 남지 않는다: 관리자 확정 없이 바로 다음 작업을 받을 수 있고, 닫힌 작업은 다시 내주지 않는다.
        assertNull(queue.status(7).get("busyTask"));
        // 최근 작업 목록에는 종료 코드 76 의 "실패"가 아니라 "전달하지 못함"으로 보인다(항목의 키는 그대로).
        var listed = (Map<?, ?>) ((List<?>) queue.status(7).get("recentTasks")).getFirst();
        assertEquals("NOT_DELIVERED", listed.get("state"));
        assertEquals(Set.of("id", "kind", "state", "createdAt", "finishedAt", "exitCode"), listed.keySet());
        assertNull(queue.poll(auth).get("task"));
        var next = enqueueExec(false);
        assertEquals(next.id(), claim(auth));
        // 닫힌 작업은 실행된 적이 없으므로 시작·결과 보고를 받지 않는다(성공으로 바뀌지 않는다).
        assertEquals(409, assertThrows(ResponseStatusException.class,
            () -> queue.result(auth, task.id(), new AgentProtocol.Result("SUCCEEDED", 0, "late", "", 1L))).getStatusCode().value());
        assertEquals("FAILED", queue.task(task.id(), false).state());
        // 에이전트가 낸 종료 코드 76 은 "전달하지 못함"이 아니다(결과 해시가 있다).
        queue.started(auth, next.id());
        queue.result(auth, next.id(), new AgentProtocol.Result("FAILED", 76, "", "real failure", 1L));
        assertFalse(AgentQueueService.notDelivered(queue.task(next.id(), false)));
    }

    @Test void aClaimedTaskStillBecomesUnknownAndAnExpiredUnclaimedOneIsClosedByThePoll() {
        String auth = activeAgent(7, "WAS");
        // 받아 간 작업: 기존 규칙 그대로 결과 불명이고 서버를 막는다(자동 성공·자동 종료 없음).
        var claimed = enqueueExec(false); claim(auth);
        queue.markUnknown(claimed.id());
        assertEquals("UNKNOWN", queue.task(claimed.id(), false).state());
        assertFalse(AgentQueueService.notDelivered(queue.task(claimed.id(), false)));
        var busy = assertThrows(AgentBusyException.class, () -> enqueueExec(false));
        assertTrue(busy.getMessage().contains("③ 트래픽을 빼 둔 요청 상세의 [트래픽 복구]"), busy.getMessage());
        assertFalse(busy.getMessage().contains("이 요청 상세의"));
        queue.result(auth, claimed.id(), new AgentProtocol.Result("FAILED", 75, "", "INTERRUPTED_BY_AGENT_RESTART(NOT_STARTED)", 0L));
        // 받아 가지 않은 채 유효 시간이 지난 작업: 에이전트가 돌아와 poll 해도 내주지 않고 닫는다.
        var expired = enqueueExec(false);
        jdbc.update("UPDATE server_agent_task SET expires_at=? WHERE id=?", LocalDateTime.now().minusSeconds(1), expired.id());
        assertNull(queue.poll(auth).get("task"));
        assertTrue(AgentQueueService.notDelivered(queue.task(expired.id(), false)));
        assertNull(queue.status(7).get("busyTask"));
    }

    @SuppressWarnings("unchecked")
    @Test void theFailedRequestOfAnUnknownTaskIsTheOneThatWaitedForItNotALaterRefusedOne() {
        // r18 5차: 같은 작업 때문에 나중에 거절된 새 요청이 아니라, 그 작업을 기다리다 실패한 요청을 가리킨다.
        jdbc.execute("CREATE TABLE deploy_request(id BIGINT PRIMARY KEY,req_no VARCHAR(30),status VARCHAR(30),failure_reason TEXT)");
        String auth = activeAgent(7, "WAS");
        var task = enqueueExec(false); claim(auth); queue.started(auth, task.id());
        queue.markUnknown(task.id());
        jdbc.update("INSERT INTO deploy_request VALUES(64,'REQ-20261124-035','TEST_FAILED',?)",
            "에이전트 작업의 실행 결과를 확인 중입니다. 자동 재실행·보상은 중지했습니다. 작업 " + task.id() + AgentQueueService.UNKNOWN_GUIDANCE);
        var refused = assertThrows(AgentBusyException.class, () -> enqueueExec(false));
        assertTrue(refused.getMessage().contains("③ 트래픽을 빼 둔 요청(배포 요청 REQ-20261124-035(요청 ID 64)) 상세의 [트래픽 복구]"), refused.getMessage());
        jdbc.update("INSERT INTO deploy_request VALUES(65,'REQ-20261124-036','TEST_FAILED',?)", refused.getMessage());
        assertEquals(64L, queue.requestOfTask(task.id()).get("id"));
        assertEquals("REQ-20261124-035", ((Map<String, Object>) ((Map<String, Object>) queue.status(7).get("busyTask")).get("request")).get("reqNo"));
        assertEquals(64L, RolloutTrafficService.trafficHolder(refused.getMessage()).get("id"));
        assertNull(RolloutTrafficService.trafficHolder(AgentQueueService.UNKNOWN_GUIDANCE));
    }

    private void heartbeat(String auth, Map<String, Object> tasks) {
        Map<String, Object> readiness = new LinkedHashMap<>();
        readiness.put("ready", true); readiness.put("role", "WAS");
        if (tasks != null) readiness.put("tasks", tasks);
        queue.heartbeat(auth, new AgentProtocol.Heartbeat("host-7", "1.2.0", readiness));
    }

    @SuppressWarnings("unchecked")
    @Test void anUnknownTaskIsSettledWithoutRevokingOnlyWhenTheSameAgentReportsNothingRunning() {
        // r18 N5: 배포 도중 에이전트가 재시작돼 결과 불명으로 남은 작업. 등록 해제·재등록 없이 관리자가 확정한다.
        String auth = activeAgent(7, "WAS"); Server pinned = server(7);
        var task = enqueueExec(false); claim(auth); queue.started(auth, task.id());
        queue.result(auth, task.id(), new AgentProtocol.Result("UNCERTAIN", 125, "", "Worker restarted before durable completion", 0L));
        assertEquals("UNKNOWN", queue.task(task.id(), false).state());
        assertThrows(AgentOutcomeUnknownException.class, () -> enqueueExec(false));

        // 이전 버전 에이전트(작업 수를 보고하지 않음): 확정할 수 없다.
        Map<String, Object> busy = (Map<String, Object>) queue.status(7).get("busyTask");
        assertEquals(false, busy.get("settleAllowed"));
        assertTrue(String.valueOf(busy.get("settleBlockedReason")).contains("이전 버전"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true)).getStatusCode().value());
        // 아직 실행 중이거나 보고하지 못한 결과가 있다고 하면 거절한다.
        heartbeat(auth, Map.of("running", 1, "unreported", 0));
        var running = assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true));
        assertEquals(409, running.getStatusCode().value());
        assertTrue(String.valueOf(running.getReason()).contains("아직 작업을 실행 중"));
        heartbeat(auth, Map.of("running", 0, "unreported", 1));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true)).getStatusCode().value());
        // 실행 중 0·미보고 0: 사유와 확인 표시가 있어야 한다.
        heartbeat(auth, Map.of("running", 0, "unreported", 0));
        assertEquals(true, ((Map<String, Object>) queue.status(7).get("busyTask")).get("settleAllowed"));
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), " ", true)).getStatusCode().value());
        assertEquals(400, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", false)).getStatusCode().value());
        assertEquals("UNKNOWN", queue.task(task.id(), false).state());

        queue.settleUnknown(7, task.id(), "devweb1 컨테이너가 직전 버전으로 서비스 중임을 확인", true);

        assertEquals("RESOLVED_UNKNOWN", queue.task(task.id(), false).state());
        assertNull(queue.status(7).get("busyTask"));
        // 등록·인증·바인딩은 그대로이고 바로 다음 작업을 받을 수 있다. 성공으로 바뀌지 않는다.
        assertEquals("ACTIVE", queue.status(7).get("registrationState"));
        assertEquals(pinned.getAgentBindingId(), server(7).getAgentBindingId());
        var next = enqueueExec(false);
        assertEquals(next.id(), claim(auth));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "다시", true)).getStatusCode().value());
        // 같은 결과를 에이전트가 다시 보내도 받아 줄 뿐 상태는 바뀌지 않는다.
        assertEquals("RESOLVED_UNKNOWN", queue.result(auth, task.id(),
            new AgentProtocol.Result("UNCERTAIN", 125, "", "Worker restarted before durable completion", 0L)).get("state"));
    }

    @Test void aLateResultForASettledTaskIsAcknowledgedButNotAccepted() {
        // 서버가 시간 초과로 결과 불명 처리한 작업(에이전트 결과 없음)을 확정한 뒤 늦은 결과가 와도 에이전트가 막히지 않는다.
        String auth = activeAgent(7, "WAS");
        var task = enqueueExec(false); claim(auth); queue.started(auth, task.id());
        queue.markUnknown(task.id());
        heartbeat(auth, Map.of("running", 0, "unreported", 0));
        queue.settleUnknown(7, task.id(), "서버 상태 확인", true);
        assertEquals("RESOLVED_UNKNOWN", queue.result(auth, task.id(), new AgentProtocol.Result("SUCCEEDED", 0, "late", "", 1L)).get("state"));
        var settled = queue.task(task.id(), false);
        assertEquals("RESOLVED_UNKNOWN", settled.state());
        assertNull(settled.exitCode());
        assertNull(settled.resultHash());
    }

    @Test void settlingNeedsAConnectedApprovedAgentOfTheSameRegistration() {
        String auth = activeAgent(7, "WAS");
        var task = enqueueExec(false); claim(auth); queue.started(auth, task.id());
        queue.markUnknown(task.id());
        heartbeat(auth, Map.of("running", 0, "unreported", 0));
        jdbc.update("UPDATE server_agent SET last_seen_at=? WHERE server_id=7", java.time.LocalDateTime.now().minusMinutes(5));
        var offline = assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true));
        assertEquals(409, offline.getStatusCode().value());
        assertTrue(String.valueOf(offline.getReason()).contains("최근 보고가 없습니다"));
        // r18(낮음): 에이전트가 멈춘 뒤에도 약 60초 동안은 "연결됨"으로 보인다. 그 사이의 확정은 받지 않는다.
        jdbc.update("UPDATE server_agent SET last_seen_at=? WHERE server_id=7", java.time.LocalDateTime.now().minusSeconds(30));
        assertEquals(true, queue.status(7).get("connected"));
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true)).getStatusCode().value());
        // 작업이 미확정이 되기 전의 보고도 근거가 아니다(그 뒤에 온 보고가 있어야 한다).
        jdbc.update("UPDATE server_agent SET last_seen_at=? WHERE server_id=7", java.time.LocalDateTime.now().minusSeconds(2));
        jdbc.update("UPDATE server_agent_task SET finished_at=? WHERE id=?", java.time.LocalDateTime.now(), task.id());
        var stale = assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true));
        assertEquals(409, stale.getStatusCode().value());
        assertTrue(String.valueOf(stale.getReason()).contains("미확정이 되기 전"));
        assertEquals("UNKNOWN", queue.task(task.id(), false).state());
        // 등록을 해제한 뒤에는 기존 절차(등록 해제 → 결과 불명 작업 종료)만 쓸 수 있다.
        queue.revoke(7);
        assertEquals(409, assertThrows(ResponseStatusException.class, () -> queue.settleUnknown(7, task.id(), "확인", true)).getStatusCode().value());
        queue.resolveUnknown(7, task.id(), "서버에서 실행 중지 확인", true);
        assertEquals("RESOLVED_UNKNOWN", queue.task(task.id(), false).state());
    }

    @Test void artifactDownloadIsScopedToClaimedTaskAndOtherAgentCannotReadIt() throws Exception {
        String auth=activeAgent(7,"WAS"), other=activeAgent(8,"WEB");
        Path source=Files.writeString(files.resolve("image.tar"),"immutable-image");
        String hash=AgentQueueService.sha(source); long size=Files.size(source);
        var task=queue.enqueue(server(7),"COPY",Map.of("argv",List.of(),"file",Map.of("path","/var/tmp/deploy-ops/image.tar","sha256",hash,"size",size)),false,30,source,hash,size);
        assertThrows(ResponseStatusException.class,()->queue.artifact(auth,task.id()));
        String claimed=claim(auth); assertEquals(task.id(),claimed);
        assertEquals(source,queue.artifact(auth,task.id()));
        assertEquals(401,assertThrows(ResponseStatusException.class,()->queue.artifact(other,task.id())).getStatusCode().value());
        Files.writeString(source,"changed-image");
        assertEquals(409,assertThrows(ResponseStatusException.class,()->queue.artifact(auth,task.id())).getStatusCode().value());
    }

    @Test void revocationManualResolutionAndNewEnrollmentInvalidateTheOldCredentialAndBinding() {
        String auth=activeAgent(7,"WAS"); Server pinned=server(7); var task=enqueueExec(false); claim(auth); queue.started(auth,task.id());
        queue.revoke(7); assertEquals("UNKNOWN",queue.task(task.id(),false).state());
        assertEquals(401,assertThrows(ResponseStatusException.class,()->queue.heartbeat(auth,new AgentProtocol.Heartbeat("was7","1",Map.of()))).getStatusCode().value());
        assertThrows(ResponseStatusException.class,()->queue.issueCode(7));
        queue.resolveUnknown(7,task.id(),"서버에서 실행 중지 및 현재 상태 확인",true);
        assertEquals("RESOLVED_UNKNOWN",queue.task(task.id(),false).state());
        String replacement=activeAgent(7,"WAS");
        assertNotEquals(auth,replacement); assertNotEquals(pinned.getAgentBindingId(),server(7).getAgentBindingId());
        assertThrows(RemoteExecutionException.class,()->queue.enqueue(pinned,"EXEC",Map.of("argv",List.of("probe")),false,30,null,null,null));
    }
    @Test void migrationCanResumeAfterNonTransactionalDdlWithoutDeletingExistingRegistration() throws Exception {
        activeAgent(7,"WAS");
        String binding=server(7).getAgentBindingId();
        jdbc.execute("DROP TABLE server_agent_task");
        try(var connection=dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V53__outbound_server_agents.sql"));
        }
        assertEquals(binding,server(7).getAgentBindingId());
        assertEquals("ACTIVE",jdbc.queryForObject("SELECT state FROM server_agent WHERE server_id=7",String.class));
        var task=enqueueExec(true);
        assertTrue(jdbc.queryForObject("SELECT is_sensitive FROM server_agent_task WHERE id=?",Boolean.class,task.id()));
        try(var connection=dataSource.getConnection()) {
            ScriptUtils.executeSqlScript(connection,new ClassPathResource("db/migration/V53__outbound_server_agents.sql"));
        }
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM server_agent_task",Integer.class));
    }
    @Test void ordinaryOutputIsEncryptedAtRestAndLiteralCipherLikeTextRoundTripsWithoutChangingResultHash() {
        String auth=activeAgent(7,"WAS"); var task=enqueueExec(false); claim(auth); queue.started(auth,task.id());
        String output="enc:v2:literal-application-output\n{\"configuration\":\"unchanged\"}";
        var result=new AgentProtocol.Result("SUCCEEDED",0,output,"diagnostic-secret",11L);
        queue.result(auth,task.id(),result);
        String stored=jdbc.queryForObject("SELECT stdout_text FROM server_agent_task WHERE id=?",String.class,task.id());
        assertTrue(stored.startsWith("enc:v2:")); assertFalse(stored.contains("literal-application-output"));
        assertEquals(output,queue.task(task.id(),false).stdout());
        assertEquals("diagnostic-secret",queue.task(task.id(),false).stderr());
        assertEquals("SUCCEEDED",queue.result(auth,task.id(),result).get("state"));
    }
    @Test void strictApprovalAcceptsOnlyTheReviewedPendingHostAndBinding() {
        String code=String.valueOf(queue.issueCode(7).get("enrollmentCode"));
        String binding=server(7).getAgentBindingId();
        queue.enroll(new AgentProtocol.Enrollment(7L,code,"WAS","machine7","was7","1.0.0"));
        assertThrows(ResponseStatusException.class,()->queue.approve(7,binding,"forged-machine","WAS"));
        assertThrows(ResponseStatusException.class,()->queue.approve(7,binding,"machine7","WEB"));
        assertEquals("PENDING",queue.status(7).get("registrationState"));
        queue.approve(7,binding,"machine7","WAS");
        assertEquals("ACTIVE",queue.status(7).get("registrationState"));
    }
    @Test void strictApprovalRejectsAReplacedEnrollmentEvenWhenMachineIdAndRoleAreTheSame() {
        String firstCode=String.valueOf(queue.issueCode(7).get("enrollmentCode"));
        queue.enroll(new AgentProtocol.Enrollment(7L,firstCode,"WAS","machine7","was7","1.0.0"));
        String reviewedBinding=server(7).getAgentBindingId();
        String replacementCode=String.valueOf(queue.issueCode(7).get("enrollmentCode"));
        queue.enroll(new AgentProtocol.Enrollment(7L,replacementCode,"WAS","machine7","was7","1.0.0"));
        assertEquals(409,assertThrows(ResponseStatusException.class,()->queue.approve(7,reviewedBinding,"machine7","WAS")).getStatusCode().value());
        assertEquals("PENDING",queue.status(7).get("registrationState"));
        queue.approve(7,server(7).getAgentBindingId(),"machine7","WAS");
        assertEquals("ACTIVE",queue.status(7).get("registrationState"));
    }
    @Test void expiredReadOnlyQueryNeedsExplicitRecoveryAndPreservesBindingAndOutcome() {
        jdbc.update("UPDATE server SET server_type='DEPLOY' WHERE id=7");
        String auth=activeAgent(7,"DEPLOY"), binding=server(7).getAgentBindingId();
        Map<String,Object> payload=Map.of("argv",List.of("/usr/local/deploy/bin/deploy-infrastructure.sh","nexus-broker"),
            "stdinBase64",Base64.getEncoder().encodeToString("{\"operation\":\"exists\",\"path\":\"results/1.json\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var task=queue.enqueue(server(7),"EXEC",payload,false,30,null,null,null);
        // A real expired claimed task models the bounded TTL failure, without sleeping.
        // (A task the agent never claimed is closed as not delivered instead: r18 N10.)
        assertEquals(task.id(),claim(auth));
        jdbc.update("UPDATE server_agent_task SET expires_at=? WHERE id=?",LocalDateTime.now().minusSeconds(1),task.id());
        assertNull(queue.poll(auth).get("task"));
        assertEquals("UNKNOWN",queue.task(task.id(),false).state());
        assertNull(queue.task(task.id(),false).startedAt());
        assertThrows(AgentOutcomeUnknownException.class,()->enqueueExec(false));
        assertEquals(true,((Map<?,?>)queue.status(7).get("busyTask")).get("readOnlyQueryRecoverable"));
        queue.resolveReadOnlyQuery(7,task.id(),"Nexus 상태 조회만 재개",true);
        assertEquals(binding,server(7).getAgentBindingId());
        assertEquals("RESOLVED_UNKNOWN",queue.task(task.id(),false).state());
        assertNull(queue.task(task.id(),false).exitCode());
        assertEquals("RESOLVED_UNKNOWN",queue.result(auth,task.id(),new AgentProtocol.Result("SUCCEEDED",0,"stale-exists", "",1L)).get("state"));
        assertNull(queue.task(task.id(),false).stdout());
        var next=queue.enqueue(server(7),"EXEC",payload,false,30,null,null,null);
        assertEquals(next.id(),claim(auth));
        queue.started(auth,next.id());
        queue.result(auth,next.id(),new AgentProtocol.Result("SUCCEEDED",0,"fresh-exists","",1L));
        assertEquals("SUCCEEDED",queue.task(next.id(),false).state());
        assertEquals("RESOLVED_UNKNOWN",queue.task(task.id(),false).state());
    }
    @Test void revocationCommittedBetweenAuthenticationAndResultLockRejectsOldCredential() throws Exception {
        String auth=activeAgent(7,"WAS");var task=enqueueExec(false);claim(auth);queue.started(auth,task.id());
        CountDownLatch authenticated=new CountDownLatch(1), revoked=new CountDownLatch(1);
        doAnswer(call->{
            Object identity=call.callRealMethod();authenticated.countDown();
            assertTrue(revoked.await(5,TimeUnit.SECONDS));return identity;
        }).when(target).authenticate(auth,true);
        var executor=Executors.newSingleThreadExecutor();
        try {
            Future<?> completion=executor.submit(()->assertEquals(401,assertThrows(ResponseStatusException.class,
                ()->queue.result(auth,task.id(),new AgentProtocol.Result("SUCCEEDED",0,"stale", "",1L))).getStatusCode().value()));
            assertTrue(authenticated.await(5,TimeUnit.SECONDS));queue.revoke(7);revoked.countDown();
            completion.get(8,TimeUnit.SECONDS);
            assertEquals("UNKNOWN",queue.task(task.id(),false).state());
            assertNull(queue.task(task.id(),false).resultHash());
        } finally { revoked.countDown();executor.shutdownNow(); }
    }
}
