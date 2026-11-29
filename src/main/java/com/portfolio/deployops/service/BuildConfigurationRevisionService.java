package com.portfolio.deployops.service;

import com.portfolio.deployops.repository.BuildConfigurationRevisionRepository;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/**
 * 승인 snapshot 이 참조하는 빌드 설정 원문(spec 8, plan Task 7)을 content-addressed 불변 revision 으로 보관한다.
 *
 * <p>snapshot 에는 revisionId 와 원문 SHA-256 만 남기고, CI 실행 직전 {@link #resolve} 로 과거 원문을 정확히 복원한다.
 * revision 이 없거나 내용이 다르면 현재 GitLab File 변수·프로젝트 설정으로 대신하지 않고 실행을 멈춘다.
 * 실제 credential 은 원문에 넣지 않는다(환경변수 참조만 허용).
 */
@Service
@RequiredArgsConstructor
public class BuildConfigurationRevisionService {

    public static final String MAVEN_SETTINGS = "MAVEN_SETTINGS";
    public static final String GRADLE_INIT_SCRIPT = "GRADLE_INIT_SCRIPT";
    public static final String NPM_REGISTRY = "NPM_REGISTRY";
    public static final String WAR_RUNTIME_PROFILE = "WAR_RUNTIME_PROFILE";
    static final Set<String> KINDS = Set.of(MAVEN_SETTINGS, GRADLE_INIT_SCRIPT, NPM_REGISTRY, WAR_RUNTIME_PROFILE);
    static final int MAX_BYTES = 64 * 1024;
    private static final Pattern HEX64 = Pattern.compile("[0-9a-f]{64}");
    private final BuildConfigurationRevisionRepository repository;
    private AuditLogService audit;

    @org.springframework.beans.factory.annotation.Autowired
    void configureAudit(AuditLogService service) { this.audit = service; }

    public record ConfigurationRevision(String revisionId, String kind, String contentHash) { }

    /** 같은 kind·원문이면 같은 revision 을 돌려준다(재저장 없음). 승인 뒤 바뀌는 원문은 새 revision 이 된다. */
    public ConfigurationRevision store(String kind, String content) {
        validate(kind, content);
        String contentHash = sha256(content);
        String revisionId = revisionId(kind, content);
        // 일반 조회를 먼저 하지 않는다. REPEATABLE READ 에서 먼저 읽은 snapshot 은 동시에 커밋된 같은 행을 보지 못해
        // 중복 INSERT 뒤 재조회가 비어 409 가 났다. 충돌 없는 INSERT(있으면 아무것도 바꾸지 않음) 뒤 잠금 조회로
        // 최신 커밋 행을 읽는다(같은 행을 넣는 다른 트랜잭션이 있으면 그 커밋/롤백을 기다린다).
        try {
            repository.insertIfAbsent(revisionId, kind, contentHash, content, content.getBytes(StandardCharsets.UTF_8).length);
        } catch (DuplicateKeyException concurrent) {
            // UNIQUE(kind, content_sha256) 경합. 아래 잠금 조회로 그 행을 그대로 대조한다.
        }
        var existing = repository.findLocked(revisionId);
        assertIntact(existing, revisionId, contentHash);
        return new ConfigurationRevision(revisionId, kind, contentHash);
    }

    /** 과거 revision 원문을 정확히 돌려준다. 없거나 hash 가 다르면 명확히 차단한다. */
    public String resolve(String revisionId, String expectedHash) {
        if (revisionId == null || !HEX64.matcher(revisionId).matches()
                || expectedHash == null || !HEX64.matcher(expectedHash).matches()) {
            throw conflict("승인된 빌드 설정 revision 정보가 올바르지 않습니다. 새 배포 요청을 만들어 다시 승인받아 주세요.");
        }
        BuildConfigurationRevisionRepository.Row row;
        try {
            row = repository.find(revisionId);
        } catch (RuntimeException unavailable) {
            throw conflict("승인된 빌드 설정 원문을 읽지 못했습니다. 현재 설정으로 대신 실행하지 않습니다.");
        }
        if (row == null) {
            throw conflict("승인 당시 빌드 설정 원문(revision " + revisionId.substring(0, 12)
                + ")을 찾을 수 없습니다. 현재 설정으로 대신 실행하지 않습니다. 새 배포 요청을 만들어 다시 승인받아 주세요.");
        }
        assertIntact(row, revisionId, expectedHash);
        return row.content();
    }

