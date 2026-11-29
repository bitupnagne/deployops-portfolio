package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.ToolchainBuildAttempt;
import com.portfolio.deployops.domain.ToolchainSpec;
import com.portfolio.deployops.domain.ToolchainSpec.Family;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * factory 결과 검증(spec 7.2). artifact 의 자기 신고만으로 판정하지 않는다.
 * <ol>
 *   <li>GitLab API: pipeline 의 project·ref·승인 commit·성공 상태, 정해진 job 이름의 유일한 성공 job(재시도본 제외)·commit.</li>
 *   <li>attestation artifact: attempt·spec·recipe·재료 hash·pipeline/job/commit·이미지 repository/tag 가 기대값과 같다.</li>
 *   <li>registry: tag 가 가리키는 digest = attestation digest(다르면 immutable tag 충돌), manifest·config 를 다시 받아
 *       digest 재계산, config 의 os/arch = spec, label 의 specHash = spec.</li>
 *   <li>도구 버전: java -version 의 정확한 버전, mvn -version / gradle --version / catalina version 의 정확한 버전.</li>
 * </ol>
 */
@Service
public class ToolchainVerificationService {
    private static final int ATTESTATION_MAX = 64 * 1024;
    private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private final ToolchainFactoryGateway gateway;
    private final ToolchainRemoteStore remote;
    private final ObjectMapper json = new ObjectMapper();

    public ToolchainVerificationService(ToolchainFactoryGateway gateway, ToolchainRemoteStore remote) {
        this.gateway = gateway; this.remote = remote;
    }

    /** 검증된 조합. Task 6·7 은 이 값(특히 reference)만 신뢰한다. */
    public record VerifiedToolchain(String specHash, String family, String repository, String tag, String manifestDigest,
                                    String configDigest, String platform, String materialHash, String recipeHash,
                                    Map<String, String> attestedToolVersions, long pipelineId, long jobId, String commit) {
        public String reference() { return repository + "@" + manifestDigest; }
    }

    /** definitive=true 면 다시 확인해도 결과가 같은 위조·불일치(FAILED), false 면 일시 오류(다음 주기 재확인). */
    public static class VerificationException extends Exception {
        private final String code;
        private final boolean definitive;
        public VerificationException(String code, String message, boolean definitive) {
            super(message); this.code = code; this.definitive = definitive;
        }
        public String code() { return code; }
        public boolean definitive() { return definitive; }
    }

    void verifyPipelineVariablePolicy(long projectId) throws VerificationException {
        String minimumRole;
        try {
            minimumRole = gateway.pipelineVariablesMinimumRole(projectId);
        } catch (Exception e) {
            throw new VerificationException("GITLAB_UNAVAILABLE", "factory 프로젝트의 파이프라인 변수 설정을 조회하지 못했습니다. 다시 확인합니다.", false);
        }
        expect("maintainer".equals(minimumRole) || "owner".equals(minimumRole), "FACTORY_VARIABLES_UNPROTECTED",
            "GitLab factory 프로젝트의 설정 → CI/CD → 변수에서 파이프라인 변수 사용 최소 역할을 Maintainer 또는 Owner로 설정하세요. 연동 계정에는 해당 권한이 필요합니다.");
    }

