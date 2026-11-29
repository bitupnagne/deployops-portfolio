package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.Server;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AgentDispatchServiceTest {
    final AgentQueueService queue=mock(AgentQueueService.class);
    final AgentDispatchService dispatch=new AgentDispatchService(queue,JsonMapper.builder().build());
    final Server server=Server.builder().id(7L).build();
    AgentQueueService.Task task(String state,boolean sensitive) {
        return new AgentQueueService.Task("job7",7L,1L,"EXEC",state,"payload",sensitive,30,LocalDateTime.now(),LocalDateTime.now().plusSeconds(30),LocalDateTime.now(),LocalDateTime.now(),state.equals("FAILED")?4:0,"stdout-secret","stderr-secret",20L,null,null,null,null);
    }
    @Test void uncertainRemoteOutcomeIsNotReturnedAsAFailedExitCode() {
        when(queue.enqueue(eq(server),eq("EXEC"),anyMap(),eq(false),eq(30),isNull(),isNull(),isNull())).thenReturn(task("QUEUED",false));
        when(queue.task("job7",false)).thenReturn(task("UNKNOWN",false));
        assertThrows(AgentOutcomeUnknownException.class,()->dispatch.execute(server,List.of("probe"),null,false,30));
        verify(queue,times(1)).enqueue(any(),anyString(),anyMap(),anyBoolean(),anyInt(),isNull(),isNull(),isNull());
    }
    @Test void aTaskTheAgentNeverTookIsReportedAsNotDeliveredNotAsUnknown() {
        // r18 N10: 서버가 "시작되지 않음"으로 닫은 작업(종료 코드 76, 결과 해시·시작 시각 없음).
        var closed=new AgentQueueService.Task("job7",7L,1L,"EXEC","FAILED","payload",false,30,LocalDateTime.now(),LocalDateTime.now().plusSeconds(30),null,LocalDateTime.now(),AgentQueueService.NOT_DELIVERED_EXIT,null,"NOT_DELIVERED: x",0L,null,null,null,null);
        when(queue.enqueue(eq(server),eq("EXEC"),anyMap(),eq(false),eq(30),isNull(),isNull(),isNull())).thenReturn(task("QUEUED",false));
        when(queue.task("job7",false)).thenReturn(closed);
        var failure=assertThrows(AgentTaskNotDeliveredException.class,()->dispatch.execute(server,List.of("probe"),null,false,30));
        assertFalse(AgentOutcomeUnknownException.class.isInstance(failure));
        assertTrue(failure.getMessage().contains("받아 가지 않았습니다") && failure.getMessage().contains("시작되지 않았습니다") && failure.getMessage().contains("job7"));
        assertFalse(failure.getMessage().contains("결과를 확인 중"));
        verify(queue,never()).markUnknown(any());
    }
    @Test void knownFailurePreservesExitCodeAndDoesNotReplay() {
        when(queue.enqueue(eq(server),eq("EXEC"),anyMap(),eq(false),eq(30),isNull(),isNull(),isNull())).thenReturn(task("QUEUED",false));
        when(queue.task("job7",false)).thenReturn(task("FAILED",false));
        assertEquals(4,dispatch.execute(server,List.of("probe"),null,false,30).exitCode());
        verify(queue,times(1)).enqueue(any(),anyString(),anyMap(),anyBoolean(),anyInt(),isNull(),isNull(),isNull());
    }
    @Test void sensitiveOutputIsAlsoSuppressedAtDispatchBoundary() {
        when(queue.enqueue(eq(server),eq("EXEC"),anyMap(),eq(true),eq(30),isNull(),isNull(),isNull())).thenReturn(task("QUEUED",true));
        when(queue.task("job7",false)).thenReturn(task("SUCCEEDED",true));
        var result=dispatch.execute(server,List.of("runtime","set"),"secret".getBytes(),true,30);
        assertEquals("",result.stdout()); assertEquals("",result.stderr()); assertFalse(result.commandDisplay().contains("secret"));
    }
    @Test void noConnectionCannotBePresentedAsReady() {
        when(queue.status(7L)).thenReturn(Map.of("connected",false,"registrationState","ACTIVE"));
        var result=dispatch.checkServer(server);
        assertFalse((boolean)result.get("ready")); assertFalse((boolean)result.get("reachable"));
        verify(queue,never()).enqueue(any(),anyString(),anyMap(),anyBoolean(),anyInt(),any(),any(),any());
    }
    @Test void copyFailureCodesBecomeKoreanReasonsWithWhatToDo() {
        // r19 R9: 전송이 멈춰 실패하면 영어 일반 문구가 아니라 이유·서버가 안 바뀌었다는 것·할 일을 보여 준다.
        String stalled=AgentDispatchService.copyFailureMessage("COPY_FAILED STALLED: no data for 120 seconds");
        assertTrue(stalled.startsWith("파일 전송이 120초 동안 멈춰 실패했습니다"), stalled);
        assertTrue(stalled.contains("대상 서버의 서비스는 바뀌지 않았습니다") && stalled.contains("방화벽") && stalled.contains("다시 시도하세요"));
        assertTrue(stalled.endsWith("(에이전트: COPY_FAILED STALLED: no data for 120 seconds)"));
        assertTrue(AgentDispatchService.copyFailureMessage("COPY_FAILED CONNECTION: x").contains("연결하지 못했거나"));
        assertTrue(AgentDispatchService.copyFailureMessage("COPY_FAILED HTTP_404: x").contains("(HTTP 404)"));
        assertTrue(AgentDispatchService.copyFailureMessage("COPY_FAILED DISK_FULL: x").contains("df -h"));
        for(String code:List.of("SIZE","INCOMPLETE","CHECKSUM"))
            assertTrue(AgentDispatchService.copyFailureMessage("COPY_FAILED "+code+": x").contains("원본과 달라"), code);
        String legacy=AgentDispatchService.copyFailureMessage("Local agent operation failed; inspect the server locally");
        assertTrue(legacy.contains("이유를 알려 주지 않습니다") && legacy.contains("journalctl -u deploy-pull-agent") && legacy.contains("1.3.0"), legacy);
        assertEquals("Artifact metadata refused",AgentDispatchService.copyFailureMessage("Artifact metadata refused"));
    }
    @Test void aFailedCopyReturnsTheExplainedReasonAndASuccessIsUntouched() {
        var ok=new RemoteCommandResult(0,"","", "agent file transfer",null,null,5);
        assertSame(ok,AgentDispatchService.explainCopy(ok));
        var failed=AgentDispatchService.explainCopy(new RemoteCommandResult(125,"","COPY_FAILED STALLED: no data for 120 seconds","agent file transfer [task=job7]",null,null,120051));
        assertEquals(125,failed.exitCode());
        assertTrue(failed.stderr().startsWith("파일 전송이 120초 동안 멈춰"));
        assertEquals("agent file transfer [task=job7]",failed.commandDisplay());
        assertEquals(120051,failed.durationMs());
    }
    @Test void invalidCommandsAndPathsNeverReachQueue() {
        assertThrows(RemoteExecutionException.class,()->dispatch.execute(server,List.of(),null,false,30));
        assertThrows(RemoteExecutionException.class,()->dispatch.execute(server,List.of("bad\0arg"),null,false,30));
        assertThrows(RemoteExecutionException.class,()->dispatch.copyFile(server,null,"/var/tmp/../etc/passwd"));
        verifyNoInteractions(queue);
    }
}
