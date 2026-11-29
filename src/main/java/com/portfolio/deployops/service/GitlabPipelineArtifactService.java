package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.Project;
import com.portfolio.deployops.dto.GitlabBuildArtifactMetadata;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 성공한 image job의 artifact를 배포 메타데이터 정본으로 읽고 교차 검증한다. */
@Service
@RequiredArgsConstructor
public class GitlabPipelineArtifactService {

    private static final int MAX_DOTENV_LENGTH = 16 * 1024;
    private static final Pattern DIGEST_PATTERN = Pattern.compile("^sha256:[0-9a-fA-F]{64}$");

    private final GitlabService gitlabService;

    public GitlabBuildArtifactMetadata resolveAndVerify(
        String token,
        String gitlabUrl,
        Project project,
        Map<String, Object> pipeline
    ) throws Exception {
        if (project == null || project.getGitlabProjectId() == null) {
            throw new RemoteExecutionException("GitLab 프로젝트 정보를 확인할 수 없습니다.");
        }
        long pipelineId = requireLong(pipeline.get("id"), "완료된 GitLab pipeline id가 없습니다.");
        String pipelineSha = requireText(pipeline.get("sha"), "완료된 GitLab pipeline commit SHA가 없습니다.");

        List<Map<String, Object>> jobs = gitlabService.getPipelineJobs(
            token, gitlabUrl, project.getGitlabProjectId(), pipelineId);
        Map<String, Object> imageJob = jobs.stream()
            .filter(job -> GitlabCiContract.IMAGE_JOB_NAME.equals(String.valueOf(job.get("name"))))
            .filter(job -> "success".equalsIgnoreCase(String.valueOf(job.get("status"))))
            .max((left, right) -> Long.compare(longValue(left.get("id")), longValue(right.get("id"))))
            .orElseThrow(() -> new RemoteExecutionException(
                "성공한 GitLab job '" + GitlabCiContract.IMAGE_JOB_NAME + "'을 찾을 수 없습니다."));
        long jobId = requireLong(imageJob.get("id"), "이미지 job id를 확인할 수 없습니다.");

        String dotenv = gitlabService.downloadJobArtifactFile(
            token,
            gitlabUrl,
            project.getGitlabProjectId(),
            jobId,
            GitlabCiContract.ARTIFACT_FILE
        );
        Map<String, String> values = parseDotenv(dotenv);

        String repository = requireValue(values, "IMAGE_REPOSITORY");
        String tag = requireValue(values, "IMAGE_TAG");
        String digest = requireValue(values, "IMAGE_DIGEST");
        String commitSha = requireValue(values, "CI_COMMIT_SHA");
        long artifactPipelineId = requireLong(requireValue(values, "CI_PIPELINE_ID"),
            "deploy-image.env의 CI_PIPELINE_ID가 숫자가 아닙니다.");

        String expectedRepository = requireText(project.getImageRepository(), "프로젝트 이미지 저장소가 비어 있습니다.");
        if (!expectedRepository.equals(repository)) {
            throw new RemoteExecutionException(
                "deploy-image.env 이미지 저장소가 프로젝트 설정과 다릅니다. expected="
                    + expectedRepository + ", actual=" + repository);
        }
        if ("latest".equalsIgnoreCase(tag)) {
            throw new RemoteExecutionException("변경 가능한 이미지 태그 latest는 배포할 수 없습니다.");
        }
        if (!GitlabCiContract.isValidImageTag(tag)) {
            throw new RemoteExecutionException(
                "deploy-image.env의 IMAGE_TAG가 Docker tag 규칙에 맞지 않거나 미치환 토큰을 포함합니다.");
        }
        if (!DIGEST_PATTERN.matcher(digest).matches()) {
            throw new RemoteExecutionException("deploy-image.env의 IMAGE_DIGEST 형식이 올바르지 않습니다.");
        }
        if (!pipelineSha.equalsIgnoreCase(commitSha)) {
            throw new RemoteExecutionException(
                "deploy-image.env commit SHA가 완료된 pipeline과 다릅니다. expected="
                    + pipelineSha + ", actual=" + commitSha);
        }
        if (pipelineId != artifactPipelineId) {
            throw new RemoteExecutionException(
                "deploy-image.env pipeline id가 완료된 pipeline과 다릅니다. expected="
                    + pipelineId + ", actual=" + artifactPipelineId);
        }

        GitlabBuildArtifactMetadata primary = new GitlabBuildArtifactMetadata(
            jobId, pipelineId, repository, tag, digest.toLowerCase(java.util.Locale.ROOT), commitSha);
        if (!GitlabReleaseManifest.required(project)) return primary;
        // No 404/failure fallback for a multi-component release: both contracts come
        // from this exact successful job, never another job or a mutable branch.
        String release = gitlabService.downloadJobArtifactFile(token, gitlabUrl,
            project.getGitlabProjectId(), jobId, GitlabCiContract.RELEASE_ARTIFACT_FILE);
        return GitlabReleaseManifest.parse(release, project, primary);
    }