    public VerifiedToolchain verify(ToolchainBuildAttempt attempt, ToolchainSpec spec, String jobName,
                                    List<ToolchainCatalogService.SelectedMaterial> materials) throws VerificationException {
        long projectId = attempt.getFactoryProjectId(), pipelineId = attempt.getPipelineId();
        // 1. GitLab API 정본
        ToolchainFactoryGateway.Pipeline pipeline;
        List<ToolchainFactoryGateway.Job> jobs;
        try {
            pipeline = gateway.pipeline(projectId, pipelineId);
            jobs = gateway.jobs(projectId, pipelineId);
        } catch (Exception e) {
            throw new VerificationException("GITLAB_UNAVAILABLE", "factory pipeline 을 조회할 수 없습니다: " + e.getMessage(), false);
        }
        expect(pipeline.id() == pipelineId, "PIPELINE_MISMATCH", "pipeline ID 가 다릅니다.");
        expect(pipeline.projectId() == projectId, "PROJECT_MISMATCH", "pipeline 이 factory 프로젝트의 것이 아닙니다.");
        expect("success".equals(pipeline.status()), "PIPELINE_NOT_SUCCESS", "pipeline 이 성공 상태가 아닙니다(" + pipeline.status() + ").");
        expect(attempt.getFactoryRef().equals(pipeline.ref()), "REF_MISMATCH", "pipeline ref 가 factory 보호 branch 와 다릅니다.");
        expect(attempt.getFactoryCommit().equals(pipeline.sha()), "COMMIT_MISMATCH", "pipeline commit 이 승인된 factory commit 과 다릅니다.");
        expect("api".equals(pipeline.source()), "SOURCE_MISMATCH", "pipeline 이 배포시스템 API trigger 로 만들어지지 않았습니다(" + pipeline.source() + ").");
        List<ToolchainFactoryGateway.Job> builds = jobs.stream().filter(j -> jobName.equals(j.name()) && !j.retried()).toList();
        expect(builds.size() == 1, "JOB_MISMATCH", "factory job(" + jobName + ")이 정확히 하나가 아닙니다.");
        ToolchainFactoryGateway.Job job = builds.get(0);
        expect("success".equals(job.status()), "JOB_NOT_SUCCESS", "factory job 이 성공 상태가 아닙니다.");
        expect(attempt.getFactoryCommit().equals(job.commitSha()), "COMMIT_MISMATCH", "job commit 이 승인된 factory commit 과 다릅니다.");

        // 1-2. 승인 commit 의 factory 고정 설정·pipeline 변수 보호 설정
        String expectedTag = ToolchainFactoryTemplateService.imageTag(spec, attempt.getId());
        String registryHost = attempt.getImageRepository().substring(0, attempt.getImageRepository().indexOf('/'));
        expect(spec.baseImage().startsWith(registryHost + "/"), "BASE_REGISTRY_MISMATCH",
            "base 이미지가 toolchain 내부 registry(" + registryHost + ")의 것이 아닙니다.");
        Map<String, String> factoryConf;
        try {
            factoryConf = ToolchainFactoryTemplateService.parseFactoryConf(
                gateway.readFile(projectId, attempt.getFactoryCommit(), ToolchainFactoryTemplateService.FACTORY_CONF));
        } catch (IllegalArgumentException e) {
            throw new VerificationException("FACTORY_CONFIG_INVALID", "승인 commit 의 factory/factory.conf 가 올바르지 않습니다.", true);
        } catch (Exception e) {
            throw new VerificationException("GITLAB_UNAVAILABLE", "factory 설정을 조회할 수 없습니다: " + e.getMessage(), false);
        }
        expectEqual(attempt.getImageRepository(), factoryConf.get("TOOLCHAIN_REGISTRY_REPOSITORY"), "FACTORY_CONFIG_MISMATCH",
            "승인 commit 의 push 대상 저장소");
        verifyPipelineVariablePolicy(projectId);

        // 2. attestation
        JsonNode attestation;
        try {
            String text = gateway.artifact(projectId, job.id(), ToolchainFactoryTemplateService.ATTESTATION_FILE, ATTESTATION_MAX);
            expect(text != null, "ATTESTATION_MISSING", "attestation artifact 가 없습니다.");
            attestation = json.readTree(text);
        } catch (VerificationException e) {
            throw e;
        } catch (Exception e) {
            throw new VerificationException("ATTESTATION_UNREADABLE", "attestation artifact 를 읽을 수 없습니다.", false);
        }
        String materialHash = materialHash(materials);
        expect("1".equals(text(attestation, "schemaVersion")), "ATTESTATION_SCHEMA", "attestation schemaVersion 이 1 이 아닙니다.");
        expectEqual(attempt.getId(), text(attestation, "attemptId"), "ATTEMPT_MISMATCH", "attempt");
        expectEqual(spec.specHash(), text(attestation, "specHash"), "SPEC_MISMATCH", "specHash");
        expectEqual(spec.family().name(), text(attestation, "family"), "SPEC_MISMATCH", "family");
        expectEqual(attempt.getRecipeHash(), text(attestation, "recipeHash"), "RECIPE_MISMATCH", "recipe hash");
        expectEqual(materialHash, text(attestation, "materialHash"), "MATERIAL_MISMATCH", "재료 hash");
        expectEqual(String.valueOf(pipelineId), text(attestation, "pipelineId"), "PIPELINE_MISMATCH", "pipeline");
        expectEqual(String.valueOf(job.id()), text(attestation, "jobId"), "JOB_MISMATCH", "job");
        expectEqual(attempt.getFactoryCommit(), text(attestation, "commitSha"), "COMMIT_MISMATCH", "commit");
        Map<String, String> attestedMaterials = new TreeMap<>();
        attestation.path("materials").forEach(m -> attestedMaterials.put(m.path("role").asString(""),
            m.path("id").asString("") + ":" + m.path("sha256").asString("")));
        Map<String, String> expectedMaterials = new TreeMap<>();
        materials.forEach(m -> expectedMaterials.put(m.role(), m.id() + ":" + m.sha256()));
        expect(expectedMaterials.equals(attestedMaterials), "MATERIAL_MISMATCH", "attestation 의 재료 ID/hash 가 요청과 다릅니다.");
        JsonNode image = attestation.path("image");
        expectEqual(attempt.getImageRepository(), image.path("repository").asString(""), "IMAGE_MISMATCH", "이미지 저장소");
        expectEqual(expectedTag, image.path("tag").asString(""), "IMAGE_MISMATCH", "이미지 tag");
        String manifestDigest = image.path("manifestDigest").asString(""), configDigest = image.path("configDigest").asString("");
        expect(DIGEST.matcher(manifestDigest).matches() && DIGEST.matcher(configDigest).matches(), "IMAGE_MISMATCH", "attestation digest 형식이 올바르지 않습니다.");
        String platform = spec.os() + "/" + spec.arch();
        expectEqual(platform, image.path("platform").asString(""), "PLATFORM_MISMATCH", "플랫폼");

        // 3. registry 정본
        try {
            String tagged = remote.tagDigest(attempt.getImageRepository(), expectedTag);
            expect(tagged != null, "IMAGE_MISSING", "registry 에 이미지 tag 가 없습니다.");
            expect(manifestDigest.equals(tagged), "TAG_CONFLICT", "같은 immutable tag 가 다른 내용(" + tagged + ")을 가리킵니다.");
            var info = remote.inspect(attempt.getImageRepository(), manifestDigest);
            expect(info != null, "IMAGE_MISSING", "registry 에서 manifest 를 찾을 수 없습니다.");
            expectEqual(configDigest, info.configDigest(), "CONFIG_MISMATCH", "config digest");
            expectEqual(platform, info.os() + "/" + info.arch(), "PLATFORM_MISMATCH", "registry 플랫폼");
            String label = "RUNTIME".equals(spec.kind()) ? "deploy.runtime.spec-hash" : "deploy.toolchain.spec-hash";
            expectEqual(spec.specHash(), info.labels().get(label), "SPEC_MISMATCH", "이미지 label specHash");
        } catch (VerificationException e) {
            throw e;
        } catch (IllegalArgumentException e) {
            throw new VerificationException("IMAGE_REPOSITORY_NOT_ALLOWED", e.getMessage(), true);
        } catch (Exception e) {
            throw new VerificationException("REGISTRY_UNAVAILABLE", "registry 를 확인할 수 없습니다: " + e.getMessage(), false);
        }

        // 4. 실제 도구 버전(이미지가 만든 출력이므로 base64 로만 받고 정확한 줄로 비교한다)
        boolean node = spec.family() == Family.NODE;
        JsonNode tools = attestation.path("tools");
        expect("base64".equals(tools.path("encoding").asString("")), "ATTESTATION_SCHEMA", "도구 출력 encoding 이 base64 가 아닙니다.");
        String java = decode(tools.path(node ? "node" : "java").asString(""));
        String tool = decode(tools.path(node ? "manager" : "tool").asString(""));
        List<String> javaLines = lines(java), toolLines = lines(tool);
        boolean runtimeOk = node ? javaLines.contains("v" + spec.nodeVersion())
            : javaLines.stream().anyMatch(line -> javaVersionLine(line, spec.jdkVersion()));
        expect(runtimeOk, "VERSION_MISMATCH", "실행 환경 버전이 선택한 " + (node ? "Node " + spec.nodeVersion() : "JDK " + spec.jdkVersion()) + "와 다릅니다.");
        java.util.function.Predicate<String> toolLine = switch (spec.family()) {
            case MAVEN -> line -> line.startsWith("Apache Maven " + spec.toolVersion() + " (") || line.equals("Apache Maven " + spec.toolVersion());
            case GRADLE -> line -> line.equals("Gradle " + spec.toolVersion());
            case TOMCAT_RUNTIME -> line -> line.equals("Server version: Apache Tomcat/" + spec.toolVersion());
            case NODE -> line -> line.equals(spec.toolVersion());
            case JDK -> line -> line.equals("javac " + spec.jdkVersion());
            case JAVA_RUNTIME -> line -> javaVersionLine(line, spec.jdkVersion());
        };
        String matched = toolLines.stream().filter(toolLine).findFirst().orElse(null);
        expect(matched != null, "VERSION_MISMATCH", "도구 버전 출력이 선택한 " + spec.family().toolName + " "
            + spec.toolVersion() + " 과 다릅니다.");
        Map<String, String> versions = new LinkedHashMap<>();
        versions.put(node ? "node" : "java", javaLines.isEmpty() ? "" : safe(javaLines.get(0)));
        versions.put(node ? spec.nodeManager() : spec.family().toolName, safe(matched));
        return new VerifiedToolchain(spec.specHash(), spec.family().name(), attempt.getImageRepository(), expectedTag,
            manifestDigest, configDigest, platform, materialHash, attempt.getRecipeHash(), versions, pipelineId, job.id(),
            attempt.getFactoryCommit());
    }

