package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.Server;
import com.portfolio.deployops.domain.ServerType;
import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.repository.ServerRepository;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

@Service
@RequiredArgsConstructor
public class AgentQueueService {
    private final JdbcTemplate jdbc;
    private final ServerRepository servers;
    private final SecretCryptoService crypto;
    private final ObjectMapper mapper;
    private final SecureRandom random = new SecureRandom();
    private static final Set<String> UNFINISHED = Set.of("QUEUED", "CLAIMED", "RUNNING", "UNKNOWN");
    private static final int OUTPUT_LIMIT = 2097152;
    public static final int RUNTIME_BYTES = 64 * 1024;
    private static final Set<String> RUNTIME_ROLES = Set.of("WAS", "WEB");
    private static final Set<String> CONTAINER_STATES = Set.of("created", "running", "paused", "restarting", "removing", "exited", "dead");
    /** 미확정 작업 때문에 막혔을 때 실패 문구 뒤에 붙이는 조치 순서(r18 N5). 화면의 에이전트 창이 같은 순서를 보여 준다. */
    public static final String UNKNOWN_GUIDANCE = unknownGuidance("이 요청 상세의");

    /** {@code where}: 트래픽 복구를 어느 요청에서 해야 하는지("이 요청 상세의", "배포 요청 X(요청 ID n) 상세의" …). */
    static String unknownGuidance(String where) {
        return "\n조치(이 순서대로): ① 서버 그룹 화면에서 해당 서버의 [에이전트 관리]를 엽니다. "
            + "에이전트가 다시 연결되면 실제 결과가 자동으로 들어와 스스로 풀립니다(1~2분). "
            + "② 풀리지 않으면 서버의 컨테이너 상태를 확인한 뒤 같은 창의 [미확정 작업 확정]으로 종료합니다. "
            + "③ " + where + " [트래픽 복구]를 실행합니다(WAS 배포가 nginx 에서 트래픽을 빼 둔 채 끊겼을 수 있습니다. 새 배포보다 먼저 해야 합니다). "
            + "④ 이 요청은 실패로 남으므로, 그다음 새 배포 요청을 만들어 다시 배포합니다.";
    }

    /**
     * 다른 작업의 미확정 때문에 거절된 호출의 안내(r18 5차). 트래픽을 뺐을 수 있는 것은 이 요청이 아니라
     * 그 작업을 기다리다 실패한 요청이므로, 알 수 있으면 그 요청 번호를 적고 모르면 일반 문구를 쓴다.
     */
    String busyGuidance(String taskId) {
        Map<String, Object> holder = requestOfTask(taskId);
        return unknownGuidance(holder == null ? "트래픽을 빼 둔 요청 상세의"
            : "트래픽을 빼 둔 요청(배포 요청 " + holder.get("reqNo") + "(요청 ID " + holder.get("id") + ")) 상세의");
    }

    /** 한 번도 전달되지 않고 닫힌 작업의 종료 코드(에이전트가 보낸 결과가 아니다: result_hash 가 없다). */
    public static final int NOT_DELIVERED_EXIT = 76;
    static final String NOT_DELIVERED = "NOT_DELIVERED: 에이전트가 제한 시간 안에 이 작업을 받아 가지 않았습니다. 서버에서는 시작되지 않았습니다.";

    /** 에이전트가 받아 간 적이 없어 서버가 "시작되지 않음"으로 닫은 작업인가. */
    public static boolean notDelivered(Task task) {
        return task != null && "FAILED".equals(task.state()) && task.resultHash() == null && task.startedAt() == null
            && task.exitCode() != null && task.exitCode() == NOT_DELIVERED_EXIT;
    }

    /** 미확정 확정은 최근 보고가 이만큼 새로울 때만 받는다(에이전트는 2초마다 보고한다). 끊긴 에이전트의 마지막 보고로 확정하지 않는다. */
    static final long SETTLE_FRESH_SECONDS = 15;

    public record Registration(long serverId, long generation, String state, String enrollmentHash,
        LocalDateTime enrollmentExpires, String credentialHash, String machineId, String hostname,
        String version, String role, LocalDateTime lastSeen, String readiness) { }
    public record Task(String id, long serverId, long generation, String kind, String state, String payload,
        boolean sensitive, int timeoutSec, LocalDateTime createdAt, LocalDateTime expiresAt,
        LocalDateTime startedAt, LocalDateTime finishedAt, Integer exitCode, String stdout, String stderr,
        Long durationMs, String resultHash, String artifactPath, String artifactSha256, Long artifactSize) { }

    @Transactional
    public Map<String, Object> issueCode(long serverId) {
        requireAgentServer(serverId);
        Registration previous = registration(serverId, true);
        if(previous != null && "ACTIVE".equals(previous.state()))
            throw conflict("사용 중인 에이전트는 먼저 등록을 해제한 뒤 재등록해 주세요.");
        if (previous != null && busy(serverId, previous.generation()) != null)
            throw conflict("확인 중인 에이전트 작업이 있습니다. 실행 결과를 확인한 뒤 재등록해 주세요.");
        String code = token();
        LocalDateTime now = LocalDateTime.now(), expires = now.plusMinutes(15);
        long generation = previous == null ? 1 : previous.generation() + 1;
        jdbc.update("""
            INSERT INTO server_agent(server_id,generation,state,enrollment_hash,enrollment_expires_at,created_at,updated_at)
            VALUES(?,?,'AWAITING_ENROLLMENT',?,?,?,?)
            ON DUPLICATE KEY UPDATE generation=VALUES(generation),state='AWAITING_ENROLLMENT',
            enrollment_hash=VALUES(enrollment_hash),enrollment_expires_at=VALUES(enrollment_expires_at),
            credential_hash=NULL,machine_id=NULL,hostname=NULL,agent_version=NULL,role=NULL,last_seen_at=NULL,
            readiness_json=NULL,approved_at=NULL,updated_at=VALUES(updated_at)
            """, serverId, generation, sha(code), expires, now, now);
        rotateBinding(serverId);
        return Map.of("serverId", serverId, "enrollmentCode", code, "expiresAt", expires, "state", "AWAITING_ENROLLMENT");
    }

