package com.portfolio.deployops.service;

/**
 * 서버에 결과를 알 수 없는 이전 작업이 남아 있어 새 작업을 큐에 넣지 않았다(r18 N10).
 * 이전 작업의 결과는 여전히 불명이므로 자동 보상·재시도는 하지 않지만, 이 호출 자체는 서버에서 아무것도 실행하지 않았다.
 */
public class AgentBusyException extends AgentOutcomeUnknownException {
    public AgentBusyException(String message) { super(message); }
}
