package com.portfolio.deployops.dto;

import java.util.Map;
import java.util.List;

/** Worker API deliberately uses a small versioned protocol, separate from user sessions. */
public final class AgentProtocol {
    private AgentProtocol() { }

    // ---- r19 버전 짝(installer/COMPATIBILITY.env 와 같아야 한다 — AgentProtocolCompatibilityTest) ----
    /** 이 Deploy 가 말하는 에이전트 프로토콜. 에이전트는 heartbeat readiness 의 protocol 로 자기 값을 보낸다. */
    public static final int PROTOCOL_VERSION = 1;
    /** 이 Deploy 가 받아들이는 에이전트 프로토콜 범위(heartbeat 응답 agentProtocol{min,max}). */
    public static final int AGENT_PROTOCOL_MIN = 1;
    public static final int AGENT_PROTOCOL_MAX = 1;
    /** 출시 판 번호(r18 = 18). heartbeat 응답 deployRelease. 에이전트가 control-plane.json 에 남겨 패치 도구가 읽는다. */
    public static final int DEPLOY_RELEASE = 20;
    /** 이보다 낮은 에이전트는 서버 상태 보드에 "에이전트 갱신 필요"로 보인다(동작을 막지는 않는다). */
    public static final String MIN_AGENT_VERSION = "1.1.0";

    /**
     * 점으로 나눈 숫자 버전 비교. 숫자가 아닌 값(빈 값·"1.2.0-rc" 등)은 판단하지 않고 null.
     * @return 음수(a&lt;b)·0·양수, 또는 null
     */
    public static Integer compareVersions(String a, String b) {
        if (a == null || b == null || !a.matches("[0-9]{1,6}(\\.[0-9]{1,6}){0,5}") || !b.matches("[0-9]{1,6}(\\.[0-9]{1,6}){0,5}"))
            return null;
        String[] left = a.split("\\."), right = b.split("\\.");
        for (int i = 0; i < Math.max(left.length, right.length); i++) {
            int l = i < left.length ? Integer.parseInt(left[i]) : 0, r = i < right.length ? Integer.parseInt(right[i]) : 0;
            if (l != r) return Integer.compare(l, r);
        }
        return 0;
    }

