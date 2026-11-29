package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.Server;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

/** Synchronous adapter used by the existing rollout state machine; transport is persistent outbound jobs. */
@Service
@RequiredArgsConstructor
public class AgentDispatchService {
    private final AgentQueueService queue;
    private final ObjectMapper mapper;

    public RemoteCommandResult execute(Server server, List<String> args, byte[] stdin, boolean sensitive, int timeoutSec) {
        if (args == null || args.isEmpty() || args.size() > 4096 || args.stream().anyMatch(a -> a == null || a.indexOf('\0') >= 0 || a.length() > 65536))
            throw new RemoteExecutionException("에이전트 명령 인자를 확인해 주세요.");
        if (stdin != null && stdin.length > 65536) throw new RemoteExecutionException("에이전트 입력 크기를 확인해 주세요.");
        Map<String,Object> payload = new LinkedHashMap<>();
        payload.put("argv", List.copyOf(args));
        payload.put("stdinBase64", stdin == null ? null : Base64.getEncoder().encodeToString(stdin));
        return await(queue.enqueue(server,"EXEC",payload,sensitive,timeoutSec,null,null,null), args.isEmpty() ? "agent" : "agent " + args.getFirst());
    }

    public RemoteCommandResult copyFile(Server server, Path localFile, String remotePath) {
        if (remotePath == null || !remotePath.startsWith("/") || remotePath.indexOf('\0') >= 0 || Arrays.asList(remotePath.split("/")).contains(".."))
            throw new RemoteExecutionException("전송 대상 경로를 확인해 주세요.");
        Path staged = null;
        AgentQueueService.Task submitted = null;
        try {
            if (localFile == null || !Files.isRegularFile(localFile,LinkOption.NOFOLLOW_LINKS)) throw new IOException();
            Path pool = artifactPool();
            Files.createDirectories(pool);
            if (Files.isSymbolicLink(pool)) throw new IOException();
            try { Files.setPosixFilePermissions(pool,PosixFilePermissions.fromString("rwx------")); } catch(UnsupportedOperationException ignored) { }
            staged = Files.createTempFile(pool,"artifact-",".bin");
            try { Files.setPosixFilePermissions(staged,PosixFilePermissions.fromString("rw-------")); } catch(UnsupportedOperationException ignored) { }
            Files.copy(localFile,staged,StandardCopyOption.REPLACE_EXISTING);
            long size=Files.size(staged); String hash=AgentQueueService.sha(staged);
            Map<String,Object> file=Map.of("path",remotePath,"sha256",hash,"size",size);
            submitted=queue.enqueue(server,"COPY",Map.of("argv",List.of(),"file",file),false,1800,staged,hash,size);
            return explainCopy(await(submitted,"agent file transfer"));
        } catch(IOException e) { throw new RemoteExecutionException("에이전트 전송 파일을 준비하지 못했습니다."); }
        finally {
            // UNKNOWN may still be downloading. Durable jobs retain their immutable source until reconciliation.
            if(staged != null) {
                var current=submitted == null ? null : queue.task(submitted.id(),false);
                if(submitted == null || current != null && Set.of("SUCCEEDED","FAILED","CANCELLED","RESOLVED_UNKNOWN").contains(current.state())) {
                    try { Files.deleteIfExists(staged); } catch(IOException ignored) { }
                }
            }
        }
    }

    /** r19 R9: 에이전트가 돌려준 COPY 실패 코드를 사람이 읽고 처리할 수 있는 한국어로 바꾼다(원래 코드는 끝에 남긴다). */
    static RemoteCommandResult explainCopy(RemoteCommandResult result) {
        if(result.exitCode()==0) return result;
        return new RemoteCommandResult(result.exitCode(),result.stdout(),copyFailureMessage(result.stderr()),
            result.commandDisplay(),result.startedAt(),result.finishedAt(),result.durationMs());
    }

    static final String UNCHANGED = "받다 만 파일은 지웠고 대상 서버의 서비스는 바뀌지 않았습니다.";

