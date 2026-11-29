package com.portfolio.deployops.service;

import java.util.Map;

/**
 * 내부 Nexus RAW 저장소·내부 registry 읽기 경계. 운영 구현은 {@link NexusToolchainRemoteStore}.
 * 외부 URL 은 받지 않는다 — RAW 는 설정된 Nexus 의 저장소 이름 + 상대경로, registry 는 설정된 registry host 만 허용한다.
 */
public interface ToolchainRemoteStore {

    /** 원격 파일을 실제로 읽어 계산한 SHA-256·크기. 없으면 null. */
    record RawReadback(String sha256, long size) {}

    /** registry manifest·config 를 실제로 받아 digest 를 다시 계산한 결과. */
    record ManifestInfo(String manifestDigest, String mediaType, String configDigest, String os, String arch,
                        Map<String, String> labels) {}

    RawReadback readRaw(String repository, String path) throws Exception;

    /** repository 가 허용된 내부 registry 의 이름인지 확인한다("host:port/path"). 아니면 IllegalArgumentException. */
    void assertInternalRepository(String repository);

    /** tag 가 가리키는 manifest digest. 없으면 null. */
    String tagDigest(String repository, String tag) throws Exception;

    /** r19 R14: 다중 플랫폼 index(예: buildx 기본 push 의 attestation 포함 index) — 사용자가 고칠 수 있는 입력 문제. */
    final class MultiPlatformIndexException extends IllegalStateException {
        public MultiPlatformIndexException() {
            super("다중 플랫폼 index 는 조합 이미지로 받지 않습니다(단일 플랫폼 manifest 필요).");
        }
    }

    /** digest 로 manifest·config 를 받아 다시 hash 한다. 다중 플랫폼 index 는 {@link MultiPlatformIndexException}. 없으면 null. */
    ManifestInfo inspect(String repository, String manifestDigest) throws Exception;
}
