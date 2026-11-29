package com.portfolio.deployops.service;

import java.util.List;
import java.util.Map;

/**
 * 중앙 신뢰 factory GitLab 프로젝트와의 통신 경계(spec 7.2). 운영 구현은 {@link GitlabToolchainFactoryGateway},
 * 시험은 결과를 마음대로 만드는 stub 을 쓴다. 응답은 필요한 필드만 담는다.
 */
public interface ToolchainFactoryGateway {

    record Pipeline(long id, long projectId, String status, String ref, String sha, String source, String createdAt) {}

    record Job(long id, String name, String status, String commitSha, boolean retried) {}

    /** GitLab 이 명시적으로 거절해 pipeline 이 만들어지지 않았음이 확실할 때만 던진다(400/401/403/404/422). */
    class TriggerRejectedException extends RuntimeException {
        public TriggerRejectedException(String message) { super(message); }
    }

    /**
     * pipeline 을 만든다. 성공이면 id. {@link TriggerRejectedException} 이외의 예외(시간 초과·5xx·연결 끊김)는
     * 만들어졌는지 알 수 없는 상태이므로 호출자는 UNKNOWN 으로 두고 재조정해야 하며 다시 보내면 안 된다.
     */
    long trigger(long projectId, String ref, Map<String, String> variables) throws Exception;

    Pipeline pipeline(long projectId, long pipelineId) throws Exception;

    /** ref 의 최근 pipeline(최신순). trigger 응답 유실 뒤 correlation 변수로 찾을 때 쓴다. */
    List<Pipeline> recentPipelines(long projectId, String ref) throws Exception;

    /**
     * since 이후 갱신된 ref 의 pipeline 전부(페이지를 넘겨 끝까지, 최신순). 응답 유실 재조정이 최근 50개 밖으로 밀린
     * pipeline 을 놓치지 않게 한다. 기본 구현은 {@link #recentPipelines} 로 대신한다(시험용 stub 호환).
     */
    default List<Pipeline> pipelinesSince(long projectId, String ref, java.time.Instant since) throws Exception {
        return recentPipelines(projectId, ref);
    }

    Map<String, String> pipelineVariables(long projectId, long pipelineId) throws Exception;

    /**
     * factory 프로젝트의 "pipeline 변수 사용 최소 역할"(guest/reporter/developer/maintainer/owner/no_one_allowed).
     * 사용자 정의 변수가 제한되지 않은 옛 설정이면 "developer". 확인할 수 없으면 null(지원하지 않는 GitLab).
     */
    default String pipelineVariablesMinimumRole(long projectId) throws Exception { return null; }

    List<Job> jobs(long projectId, long pipelineId) throws Exception;

    /** job artifact 안의 파일 하나(크기 제한). 없으면 null. */
    String artifact(long projectId, long jobId, String path, int maxBytes) throws Exception;

    /** 고정 commit 의 저장소 파일 원문. 없으면 null. */
    String readFile(long projectId, String commit, String path) throws Exception;
}