    static String copyFailureMessage(String stderr) {
        String raw = stderr == null ? "" : stderr.strip();
        String code = raw.startsWith("COPY_FAILED ") ? raw.substring(12).split("[:\\s]",2)[0] : "";
        String text;
        if(code.equals("STALLED")) text = "파일 전송이 " + AGENT_READ_TIMEOUT_SEC + "초 동안 멈춰 실패했습니다(대상 서버가 Deploy 에서 데이터를 받지 못함). " + UNCHANGED
            + " Deploy 서버와 이 서버 사이의 망·방화벽(Deploy 웹 포트)을 확인한 뒤 다시 시도하세요.";
        else if(code.equals("CONNECTION")) text = "대상 서버가 Deploy 에 연결하지 못했거나 전송 중 연결이 끊겨 파일을 받지 못했습니다. " + UNCHANGED
            + " Deploy 서버와 이 서버 사이의 망·방화벽(Deploy 웹 포트)을 확인한 뒤 다시 시도하세요.";
        else if(code.startsWith("HTTP_")) text = "Deploy 가 파일 내려받기를 거절했습니다(" + code.replace('_',' ') + "). " + UNCHANGED
            + " 작업이 이미 닫혔을 수 있으니 요청을 다시 시도하세요. 되풀이되면 Deploy 로그를 확인하세요.";
        else if(code.equals("DISK_FULL")) text = "대상 서버의 스테이징 디스크 공간이 모자라 파일을 받지 못했습니다. " + UNCHANGED
            + " 그 서버의 df -h 로 공간을 확보한 뒤 다시 시도하세요.";
        else if(code.equals("SIZE") || code.equals("INCOMPLETE") || code.equals("CHECKSUM")) text = "받은 파일이 Deploy 의 원본과 달라(크기 또는 해시) 버렸습니다. " + UNCHANGED
            + " 전송 중 손상이므로 다시 시도하세요. 되풀이되면 중간 장비(프록시·L4)를 확인하세요.";
        else if(code.equals("WRITE")) text = "대상 서버가 받은 파일을 저장하지 못했습니다. " + UNCHANGED
            + " 그 서버의 스테이징 경로 권한·디스크를 확인한 뒤 다시 시도하세요.";
        else if(raw.equals(LEGACY_AGENT_FAILURE)) text = "대상 서버의 에이전트가 파일을 받다가 실패했습니다. 이 에이전트 판은 이유를 알려 주지 않습니다"
            + "(흔한 원인: 데이터가 " + AGENT_READ_TIMEOUT_SEC + "초 동안 오지 않음, 디스크 부족). 그 서버에서 journalctl -u deploy-pull-agent 와 df -h 를 확인한 뒤 다시 시도하세요. "
            + "에이전트를 r19(1.3.0) 이상으로 올리면 이유가 표시됩니다.";
        else return raw;
        return text + (raw.isEmpty() ? "" : " (에이전트: " + raw + ")");
    }

    /** 에이전트(deploy-pull-agent.py)의 내려받기 읽기 제한 시간 ARTIFACT_READ_TIMEOUT 과 같다. */
    static final int AGENT_READ_TIMEOUT_SEC = 120;
    static final String LEGACY_AGENT_FAILURE = "Local agent operation failed; inspect the server locally";

