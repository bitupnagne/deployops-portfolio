package com.portfolio.deployops.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * Build inputs stored inside the signed deployment plan, without credentials.
 *
 * <p>Task 7: 새 snapshot 은 저장소 설정(Maven settings·Gradle init·npm registry)과 WAR 실행 profile 의
 * 원문을 {@code build_configuration_revision} 에 불변 revision 으로 두고 revisionId + SHA-256 만 고정한다.
 * 이전 형식(원문을 {@code repositoryConfig} 에 직접 담은 pin)은 그대로 읽는다. 새 필드는 null 이면 생략해
 * 기존 snapshot JSON·hash 가 바뀌지 않는다.
 */
public record BuildEnvironmentPin(List<Job> jobs, String warRuntimeProfile, String ciTemplateHash,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) String warRuntimeProfileRevisionId,
                                  @JsonInclude(JsonInclude.Include.NON_NULL) String warRuntimeProfileHash) {
    public BuildEnvironmentPin(List<Job> jobs, String warRuntimeProfile) { this(jobs, warRuntimeProfile, null, null, null); }

    public BuildEnvironmentPin(List<Job> jobs, String warRuntimeProfile, String ciTemplateHash) {
        this(jobs, warRuntimeProfile, ciTemplateHash, null, null);
    }

    public BuildEnvironmentPin {
        jobs = List.copyOf(jobs);
    }

    public BuildEnvironmentPin withCiTemplateHash(String hash) {
        return new BuildEnvironmentPin(jobs, warRuntimeProfile, hash, warRuntimeProfileRevisionId, warRuntimeProfileHash);
    }

    public BuildEnvironmentPin withProfileRevision(String revisionId, String hash) {
        return new BuildEnvironmentPin(jobs, warRuntimeProfile, ciTemplateHash, revisionId, hash);
    }

    /**
     * 빌드 job 하나의 고정 환경. imageId = toolchainId, builderImage = builderRef, runtimeImage = runtimeRef.
     * repositoryConfigHash = 저장소 설정 원문의 SHA-256(revision 이 있으면 revision 원문과 같아야 한다).
     */
    public record Job(String name, long imageId, String specHash, String builderImage,
                      long runtimeImageId, String runtimeImage, String repositoryConfig, String nodeManager, String lockPath,
                      @JsonInclude(JsonInclude.Include.NON_NULL) SharedCache sharedCache,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Long componentId,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Long buildBindingGeneration,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String runtimeSpecHash,
                      @JsonInclude(JsonInclude.Include.NON_NULL) Long runtimeBindingGeneration,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String repositoryConfigKind,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String repositoryConfigRevisionId,
                      @JsonInclude(JsonInclude.Include.NON_NULL) String repositoryConfigHash) {
        public Job(String name, long imageId, String specHash, String builderImage,
                   long runtimeImageId, String runtimeImage, String repositoryConfig, String nodeManager, String lockPath) {
            this(name, imageId, specHash, builderImage, runtimeImageId, runtimeImage, repositoryConfig, nodeManager, lockPath, null);
        }

        public Job(String name, long imageId, String specHash, String builderImage,
                   long runtimeImageId, String runtimeImage, String repositoryConfig, String nodeManager, String lockPath,
                   SharedCache sharedCache) {
            this(name, imageId, specHash, builderImage, runtimeImageId, runtimeImage, repositoryConfig, nodeManager, lockPath,
                sharedCache, null, null, null, null, null, null, null);
        }

        /** revision 으로 고정한 저장소 설정(원문은 snapshot 에 넣지 않는다). */
        public boolean usesConfigurationRevision() { return repositoryConfigRevisionId != null; }

        public boolean hasRepositoryConfig() { return repositoryConfigRevisionId != null || repositoryConfig != null; }
    }

    public record SharedCache(Long componentId, String key, String platform) {}
}
