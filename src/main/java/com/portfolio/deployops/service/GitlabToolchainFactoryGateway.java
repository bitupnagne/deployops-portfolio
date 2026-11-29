package com.portfolio.deployops.service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * GitLab API 로 중앙 factory 프로젝트를 호출한다. 토큰은 시스템 봇 토큰이며 응답·오류 메시지에 토큰·본문 원문을 넣지 않는다.
 * trigger 는 자동 재전송하지 않는다(HttpClient 재시도 없음, 응답 유실은 호출자가 UNKNOWN 으로 처리).
 */
@Component
public class GitlabToolchainFactoryGateway implements ToolchainFactoryGateway {
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
        .followRedirects(HttpClient.Redirect.NEVER).build();
    private static final Set<Integer> DEFINITE_REJECT = Set.of(400, 401, 403, 404, 422);
    private final GitlabService gitlab;
    private final ObjectMapper json = new ObjectMapper();

    public GitlabToolchainFactoryGateway(GitlabService gitlab) { this.gitlab = gitlab; }

    private String base() {
        String base = gitlab.getSystemGitlabUrl();
        if (base == null || base.isBlank()) throw new IllegalStateException("GitLab 주소가 설정되지 않았습니다.");
        return base.replaceAll("/$", "") + "/api/v4/projects/";
    }

    private String token() {
        String token = gitlab.resolveAccessToken(null, AutomaticDispatchService.SYSTEM_ACTOR);
        if (token == null || token.isBlank()) throw new IllegalStateException("factory 호출용 시스템 GitLab 토큰이 설정되지 않았습니다.");
        return token;
    }

