package com.portfolio.deployops.service;

import com.portfolio.deployops.domain.DeployStatus;
import com.portfolio.deployops.repository.BuildEnvironmentReferenceRepository;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Nexus 이미지 정리에서 빌드 환경(toolchain) 참조를 보호한다 (spec 7.2, plan Task 7).
 *
 * <p>기존 정리 보호는 앱 이미지 배포 이력만 본다. 여기서는 프로젝트 이미지 이력이 없어도
 * (1) toolchain·재료 저장소 자체는 앱 이미지 정리 범위에서 제외하고,
 * (2) 활성 프로젝트 선택(binding)·진행 중 생성 시도·실행 가능한(끝나지 않은) 승인 snapshot 이
 * 가리키는 builder/runtime 이미지와 그 재료 digest 를 삭제 대상에서 거부한다.
 * 참조를 확인할 수 없으면 안전하다고 보지 않고 정리를 멈춘다.
 */
@Service
@RequiredArgsConstructor
public class BuildEnvironmentReferenceGuard {

    private static final Pattern DIGEST = Pattern.compile("sha256:[0-9a-f]{64}");
    private static final Pattern REFERENCE = Pattern.compile("(.+)@(sha256:[0-9a-f]{64})");

    private final BuildEnvironmentReferenceRepository repository;
    private final ObjectMapper objectMapper;

    /** 삭제하려는 {@code imageRepository@digest} 가 빌드 환경 참조이면 409 로 거부한다. */
    public void assertDeletable(String imageRepository, String digest) {
        String repository = normalizeRepository(imageRepository);
        String target = repository + "@" + (digest == null ? "" : digest.trim().toLowerCase(Locale.ROOT));
        Protection protection;
        try {
            protection = collect();
        } catch (RuntimeException unavailable) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "빌드 환경 참조를 확인하지 못해 Nexus 이미지 정리를 중단했습니다. 잠시 후 다시 시도하세요.", unavailable);
        }
        if (protection.repositories().contains(repository)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "빌드 환경(toolchain)·재료 저장소의 이미지는 앱 이미지 정리 대상이 아닙니다.");
        }
        if (protection.references().contains(target)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "활성 빌드 환경 선택·실행 가능한 승인 배포 요청·진행 중인 환경 준비가 참조하는 이미지는 정리할 수 없습니다.");
        }
    }

    record Protection(Set<String> repositories, Set<String> references) { }

    Protection collect() {
        Set<String> repositories = new HashSet<>();
        Set<String> references = new HashSet<>();
        List<String> referencedText = new ArrayList<>();
        for (String value : repository.toolchainRepositories()) {
            if (value != null && !value.isBlank()) repositories.add(normalizeRepository(value));
        }
        List<String> materials = repository.registryMaterials();
        for (String material : materials) {
            Matcher reference = REFERENCE.matcher(material == null ? "" : material.trim().toLowerCase(Locale.ROOT));
            if (reference.matches()) repositories.add(normalizeRepository(reference.group(1)));
        }
        for (var image : repository.boundImages()) addImage(image, references, referencedText);
        for (var attempt : repository.activeAttempts()) {
            if (attempt.imageId() != null) addImage(repository.image(attempt.imageId()), references, referencedText);
            if (attempt.canonicalSpec() != null) referencedText.add(attempt.canonicalSpec());
            if (attempt.materialsJson() != null) referencedText.add(attempt.materialsJson());
        }
        List<String> executable = Arrays.stream(DeployStatus.values()).filter(DeployStatus::isInFlight).map(Enum::name).toList();
        for (String json : repository.pinnedSnapshots(executable)) {
            JsonNode jobs = objectMapper.readTree(json).path("buildEnvironment").path("jobs");
            for (JsonNode job : jobs) {
                addReference(job.path("builderImage"), references);
                addReference(job.path("runtimeImage"), references);
                for (String id : List.of("imageId", "runtimeImageId")) {
                    long imageId = job.path(id).asLong(0);
                    if (imageId > 0) addImage(repository.image(imageId), references, referencedText);
                }
            }
        }
        // 참조된 이미지 spec·진행 중 시도 재료 목록에 digest 가 나오는 registry 재료(base 이미지 등)도 보호한다.
        Set<String> referencedDigests = new HashSet<>();
        for (String text : referencedText) {
            Matcher digest = DIGEST.matcher(text.toLowerCase(Locale.ROOT));
            while (digest.find()) referencedDigests.add(digest.group());
        }
        for (String material : materials) {
            Matcher reference = REFERENCE.matcher(material == null ? "" : material.trim().toLowerCase(Locale.ROOT));
            if (reference.matches() && referencedDigests.contains(reference.group(2)))
                references.add(normalizeRepository(reference.group(1)) + "@" + reference.group(2));
        }
        return new Protection(Set.copyOf(repositories), Set.copyOf(references));
    }

    private void addImage(BuildEnvironmentReferenceRepository.ImageReference image, Set<String> references, List<String> text) {
        if (image == null) return;
        if (image.imageRepository() != null && image.manifestDigest() != null)
            references.add(normalizeRepository(image.imageRepository()) + "@" + image.manifestDigest().trim().toLowerCase(Locale.ROOT));
        if (image.canonicalSpec() != null) text.add(image.canonicalSpec());
    }

    private void addReference(JsonNode value, Set<String> references) {
        if (value == null || !value.isString()) return;
        Matcher reference = REFERENCE.matcher(value.asString().trim().toLowerCase(Locale.ROOT));
        if (reference.matches()) references.add(normalizeRepository(reference.group(1)) + "@" + reference.group(2));
    }

    /** registry host·Docker Hub 축약까지 맞춘다({@code tomcat} ≡ {@code docker.io/library/tomcat}). */
    static String normalizeRepository(String value) {
        return ImageReferences.normalizeRepository(value);
    }
}
