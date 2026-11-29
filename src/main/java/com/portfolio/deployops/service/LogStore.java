package com.portfolio.deployops.service;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * r18 중앙 로그 파일 저장소(docs/33 §8).
 *
 * <p>경로 {@code v1/yyyy-MM-dd/s<serverId>/<SOURCE>/<container|->/HH-<seq>.log.gz}(UTC). 각 파일은 배치마다 gzip
 * member 를 덧붙이는 다중 member gzip 이다. 유효 길이는 DB {@code committed_length} 이며, append 전에 항상 그 길이로
 * truncate 해 직전 실패 꼬리를 지운다. 봉인 파일은 {@code .sha256} 사이드카를 가지며 바뀌지 않는다.
 *
 * <p>단일 인스턴스 전제: 세그먼트 잠금은 JVM 메모리의 줄무늬 잠금이다. 컨테이너 이름은 에이전트가 보낸 값이라
 * 경로에 쓰기 전에 docker 이름 규칙으로만 검증하고 절대 정규화하지 않는다(규칙 밖이면 거부).
 */
@Service
public class LogStore {
    public static final Pattern CONTAINER_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,127}");
    private static final Set<String> SOURCES = Set.of("CONTAINER", "NGINX_ACCESS", "NGINX_ERROR");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter LINE_TS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSS'Z'");
    private static final Pattern REL_PATH = Pattern.compile(
        "v1/\\d{4}-\\d{2}-\\d{2}/s[1-9]\\d{0,18}/(CONTAINER|NGINX_ACCESS|NGINX_ERROR)/([A-Za-z0-9][A-Za-z0-9_.-]{0,127}|-)/\\d{2}-[1-9]\\d{0,8}\\.log\\.gz");
    private static final int STRIPES = 256;
    private static final long USAGE_CACHE_MS = 30_000;

    private final Path root;
    private final ReentrantLock[] stripes = new ReentrantLock[STRIPES];
    private volatile int cachedUsage = -1;
    private volatile long cachedUsageAt;

    public LogStore(@Value("${deployops.logs.root:${user.dir}/data/logs}") String root) {
        this.root = Path.of(root).toAbsolutePath().normalize();
        for (int i = 0; i < STRIPES; i++) stripes[i] = new ReentrantLock();
    }

    public Path root() { return root; }

    /**
     * 저장소에 쓸 수 없으면 그 이유. 쓸 수 있으면 null.
     * 소유자가 맞지 않는 저장소(예: 업그레이드 뒤 root 소유로 남은 마운트 지점)는 앱이 정상 기동한 채 수집만 실패한다.
     * 화면(연동 설정 "로그 보관", 상태 보드, 로그 조회)과 health 세부가 이 값을 보여 준다.
     */
    public String writeProblem() {
        Path existing = root;
        while (existing != null && !Files.exists(existing)) existing = existing.getParent();   // 아직 없으면 가장 가까운 상위에 만들 수 있어야 한다
        if (existing == null || !Files.isDirectory(existing))
            return "중앙 로그 저장소 경로(" + root + ")가 디렉터리가 아니거나 만들 수 없습니다.";
        if (!Files.isWritable(existing) || !Files.isExecutable(existing))
            return "배포시스템 실행 계정이 중앙 로그 저장소(" + root + ")에 쓸 수 없습니다. 디렉터리 소유자와 권한(실행 계정 소유, 0700)을 확인하세요.";
        return null;
    }

    /** 한 줄. ts 는 epoch µs UTC, stream 은 out|err. */
    public record StoredLine(long tsMicros, String stream, String message) { }

    // ---------------------------------------------------------------- 경로

    public static String relPath(LocalDateTime hourStartUtc, long serverId, String source, String containerName, int seq) {
        if (serverId < 1 || seq < 1 || !SOURCES.contains(source)) throw new IllegalArgumentException("세그먼트 키가 올바르지 않습니다.");
        String container;
        if ("CONTAINER".equals(source)) {
            if (containerName == null || !CONTAINER_NAME.matcher(containerName).matches())
                throw new IllegalArgumentException("컨테이너 이름이 규칙에 맞지 않습니다.");
            container = containerName;
        } else {
            if (containerName != null) throw new IllegalArgumentException("nginx 세그먼트에는 컨테이너 이름이 없습니다.");
            container = "-";
        }
        return "v1/" + DAY.format(hourStartUtc) + "/s" + serverId + "/" + source + "/" + container + "/"
            + String.format("%02d", hourStartUtc.getHour()) + "-" + seq + ".log.gz";
    }

    public static boolean validRelPath(String rel) { return rel != null && REL_PATH.matcher(rel).matches(); }

    /** 상대 경로를 저장소 안의 절대 경로로. 형식이 다르거나 루트를 벗어나면 거부한다. */
    public Path resolve(String rel) {
        if (!validRelPath(rel)) throw new IllegalArgumentException("로그 세그먼트 경로가 올바르지 않습니다.");
        Path path = root.resolve(rel).normalize();
        if (!path.startsWith(root)) throw new IllegalArgumentException("로그 세그먼트 경로가 저장소를 벗어납니다.");
        return path;
    }

    /** 같은 세그먼트 키(seq 제외)는 같은 잠금을 쓴다. */
    public ReentrantLock lockFor(String rel) {
        String key = rel.substring(0, rel.lastIndexOf('-'));
        return stripes[Math.floorMod(key.hashCode(), STRIPES)];
    }

    // ---------------------------------------------------------------- 쓰기

    /** 줄 목록을 gzip member 하나로. */
    public static byte[] encodeMember(List<StoredLine> lines) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(Math.max(256, lines.size() * 64));
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes, 65536)) {
            StringBuilder line = new StringBuilder(256);
            for (StoredLine row : lines) {
                line.setLength(0);
                line.append(formatTs(row.tsMicros())).append('\t').append(row.stream()).append('\t');
                escape(line, row.message());
                line.append('\n');
                gzip.write(line.toString().getBytes(StandardCharsets.UTF_8));
            }
        } catch (IOException impossible) {
            throw new UncheckedIOException(impossible);
        }
        return bytes.toByteArray();
    }

    /**
     * 파일을 committed 로 자르고(직전 실패 꼬리 제거) member 를 덧붙인 뒤 fsync 한다.
     * @return 새 파일 길이(다음 committed_length)
     * @throws IOException 파일이 committed 보다 짧으면(손상) 또는 I/O 실패
     */
    public long append(String rel, long committed, byte[] member) throws IOException {
        Path file = resolve(rel);
        ensureDirectories(file.getParent());
        if (Files.isSymbolicLink(file)) throw new IOException("로그 세그먼트가 심볼릭 링크입니다: " + rel);
        if (Files.exists(sidecar(file), LinkOption.NOFOLLOW_LINKS)) {
            // 호출자는 DB 에서 미봉인(sealed=0)인 행에만 덧붙인다. 사이드카가 남아 있으면 복원·고아의 흔적이다(r18 review).
            // DB 가 기준이므로 사이드카를 지우고 committed_length 로 잘라 이어 쓴다.
            Files.delete(sidecar(file));
        }
        boolean created = !Files.exists(file, LinkOption.NOFOLLOW_LINKS);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (created) restrictFile(file);
            long size = channel.size();
            if (size < committed) throw new IOException("로그 세그먼트가 기록된 길이보다 짧습니다(손상): " + rel);
            if (size > committed) channel.truncate(committed);
            ByteBuffer buffer = ByteBuffer.wrap(member);
            long position = committed;
            while (buffer.hasRemaining()) position += channel.write(buffer, position);
            channel.force(true);
            return position;
        }
    }

    /** committed 로 자르고 sha256 을 계산해 사이드카를 원자적으로 쓴다. */
    public String seal(String rel, long committed) throws IOException {
        Path file = resolve(rel);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) throw new java.nio.file.NoSuchFileException(rel);
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() < committed) throw new IOException("로그 세그먼트가 기록된 길이보다 짧습니다(손상): " + rel);
            if (channel.size() > committed) { channel.truncate(committed); channel.force(true); }
        }
        String sha = sha256(file);
        Path side = sidecar(file);
        Path temp = side.resolveSibling(side.getFileName() + ".tmp");
        Files.writeString(temp, sha + "  " + file.getFileName() + "\n", StandardCharsets.US_ASCII);
        restrictFile(temp);
        try { Files.move(temp, side, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(temp, side, StandardCopyOption.REPLACE_EXISTING); }
        return sha;
    }

    public void delete(String rel) throws IOException {
        Path file = resolve(rel);
        Files.deleteIfExists(sidecar(file));
        Files.deleteIfExists(file);
        pruneEmptyParents(file.getParent());
    }

    /** DB 가 모르는 파일을 quarantine/ 아래 같은 상대 경로로 옮긴다(지우지 않음). */
    public void quarantine(Path file) throws IOException {
        Path relative = root.relativize(file.toAbsolutePath().normalize());
        if (relative.startsWith("..") || relative.isAbsolute()) throw new IOException("저장소 밖 파일입니다.");
        Path target = root.resolve("quarantine").resolve(relative).normalize();
        if (!target.startsWith(root.resolve("quarantine"))) throw new IOException("격리 경로가 올바르지 않습니다.");
        ensureDirectories(target.getParent());
        Files.move(file, target, StandardCopyOption.REPLACE_EXISTING);
        pruneEmptyParents(file.getParent());
    }

    public Path sidecar(Path file) { return file.resolveSibling(file.getFileName() + ".sha256"); }

    public long size(String rel) throws IOException {
        Path file = resolve(rel);
        return Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) ? Files.size(file) : -1;
    }

    public void truncate(String rel, long length) throws IOException {
        try (FileChannel channel = FileChannel.open(resolve(rel), StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            if (channel.size() > length) { channel.truncate(length); channel.force(true); }
        }
    }

    // ---------------------------------------------------------------- 읽기

    /** committed 길이까지만 읽는 압축 해제 스트림(다중 member 지원). inflatedCounter 는 풀린 바이트를 센다. */
    public InputStream open(String rel, long committed) throws IOException {
        InputStream raw = new BoundedInputStream(Files.newInputStream(resolve(rel), LinkOption.NOFOLLOW_LINKS), committed);
        return new GZIPInputStream(raw, 65536);
    }

    public BufferedReader reader(String rel, long committed) throws IOException {
        if (committed <= 0) return new BufferedReader(new java.io.StringReader(""));
        return new BufferedReader(new InputStreamReader(open(rel, committed), StandardCharsets.UTF_8), 65536);
    }

    /**
     * gzip member 경계 {@code offset} 부터 {@code committed} 까지만 읽는다(r19 로그 감시 커서).
     * offset 은 반드시 이전에 본 committed_length 여야 한다(그 위치가 member 시작이다).
     */
    public BufferedReader readerFrom(String rel, long offset, long committed) throws IOException {
        if (offset < 0 || offset > committed) throw new IOException("로그 세그먼트 읽기 위치가 올바르지 않습니다: " + rel);
        if (committed - offset <= 0) return new BufferedReader(new java.io.StringReader(""));
        java.nio.channels.SeekableByteChannel channel = Files.newByteChannel(resolve(rel), StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.size() < committed) throw new IOException("로그 세그먼트가 기록된 길이보다 짧습니다(손상): " + rel);
            channel.position(offset);
            InputStream raw = new BoundedInputStream(java.nio.channels.Channels.newInputStream(channel), committed - offset);
            return new BufferedReader(new InputStreamReader(new GZIPInputStream(raw, 65536), StandardCharsets.UTF_8), 65536);
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    /** 저장 형식 한 줄을 해석한다. 형식이 다르면 null. */
    public static StoredLine parse(String line) {
        int first = line.indexOf('\t');
        int second = first < 0 ? -1 : line.indexOf('\t', first + 1);
        if (second < 0) return null;
        try {
            LocalDateTime ts = LocalDateTime.parse(line.substring(0, first), LINE_TS);
            long micros = ts.toEpochSecond(ZoneOffset.UTC) * 1_000_000L + ts.getNano() / 1000;
            return new StoredLine(micros, line.substring(first + 1, second), unescape(line.substring(second + 1)));
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    public static String formatTs(long micros) {
        return LINE_TS.format(toUtc(micros));
    }

    public static LocalDateTime toUtc(long micros) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1000L), ZoneOffset.UTC);
    }

    public static long toMicros(LocalDateTime utc) {
        return utc.toEpochSecond(ZoneOffset.UTC) * 1_000_000L + utc.getNano() / 1000;
    }

    static void escape(StringBuilder out, String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\t' -> out.append("\\t");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
    }

    static String unescape(String value) {
        if (value.indexOf('\\') < 0) return value;
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char n = value.charAt(++i);
                out.append(switch (n) { case 't' -> '\t'; case 'n' -> '\n'; case 'r' -> '\r'; default -> n; });
            } else out.append(c);
        }
        return out.toString();
    }

    // ---------------------------------------------------------------- 저장소 상태

    /** 저장소 파일시스템 사용률(%). 30초 캐시. 알 수 없으면 0. */
    public int usagePercent() {
        long now = System.currentTimeMillis();
        if (cachedUsage >= 0 && now - cachedUsageAt < USAGE_CACHE_MS) return cachedUsage;
        int value = 0;
        try {
            ensureDirectories(root);
            FileStore store = Files.getFileStore(root);
            long total = store.getTotalSpace();
            if (total > 0) value = (int) Math.min(100, Math.round((total - store.getUsableSpace()) * 100.0 / total));
        } catch (IOException | RuntimeException ignored) { }
        cachedUsage = value;
        cachedUsageAt = now;
        return value;
    }

    public record DiskUsage(long totalBytes, long usableBytes, int usedPercent) { }

    public DiskUsage diskUsage() {
        try {
            ensureDirectories(root);
            FileStore store = Files.getFileStore(root);
            long total = store.getTotalSpace(), usable = store.getUsableSpace();
            return new DiskUsage(total, usable, total <= 0 ? 0 : (int) Math.min(100, Math.round((total - usable) * 100.0 / total)));
        } catch (IOException | RuntimeException e) {
            return new DiskUsage(0, 0, 0);
        }
    }

    /** 테스트용: 사용률 캐시를 지정 값으로. */
    void overrideUsageForTest(int percent) { cachedUsage = percent; cachedUsageAt = Long.MAX_VALUE / 2; }

    /** 저장소 배타 잠금(보존 작업). 백업 helper 는 같은 파일에 fcntl.lockf(LOCK_SH) 를 잡는다. */
    public <T> T withStoreLock(IoSupplier<T> body) throws IOException {
        ensureDirectories(root);
        Path lockFile = root.resolve(".store.lock");
        try (FileChannel channel = FileChannel.open(lockFile, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            return body.get();
        }
    }

    @FunctionalInterface
    public interface IoSupplier<T> { T get() throws IOException; }

    public void ensureDirectories(Path dir) throws IOException {
        if (dir == null) return;
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
        if (Files.isSymbolicLink(dir)) throw new IOException("로그 저장소 경로에 심볼릭 링크가 있습니다: " + dir);
        if (!dir.equals(root) && dir.startsWith(root)) ensureDirectories(dir.getParent());
        Files.createDirectories(dir);
        restrictDirectory(dir);
    }

    private void pruneEmptyParents(Path dir) {
        Path stop = root.resolve("v1");
        Path quarantineRoot = root.resolve("quarantine");
        Path current = dir;
        while (current != null && current.startsWith(root) && !current.equals(root) && !current.equals(stop) && !current.equals(quarantineRoot)) {
            try (var entries = Files.list(current)) {
                if (entries.findAny().isPresent()) return;
            } catch (IOException e) { return; }
            try { Files.deleteIfExists(current); } catch (IOException e) { return; }
            current = current.getParent();
        }
    }

    static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] buffer = new byte[65536];
                for (int n; (n = in.read(buffer)) >= 0; ) if (n > 0) digest.update(buffer, 0, n);
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void restrictFile(Path file) {
        try { Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------")); }
        catch (UnsupportedOperationException | IOException ignored) { }
    }

    private static void restrictDirectory(Path dir) {
        try { Files.setPosixFilePermissions(dir, Set.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE)); }
        catch (UnsupportedOperationException | IOException ignored) { }
    }

    /** 앞에서부터 limit 바이트만 읽는다(커밋되지 않은 꼬리를 읽지 않기 위해). */
    static final class BoundedInputStream extends FilterInputStream {
        private long remaining;
        BoundedInputStream(InputStream in, long limit) { super(in); this.remaining = limit; }
        @Override public int read() throws IOException {
            if (remaining <= 0) return -1;
            int b = super.read();
            if (b >= 0) remaining--;
            return b;
        }
        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (remaining <= 0) return -1;
            int n = super.read(b, off, (int) Math.min(len, remaining));
            if (n > 0) remaining -= n;
            return n;
        }
        @Override public long skip(long n) throws IOException {
            long skipped = super.skip(Math.min(n, remaining));
            remaining -= skipped;
            return skipped;
        }
        @Override public int available() throws IOException { return (int) Math.min(super.available(), remaining); }
    }
}
