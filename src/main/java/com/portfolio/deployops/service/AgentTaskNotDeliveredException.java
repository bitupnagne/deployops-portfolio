package com.portfolio.deployops.service;

/**
 * 에이전트가 한 번도 받아 가지 않은 작업을 제한 시간이 지나 닫았다(r18 N10).
 * 작업은 poll 응답으로만 전달되고 그때 CLAIMED 로 바뀌므로, QUEUED 인 채 닫힌 작업은 서버에서 시작되지 않았다.
 */
public class AgentTaskNotDeliveredException extends RemoteExecutionException {
    public AgentTaskNotDeliveredException(String message) { super(message); }
}