    static String revisionId(String kind, String content) {
        return sha256(kind + "\n" + content);
    }

    static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void assertIntact(BuildConfigurationRevisionRepository.Row row, String revisionId, String expectedHash) {
        if (row == null || row.content() == null || !KINDS.contains(row.kind())
                || !expectedHash.equals(row.contentSha256()) || !expectedHash.equals(sha256(row.content()))
                || !revisionId.equals(revisionId(row.kind(), row.content()))) {
            throw conflict("승인된 빌드 설정 원문이 승인 당시 hash 와 다릅니다. 실행을 중단했습니다.");
        }
    }

    static void validate(String kind, String content) {
        if (kind == null || !KINDS.contains(kind)) throw new IllegalArgumentException("지원하지 않는 빌드 설정 종류입니다.");
        if (content == null || content.isBlank()) throw conflict("저장할 빌드 설정 원문이 비어 있습니다.");
        if (content.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw conflict("빌드 설정 원문이 허용 크기(64KiB)를 초과합니다.");
        if (content.indexOf('\0') >= 0) throw conflict("빌드 설정 원문에 허용하지 않는 문자가 있습니다.");
        String secret = BuildConfigurationSecretScanner.findSecret(kind, content);
        if (secret == null && WAR_RUNTIME_PROFILE.equals(kind)) {
            // 비밀값 판정은 형식 검증(TomcatRuntimeService)보다 먼저, JSON 의 jvmOptions 문자열 전부에 대해 한다.
            java.util.List<String> options = new java.util.ArrayList<>();
            try {
                var node = tools.jackson.databind.json.JsonMapper.builder().build().readTree(content).path("jvmOptions");
                for (var option : node) options.add(option.isString() ? option.asString() : option.toString());
            } catch (RuntimeException invalid) {
                throw conflict("WAR 실행 설정을 해석할 수 없어 저장하지 않았습니다.");
            }
            secret = BuildConfigurationSecretScanner.jvmOptionSecret(options);
        }
        if (secret != null) {
            throw conflict("빌드 설정 원문에 비밀값(비밀번호·토큰 등)이 들어 있어 저장하지 않았습니다. "
                + "저장한 원문은 고칠 수 없으므로 환경변수 참조(${env.변수})로 바꿔 주세요. " + secret);
        }
    }

    /**
     * 실수로 저장된 revision 을 지운다(최고 관리자 전용·감사 기록 필수). 어떤 배포 요청 snapshot 도 참조하지 않는
     * revision 만 지울 수 있다 — 승인 기록이 가리키는 원문은 지우지 않는다.
     */
    @org.springframework.transaction.annotation.Transactional
    public void purge(String revisionId, String reason, com.portfolio.deployops.config.SecurityUserDetails actor) {
        if (actor == null || !"SUPER_ADMIN".equals(actor.getRole()))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "빌드 설정 revision 삭제는 최고 관리자만 할 수 있습니다.");
        if (revisionId == null || !HEX64.matcher(revisionId).matches())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "revision 식별자가 올바르지 않습니다.");
        String normalized = reason == null ? "" : reason.trim();
        if (normalized.isEmpty() || normalized.length() > 500)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "삭제 사유를 500자 이내로 입력하세요.");
        var row = repository.findLocked(revisionId);
        if (row == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "빌드 설정 revision 을 찾을 수 없습니다.");
        if (repository.countSnapshotReferences("%" + revisionId + "%") > 0)
            throw conflict("배포 요청 snapshot 이 참조하는 빌드 설정 revision 은 삭제할 수 없습니다.");
        if (audit == null) throw conflict("감사 기록을 남길 수 없어 삭제하지 않았습니다.");
        if (repository.delete(revisionId) != 1) throw conflict("빌드 설정 revision 상태가 바뀌었습니다. 다시 조회하세요.");
        audit.recordCurrentRequired("빌드 설정 revision 삭제", "BuildConfigurationRevision", revisionId,
            "kind=" + row.kind() + " sha256=" + row.contentSha256() + " reason=" + normalized,
            com.portfolio.deployops.domain.AuditResult.SUCCESS);
    }

    private static ResponseStatusException conflict(String message) {
        return new ResponseStatusException(HttpStatus.CONFLICT, message);
    }
}
