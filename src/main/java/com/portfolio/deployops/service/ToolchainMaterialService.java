package com.portfolio.deployops.service;

import com.portfolio.deployops.config.SecurityUserDetails;
import com.portfolio.deployops.domain.AuditResult;
import com.portfolio.deployops.domain.ToolchainMaterial;
import com.portfolio.deployops.repository.ToolchainMaterialRepository;
import java.time.Clock;
import java.time.LocalDateTime;
import java.util.*;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

/**
 * 빌드 환경 재료 등록·검증·승인(spec 7.1 "재료 등록도 구현 범위").
 *
 * <p>등록: OPERATOR/SUPER_ADMIN. 내부 RAW 저장소 이름 + 상대경로(서버가 실제 bytes 를 읽어 SHA-256·크기 확인) 또는
 * 허용된 내부 registry 의 {@code repository@sha256:...}(서버가 manifest·config 를 받아 digest·플랫폼 확인)만 받는다.
 * 임의 외부 URL 은 받지 않는다. 등록만으로는 카탈로그에 나오지 않는다.
 * 승인: 등록자와 다른 APPROVER/SUPER_ADMIN 이 승인 직전 원격 bytes 를 다시 확인한 뒤에만. 승인된 기록은 고치지 않고
 * 같은 이름(type·vendor·version·OS·arch)으로 다시 등록하면 새 revision 이 된다.
 */
@Service
public class ToolchainMaterialService {
    public static final Set<String> TYPES = Set.of("JDK", "JRE", "MAVEN_DIST", "GRADLE_DIST", "TOMCAT_DIST", "BASE_IMAGE",
        "NODE_DIST", "NPM_DIST", "YARN_DIST");
    private static final Pattern TEXT = Pattern.compile("[A-Za-z0-9._+-]{1,64}");
    private static final Pattern SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern DIGEST_REF = Pattern.compile("([a-z0-9.-]+(:[0-9]{1,5})?(/[a-z0-9._-]{1,64}){1,6})@sha256:([0-9a-f]{64})");

    private final ToolchainMaterialRepository materials;
    private final ToolchainRemoteStore remote;
    private final NexusMetadataService nexus;
    private final AuditLogService audit;
    private final TransactionTemplate transaction;
    private final ObjectMapper json = new ObjectMapper();
    private Clock clock = Clock.systemDefaultZone();

    public ToolchainMaterialService(ToolchainMaterialRepository materials, ToolchainRemoteStore remote,
                                    NexusMetadataService nexus, AuditLogService audit, TransactionTemplate transaction) {
        this.materials = materials; this.remote = remote; this.nexus = nexus; this.audit = audit; this.transaction = transaction;
    }

    void setClock(Clock clock) { this.clock = clock; }

    public record MaterialForm(String materialType, String vendor, String version, String os, String arch,
                               String rawRepository, String rawPath, String registryReference, String sha256, String reason) {}

    public record MaterialView(Long id, String materialKey, int revision, String materialType, String vendor, String version,
                               String os, String arch, String sourceKind, String location, String sha256, Long sizeBytes,
                               String configDigest, String status, Long requesterId, Long approverId, String reason,
                               String decisionReason, LocalDateTime verifiedAt, LocalDateTime createdAt, LocalDateTime decidedAt) {}

    public static MaterialView view(ToolchainMaterial m) {
        String location = "RAW".equals(m.getSourceKind()) ? m.getRawRepository() + "/" + m.getRawPath() : m.getRegistryReference();
        return new MaterialView(m.getId(), m.getMaterialKey(), m.getRevision(), m.getMaterialType(), m.getVendor(), m.getVersion(),
            m.getOs(), m.getArch(), m.getSourceKind(), location, m.getSha256(), m.getSizeBytes(), m.getConfigDigest(), m.getStatus(),
            m.getRequesterId(), m.getApproverId(), m.getReason(), m.getDecisionReason(), m.getVerifiedAt(), m.getCreatedAt(),
            m.getDecidedAt());
    }

