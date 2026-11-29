package com.portfolio.deployops.controller;

import com.portfolio.deployops.dto.AgentProtocol;
import com.portfolio.deployops.service.AgentQueueService;
import com.portfolio.deployops.service.LogIngestService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent/v1")
@RequiredArgsConstructor
public class AgentWorkerController {
    private final AgentQueueService agents;
    private final LogIngestService logs;
    @PostMapping("/enroll")
    public Map<String,Object> enroll(@RequestBody AgentProtocol.Enrollment body) { return agents.enroll(body); }
    @PostMapping("/heartbeat")
    public Map<String,Object> heartbeat(@RequestHeader(value="Authorization",required=false) String authorization,
        @RequestBody AgentProtocol.Heartbeat body) {
        Map<String,Object> result=new LinkedHashMap<>(agents.heartbeat(authorization,body));
        // r18: 로그 수집 설정 하달(docs/33 §6.2). 예전 에이전트는 이 키를 무시한다.
        if(result.get("serverId") instanceof Number serverId)
            result.put("logShipping",logs.shippingConfig(serverId.longValue(),String.valueOf(result.get("state"))));
        return result;
    }
    /** r18 중앙 로그 수집 v1(docs/33). 응답 본문은 항상 {code,...} JSON 이며 task 큐를 쓰지 않는다. */
    @PostMapping(value="/logs/batch", consumes=MediaType.APPLICATION_JSON_VALUE, produces=MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Map<String,Object>> logBatch(@RequestHeader(value="Authorization", required=false) String authorization,
                                                       @RequestHeader(value="Content-Encoding", required=false) String contentEncoding,
                                                       HttpServletRequest request) throws IOException {
        byte[] body=request.getInputStream().readNBytes(AgentProtocol.LOG_MAX_COMPRESSED_BYTES + 1);
        LogIngestService.Outcome outcome=logs.ingest(authorization,contentEncoding,body);
        var response=ResponseEntity.status(outcome.status()).contentType(MediaType.APPLICATION_JSON).header("Cache-Control","no-store");
        if(outcome.body().get("retryAfterSec") instanceof Number seconds) response.header("Retry-After",String.valueOf(seconds.longValue()));
        return response.body(outcome.body());
    }
    @PostMapping("/poll")
    public Map<String,Object> poll(@RequestHeader(value="Authorization",required=false) String authorization) { return agents.poll(authorization); }
    @PostMapping(value="/runtime", consumes=MediaType.APPLICATION_JSON_VALUE)
    public Map<String,Object> runtime(@RequestHeader(value="Authorization", required=false) String authorization,
                                      HttpServletRequest request) throws IOException {
        return agents.recordRuntime(authorization, request.getInputStream().readNBytes(AgentQueueService.RUNTIME_BYTES + 1));
    }
    @PostMapping("/tasks/{id}/started")
    public Map<String,Object> started(@RequestHeader(value="Authorization",required=false) String authorization,
        @PathVariable String id) { return agents.started(authorization,id); }
    @PostMapping("/tasks/{id}/result")
    public Map<String,Object> result(@RequestHeader(value="Authorization",required=false) String authorization,
        @PathVariable String id,@RequestBody AgentProtocol.Result body) { return agents.result(authorization,id,body); }
    @GetMapping("/tasks/{id}/artifact")
    public ResponseEntity<Resource> artifact(@RequestHeader(value="Authorization",required=false) String authorization,
        @PathVariable String id) throws IOException {
        var file=agents.artifact(authorization,id);
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
            .contentLength(java.nio.file.Files.size(file)).header("Cache-Control","no-store")
            .body(new FileSystemResource(file));
    }
}