    /**
     * 승인 snapshot 으로 고정한 빌드 환경의 실행 증적(plan Task 7). 각 빌드 job 이 남긴
     * {@link GitlabCiContract#BUILD_ENVIRONMENT_FILE} 과 같은 이미지 job 이 남긴
     * {@link GitlabCiContract#RUNTIME_ENVIRONMENT_FILE} 을 GitLab API 의 job ID·pipeline·commit 과
     * 배포 요청 번호, snapshot 의 builder/runtime digest·저장소 설정 hash 와 모두 대조한다.
     * 증적이 없거나 하나라도 다르면 산출물을 결속하지 않는다.
     *
     * @return 사람이 읽는 확인 내용(비밀값 없음)
     */
    public List<String> verifyBuildEnvironment(String token, String gitlabUrl, Project project,
                                               Map<String, Object> pipeline, long imageJobId, String requestNo) throws Exception {
        var pin = project == null ? null : project.getApprovedBuildEnvironment();
        if (pin == null) return List.of();
        long pipelineId = requireLong(pipeline.get("id"), "완료된 GitLab pipeline id가 없습니다.");
        String pipelineSha = requireText(pipeline.get("sha"), "완료된 GitLab pipeline commit SHA가 없습니다.");
        String request = requireText(requestNo, "배포 요청 번호가 없어 빌드 환경 증적을 대조할 수 없습니다.");
        List<Map<String, Object>> jobs = gitlabService.getPipelineJobs(token, gitlabUrl, project.getGitlabProjectId(), pipelineId);
        List<String> summary = new java.util.ArrayList<>();
        for (var pinned : pin.jobs()) {
            Map<String, Object> job = jobs.stream()
                .filter(candidate -> pinned.name().equals(String.valueOf(candidate.get("name"))))
                .filter(candidate -> "success".equalsIgnoreCase(String.valueOf(candidate.get("status"))))
                .max((left, right) -> Long.compare(longValue(left.get("id")), longValue(right.get("id"))))
                .orElseThrow(() -> new RemoteExecutionException(
                    "승인 빌드 환경을 쓴 성공 job '" + pinned.name() + "'을 찾을 수 없습니다."));
            long jobId = requireLong(job.get("id"), "빌드 job id를 확인할 수 없습니다.");
            String file = GitlabCiContract.BUILD_ENVIRONMENT_FILE;
            Map<String, String> values = parseDotenv(gitlabService.downloadJobArtifactFile(
                token, gitlabUrl, project.getGitlabProjectId(), jobId, file), file);
            expect(values, file, "JOB_NAME", pinned.name());
            expect(values, file, "CI_JOB_ID", String.valueOf(jobId));
            expectCommon(values, file, pipelineId, pipelineSha, request);
            if (pinned.builderImage() != null) {
                // 고정 builder 가 있는 job 만 실제 실행 이미지를 대조한다. builder 가 없는 job(NONE·STATIC·실행 이미지만
                // 고정)은 프로젝트 CI 변수 이미지로 실행되므로 이 값이 승인 대상이 아니다.
                String actual = values.get("BUILD_IMAGE");
                if (actual == null || actual.isBlank()) {
                    throw new RemoteExecutionException(file + "에 BUILD_IMAGE 값이 없습니다. 승인된 CI 파일로 다시 빌드해 주세요.");
                }
                if (!ImageReferences.sameDigestReference(pinned.builderImage(), actual.trim())) {
                    throw new RemoteExecutionException(file + "의 BUILD_IMAGE가 승인된 빌드 환경과 다릅니다. expected="
                        + pinned.builderImage() + ", actual=" + actual.trim());
                }
            }
            String configHash = BuildEnvironmentPinService.repositoryConfigHash(pinned);
            expect(values, file, "REPOSITORY_SHA256", configHash == null ? "-" : configHash);
            if (pinned.lockPath() != null) summary.add(verifyNodeLockNormalization(token, gitlabUrl, project, pinned, values, file, pipelineSha));
            summary.add(pinned.name() + " job #" + jobId + " · 빌드 이미지 "
                + (pinned.builderImage() == null ? "-" : pinned.builderImage())
                + (configHash == null ? "" : " · 저장소 설정 " + configHash.substring(0, 12)));
        }
        String file = GitlabCiContract.RUNTIME_ENVIRONMENT_FILE;
        Map<String, String> runtime = parseDotenv(gitlabService.downloadJobArtifactFile(
            token, gitlabUrl, project.getGitlabProjectId(), imageJobId, file), file);
        expect(runtime, file, "CI_JOB_ID", String.valueOf(imageJobId));
        expectCommon(runtime, file, pipelineId, pipelineSha, request);
        for (var pinned : pin.jobs()) {
            String key = BuildEnvironmentPinService.key("RUNTIME_IMAGE", pinned.name());
            expect(runtime, file, key, pinned.runtimeImage() == null ? "-" : pinned.runtimeImage());
            if (pinned.runtimeImage() != null) summary.add(pinned.name() + " 실행 이미지 " + pinned.runtimeImage());
        }
        return List.copyOf(summary);
    }