    /** 정렬한 "role=id:sha256" 줄의 SHA-256. factory 스크립트가 같은 규칙으로 계산한다. */
    public static String materialHash(List<ToolchainCatalogService.SelectedMaterial> materials) {
        StringBuilder text = new StringBuilder();
        materials.stream().sorted(Comparator.comparing(ToolchainCatalogService.SelectedMaterial::role))
            .forEach(m -> text.append(m.role()).append('=').append(m.id()).append(':').append(m.sha256()).append('\n'));
        return ToolchainSpec.sha256(text.toString());
    }

    private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/]{0,21848}={0,2}");

    /** 엄격한 base64(16KB 이하 원문). 형식이 다르면 위조로 본다. */
    static String decode(String value) throws VerificationException {
        if (value == null || !BASE64.matcher(value).matches() || value.length() % 4 != 0)
            throw new VerificationException("ATTESTATION_SCHEMA", "도구 출력이 base64 형식이 아닙니다.", true);
        try {
            byte[] bytes = Base64.getDecoder().decode(value);
            if (bytes.length > 16384) throw new VerificationException("ATTESTATION_SCHEMA", "도구 출력이 너무 깁니다.", true);
            return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new VerificationException("ATTESTATION_SCHEMA", "도구 출력이 base64 형식이 아닙니다.", true);
        }
    }

    private static List<String> lines(String text) {
        return Arrays.stream(text.replace("\r", "").split("\n")).map(String::strip).filter(l -> !l.isEmpty()).toList();
    }

    /** {@code openjdk version "1.8.0_402"} 또는 {@code java version "17.0.9" 2023-10-17} — 버전 토큰이 정확히 같아야 한다. */
    static boolean javaVersionLine(String line, String version) {
        String[] tokens = line.split("\\s+");
        return tokens.length >= 3 && (tokens[0].equals("openjdk") || tokens[0].equals("java")) && tokens[1].equals("version")
            && tokens[2].equals("\"" + version + "\"");
    }

    /** 감사·화면에 남기는 버전 줄: 인쇄 가능한 ASCII 만, 200자 이내. */
    private static String safe(String line) {
        String clean = line == null ? "" : line.replaceAll("[^\\x20-\\x7E]", "?");
        return clean.length() > 200 ? clean.substring(0, 200) : clean;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? "" : value.asString("");
    }

    private static void expect(boolean condition, String code, String message) throws VerificationException {
        if (!condition) throw new VerificationException(code, message, true);
    }

    private static void expectEqual(String expected, String actual, String code, String label) throws VerificationException {
        if (expected == null || !expected.equals(actual))
            throw new VerificationException(code, label + " 이(가) 기대값과 다릅니다.", true);
    }
}