    private HttpRequest.Builder request(String url, int seconds) {
        return HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(seconds)).header("PRIVATE-TOKEN", token());
    }

    private JsonNode getJson(String url) throws Exception {
        HttpResponse<String> response = HTTP.send(request(url, 15).GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IllegalStateException("factory GitLab 조회 실패: HTTP " + response.statusCode());
        return json.readTree(response.body());
    }

    @Override
    public long trigger(long projectId, String ref, Map<String, String> variables) throws Exception {
        List<Map<String, String>> list = new ArrayList<>();
        variables.forEach((key, value) -> list.add(Map.of("key", key, "value", value, "variable_type", "env_var")));
        String body = json.writeValueAsString(Map.of("ref", ref, "variables", list));
        HttpResponse<String> response = HTTP.send(request(base() + projectId + "/pipeline", 20)
            .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),
            HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 201 || response.statusCode() == 200) {
            JsonNode node = json.readTree(response.body());
            long id = node.path("id").asLong(0);
            if (id <= 0) throw new IllegalStateException("factory pipeline id 를 읽을 수 없습니다.");
            return id;
        }
        if (DEFINITE_REJECT.contains(response.statusCode()))
            throw new TriggerRejectedException("factory pipeline 생성이 거절되었습니다: HTTP " + response.statusCode());
        throw new IllegalStateException("factory pipeline 생성 결과를 알 수 없습니다: HTTP " + response.statusCode());
    }

    private static Pipeline pipeline(JsonNode node) {
        return new Pipeline(node.path("id").asLong(0), node.path("project_id").asLong(0), node.path("status").asString(""),
            node.path("ref").asString(""), node.path("sha").asString(""), node.path("source").asString(""),
            node.path("created_at").asString(""));
    }

    @Override
    public Pipeline pipeline(long projectId, long pipelineId) throws Exception {
        return pipeline(getJson(base() + projectId + "/pipelines/" + pipelineId));
    }

    @Override
    public List<Pipeline> recentPipelines(long projectId, String ref) throws Exception {
        JsonNode node = getJson(base() + projectId + "/pipelines?per_page=50&order_by=id&sort=desc&ref="
            + URLEncoder.encode(ref, StandardCharsets.UTF_8));
        List<Pipeline> result = new ArrayList<>();
        node.forEach(item -> result.add(pipeline(item)));
        return result;
    }

    /** updated_after 로 좁히고 페이지를 끝까지(최대 20쪽 × 100) 읽는다. 상한을 넘으면 놓친 것이 없다고 말할 수 없어 오류. */
    @Override
    public List<Pipeline> pipelinesSince(long projectId, String ref, java.time.Instant since) throws Exception {
        List<Pipeline> result = new ArrayList<>();
        String after = URLEncoder.encode(since.minusSeconds(120).toString(), StandardCharsets.UTF_8);
        for (int page = 1; page <= 20; page++) {
            JsonNode node = getJson(base() + projectId + "/pipelines?per_page=100&page=" + page + "&order_by=id&sort=desc&ref="
                + URLEncoder.encode(ref, StandardCharsets.UTF_8) + "&updated_after=" + after);
            node.forEach(item -> result.add(pipeline(item)));
            if (node.size() < 100) return result;
        }
        throw new IllegalStateException("재조정할 factory pipeline 이 너무 많습니다(2,000개 초과). 관리자가 확인하세요.");
    }

    @Override
    public String pipelineVariablesMinimumRole(long projectId) throws Exception {
        JsonNode project = getJson(base() + projectId);
        String role = project.path("ci_pipeline_variables_minimum_override_role").asString("");
        if (!role.isBlank()) return role;
        JsonNode restricted = project.path("restrict_user_defined_variables");
        if (restricted.isBoolean()) return restricted.asBoolean() ? "maintainer" : "developer";
        return null;
    }

    @Override
    public Map<String, String> pipelineVariables(long projectId, long pipelineId) throws Exception {
        JsonNode node = getJson(base() + projectId + "/pipelines/" + pipelineId + "/variables");
        Map<String, String> result = new LinkedHashMap<>();
        node.forEach(item -> result.put(item.path("key").asString(""), item.path("value").asString("")));
        return result;
    }

    @Override
    public List<Job> jobs(long projectId, long pipelineId) throws Exception {
        JsonNode node = getJson(base() + projectId + "/pipelines/" + pipelineId + "/jobs?per_page=100&include_retried=true");
        List<Job> result = new ArrayList<>();
        node.forEach(item -> result.add(new Job(item.path("id").asLong(0), item.path("name").asString(""),
            item.path("status").asString(""), item.path("commit").path("id").asString(""), item.path("retried").asBoolean(false))));
        return result;
    }

    @Override
    public String artifact(long projectId, long jobId, String path, int maxBytes) throws Exception {
        String encoded = URLEncoder.encode(path, StandardCharsets.UTF_8).replace("+", "%20");
        HttpResponse<InputStream> response = HTTP.send(request(base() + projectId + "/jobs/" + jobId + "/artifacts/" + encoded, 20)
            .GET().build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200) throw new IllegalStateException("factory artifact 조회 실패: HTTP " + response.statusCode());
            return bounded(in, maxBytes);
        }
    }

    @Override
    public String readFile(long projectId, String commit, String path) throws Exception {
        String encoded = URLEncoder.encode(path, StandardCharsets.UTF_8).replace("+", "%20");
        HttpResponse<InputStream> response = HTTP.send(request(base() + projectId + "/repository/files/" + encoded
            + "/raw?ref=" + URLEncoder.encode(commit, StandardCharsets.UTF_8), 20).GET().build(),
            HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = response.body()) {
            if (response.statusCode() == 404) return null;
            if (response.statusCode() != 200) throw new IllegalStateException("factory recipe 조회 실패: HTTP " + response.statusCode());
            return bounded(in, 256 * 1024);
        }
    }

    static String bounded(InputStream in, int maxBytes) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            if (out.size() + read > maxBytes) throw new IllegalStateException("factory 응답이 허용 크기(" + maxBytes + " bytes)를 넘습니다.");
            out.write(buffer, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