    /** CI 작업 복사본 lock 준비 규칙 revision. 생성 CI 의 prepare-node.cjs 와 Node cache key 가 같은 값을 쓴다. */
    static final String NODE_LOCK_NORMALIZATION = "node-lock-map-v1";

    /**
     * Node lock normalization 증적(plan Task 10). 원본 lock hash 는 pipeline commit 의 저장소 파일로 다시 계산해 대조하고,
     * 준비 lock·주소 매핑 hash 는 형식을 확인해 provenance 로 남긴다. 매핑 규칙 자체는 승인 CI 파일 hash 로 고정된다.
     */
    private String verifyNodeLockNormalization(String token, String gitlabUrl, Project project, com.portfolio.deployops.domain.BuildEnvironmentPin.Job pinned,
                                               Map<String, String> values, String file, String pipelineSha) throws Exception {
        String lock = gitlabService.readRepositoryFileBounded(token, gitlabUrl, project.getGitlabProjectId(), pinned.lockPath(), pipelineSha, 1_048_576);
        if (lock == null || lock.isBlank())
            throw new RemoteExecutionException("pipeline commit 에서 Node lock 파일(" + pinned.lockPath() + ")을 읽을 수 없어 lock 증적을 대조하지 못했습니다.");
        expect(values, file, "NODE_LOCK_NORMALIZATION", NODE_LOCK_NORMALIZATION);
        String original = com.portfolio.deployops.domain.ToolchainSpec.sha256(lock);
        expect(values, file, "NODE_LOCK_ORIGINAL_SHA256", original);
        String prepared = requireText(values.get("NODE_LOCK_PREPARED_SHA256"), file + "에 NODE_LOCK_PREPARED_SHA256 값이 없습니다.");
        String mapping = requireText(values.get("NODE_LOCK_MAPPING_SHA256"), file + "에 NODE_LOCK_MAPPING_SHA256 값이 없습니다.");
        String mapped = requireText(values.get("NODE_LOCK_MAPPED"), file + "에 NODE_LOCK_MAPPED 값이 없습니다.");
        if (!prepared.matches("[0-9a-f]{64}") || !mapping.matches("[0-9a-f]{64}") || !mapped.matches("[0-9]{1,6}")
                || ("0".equals(mapped) != prepared.equals(original)))
            throw new RemoteExecutionException(file + "의 Node lock 준비 증적 형식이 올바르지 않습니다.");
        return pinned.name() + " lock " + pinned.lockPath() + " 원본 " + original.substring(0, 12) + " → 준비 " + prepared.substring(0, 12)
            + " (" + NODE_LOCK_NORMALIZATION + ", 주소 " + mapped + "건)";
    }