    public boolean canRegister(SecurityUserDetails user) {
        return user != null && ("OPERATOR".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()));
    }

    public boolean canApprove(SecurityUserDetails user) {
        return user != null && ("APPROVER".equals(user.getRole()) || "SUPER_ADMIN".equals(user.getRole()));
    }

    public boolean canView(SecurityUserDetails user) { return canRegister(user) || canApprove(user); }

    public List<MaterialView> list(SecurityUserDetails actor) {
        if (!canView(actor)) throw status(HttpStatus.FORBIDDEN, "재료 목록은 운영자·승인자·최고 관리자만 볼 수 있습니다.");
        return materials.list().stream().map(ToolchainMaterialService::view).toList();
    }

    public MaterialView register(MaterialForm form, SecurityUserDetails actor) throws Exception {
        if (!canRegister(actor)) throw status(HttpStatus.FORBIDDEN, "재료 등록은 운영자 또는 최고 관리자만 할 수 있습니다.");
        if (form == null) throw status(HttpStatus.BAD_REQUEST, "등록할 재료 정보가 없습니다.");
        String type = form.materialType() == null ? "" : form.materialType().trim();
        if (!TYPES.contains(type)) throw status(HttpStatus.BAD_REQUEST, "재료 종류가 올바르지 않습니다.");
        require(TEXT, form.vendor(), "공급사");
        require(TEXT, form.version(), "정확한 버전");
        if (!"linux".equals(form.os())) throw status(HttpStatus.BAD_REQUEST, "Linux 재료만 등록할 수 있습니다(Windows 설치 폴더는 Linux 빌더에 쓸 수 없습니다).");
        if (!"amd64".equals(form.arch()) && !"arm64".equals(form.arch())) throw status(HttpStatus.BAD_REQUEST, "CPU 아키텍처는 amd64 또는 arm64 입니다.");
        String reason = reason(form.reason());

        ToolchainMaterial material = new ToolchainMaterial();
        material.setMaterialType(type); material.setVendor(form.vendor()); material.setVersion(form.version());
        material.setOs(form.os()); material.setArch(form.arch()); material.setReason(reason);
        material.setRequesterId(actor.getId()); material.setStatus("PENDING_APPROVAL");
        Map<String, Object> evidence = new LinkedHashMap<>();
        if ("BASE_IMAGE".equals(type)) {
            var match = form.registryReference() == null ? null : DIGEST_REF.matcher(form.registryReference().trim());
            if (match == null || !match.matches())
                throw status(HttpStatus.BAD_REQUEST, "base 이미지는 내부 registry 의 repository@sha256:<digest> 로만 등록합니다.");
            String repository = match.group(1), digest = "sha256:" + match.group(4);
            try { remote.assertInternalRepository(repository); }
            catch (IllegalArgumentException e) { throw status(HttpStatus.BAD_REQUEST, e.getMessage()); }
            ToolchainRemoteStore.ManifestInfo info;
            try { info = remote.inspect(repository, digest); }
            catch (ToolchainRemoteStore.MultiPlatformIndexException e) {
                // r19 R14: 500 이 아니라 이유와 고치는 법을 보여 준다.
                throw failed(type, form, "MULTI_PLATFORM_INDEX", "이 digest 는 여러 플랫폼을 묶은 index 입니다. 빌드 환경 재료는 단일 플랫폼 manifest digest 로만 등록합니다. "
                    + "이미지를 `docker buildx build --platform linux/amd64 --provenance=false --sbom=false --push …` 처럼 한 플랫폼·attestation 없이 다시 올리거나, "
                    + "index 안의 linux/amd64 manifest digest(`docker buildx imagetools inspect <이미지>` 의 Manifests 항목)를 넣으세요.", HttpStatus.BAD_REQUEST);
            } catch (IllegalStateException e) {
                throw failed(type, form, "REGISTRY_READ_FAILED", "registry 에서 이미지 정보를 읽지 못했습니다: " + e.getMessage(), HttpStatus.BAD_GATEWAY);
            }
            if (info == null) throw failed(type, form, "NOT_FOUND", "registry 에서 해당 digest 를 찾을 수 없습니다.", HttpStatus.NOT_FOUND);
            if (!form.os().equals(info.os()) || !form.arch().equals(info.arch()))
                throw failed(type, form, "PLATFORM_MISMATCH", "이미지 플랫폼(" + info.os() + "/" + info.arch() + ")이 입력과 다릅니다.", HttpStatus.CONFLICT);
            if (form.sha256() != null && !form.sha256().isBlank() && !form.sha256().equals(match.group(4)))
                throw failed(type, form, "HASH_MISMATCH", "입력한 SHA-256 이 digest 와 다릅니다.", HttpStatus.CONFLICT);
            material.setSourceKind("REGISTRY"); material.setRegistryReference(repository + "@" + digest);
            material.setSha256(match.group(4)); material.setConfigDigest(info.configDigest());
            evidence.put("manifestDigest", digest); evidence.put("configDigest", info.configDigest());
            evidence.put("platform", info.os() + "/" + info.arch()); evidence.put("mediaType", info.mediaType());
        } else {
            if (form.sha256() == null || !SHA256.matcher(form.sha256()).matches())
                throw status(HttpStatus.BAD_REQUEST, "재료 파일의 SHA-256(소문자 64자리)을 입력하세요. 서버가 실제 파일과 대조합니다.");
            try { NexusToolchainRemoteStore.assertRawLocation(form.rawRepository(), form.rawPath()); }
            catch (IllegalArgumentException e) { throw status(HttpStatus.BAD_REQUEST, e.getMessage()); }
            assertRawRepository(form.rawRepository());
            var readback = remote.readRaw(form.rawRepository(), form.rawPath());
            if (readback == null) throw failed(type, form, "NOT_FOUND", "RAW 저장소에 해당 파일이 없습니다.", HttpStatus.NOT_FOUND);
            if (!readback.sha256().equals(form.sha256()))
                throw failed(type, form, "HASH_MISMATCH", "실제 파일 SHA-256(" + readback.sha256() + ")이 입력값과 다릅니다.", HttpStatus.CONFLICT);
            material.setSourceKind("RAW"); material.setRawRepository(form.rawRepository()); material.setRawPath(form.rawPath());
            material.setSha256(readback.sha256()); material.setSizeBytes(readback.size());
            evidence.put("sha256", readback.sha256()); evidence.put("size", readback.size());
        }
        ToolchainMaterial existing = materials.findLiveBySha(type, material.getSha256());
        if (existing != null)
            throw status(HttpStatus.CONFLICT, "같은 내용의 재료가 이미 등록되어 있습니다(#" + existing.getId() + ", " + existing.getStatus() + ").");
        LocalDateTime now = LocalDateTime.now(clock);
        evidence.put("verifiedAt", now.toString());
        material.setVerificationJson(json.writeValueAsString(evidence));
        material.setVerifiedAt(now);
        material.setMaterialKey(String.join(":", type, form.vendor(), form.version(), form.os(), form.arch()));
        material.setLiveKey(type + ":" + material.getSha256());
        for (int attempt = 0; ; attempt++) {
            material.setRevision(materials.maxRevision(material.getMaterialKey()) + 1);
            try {
                transaction.executeWithoutResult(tx -> {
                    materials.insert(material);
                    audit.recordCurrentRequired("빌드 환경 재료 등록", "ToolchainMaterial", String.valueOf(material.getId()),
                        "key=" + material.getMaterialKey() + " revision=" + material.getRevision() + " source=" + material.getSourceKind()
                            + " sha256=" + material.getSha256(), AuditResult.SUCCESS);
                });
                break;
            } catch (DuplicateKeyException e) {
                ToolchainMaterial same = materials.findLiveBySha(type, material.getSha256());
                if (same != null)   // 동시에 같은 내용이 등록됐다(uk_toolchain_material_live)
                    throw status(HttpStatus.CONFLICT, "같은 내용의 재료가 이미 등록되어 있습니다(#" + same.getId() + ", " + same.getStatus() + ").");
                if (attempt >= 2) throw status(HttpStatus.CONFLICT, "동시에 같은 재료가 등록되었습니다. 다시 조회하세요.");
            }
        }
        return view(materials.find(material.getId()));
    }

    /** 승인 직전 원격 bytes/digest 를 다시 확인한다. 바뀌었으면 승인하지 않는다. */
    public MaterialView approve(Long id, String reason, SecurityUserDetails actor) throws Exception {
        if (!canApprove(actor)) throw status(HttpStatus.FORBIDDEN, "재료 승인은 승인자 또는 최고 관리자만 할 수 있습니다.");
        ToolchainMaterial material = require(id);
        if (!"PENDING_APPROVAL".equals(material.getStatus()))
            throw status(HttpStatus.CONFLICT, "승인 대기 상태가 아닙니다(" + material.getStatus() + "). 승인된 재료는 바꿀 수 없으며 새 revision 으로 등록합니다.");
        if (Objects.equals(material.getRequesterId(), actor.getId()))
            throw status(HttpStatus.FORBIDDEN, "자기가 등록한 재료는 승인할 수 없습니다.");
        String decision = reason(reason);
        String evidence = reverify(material);
        LocalDateTime now = LocalDateTime.now(clock);
        transaction.executeWithoutResult(tx -> {
            if (materials.approve(id, actor.getId(), decision, material.getSha256(), evidence, now) != 1)
                throw status(HttpStatus.CONFLICT, "재료 상태가 바뀌었습니다. 다시 조회하세요.");
            audit.recordCurrentRequired("빌드 환경 재료 승인", "ToolchainMaterial", String.valueOf(id),
                "key=" + material.getMaterialKey() + " revision=" + material.getRevision() + " sha256=" + material.getSha256(),
                AuditResult.SUCCESS);
        });
        return view(materials.find(id));
    }

    public MaterialView reject(Long id, String reason, SecurityUserDetails actor) {
        if (!canApprove(actor)) throw status(HttpStatus.FORBIDDEN, "재료 반려는 승인자 또는 최고 관리자만 할 수 있습니다.");
        ToolchainMaterial material = require(id);
        String decision = reason(reason);
        LocalDateTime now = LocalDateTime.now(clock);
        transaction.executeWithoutResult(tx -> {
            if (materials.reject(id, actor.getId(), decision, now) != 1)
                throw status(HttpStatus.CONFLICT, "승인 대기 상태가 아니어서 반려할 수 없습니다(" + material.getStatus() + ").");
            audit.recordCurrentRequired("빌드 환경 재료 반려", "ToolchainMaterial", String.valueOf(id),
                "key=" + material.getMaterialKey() + " revision=" + material.getRevision(), AuditResult.SUCCESS);
        });
        return view(materials.find(id));
    }

    /** 승인 전 재확인(운영자·승인자). 결과가 다르면 오류로 알려 주고 기록은 그대로 둔다. */
    public MaterialView verify(Long id, SecurityUserDetails actor) throws Exception {
        if (!canView(actor)) throw status(HttpStatus.FORBIDDEN, "재료 확인 권한이 없습니다.");
        ToolchainMaterial material = require(id);
        String evidence = reverify(material);
        if ("PENDING_APPROVAL".equals(material.getStatus()))
            materials.reverified(id, material.getSha256(), evidence, LocalDateTime.now(clock));
        return view(materials.find(id));
    }

    private String reverify(ToolchainMaterial material) throws Exception {
        Map<String, Object> evidence = new LinkedHashMap<>();
        if ("REGISTRY".equals(material.getSourceKind())) {
            String reference = material.getRegistryReference();
            String repository = reference.substring(0, reference.indexOf('@')), digest = reference.substring(reference.indexOf('@') + 1);
            var info = remote.inspect(repository, digest);
            if (info == null || !Objects.equals(info.configDigest(), material.getConfigDigest())
                    || !material.getOs().equals(info.os()) || !material.getArch().equals(info.arch()))
                throw status(HttpStatus.CONFLICT, "registry 의 이미지가 등록 시점과 다릅니다(없음 또는 config/플랫폼 변경). 새로 등록하세요.");
            evidence.put("manifestDigest", digest); evidence.put("configDigest", info.configDigest());
        } else {
            var readback = remote.readRaw(material.getRawRepository(), material.getRawPath());
            if (readback == null || !material.getSha256().equals(readback.sha256()))
                throw status(HttpStatus.CONFLICT, "RAW 저장소의 파일이 등록 시점과 다릅니다(없음 또는 내용 변경). 새로 등록하세요.");
            evidence.put("sha256", readback.sha256()); evidence.put("size", readback.size());
        }
        evidence.put("verifiedAt", LocalDateTime.now(clock).toString());
        return json.writeValueAsString(evidence);
    }

    private void assertRawRepository(String repository) throws Exception {
        boolean raw = nexus.listRepositories("raw").stream()
            .anyMatch(r -> repository.equals(r.get("name")) && "hosted".equals(r.get("type")));
        if (!raw) throw status(HttpStatus.BAD_REQUEST, "내부 Nexus 의 RAW hosted 저장소만 재료 위치로 쓸 수 있습니다.");
    }

    private ResponseStatusException failed(String type, MaterialForm form, String code, String message, HttpStatus status) {
        try {
            audit.recordCurrentRequired("빌드 환경 재료 등록 검증 실패", "ToolchainMaterial", "-",
                "type=" + type + " vendor=" + form.vendor() + " version=" + form.version() + " code=" + code, AuditResult.FAIL);
        } catch (RuntimeException ignored) {
            // 검증 실패 응답 자체는 그대로 돌려준다(아무것도 저장하지 않았다).
        }
        return status(status, "[" + code + "] " + message);
    }

    private ToolchainMaterial require(Long id) {
        ToolchainMaterial material = id == null ? null : materials.find(id);
        if (material == null) throw status(HttpStatus.NOT_FOUND, "재료를 찾을 수 없습니다.");
        return material;
    }

    private static String reason(String reason) {
        String value = reason == null ? "" : reason.trim();
        if (value.isEmpty() || value.length() > 500) throw status(HttpStatus.BAD_REQUEST, "사유를 1~500자로 입력하세요.");
        return value;
    }

    private static void require(Pattern pattern, String value, String label) {
        if (value == null || !pattern.matcher(value).matches())
            throw status(HttpStatus.BAD_REQUEST, label + " 값이 올바르지 않습니다(영문·숫자·._+- 64자 이내).");
    }

    static ResponseStatusException status(HttpStatus status, String message) {
        return new ResponseStatusException(status, message);
    }
}
