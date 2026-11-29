package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.BuildToolType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * Maven·Gradle 의존성 재사용 캐시(spec 8.1)의 키 계약.
 *
 * <p>캐시 키 = builder 이미지 식별 + 의존성 입력 hash + 저장소 설정 revision hash + 보호 범위.
 * GitLab 의 {@code cache:key} 는 job 이 시작하기 전에 정해지므로 저장소 파일 내용으로 직접 만들 수 없다.
 * 그래서 GitLab 캐시 slot(도구·job·수동 generation)은 고정하고, job 안에서 위 네 값을 계산해
 * 캐시 폴더의 표시 파일({@value #MARKER})과 다르면 이전 캐시를 버린다. 결과적으로 키가 바뀌면
 * 빈 캐시에서 내부 Nexus로 다시 받는 것과 같다. 보호/비보호 범위는 GitLab 의 보호 브랜치 캐시 분리에
 * 더해 키 자체에도 넣고, 비보호 ref 는 {@code policy: pull} 로 저장을 하지 않는다.
 *
 * <p>Java 계산({@link #dependencyInputHash(Path)})과 job 안의 shell 계산({@link #prepareScript})은
 * 같은 값을 내야 한다. 둘을 함께 바꾸고 테스트로 대조한다. 캐시는 가속 장치일 뿐 정본은 Nexus이다.
 */
@Service
public class DependencyCacheKeyService {

    public static final String KEY_VERSION = "v1";
    public static final String MARKER = ".deploy-cache-key";
    public static final String GENERATION_VARIABLE = "DEPENDENCY_CACHE_GENERATION";
    public static final String POLICY_VARIABLE = "DEPENDENCY_CACHE_POLICY";
    public static final String GRADLE_CACHE_PATH = ".gradle-home/caches/modules-2/";
    public static final String MAVEN_CACHE_PATH = ".m2/repository/";

    /** 빌드 출력·캐시·VCS 폴더는 입력에서 뺀다(.java 처럼 의존성과 무관). */
    static final Set<String> PRUNED_DIRECTORIES = Set.of(
        ".git", ".gradle-home", ".m2", ".gradle", "build", "target", "node_modules");
    static final Set<String> INPUT_FILE_NAMES = Set.of("gradle.properties", "pom.xml", "extensions.xml", "maven.config");
    static final List<String> INPUT_FILE_SUFFIXES = List.of(".gradle", ".gradle.kts", ".versions.toml", ".lockfile", ".jar");

    public boolean supports(BuildToolType tool) {
        return tool == BuildToolType.GRADLE || tool == BuildToolType.MAVEN;
    }

    /** 도구·job별 GitLab cache slot. 다중 배포 단위 job 끼리 같은 캐시를 덮어쓰지 않게 job 이름을 넣는다. */
    public String cacheSlot(BuildToolType tool, String jobName) {
        if (!supports(tool) || jobName == null || !jobName.matches("[A-Za-z0-9_-]{1,80}"))
            throw new IllegalArgumentException("의존성 캐시는 Maven·Gradle 빌드 job에만 지정할 수 있습니다.");
        return "deploy-deps-" + tool.name().toLowerCase() + "-" + jobName + "-" + KEY_VERSION + "-g$" + GENERATION_VARIABLE;
    }

    public String cachePath(BuildToolType tool) {
        return tool == BuildToolType.GRADLE ? GRADLE_CACHE_PATH : MAVEN_CACHE_PATH;
    }

    /** 의존성 입력 파일(상대 경로 + 내용 SHA-256, 텍스트는 CR 제거)을 경로 순서로 결합한 hash. */
    public String dependencyInputHash(Path root) {
        List<String> files = new ArrayList<>();
        try {
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    return !dir.equals(root) && PRUNED_DIRECTORIES.contains(dir.getFileName().toString())
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isRegularFile() && isInput(file.getFileName().toString())) {
                        files.add("./" + root.relativize(file).toString().replace('\\', '/'));
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
            // shell 의 LC_ALL=C sort 와 같은 바이트 순서
            files.sort((a, b) -> Arrays.compareUnsigned(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8)));
            StringBuilder lines = new StringBuilder();
            for (String relative : files) {
                byte[] bytes = Files.readAllBytes(root.resolve(relative.substring(2)));
                String hash = relative.endsWith(".jar") ? sha256(bytes) : sha256(stripCarriageReturns(bytes));
                lines.append(relative).append(' ').append(hash).append('\n');
            }
            return sha256(lines.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** settings.xml·init script 원문(비밀값 없음)의 revision hash. 미등록이면 "none". */
    public String repositoryConfigRevisionHash(String content) {
        String value = content == null ? "none" : content;
        return sha256(stripCarriageReturns(value.getBytes(StandardCharsets.UTF_8)));
    }

    public String cacheKey(String builderImage, String dependencyInputHash, String repositoryConfigRevisionHash,
                           boolean protectedRef) {
        String material = KEY_VERSION + "\n" + (builderImage == null ? "" : builderImage) + "\n"
            + dependencyInputHash + "\n" + repositoryConfigRevisionHash + "\n" + protectedRef + "\n";
        return sha256(material.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * job 안에서 키를 계산하고, 캐시 폴더의 표시와 다르면 이전 캐시를 버린다(before_script 한 줄).
     * sha256sum 이 없거나 계산이 실패하면 캐시를 쓰지 않고 Nexus 에서 받는다.
     */
    public String prepareScript(BuildToolType tool) {
        boolean gradle = tool == BuildToolType.GRADLE;
        String cacheDir = gradle ? "$CI_PROJECT_DIR/.gradle-home/caches/modules-2" : "$CI_PROJECT_DIR/.m2/repository";
        String configVariable = gradle ? "GRADLE_INIT_SCRIPT_FILE" : "MAVEN_SETTINGS_FILE";
        String pruned = String.join(" -o ", PRUNED_DIRECTORIES.stream().sorted().map(name -> "-name " + name).toList());
        String names = String.join(" -o ", java.util.stream.Stream.concat(
            INPUT_FILE_NAMES.stream().sorted().map(name -> "-name " + name),
            INPUT_FILE_SUFFIXES.stream().map(suffix -> "-name '*" + suffix + "'")).toList());
        return "DEPLOY_CACHE_DIR=\"" + cacheDir + "\"; DEPLOY_CACHE_KEY=none; "
            + "if command -v sha256sum >/dev/null 2>&1; then "
            + "DEPLOY_DEP_INPUT_HASH=$(find . \\( -type d \\( " + pruned + " \\) \\) -prune -o -type f \\( " + names + " \\) -print"
            + " | LC_ALL=C sort | while IFS= read -r f; do case \"$f\" in *.jar) h=$(sha256sum < \"$f\");; "
            + "*) h=$(tr -d '\\r' < \"$f\" | sha256sum);; esac; printf '%s %s\\n' \"$f\" \"${h%% *}\"; done"
            + " | sha256sum | cut -c1-64) || DEPLOY_DEP_INPUT_HASH=; "
            + "if test -f \"${" + configVariable + ":-}\"; then DEPLOY_REPO_CONFIG_HASH=$(tr -d '\\r' < \"$" + configVariable
            + "\" | sha256sum | cut -c1-64); else DEPLOY_REPO_CONFIG_HASH=$(printf none | sha256sum | cut -c1-64); fi; "
            + "if test -n \"$DEPLOY_DEP_INPUT_HASH\"; then DEPLOY_CACHE_KEY=$(printf '" + KEY_VERSION + "\\n%s\\n%s\\n%s\\n%s\\n' "
            + "\"${CI_JOB_IMAGE:-}\" \"$DEPLOY_DEP_INPUT_HASH\" \"$DEPLOY_REPO_CONFIG_HASH\" \"${CI_COMMIT_REF_PROTECTED:-false}\""
            + " | sha256sum | cut -c1-64); fi; fi; "
            + "if test \"$DEPLOY_CACHE_KEY\" = none || test \"$(cat \"$DEPLOY_CACHE_DIR/" + MARKER + "\" 2>/dev/null || true)\" != \"$DEPLOY_CACHE_KEY\"; then "
            + "rm -rf \"$DEPLOY_CACHE_DIR\"; echo '의존성 캐시 없음 또는 의존성 입력 변경: 내부 Nexus에서 받습니다.'; "
            + "else echo '같은 의존성 입력의 캐시를 재사용합니다.'; fi; "
            + "mkdir -p \"$DEPLOY_CACHE_DIR\" && printf '%s\\n' \"$DEPLOY_CACHE_KEY\" > \"$DEPLOY_CACHE_DIR/" + MARKER + "\"; "
            + "echo \"의존성 캐시 키: $DEPLOY_CACHE_KEY\"";
    }

    /** 캐시 저장 전(after_script) 잠금·실패 표시·init script 사본을 지운다. */
    public String cleanupScript(BuildToolType tool) {
        if (tool == BuildToolType.GRADLE) {
            // --no-daemon 이어도 단일 사용 daemon 이 끝나며 gc.properties 를 쓴다. 최대 30초 종료를 기다린 뒤 지운다.
            return "i=0; while test \"$i\" -lt 30 && grep -qs '[G]radleDaemon' /proc/[0-9]*/cmdline; do sleep 1; i=$((i+1)); done; "
                + "if test -d \"$CI_PROJECT_DIR/.gradle-home/caches/modules-2\"; then "
                + "find \"$CI_PROJECT_DIR/.gradle-home/caches/modules-2\" -type f \\( -name '*.lock' -o -name gc.properties \\) -delete || true; fi; "
                + "rm -rf \"$CI_PROJECT_DIR/.gradle-home/init.d\"";
        }
        return "if test -d \"$CI_PROJECT_DIR/.m2/repository\"; then "
            + "find \"$CI_PROJECT_DIR/.m2/repository\" -type f \\( -name '*.lastUpdated' -o -name resolver-status.properties \\) -delete || true; "
            + "rm -rf \"$CI_PROJECT_DIR/.m2/repository/.locks\"; fi";
    }

    private static boolean isInput(String name) {
        return INPUT_FILE_NAMES.contains(name) || INPUT_FILE_SUFFIXES.stream().anyMatch(name::endsWith);
    }

    private static byte[] stripCarriageReturns(byte[] bytes) {
        int count = 0;
        byte[] result = new byte[bytes.length];
        for (byte b : bytes) if (b != '\r') result[count++] = b;
        return Arrays.copyOf(result, count);
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