    private void expectCommon(Map<String, String> values, String file, long pipelineId, String sha, String request) {
        expect(values, file, "CI_PIPELINE_ID", String.valueOf(pipelineId));
        String commit = requireText(values.get("CI_COMMIT_SHA"), file + "에 CI_COMMIT_SHA 값이 없습니다.");
        if (!sha.equalsIgnoreCase(commit)) {
            throw new RemoteExecutionException(file + "의 commit SHA가 완료된 pipeline과 다릅니다.");
        }
        expect(values, file, "DEPLOY_REQUEST_ID", request);
    }

    private void expect(Map<String, String> values, String file, String key, String expected) {
        String actual = values.get(key);
        if (actual == null || actual.isBlank()) {
            throw new RemoteExecutionException(file + "에 " + key + " 값이 없습니다. 승인된 CI 파일로 다시 빌드해 주세요.");
        }
        if (!expected.equals(actual.trim())) {
            throw new RemoteExecutionException(file + "의 " + key + "가 승인된 빌드 환경과 다릅니다. expected="
                + expected + ", actual=" + actual.trim());
        }
    }

    Map<String, String> parseDotenv(String body) {
        return parseDotenv(body, GitlabCiContract.ARTIFACT_FILE);
    }

    Map<String, String> parseDotenv(String body, String file) {
        if (body == null || body.isBlank()) {
            throw new RemoteExecutionException("GitLab " + file + " artifact가 비어 있습니다.");
        }
        if (body.length() > MAX_DOTENV_LENGTH) {
            throw new RemoteExecutionException("GitLab " + file + " artifact가 허용 크기를 초과했습니다.");
        }

        Map<String, String> values = new LinkedHashMap<>();
        for (String rawLine : body.split("\\R")) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            int separator = line.indexOf('=');
            if (separator <= 0) {
                throw new RemoteExecutionException(file + "에 잘못된 줄이 있습니다: " + line);
            }
            String key = line.substring(0, separator).trim();
            String value = line.substring(separator + 1).trim();
            if (values.putIfAbsent(key, value) != null) {
                throw new RemoteExecutionException(file + "에 중복된 키가 있습니다: " + key);
            }
        }
        return values;
    }

    private String requireValue(Map<String, String> values, String key) {
        return requireText(values.get(key), "deploy-image.env에 " + key + " 값이 없습니다.");
    }

    private String requireText(Object value, String message) {
        if (value == null || String.valueOf(value).isBlank()) {
            throw new RemoteExecutionException(message);
        }
        return String.valueOf(value).trim();
    }

    private long requireLong(Object value, String message) {
        try {
            return Long.parseLong(requireText(value, message));
        } catch (NumberFormatException e) {
            throw new RemoteExecutionException(message, e);
        }
    }

    private long longValue(Object value) {
        try {
            return Long.parseLong(String.valueOf(value));
        } catch (Exception ignored) {
            return Long.MIN_VALUE;
        }
    }
}