    @Transactional
    public Map<String, Object> enroll(AgentProtocol.Enrollment input) {
        if (input == null || input.serverId() == null) throw bad("서버 등록 정보를 확인해 주세요.");
        Server server = requireAgentServer(input.serverId());
        requireText(input.enrollmentCode(), 256, "등록 코드");
        requireText(input.machineId(), 128, "서버 식별자");
        requireText(input.hostname(), 255, "호스트 이름");
        requireText(input.version(), 64, "에이전트 버전");
        if (!server.getServerType().name().equals(input.role())) throw conflict("등록한 서버 역할과 에이전트 역할이 다릅니다.");
        Registration row = registration(input.serverId(), true);
        if (row == null || !"AWAITING_ENROLLMENT".equals(row.state()) || row.enrollmentExpires() == null
            || row.enrollmentExpires().isBefore(LocalDateTime.now()) || !constantEquals(row.enrollmentHash(), sha(input.enrollmentCode())))
            throw unauthorized();
        Long duplicate = jdbc.queryForObject("SELECT COUNT(*) FROM server_agent WHERE machine_id=? AND server_id<>? AND state IN ('PENDING','ACTIVE')",
            Long.class, input.machineId(), input.serverId());
        if (duplicate != null && duplicate > 0) throw conflict("같은 서버 식별자가 이미 등록되어 있습니다. 복제 서버는 새 식별자로 등록해 주세요.");
        String credential = token();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE server_agent SET state='PENDING',enrollment_hash=NULL,enrollment_expires_at=NULL,credential_hash=?,machine_id=?,hostname=?,agent_version=?,role=?,last_seen_at=?,updated_at=? WHERE server_id=?",
            sha(credential), input.machineId(), input.hostname(), input.version(), input.role(), now, now, input.serverId());
        return Map.of("serverId", input.serverId(), "credential", credential, "state", "PENDING");
    }

    @Transactional
    public void approve(long serverId) {
        approvePending(serverId,null,null,null,false);
    }

    @Transactional
    public void approve(long serverId,String expectedBindingId,String expectedMachineId,String expectedRole) {
        requireText(expectedBindingId,64,"확인한 등록 세대");
        requireText(expectedMachineId,128,"확인한 서버 식별자");
        requireText(expectedRole,8,"확인한 서버 역할");
        approvePending(serverId,expectedBindingId,expectedMachineId,expectedRole,true);
    }

    private void approvePending(long serverId,String expectedBindingId,String expectedMachineId,String expectedRole,boolean strict) {
        Server server = requireAgentServer(serverId);
        Registration row = registration(serverId, true);
        if (row == null || !"PENDING".equals(row.state())) throw conflict("승인 대기 중인 에이전트가 없습니다.");
        if(strict) {
            // Locking read observes the current binding even under MariaDB REPEATABLE READ.
            // Registration code replacement locks server_agent before changing this server row too.
            Map<String,Object> current=jdbc.queryForMap("SELECT control_mode,agent_binding_id,server_type FROM server WHERE id=? FOR UPDATE",serverId);
            if(!"AGENT".equals(current.get("control_mode")) || !Objects.equals(expectedBindingId,current.get("agent_binding_id"))
                || !Objects.equals(expectedMachineId,row.machineId()) || !Objects.equals(expectedRole,row.role())
                || !Objects.equals(expectedRole,current.get("server_type")))
                throw conflict("화면을 확인한 뒤 에이전트 등록 정보가 변경되었습니다. 현재 호스트 정보를 다시 확인해 주세요.");
        }
        if (!server.getServerType().name().equals(row.role())) throw conflict("서버 역할이 바뀌었습니다. 에이전트를 재등록해 주세요.");
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE server_agent SET state='ACTIVE',approved_at=?,updated_at=? WHERE server_id=?", now, now, serverId);
        rotateBinding(serverId);
    }

    @Transactional
    public void revoke(long serverId) {
        Registration row = registration(serverId, true);
        if (row == null) throw conflict("등록된 에이전트가 없습니다.");
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE server_agent SET state='REVOKED',credential_hash=NULL,enrollment_hash=NULL,enrollment_expires_at=NULL,machine_id=NULL,updated_at=? WHERE server_id=?", now, serverId);
        rotateBinding(serverId);
        jdbc.update("UPDATE server_agent_task SET state='CANCELLED',finished_at=? WHERE server_id=? AND generation=? AND state='QUEUED'", now, serverId, row.generation());
        jdbc.update("UPDATE server_agent_task SET state='UNKNOWN' WHERE server_id=? AND generation=? AND state IN ('CLAIMED','RUNNING')", serverId, row.generation());
    }

    @Transactional
    public void resolveUnknown(long serverId,String taskId,String reason,boolean executionStopped) {
        requireServer(serverId);
        requireText(reason,1000,"확인 사유");
        if(!executionStopped) throw bad("해당 서버에서 작업이 중지된 것을 확인해야 합니다.");
        Registration row=registration(serverId,true);
        if(row == null || !"REVOKED".equals(row.state())) throw conflict("먼저 에이전트 등록을 해제해 기존 인증을 폐기해 주세요.");
        Task task=task(taskId,true);
        if(task == null || task.serverId()!=serverId || task.generation()!=row.generation() || !"UNKNOWN".equals(task.state()))
            throw conflict("확인 대기 중인 에이전트 작업이 아닙니다.");
        jdbc.update("UPDATE server_agent_task SET state='RESOLVED_UNKNOWN',finished_at=? WHERE id=? AND state='UNKNOWN'",LocalDateTime.now(),task.id());
        if(task.artifactPath()!=null) {
            Path file=Path.of(task.artifactPath());
            Path pool=AgentDispatchService.artifactPool();
            if(file.toAbsolutePath().normalize().getParent().equals(pool) && !Files.isSymbolicLink(file)) {
                try { Files.deleteIfExists(file); } catch(java.io.IOException ignored) { }
            }
        }
    }

    /**
     * r18 N5: 미확정(UNKNOWN) 작업을 에이전트 등록을 해제하지 않고 확정한다.
     *
     * <p>같은 등록(세대·인증)의 에이전트가 다시 연결되어 "실행 중인 작업 0, 보고하지 못한 결과 0"을 보고할 때만 허용한다.
     * 그러면 그 서버에서 이 작업의 명령은 더 이상 돌고 있지 않고, 뒤늦게 다른 결과가 올 일도 없다.
     * 작업을 성공으로 만들지 않는다(RESOLVED_UNKNOWN = 결과 불명으로 종료). 요청은 실패 상태 그대로다.
     * 에이전트 신원이 의심스러우면 기존의 등록 해제 → {@link #resolveUnknown} 절차를 쓴다.
     */
    @Transactional
    public void settleUnknown(long serverId, String taskId, String reason, boolean acknowledged) {
        requireAgentServer(serverId);
        requireText(reason, 1000, "확정 사유");
        if (!acknowledged) throw bad("이 작업을 성공으로 처리하지 않으며, 서버의 실제 상태를 확인했음을 표시해 주세요.");
        Registration row = registration(serverId, true);
        Task task = task(taskId, true);
        if (row == null || task == null || task.serverId() != serverId || !"UNKNOWN".equals(task.state()))
            throw conflict("확인 대기 중인 에이전트 작업이 아닙니다.");
        String problem = settleProblem(row, task);
        if (problem != null) throw conflict(problem);
        if (jdbc.update("UPDATE server_agent_task SET state='RESOLVED_UNKNOWN',finished_at=? WHERE id=? AND state='UNKNOWN'",
                LocalDateTime.now(), task.id()) != 1) throw conflict("작업 상태가 변경되었습니다. 새로 조회해 주세요.");
        discardArtifact(task);
    }

    /**
     * 이 에이전트 작업의 결과를 기다리다 실패한 배포 요청({id, reqNo}). 실패 사유에 작업 ID 가 적혀 있다. 없으면 null.
     * 확정 뒤 "그 요청에서 트래픽 복구 → 새 배포" 순서를 화면이 링크로 안내하는 데만 쓴다.
     */
    public Map<String, Object> requestOfTask(String taskId) {
        if (taskId == null || !taskId.matches("[a-f0-9-]{36}")) return null;
        try {
            List<Map<String, Object>> rows = jdbc.query(
                // 그 작업을 직접 기다리다 실패한 요청이 먼저다. 같은 작업 때문에 나중에 거절된 새 요청("서버의 이전 작업…")은 뒤로 둔다.
                "SELECT id,req_no FROM deploy_request WHERE status IN ('TEST_FAILED','PROD_FAILED') AND failure_reason LIKE ? "
                    + "ORDER BY CASE WHEN failure_reason LIKE '%서버의 이전 작업 결과를 확인 중%' THEN 1 ELSE 0 END, id LIMIT 1",
                (r, n) -> { Map<String, Object> row = new LinkedHashMap<>(); row.put("id", r.getLong("id")); row.put("reqNo", r.getString("req_no")); return row; },
                "%작업 " + taskId + "%");
            return rows.isEmpty() ? null : rows.getFirst();
        } catch (org.springframework.dao.DataAccessException unavailable) {
            return null;
        }
    }

    /** 등록을 유지한 채 확정할 수 없는 이유. 확정할 수 있으면 null. */
    private String settleProblem(Registration row, Task task) {
        if (!"ACTIVE".equals(row.state()))
            return "에이전트 등록이 승인 상태가 아닙니다. 등록 해제 뒤의 [결과 불명 작업 종료] 절차를 사용하세요.";
        if (task.generation() != row.generation())
            return "이 작업은 이전 등록의 것입니다. 등록 해제 뒤의 [결과 불명 작업 종료] 절차를 사용하세요.";
        // 일반 연결 판정(60초)보다 엄격하게: 방금 들어온 보고여야 하고, 작업이 미확정이 된 뒤의 보고여야 한다.
        LocalDateTime decided = task.finishedAt() != null ? task.finishedAt() : task.startedAt() != null ? task.startedAt() : task.createdAt();
        if (row.lastSeen() == null || row.lastSeen().isBefore(LocalDateTime.now().minusSeconds(SETTLE_FRESH_SECONDS))
                || decided != null && row.lastSeen().isBefore(decided))   // 같은 시각의 보고는 그 뒤의 보고로 본다(시계 해상도)
            return "에이전트의 최근 보고가 없습니다(마지막 보고가 " + SETTLE_FRESH_SECONDS + "초보다 오래됐거나 작업이 미확정이 되기 전의 것입니다). "
                + "서버에서 에이전트(deploy-pull-agent)가 실행 중인지 확인하고, 연결되면 다시 시도하세요.";
        Object tasks = jsonMap(row.readiness()).get("tasks");
        if (!(tasks instanceof Map<?, ?> counts) || !(counts.get("running") instanceof Number running)
                || !(counts.get("unreported") instanceof Number unreported))
            return "이 서버의 에이전트는 실행 중인 작업 수를 보고하지 않는 이전 버전입니다. 에이전트를 갱신하거나 등록 해제 절차를 사용하세요.";
        if (running.longValue() != 0)
            return "에이전트가 아직 작업을 실행 중이라고 보고합니다. 끝나면 실제 결과가 자동으로 들어옵니다. 잠시 뒤 다시 확인하세요.";
        if (unreported.longValue() != 0)
            return "에이전트가 아직 보내지 못한 작업 결과가 있습니다. 잠시 뒤 자동으로 들어오니 다시 확인하세요.";
        return null;
    }

    private void discardArtifact(Task task) {
        if (task.artifactPath() == null) return;
        Path file = Path.of(task.artifactPath());
        Path pool = AgentDispatchService.artifactPool();
        if (file.toAbsolutePath().normalize().getParent().equals(pool) && !Files.isSymbolicLink(file)) {
            try { Files.deleteIfExists(file); } catch (java.io.IOException ignored) { }
        }
    }

    @Transactional
    public void resolveReadOnlyQuery(long serverId, String taskId, String reason, boolean acknowledged) {
        Server server = requireAgentServer(serverId);
        requireText(reason, 1000, "조회 재개 사유");
        if (!acknowledged) throw bad("읽기 전용 조회만 종료하며 원래 작업 성공을 뜻하지 않음을 확인해 주세요.");
        Registration row = registration(serverId, true);
        if (row==null || !"ACTIVE".equals(row.state())) throw conflict("현재 승인된 에이전트 등록이 필요합니다.");
        Task task = task(taskId, true);
        if (task==null || task.serverId()!=serverId || task.generation()!=row.generation()
                || !readOnlyQueryRecoverable(server, task))
            throw conflict("이 작업은 안전한 읽기 전용 Nexus 결과 조회로 확인되지 않았습니다. 일반 작업의 실행 중지·등록 해제 절차를 사용하세요.");
        if (jdbc.update("UPDATE server_agent_task SET state='RESOLVED_UNKNOWN',finished_at=? WHERE id=? AND state='UNKNOWN'",
                LocalDateTime.now(), task.id())!=1) throw conflict("작업 상태가 변경되었습니다. 새로 조회해 주세요.");
    }

    private boolean readOnlyQueryRecoverable(Server server, Task task) {
        return "UNKNOWN".equals(task.state()) && readOnlyQueryPayload(server, task);
    }

    private boolean readOnlyQueryPayload(Server server, Task task) {
        if ((server.getServerType()!=ServerType.DEPLOY && server.getServerType()!=ServerType.NEXUS)
                || !"EXEC".equals(task.kind()) || task.sensitive()
                || task.artifactPath()!=null || task.artifactSha256()!=null || task.artifactSize()!=null) return false;
        try { return NexusReadOnlyAgentTask.allowed(crypto.decryptIfEncrypted(task.payload())); }
        catch (RuntimeException rejected) { return false; }
    }

    public Map<String, Object> status(long serverId) {
        requireServer(serverId);
        Registration row = registration(serverId, false);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("serverId", serverId);
        result.put("agentBindingId", requireServer(serverId).getAgentBindingId());
        result.put("registrationState", row == null ? "NOT_REGISTERED" : row.state());
        boolean connected = row != null && Set.of("PENDING","ACTIVE").contains(row.state()) && fresh(row.lastSeen());
        result.put("connected", connected);
        result.put("connectionState", row == null ? "NOT_REGISTERED" : connected ? "CONNECTED" : "DISCONNECTED");
        if (row != null) {
            result.put("hostname", row.hostname()); result.put("machineId", row.machineId());
            result.put("version", row.version()); result.put("role", row.role());
            result.put("lastSeenAt", row.lastSeen());
            result.put("readiness", jsonMap(row.readiness()));
            Task task = busy(serverId, row.generation());
            if (task != null) {
                Map<String, Object> busy = new LinkedHashMap<>();
                busy.put("id", task.id()); busy.put("state", task.state()); busy.put("kind", task.kind());
                busy.put("createdAt", task.createdAt());
                busy.put("readOnlyQueryRecoverable", "ACTIVE".equals(row.state()) && readOnlyQueryRecoverable(requireServer(serverId), task));
                // r18 N5: 등록을 해제하지 않고 미확정 작업을 확정할 수 있는지와, 안 되면 그 이유.
                if ("UNKNOWN".equals(task.state())) {
                    String problem = settleProblem(row, task);
                    busy.put("settleAllowed", problem == null);
                    busy.put("settleBlockedReason", problem);
                    // r18 N6: 이 작업 때문에 실패한 배포 요청(확정 뒤 그 요청에서 트래픽 복구를 해야 한다).
                    busy.put("request", requestOfTask(task.id()));
                }
                result.put("busyTask", busy);
            }
        }
        result.put("recentTasks",jdbc.query("SELECT id,kind,state,created_at,started_at,finished_at,exit_code,result_hash FROM server_agent_task WHERE server_id=? ORDER BY created_at DESC,id DESC LIMIT 10",
            (r,n)-> {
                Map<String,Object> item=new LinkedHashMap<>();
                // 에이전트가 받아 가지 않아 닫힌 작업은 실패(종료 코드 76)가 아니라 "전달하지 못함"으로 보인다(r18 N10).
                boolean undelivered="FAILED".equals(r.getString("state")) && r.getString("result_hash")==null && r.getObject("started_at")==null
                    && r.getObject("exit_code") instanceof Number code && code.intValue()==NOT_DELIVERED_EXIT;
                item.put("id",r.getString("id")); item.put("kind",r.getString("kind")); item.put("state",undelivered ? "NOT_DELIVERED" : r.getString("state"));
                item.put("createdAt",time(r,"created_at")); item.put("finishedAt",time(r,"finished_at"));
                item.put("exitCode",r.getObject("exit_code")); return item;
            },serverId));
        return result;
    }

    @Transactional
    public Map<String, Object> heartbeat(String authorization, AgentProtocol.Heartbeat body) {
        Registration row = authenticate(authorization, false);
        if (body == null) throw bad("에이전트 상태가 없습니다.");
        requireText(body.hostname(), 255, "호스트 이름"); requireText(body.version(), 64, "에이전트 버전");
        Map<String, Object> readinessMap = new LinkedHashMap<>(body.readiness() == null ? Map.of() : body.readiness());
        // r18: 에이전트 시각(agentTimeMs)과 비교할 서버 수신 시각. poll 이 last_seen_at 을 더 자주 바꾸므로 따로 남긴다.
        if (readinessMap.containsKey("agentTimeMs")) readinessMap.put("receivedAtMs", System.currentTimeMillis());
        else readinessMap.remove("receivedAtMs");
        String readiness = serialize(readinessMap);
        if (readiness.length() > 16384) throw bad("에이전트 상태 정보가 너무 큽니다.");
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("UPDATE server_agent SET hostname=?,agent_version=?,readiness_json=?,last_seen_at=?,updated_at=? WHERE server_id=?",
            body.hostname(), body.version(), readiness, now, now, row.serverId());
        // r19 버전 짝: 이 Deploy 의 판과 받아들이는 에이전트 프로토콜 범위. 예전 에이전트는 state·logShipping 만 읽어 무시한다.
        return Map.of("state", row.state(), "serverId", row.serverId(), "deployRelease", AgentProtocol.DEPLOY_RELEASE,
            "agentProtocol", Map.of("min", AgentProtocol.AGENT_PROTOCOL_MIN, "max", AgentProtocol.AGENT_PROTOCOL_MAX));
    }

    @Transactional
    public Map<String, Object> poll(String authorization) {
        Registration identity = authenticate(authorization, true);
        registration(identity.serverId(), true);
        jdbc.update("UPDATE server_agent SET last_seen_at=?,updated_at=? WHERE server_id=?", LocalDateTime.now(), LocalDateTime.now(), identity.serverId());
        Task current = busy(identity.serverId(), identity.generation());
        if (current == null) return Collections.singletonMap("task", null);
        if (current.expiresAt().isBefore(LocalDateTime.now()) && !"UNKNOWN".equals(current.state())) {
            if (!closeUndelivered(current.id()))
                jdbc.update("UPDATE server_agent_task SET state='UNKNOWN' WHERE id=? AND state IN ('CLAIMED','RUNNING')", current.id());
            return Collections.singletonMap("task", null);
        }
        if ("UNKNOWN".equals(current.state())) return Collections.singletonMap("task", null);
        if ("QUEUED".equals(current.state())) jdbc.update("UPDATE server_agent_task SET state='CLAIMED' WHERE id=? AND state='QUEUED'", current.id());
        Map<String, Object> task = new LinkedHashMap<>(jsonMap(crypto.decryptIfEncrypted(current.payload())));
        task.put("id", current.id()); task.put("kind", current.kind());
        task.put("sensitive", current.sensitive()); task.put("timeoutSec", current.timeoutSec());
        return Map.of("task", task);
    }

    @Transactional
    public Map<String, Object> recordRuntime(String authorization, byte[] body) {
        Registration identity = authenticate(authorization, true);
        if (!RUNTIME_ROLES.contains(identity.role())) throw bad("WEB·WAS 에이전트만 실행 상태를 제출할 수 있습니다.");
        if (body.length > RUNTIME_BYTES) {
            throw new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, "실행 상태는 UTF-8 기준 64KiB 이하여야 합니다.");
        }
        AgentProtocol.RuntimeSnapshot snapshot;
        try {
            String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
            snapshot = mapper.readValue(json, AgentProtocol.RuntimeSnapshot.class);
        } catch (CharacterCodingException | RuntimeException invalid) {
            throw bad("실행 상태의 형식이 올바르지 않습니다.");
        }
        validateRuntime(snapshot, identity.role());
        Registration locked = registration(identity.serverId(), true);
        Server server = requireAgentServer(identity.serverId());
        if (locked == null || !"ACTIVE".equals(locked.state()) || locked.generation() != identity.generation()
            || !Objects.equals(locked.credentialHash(), identity.credentialHash()) || !Objects.equals(locked.role(), identity.role())
            || !server.getServerType().name().equals(identity.role()) || server.getAgentBindingId() == null) throw unauthorized();
        LocalDateTime now = LocalDateTime.now();
        jdbc.update("""
            INSERT INTO server_agent_runtime_snapshot (server_id,generation,sample_minute,observed_at,snapshot_json)
            VALUES (?,?,?,?,?) ON DUPLICATE KEY UPDATE observed_at=VALUES(observed_at),snapshot_json=VALUES(snapshot_json)
            """, identity.serverId(), identity.generation(), now.truncatedTo(ChronoUnit.MINUTES), now, serialize(snapshot));
        return Map.of("accepted", true);
    }

    public record RuntimeStatus(LocalDateTime observedAt, boolean stale, AgentProtocol.RuntimeSnapshot snapshot) { }

    @Transactional(readOnly = true)
    public RuntimeStatus runtime(long serverId) {
        Server server = requireAgentServer(serverId);
        if (!RUNTIME_ROLES.contains(server.getServerType().name())) throw bad("WEB·WAS 서버의 실행 상태만 조회할 수 있습니다.");
        Registration identity = registration(serverId, false);
        if (identity == null || !"ACTIVE".equals(identity.state()) || !server.getServerType().name().equals(identity.role())
            || server.getAgentBindingId() == null) return new RuntimeStatus(null, true, null);
        LocalDateTime now = LocalDateTime.now();
        return jdbc.query("""
            SELECT observed_at,snapshot_json FROM server_agent_runtime_snapshot
            WHERE server_id=? AND generation=? AND observed_at>=? ORDER BY sample_minute DESC LIMIT 1
            """, (row, index) -> {
                LocalDateTime observed = time(row, "observed_at");
                return new RuntimeStatus(observed, observed.isBefore(now.minusSeconds(45)),
                    mapper.readValue(row.getString("snapshot_json"), AgentProtocol.RuntimeSnapshot.class));
            }, serverId, identity.generation(), now.minusHours(24)).stream().findFirst().orElseGet(() -> new RuntimeStatus(null, true, null));
    }

    @Scheduled(fixedDelay = 300_000)
    public void pruneRuntime() {
        jdbc.update("DELETE FROM server_agent_runtime_snapshot WHERE observed_at<?", LocalDateTime.now().minusHours(24));
    }

    private void validateRuntime(AgentProtocol.RuntimeSnapshot snapshot, String role) {
        if (snapshot == null || snapshot.dockerAvailable() == null || snapshot.truncated() == null
            || snapshot.containers() == null || snapshot.containers().size() > 32
            || (!snapshot.dockerAvailable() && !snapshot.containers().isEmpty())
            || ("WAS".equals(role) && (snapshot.nginxActive() != null || snapshot.nginxConfigOk() != null || snapshot.webGuardOk() != null
                || snapshot.selinux() != null || snapshot.nginxLogRotationOk() != null || snapshot.nginxLogRotationLastRunAgeSec() != null))
            || Boolean.TRUE.equals(snapshot.containerQueryFailed()) && !snapshot.containers().isEmpty()
            || snapshot.selinux() != null && (!matches(snapshot.selinux().mode(), "Enforcing|Permissive|Disabled|Absent")
                || (Set.of("Disabled", "Absent").contains(snapshot.selinux().mode()) && snapshot.selinux().proxyAllowed() != null))) throw invalidRuntime();
        Set<String> names = new HashSet<>();
        for (var row : snapshot.containers()) {
            if (row == null || row.projectId() < 1 || !matches(row.name(), "[A-Za-z0-9][A-Za-z0-9._-]{0,95}")
                || !names.add(row.name()) || !matches(row.imageId(), "sha256:[0-9a-f]{64}")
                || row.state() == null || !CONTAINER_STATES.contains(row.state()) || row.restartCount() < 0
                || row.cpuPercent() != null && (!Double.isFinite(row.cpuPercent()) || row.cpuPercent() < 0 || row.cpuPercent() > 100_000)
                || row.memory() != null && !matches(row.memory(), "[0-9.]{1,10}[KMGTPE]?i?B / [0-9.]{1,10}[KMGTPE]?i?B")
                || row.ports() == null || row.ports().size() > 16
                || row.logDriver() != null && !matches(row.logDriver(), "[a-z0-9_-]{1,32}")) throw invalidRuntime();
            for (var port : row.ports()) {
                if (port == null || !matches(port.hostAddress(), "[0-9a-fA-F:.]{1,45}")
                    || port.hostPort() < 1 || port.hostPort() > 65535 || port.containerPort() < 1 || port.containerPort() > 65535
                    || !matches(port.protocol(), "tcp|udp|sctp")) throw invalidRuntime();
            }
        }
        // r18 선택 필드(docs/33 §7). r17 agent 는 null 이며 그대로 받는다.
        if (snapshot.hostMemoryMiB() != null && (snapshot.hostMemoryMiB() < 0 || snapshot.hostMemoryMiB() > 16_777_216L)) throw invalidRuntime();
        if (snapshot.nginxLogRotationLastRunAgeSec() != null && snapshot.nginxLogRotationLastRunAgeSec() < 0) throw invalidRuntime();
        if (snapshot.journal() != null && (snapshot.journal().usedMiB() == null || snapshot.journal().usedMiB() < 0
            || snapshot.journal().oldestEntryAgeSec() != null && snapshot.journal().oldestEntryAgeSec() < 0)) throw invalidRuntime();
        if (snapshot.disks() != null) {
            if (snapshot.disks().size() > 8) throw invalidRuntime();
            for (var disk : snapshot.disks()) {
                if (disk == null || !matches(disk.mount(), "/(?:[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*)?") || disk.mount().length() > 128
                    || disk.usedPercent() < 0 || disk.usedPercent() > 100 || disk.totalMiB() < 0 || disk.availableMiB() < 0
                    || disk.availableMiB() > disk.totalMiB()) throw invalidRuntime();
            }
        }
        if (snapshot.listeners() != null) {
            if (snapshot.listeners().size() > 64) throw invalidRuntime();
            for (var listener : snapshot.listeners()) {
                if (listener == null || !matches(listener.address(), "[0-9a-fA-F:.]{1,45}")
                    || listener.port() < 1 || listener.port() > 65535) throw invalidRuntime();
            }
        }
    }

    private static boolean matches(String value, String pattern) { return value != null && value.matches(pattern); }

    private ResponseStatusException invalidRuntime() { return bad("실행 상태에 지원하지 않는 필드 값이 있습니다."); }

    @Transactional
    public Map<String, Object> started(String authorization, String taskId) {
        Registration row = authenticate(authorization, true);
        Task task = ownTask(row, taskId, true);
        if ("RUNNING".equals(task.state()) || "SUCCEEDED".equals(task.state()) || "FAILED".equals(task.state())) return Map.of("state", task.state());
        if (!"CLAIMED".equals(task.state())) throw conflict("실행을 시작할 수 없는 작업입니다.");
        if (task.expiresAt().isBefore(LocalDateTime.now())) throw conflict("작업 유효 시간이 지났습니다. 같은 작업을 다시 실행하지 마세요.");
        jdbc.update("UPDATE server_agent_task SET state='RUNNING',started_at=? WHERE id=? AND state='CLAIMED'", LocalDateTime.now(), task.id());
        return Map.of("state", "RUNNING");
    }

    @Transactional
    public Map<String, Object> result(String authorization, String taskId, AgentProtocol.Result input) {
        Registration row = authenticate(authorization, true);
        // Serialize a late result with explicit read-only query retirement. The
        // task lookup uses an independent transaction, so its row lock alone
        // cannot protect the caller's following update.
        Registration locked = registration(row.serverId(), true);
        if (locked==null || !"ACTIVE".equals(locked.state()) || locked.generation()!=row.generation()
                || !constantEquals(locked.credentialHash(), row.credentialHash())) throw unauthorized();
        Task task = ownTask(locked, taskId, true);
        if (input == null || !Set.of("SUCCEEDED", "FAILED", "UNCERTAIN").contains(input.state() == null ? "" : input.state())) throw bad("실행 결과 상태를 확인해 주세요.");
        int exit = input.exitCode() == null ? -1 : input.exitCode();
        if ("SUCCEEDED".equals(input.state()) && exit != 0) throw bad("완료 작업의 종료 코드를 확인해 주세요.");
        if ("FAILED".equals(input.state()) && exit == 0) throw bad("실패 작업의 종료 코드를 확인해 주세요.");
        String state = "UNCERTAIN".equals(input.state()) ? "UNKNOWN" : input.state();
        String stdout = task.sensitive() ? "" : bounded(input.stdout()), stderr = task.sensitive() ? "" : bounded(input.stderr());
        long duration = input.durationMs() == null ? 0 : input.durationMs();
        if (duration < 0 || duration > 86400000L) throw bad("실행 시간을 확인해 주세요.");
        Map<String,Object> normalized = new LinkedHashMap<>();
        normalized.put("state",state); normalized.put("exitCode",exit); normalized.put("stdout",stdout);
        normalized.put("stderr",stderr); normalized.put("durationMs",duration);
        String hash = sha(serialize(normalized));
        // An explicitly retired file query may finish late. Acknowledge receipt
        // without accepting its stale contents or claiming operational success.
        if ("RESOLVED_UNKNOWN".equals(task.state()) && readOnlyQueryPayload(requireAgentServer(row.serverId()), task))
            return Map.of("state", task.state());
        // r18 N5: 관리자가 결과 불명으로 확정한 작업의 뒤늦은 결과도 받았다고만 답한다(내용은 받아들이지 않는다).
        // 거절하면 에이전트가 같은 결과를 끝없이 다시 보내며 다음 작업을 받지 못한다.
        if ("RESOLVED_UNKNOWN".equals(task.state()) && task.resultHash() == null) return Map.of("state", task.state());
        if (task.resultHash() != null) {
            if (!constantEquals(task.resultHash(), hash)) throw conflict("이미 저장된 결과와 다릅니다. 작업을 다시 실행하지 마세요.");
            return Map.of("state", task.state());
        }
        if (!Set.of("CLAIMED", "RUNNING", "UNKNOWN").contains(task.state())) throw conflict("결과를 받을 수 없는 작업입니다.");
        jdbc.update("UPDATE server_agent_task SET state=?,finished_at=?,exit_code=?,stdout_text=?,stderr_text=?,duration_ms=?,result_hash=? WHERE id=?",
            state, LocalDateTime.now(), exit, encryptOutput(stdout), encryptOutput(stderr), duration, hash, task.id());
        jdbc.update("UPDATE server_agent SET last_seen_at=?,updated_at=? WHERE server_id=? AND generation=? AND state='ACTIVE'",
            LocalDateTime.now(),LocalDateTime.now(),row.serverId(),row.generation());
        return Map.of("state", state);
    }

    public Path artifact(String authorization, String taskId) {
        Registration row = authenticate(authorization, true);
        Task task = ownTask(row, taskId, false);
        if (!"COPY".equals(task.kind()) || task.artifactPath() == null || !Set.of("CLAIMED", "RUNNING").contains(task.state())) throw conflict("받을 수 있는 전송 파일이 없습니다.");
        Path file = Path.of(task.artifactPath());
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) != task.artifactSize() || !sha(file).equals(task.artifactSha256())) throw conflict("전송 파일이 바뀌었습니다. 배포 상태를 확인해 주세요.");
        } catch (java.io.IOException e) { throw conflict("전송 파일을 읽을 수 없습니다."); }
        return file;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Task enqueue(Server server, String kind, Map<String, Object> payload, boolean sensitive, int timeoutSec,
                        Path artifact, String artifactHash, Long artifactSize) {
        Server currentServer = requireAgentServer(server.getId());
        if (server.getAgentBindingId() == null || !Objects.equals(server.getAgentBindingId(), currentServer.getAgentBindingId()))
            throw new RemoteExecutionException("서버 에이전트 등록 정보가 바뀌었습니다. 현재 서버 정보를 다시 확인해 주세요.");
        Registration row = registration(server.getId(), true);
        if (row == null) throw new RemoteExecutionException("에이전트가 등록되지 않았습니다. 서버의 연결 상태를 확인해 주세요.");
        Task current = busy(server.getId(), row.generation());
        if (current != null) throw new AgentBusyException("서버의 이전 작업 결과를 확인 중입니다. 중복 명령과 자동 복구는 중지했습니다. 작업 " + current.id()
            + busyGuidance(current.id()));
        if (!"ACTIVE".equals(row.state()) || !fresh(row.lastSeen())) throw new RemoteExecutionException("에이전트가 연결·승인되지 않았습니다. 서버의 연결 상태를 확인해 주세요.");
        if (timeoutSec < 1 || timeoutSec > 7200) throw bad("작업 제한 시간을 확인해 주세요.");
        String id = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        String json=serialize(payload);
        if(json.length()>2097152) throw bad("에이전트 작업 입력이 너무 큽니다.");
        String encrypted = crypto.encryptIfPlain(json);
        jdbc.update("""
            INSERT INTO server_agent_task(id,server_id,generation,kind,state,payload_encrypted,is_sensitive,timeout_sec,created_at,expires_at,artifact_path,artifact_sha256,artifact_size)
            VALUES(?,?,?,?,'QUEUED',?,?,?,?,?,?,?,?)
            """, id, server.getId(), row.generation(), kind, encrypted, sensitive, timeoutSec, now, now.plusSeconds(timeoutSec), artifact == null ? null : artifact.toString(), artifactHash, artifactSize);
        return task(id, false);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Task task(String id, boolean lock) {
        List<Task> rows = jdbc.query("SELECT * FROM server_agent_task WHERE id=?" + (lock ? " FOR UPDATE" : ""), this::taskRow, id);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markUnknown(String id) {
        if (closeUndelivered(id)) return;
        jdbc.update("UPDATE server_agent_task SET state='UNKNOWN' WHERE id=? AND state IN ('CLAIMED','RUNNING')", id);
    }

    /**
     * r18 N10: 에이전트가 한 번도 받아 가지 않은(QUEUED) 작업은 결과 불명이 아니다. "시작되지 않음"으로 닫는다.
     * 작업은 poll 응답으로만 전달되고 poll 은 같은 트랜잭션에서 QUEUED→CLAIMED 로 바꾼다. 이 UPDATE 는 state='QUEUED' 일 때만
     * 적용되므로 둘 중 하나만 이긴다. 닫힌 작업은 poll 이 다시 내주지 않는다. 받아 간(CLAIMED·RUNNING) 작업은 예전처럼 UNKNOWN 이다.
     */
    private boolean closeUndelivered(String id) {
        return jdbc.update("UPDATE server_agent_task SET state='FAILED',finished_at=?,exit_code=?,stderr_text=?,duration_ms=0 WHERE id=? AND state='QUEUED'",
            LocalDateTime.now(), NOT_DELIVERED_EXIT, encryptOutput(NOT_DELIVERED), id) == 1;
    }

    public Registration authenticate(String authorization, boolean active) {
        if (authorization == null || !authorization.startsWith("Bearer ") || authorization.length() > 512) throw unauthorized();
        String credential = authorization.substring(7);
        if (!credential.matches("[A-Za-z0-9_-]{40,128}")) throw unauthorized();
        List<Registration> rows = jdbc.query("SELECT * FROM server_agent WHERE credential_hash=?", this::registrationRow, sha(credential));
        if (rows.size() != 1) throw unauthorized();
        Registration row = rows.getFirst();
        if (!Set.of("PENDING", "ACTIVE").contains(row.state()) || active && !"ACTIVE".equals(row.state())) throw unauthorized();
        Server server = requireAgentServer(row.serverId());
        if (!server.getServerType().name().equals(row.role())) throw unauthorized();
        return row;
    }

    /**
     * r18 로그 수집용 인증: {@code /runtime} 과 같은 확인(ACTIVE, 세대, 자격증명 해시, 역할, 서버 바인딩)을
     * 잠금 없이 한다. 로그 배치는 task 큐·server_agent 행 잠금과 경쟁하지 않아야 한다(유휴 판정 영향 없음).
     */
    public Registration authenticateBound(String authorization) {
        Registration identity = authenticate(authorization, true);
        Registration current = registration(identity.serverId(), false);
        Server server = requireAgentServer(identity.serverId());
        if (current == null || !"ACTIVE".equals(current.state()) || current.generation() != identity.generation()
            || !constantEquals(current.credentialHash(), identity.credentialHash()) || !Objects.equals(current.role(), identity.role())
            || !server.getServerType().name().equals(identity.role()) || server.getAgentBindingId() == null) throw unauthorized();
        return identity;
    }

    private Task ownTask(Registration row, String id, boolean lock) {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw bad("작업 식별자를 확인해 주세요.");
        Task task = task(id, lock);
        if (task == null || task.serverId() != row.serverId() || task.generation() != row.generation()) throw unauthorized();
        return task;
    }

    private Task busy(long serverId, long generation) {
        List<Task> rows = jdbc.query("SELECT * FROM server_agent_task WHERE server_id=? AND generation=? AND state IN ('QUEUED','CLAIMED','RUNNING','UNKNOWN') ORDER BY created_at,id LIMIT 1", this::taskRow, serverId, generation);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    private Registration registration(long serverId, boolean lock) {
        List<Registration> rows = jdbc.query("SELECT * FROM server_agent WHERE server_id=?" + (lock ? " FOR UPDATE" : ""), this::registrationRow, serverId);
        return rows.isEmpty() ? null : rows.getFirst();
    }
    private Server requireServer(long id) {
        return servers.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "서버를 찾을 수 없습니다."));
    }
    private void rotateBinding(long id) { jdbc.update("UPDATE server SET agent_binding_id=? WHERE id=?", UUID.randomUUID().toString(), id); }
    private Server requireAgentServer(long id) {
        Server server = requireServer(id);
        if (!Set.of(ServerType.WAS, ServerType.WEB, ServerType.DEPLOY, ServerType.GITLAB, ServerType.NEXUS, ServerType.RUNNER).contains(server.getServerType())) throw bad("이 서버 역할은 에이전트 실행을 지원하지 않습니다.");
        if (!"AGENT".equals(String.valueOf(server.getControlMode()))) throw conflict("서버 제어 방식을 에이전트로 설정해 주세요.");
        return server;
    }
    private Registration registrationRow(ResultSet r, int n) throws SQLException {
        return new Registration(r.getLong("server_id"), r.getLong("generation"), r.getString("state"), r.getString("enrollment_hash"), time(r,"enrollment_expires_at"), r.getString("credential_hash"), r.getString("machine_id"), r.getString("hostname"), r.getString("agent_version"), r.getString("role"), time(r,"last_seen_at"), r.getString("readiness_json"));
    }
    private Task taskRow(ResultSet r, int n) throws SQLException {
        return new Task(r.getString("id"),r.getLong("server_id"),r.getLong("generation"),r.getString("kind"),r.getString("state"),r.getString("payload_encrypted"),r.getBoolean("is_sensitive"),r.getInt("timeout_sec"),time(r,"created_at"),time(r,"expires_at"),time(r,"started_at"),time(r,"finished_at"),(Integer)r.getObject("exit_code"),decryptOutput(r.getString("stdout_text")),decryptOutput(r.getString("stderr_text")), (Long)r.getObject("duration_ms"),r.getString("result_hash"),r.getString("artifact_path"),r.getString("artifact_sha256"),(Long)r.getObject("artifact_size"));
    }
    private static LocalDateTime time(ResultSet r,String key) throws SQLException { var t = r.getTimestamp(key); return t == null ? null : t.toLocalDateTime(); }
    private static final String OUTPUT_ENVELOPE="agent-output:v1:";
    private String encryptOutput(String value) {
        // The envelope ensures literal application output beginning with enc:v2: is still encrypted.
        return value == null || value.isEmpty() ? value : crypto.encryptIfPlain(OUTPUT_ENVELOPE+value);
    }
    private String decryptOutput(String value) {
        if(value == null || value.isEmpty() || !crypto.isEncrypted(value)) return value;
        String plaintext=crypto.decryptIfEncrypted(value);
        if(!plaintext.startsWith(OUTPUT_ENVELOPE)) throw new IllegalStateException("에이전트 출력 저장 형식이 올바르지 않습니다.");
        return plaintext.substring(OUTPUT_ENVELOPE.length());
    }
    private static boolean fresh(LocalDateTime time) { return time != null && time.isAfter(LocalDateTime.now().minusSeconds(60)); }
    private String serialize(Object value) { return mapper.writeValueAsString(value); }
    @SuppressWarnings("unchecked")
    private Map<String,Object> jsonMap(String json) { return json == null || json.isBlank() ? Map.of() : mapper.readValue(json, Map.class); }
    private String token() { byte[] bytes = new byte[48]; random.nextBytes(bytes); return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes); }
    private static void requireText(String value, int max, String label) { if(value == null || value.isBlank() || value.length() > max || value.chars().anyMatch(c -> c < 32)) throw bad(label + "을 확인해 주세요."); }
    private static String bounded(String value) { if (value == null) return ""; if (value.length() > OUTPUT_LIMIT) throw bad("작업 출력이 너무 큽니다."); return value; }
    public static String sha(String value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch(Exception e) { throw new IllegalStateException(e); } }
    public static String sha(Path file) throws java.io.IOException { try { MessageDigest hash=MessageDigest.getInstance("SHA-256"); try(var in=Files.newInputStream(file)) { byte[] b=new byte[1048576]; for(int n;(n=in.read(b))>=0;) if(n>0) hash.update(b,0,n); } return HexFormat.of().formatHex(hash.digest()); } catch(java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); } }
    static boolean constantEquals(String a,String b) { return a != null && b != null && MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8),b.getBytes(StandardCharsets.UTF_8)); }
    private static ResponseStatusException unauthorized() { return new ResponseStatusException(HttpStatus.UNAUTHORIZED,"에이전트 등록·인증 상태를 확인해 주세요."); }
    private static ResponseStatusException conflict(String text) { return new ResponseStatusException(HttpStatus.CONFLICT,text); }
    private static ResponseStatusException bad(String text) { return new ResponseStatusException(HttpStatus.BAD_REQUEST,text); }
}