    /** 에이전트 버전이 MIN_AGENT_VERSION 보다 낮으면 true, 판단할 수 없으면 null. */
    public static Boolean agentUpdateRequired(String agentVersion) {
        Integer order = compareVersions(agentVersion, MIN_AGENT_VERSION);
        return order == null ? null : order < 0;
    }
    public record Enrollment(Long serverId, String enrollmentCode, String role, String machineId,
                             String hostname, String version) { }
    public record Heartbeat(String hostname, String version, Map<String, Object> readiness) { }
    public record Result(String state, Integer exitCode, String stdout, String stderr, Long durationMs) { }
    /**
     * disks/listeners are optional: r17 agents send them, earlier r17 drafts did not (null).
     * containerQueryFailed (r17 D9 이후 agent): docker inspect 실패를 "개수 초과(truncated)"와 구분한다. 예전 agent 는 null.
     * selinux (r17 D2 이후 WEB agent): getenforce 결과와 httpd_can_network_connect 상태. 없으면 null.
     */
    public record RuntimeSnapshot(Boolean dockerAvailable, Boolean nginxActive, Boolean nginxConfigOk, Boolean truncated,
                                  List<RuntimeContainer> containers, List<RuntimeDisk> disks, List<RuntimeListener> listeners,
                                  Boolean webGuardOk, Boolean containerQueryFailed, RuntimeSelinux selinux,
                                  Long hostMemoryMiB, RuntimeJournal journal, Boolean nginxLogRotationOk,
                                  Long nginxLogRotationLastRunAgeSec) {
        /*
         * nginxLogRotationOk (r18 WEB agent): logrotate·전용 설정·deploy-nginx-logrotate.timer 가 켜져 있고 마지막 실행이
         * 실패하지 않았는지. nginxLogRotationLastRunAgeSec: 그 타이머의 마지막 logrotate 실행이 몇 초 전인지(아직 없으면 null).
         * 예전 agent 는 둘 다 null.
         */
        public RuntimeSnapshot(Boolean dockerAvailable, Boolean nginxActive, Boolean nginxConfigOk, Boolean truncated,
                               List<RuntimeContainer> containers, List<RuntimeDisk> disks, List<RuntimeListener> listeners,
                               Boolean webGuardOk, Boolean containerQueryFailed, RuntimeSelinux selinux,
                               Long hostMemoryMiB, RuntimeJournal journal, Boolean nginxLogRotationOk) {
            this(dockerAvailable, nginxActive, nginxConfigOk, truncated, containers, disks, listeners, webGuardOk,
                containerQueryFailed, selinux, hostMemoryMiB, journal, nginxLogRotationOk, null);
        }
        public RuntimeSnapshot(Boolean dockerAvailable, Boolean nginxActive, Boolean nginxConfigOk, Boolean truncated,
                               List<RuntimeContainer> containers, List<RuntimeDisk> disks, List<RuntimeListener> listeners,
                               Boolean webGuardOk, Boolean containerQueryFailed, RuntimeSelinux selinux,
                               Long hostMemoryMiB, RuntimeJournal journal) {
            this(dockerAvailable, nginxActive, nginxConfigOk, truncated, containers, disks, listeners, webGuardOk,
                containerQueryFailed, selinux, hostMemoryMiB, journal, null);
        }
        public RuntimeSnapshot(Boolean dockerAvailable, Boolean nginxActive, Boolean nginxConfigOk, Boolean truncated,
                               List<RuntimeContainer> containers, List<RuntimeDisk> disks, List<RuntimeListener> listeners,
                               Boolean webGuardOk) {
            this(dockerAvailable, nginxActive, nginxConfigOk, truncated, containers, disks, listeners, webGuardOk, null, null, null, null);
        }
        public RuntimeSnapshot(Boolean dockerAvailable, Boolean nginxActive, Boolean nginxConfigOk, Boolean truncated,
                               List<RuntimeContainer> containers, List<RuntimeDisk> disks, List<RuntimeListener> listeners,
                               Boolean webGuardOk, Boolean containerQueryFailed, RuntimeSelinux selinux) {
            this(dockerAvailable, nginxActive, nginxConfigOk, truncated, containers, disks, listeners, webGuardOk,
                containerQueryFailed, selinux, null, null);
        }
    }
    /** r18 (docs/33): journalctl --disk-usage 와 가장 오래된 항목 나이. r17 agent 는 null. */
    public record RuntimeJournal(Long usedMiB, Long oldestEntryAgeSec) { }
    /** mode: Enforcing|Permissive|Disabled|Absent. proxyAllowed: httpd_can_network_connect (Disabled/Absent 이면 null). */
    public record RuntimeSelinux(String mode, Boolean proxyAllowed) { }
    public record RuntimeDisk(String mount, int usedPercent, long totalMiB, long availableMiB) { }
    public record RuntimeListener(String address, int port) { }
    /** logDriver (r18, docs/33): HostConfig.LogConfig.Type. r17 agent 는 null. */
    public record RuntimeContainer(long projectId, String name, String imageId, String state, int restartCount,
                                   Double cpuPercent, String memory, List<RuntimePort> ports, String logDriver) {
        public RuntimeContainer(long projectId, String name, String imageId, String state, int restartCount,
                                Double cpuPercent, String memory, List<RuntimePort> ports) {
            this(projectId, name, imageId, state, restartCount, cpuPercent, memory, ports, null);
        }
    }
    public record RuntimePort(String hostAddress, int hostPort, int containerPort, String protocol) { }

    // ---- r18 중앙 로그 수집 v1 (계약: docs/33-central-log-shipping-contract.md) ----
    public static final String LOG_CAPABILITY = "logs-v1";
    public static final int LOG_PROTOCOL_VERSION = 1;
    public static final int LOG_MAX_COMPRESSED_BYTES = 1024 * 1024;
    public static final int LOG_MAX_INFLATED_BYTES = 8 * 1024 * 1024;
    public static final int LOG_MAX_ENTRIES = 5000;
    public static final int LOG_MAX_LINE_BYTES = 16 * 1024;
    public static final int LOG_MAX_CURSOR_CHARS = 512;
    public static final String STREAM_JOURNAL = "journal";
    public static final String STREAM_NGINX_ACCESS = "nginx-access";
    public static final String STREAM_NGINX_ERROR = "nginx-error";
    public static final List<String> GAP_REASONS = List.of("LOCAL_ROTATED", "TRUNCATED", "FILE_MISSING", "SUPPRESSED");

    /** previousCursor 는 키가 있어야 하지만 값은 null 일 수 있다(최초 전송). */
    public record LogBatch(Integer v, String stream, String previousCursor, String nextCursor, LogGap gap,
                           List<LogEntry> entries) { }
    /** ts: epoch µs UTC, c: container, p: project, k: component, e: TEST|PROD, r: WAS|WEB, s: out|err, m: line, t: truncated. */
    public record LogEntry(Long ts, String c, Long p, Long k, String e, String r, String s, String m, Boolean t) { }
    public record LogGap(Long fromTs, Long toTs, String reason) { }
    /** heartbeat 응답의 logShipping. */
    public record LogShippingConfig(boolean enabled, int intervalSec, int maxEntries, int maxBatchBytes, List<String> streams) { }
}