    public Map<String,Object> checkServer(Server server) {
        Map<String,Object> response=new LinkedHashMap<>();
        response.put("id",server.getId()); response.put("name",server.getName());
        Map<String,Object> registration=queue.status(server.getId());
        boolean reachable=Boolean.TRUE.equals(registration.get("connected")) && "ACTIVE".equals(registration.get("registrationState"));
        response.put("reachable",reachable); response.put("ready",false);
        response.put("status",reachable ? "ERROR" : "UNKNOWN");
        response.put("checks",registration);
        if(!reachable) { response.put("message","에이전트 연결과 등록 승인을 확인해 주세요."); return response; }
        try {
            var result=execute(server,List.of("/usr/local/deploy/bin/deploy-agent-probe"),null,false,30);
            Map<String,Object> checks=mapper.readValue(result.stdout(),Map.class);
            boolean ready=result.exitCode()==0 && Boolean.TRUE.equals(checks.get("ready"));
            response.put("checks",checks); response.put("ready",ready); response.put("status",ready ? "NORMAL" : "ERROR");
            response.put("message",ready ? "에이전트 응답과 필수 실행 준비를 확인했습니다." : "에이전트의 Docker/nginx 준비 상태를 확인해 주세요.");
        } catch(AgentOutcomeUnknownException e) {
            response.put("message",e.getMessage()); response.put("status","ERROR");
        } catch(RuntimeException e) {
            response.put("message","연결 테스트를 완료하지 못했습니다. 서버의 에이전트 작업 상태를 확인해 주세요.");
        }
        return response;
    }

    private RemoteCommandResult await(AgentQueueService.Task initial,String display) {
        long deadline=System.nanoTime()+Duration.ofSeconds(initial.timeoutSec()+5L).toNanos();
        while(true) {
            var task=queue.task(initial.id(),false);
            if(task == null) throw unknown(initial.id());
            // r18 N10: 에이전트가 받아 가지 않아 닫힌 작업은 결과 불명이 아니라 "전달하지 못함"이다(서버에서 아무것도 실행되지 않았다).
            if(AgentQueueService.notDelivered(task)) throw new AgentTaskNotDeliveredException(
                "서버의 배포 에이전트가 제한 시간 안에 작업을 받아 가지 않았습니다(에이전트 중지 또는 연결 끊김). 이 작업은 서버에서 시작되지 않았습니다. "
                + "에이전트(deploy-pull-agent)가 실행 중인지 확인한 뒤 다시 시도하세요. 작업 " + task.id());
            if(Set.of("SUCCEEDED","FAILED").contains(task.state())) {
                LocalDateTime started=task.startedAt()==null ? task.createdAt() : task.startedAt();
                return new RemoteCommandResult(task.exitCode()==null ? -1 : task.exitCode(),task.sensitive()?"":task.stdout(),task.sensitive()?"":task.stderr(),
                    display+" [task="+task.id()+"]",started,task.finishedAt(),task.durationMs()==null ? 0 : task.durationMs());
            }
            if(Set.of("UNKNOWN","CANCELLED","RESOLVED_UNKNOWN").contains(task.state())) throw unknown(task.id());
            if(System.nanoTime()>=deadline) { queue.markUnknown(task.id()); throw closed(task.id()); }
            try { Thread.sleep(250); } catch(InterruptedException e) { Thread.currentThread().interrupt(); queue.markUnknown(task.id()); throw closed(task.id()); }
        }
    }
    /** 제한 시간 뒤: 받아 가지 않은 작업이면 "전달하지 못함", 아니면 결과 불명. */
    private RemoteExecutionException closed(String id) {
        var task=queue.task(id,false);
        if(AgentQueueService.notDelivered(task)) return new AgentTaskNotDeliveredException(
            "서버의 배포 에이전트가 제한 시간 안에 작업을 받아 가지 않았습니다(에이전트 중지 또는 연결 끊김). 이 작업은 서버에서 시작되지 않았습니다. "
            + "에이전트(deploy-pull-agent)가 실행 중인지 확인한 뒤 다시 시도하세요. 작업 " + id);
        return unknown(id);
    }
    private static AgentOutcomeUnknownException unknown(String id) {
        return new AgentOutcomeUnknownException("에이전트 작업의 실행 결과를 확인 중입니다. 자동 재실행·보상은 중지했습니다. 작업 " + id + AgentQueueService.UNKNOWN_GUIDANCE);
    }
    static Path artifactPool() { return Path.of(System.getProperty("user.dir"),"data","agent-artifacts").toAbsolutePath().normalize(); }
}
