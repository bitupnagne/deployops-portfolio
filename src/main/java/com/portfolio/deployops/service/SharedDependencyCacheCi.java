package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.BuildToolType;

/** Stages a centrally published cache as a short-lived artifact on the actual build Runner. */
final class SharedDependencyCacheCi {
    static final String NONCE = "DEPLOYOPS_OCI_CACHE_NONCE";

    private SharedDependencyCacheCi() {}

    static boolean supports(BuildToolType tool) {
        return tool == BuildToolType.MAVEN || tool == BuildToolType.GRADLE;
    }

    static String imageKey(String job) { return BuildEnvironmentPinService.key("OCI_CACHE_IMAGE", job); }

    static String platformKey(String job) { return BuildEnvironmentPinService.key("OCI_CACHE_PLATFORM", job); }

    static String restoreJob(String job) { return "restore_cache_" + job; }

    static String artifactPath(String job) { return ".deployops-oci/" + job + "/"; }

    static String restoreScript(String job) {
        return "set -eu; umask 077; CACHE_REF=\"$" + imageKey(job) + "\"; CACHE_PLATFORM=\"$" + platformKey(job) + "\"; "
            + "CACHE_DIRECTORY=\"$CI_PROJECT_DIR/" + artifactPath(job) + "\"; "
            + "printf '%s' \"$CACHE_REF\" | grep -Eq '^[a-z0-9][a-z0-9.:-]*/[a-z0-9][a-z0-9._/-]*@sha256:[0-9a-f]{64}$'; "
            + "test \"${CACHE_REF%%/*}\" = \"$NEXUS_REGISTRY\"; "
            + "case \"$CACHE_PLATFORM\" in linux/amd64|linux/arm64) ;; *) exit 1;; esac; "
            + "printf '%s' \"$" + NONCE + "\" | grep -Eq '^[0-9a-f]{32}$'; "
            + "DOCKER_CONFIG=$(mktemp -d); export DOCKER_CONFIG; CACHE_CONTAINER=; "
            + "trap 'if test -n \"$CACHE_CONTAINER\"; then docker rm \"$CACHE_CONTAINER\" >/dev/null 2>&1 || true; fi; "
            // 공유 Runner daemon 에 받은 캐시 이미지를 남기지 않는다(다른 프로젝트 job 이 pull 없이 쓰지 못하게).
            + "docker image rm \"$CACHE_REF\" >/dev/null 2>&1 || true; rm -rf \"$DOCKER_CONFIG\"' 0; "
            + "test -n \"${DEPLOYOPS_CACHE_REGISTRY_USER:-}\" && test -n \"${DEPLOYOPS_CACHE_REGISTRY_PASSWORD:-}\"; "
            + "printf '%s' \"$DEPLOYOPS_CACHE_REGISTRY_PASSWORD\" | docker login \"$NEXUS_REGISTRY\" --username \"$DEPLOYOPS_CACHE_REGISTRY_USER\" --password-stdin; "
            + "docker pull --platform \"$CACHE_PLATFORM\" \"$CACHE_REF\"; "
            + "test \"$(docker image inspect --format '{{.Os}}/{{.Architecture}}' \"$CACHE_REF\")\" = \"$CACHE_PLATFORM\"; "
            + "CACHE_CONTAINER=$(docker create --pull never --network none \"$CACHE_REF\" /bin/false); "
            + "mkdir -p \"$CACHE_DIRECTORY/repository\"; docker cp \"$CACHE_CONTAINER:/repository/.\" \"$CACHE_DIRECTORY/repository/\"; "
            + "printf '%s' \"$" + NONCE + "\" > \"$CACHE_DIRECTORY/receipt\"; "
            + "printf '[deploy-oci-cache] OCI 콘텐츠 복원 완료: %s\\n' \"$CACHE_REF\"";
    }

    static String seedScript(String job, BuildToolType tool) {
        String transfer = tool == BuildToolType.MAVEN
            ? "cp -R \"$CACHE_DIRECTORY/repository/.\" \"$DEPLOY_CACHE_DIR/\""
            : gradleSeed();
        return "CACHE_DIRECTORY=\"$CI_PROJECT_DIR/" + artifactPath(job) + "\"; "
            + "if test -n \"${" + imageKey(job) + ":-}\" && test -n \"${" + NONCE + ":-}\" "
            + "&& test \"$(cat \"$CACHE_DIRECTORY/receipt\" 2>/dev/null || true)\" = \"$" + NONCE + "\" "
            + "&& test -d \"$CACHE_DIRECTORY/repository\"; then "
            + "if " + transfer + "; then echo '[deploy-oci-cache] 공용 OCI 의존성 사용'; "
            + "else echo '[deploy-oci-cache] 캐시 적용 실패: Nexus에서 받습니다.' >&2; fi; "
            + "elif test -n \"${" + imageKey(job) + ":-}\"; then echo '[deploy-oci-cache] 캐시 준비 실패: Nexus에서 받습니다.' >&2; fi; "
            + "rm -rf \"$CACHE_DIRECTORY\"";
    }

    private static String gradleSeed() {
        return "(cd \"$CACHE_DIRECTORY/repository\" && find . -type f | while IFS= read -r file; do "
            + "relative=${file#./}; filename=${relative##*/}; parent=${relative%/*}; version=${parent##*/}; "
            + "module_path=${parent%/*}; module=${module_path##*/}; group_path=${module_path%/*}; "
            + "test \"$group_path\" != \"$module_path\" || continue; group=$(printf '%s' \"$group_path\" | tr / .); "
            + "checksum=$(sha1sum < \"$file\") || exit 1; "
            + "output=\"$DEPLOY_CACHE_DIR/files-2.1/$group/$module/$version/${checksum%% *}\"; "
            + "mkdir -p \"$output\" && cp \"$file\" \"$output/$filename\" || exit 1; done)";
    }
}
