// 【模块职责】管理面手动快照串行调度、独立隔离目录快照与只读校验。
// 【上游入口与下游输出】GmDataOperations 触发手动备份，ConsoleData 扫描与校验隔离快照。
// 【线程模型与不变量】同库手动备份按规范路径互斥串行，仅在守护持锁冲突时切换 .guard-manual 通道。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在隔离库验证守护共存、并发备份、越界保留份数与块校验。
package org.jfzr.admin;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import org.jfzr.data.SaveGuardianService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteConnection;

final class GmManualBackupStore {
  private static final Logger log = LoggerFactory.getLogger(GmManualBackupStore.class);
  private static final int CHUNK = 262144;
  private static final int READ_BUFFER_SIZE = 8192;
  private static final int MAX_INDEX_BYTES = 16_777_216;
  private static final int MAX_LIST_ROWS = 256;
  private static final long OVERSIZE_WARN_INTERVAL_NS = 60_000_000_000L;
  private static final AtomicLong LAST_OVERSIZE_WARN_NS = new AtomicLong();
  private static final String GUARDIAN_LOCK_ERROR = "Another save guardian is running";
  private static final Pattern MANIFEST_PATTERN = Pattern.compile("[0-9]{16}-[0-9a-f]{64}\\.idx");
  private static final Pattern HASH_PATTERN = Pattern.compile("[0-9a-f]{64}");
  private static final Pattern BLOCK_PATTERN = Pattern.compile("[0-9a-f]{64}\\.blk");
  private static final ConcurrentHashMap<Path, ReentrantLock> LOCKS = new ConcurrentHashMap<>();

  record BackupResult(String manifest, String channel) {}

  private record ScannedBackup(long modifiedMillis, String manifest, Map<String, Object> row) {}

  private GmManualBackupStore() {}

  static int clampedKeep() {
    return Math.clamp(Integer.getInteger("jfzr.p9.keep", 5), 2, 64);
  }

  static Path guardianDir(Path database) {
    Path normalized = database.toAbsolutePath().normalize();
    return normalized.resolveSibling(normalized.getFileName() + ".guard");
  }

  static Path manualDir(Path database) {
    Path normalized = database.toAbsolutePath().normalize();
    return normalized.resolveSibling(normalized.getFileName() + ".guard-manual");
  }

  static BackupResult runBackup(Path dbFile) throws Exception {
    Path normalized = dbFile.toAbsolutePath().normalize();
    ReentrantLock lock = LOCKS.computeIfAbsent(normalized, ignored -> new ReentrantLock());
    lock.lock();
    try {
      int keep = clampedKeep();
      SaveGuardianService guard = tryOpenGuardian(normalized, keep);
      if (guard != null) {
        try (guard) {
          return new BackupResult(guard.snapshot().getFileName().toString(), "guardian");
        }
      }
      return new BackupResult(snapshot(normalized, keep).getFileName().toString(), "manual");
    } finally {
      lock.unlock();
    }
  }

  private static SaveGuardianService tryOpenGuardian(Path dbFile, int keep) throws Exception {
    try {
      return new SaveGuardianService(dbFile, keep);
    } catch (OverlappingFileLockException conflict) {
      return null;
    } catch (IllegalStateException ex) {
      if (GUARDIAN_LOCK_ERROR.equals(ex.getMessage())) {
        return null;
      }
      throw ex;
    }
  }

  static Path snapshot(Path dbFile, int retain) throws Exception {
    if (retain < 2 || retain > 64) {
      throw new IllegalArgumentException("retain");
    }
    Path db = dbFile.toAbsolutePath().normalize();
    Path dir = manualDir(db);
    if (Files.isSymbolicLink(db) || Files.isSymbolicLink(dir)) {
      throw new IllegalArgumentException("Symlink");
    }
    if (!Files.isRegularFile(db, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalStateException("No local save");
    }
    Files.createDirectories(dir);
    Path lockFile = dir.resolve("manual.lock");
    if (Files.isSymbolicLink(lockFile)) {
      throw new IllegalArgumentException("Symlink");
    }
    try (FileChannel channel = FileChannel.open(lockFile, CREATE, WRITE);
        FileLock lock = acquireLock(channel)) {
      if (!lock.isValid()) {
        throw new IllegalStateException("No local save");
      }
      return captureAndSeal(db, dir, retain);
    }
  }

  private static FileLock acquireLock(FileChannel channel) throws IOException {
    FileLock lock = channel.tryLock();
    if (lock == null) {
      throw new IllegalStateException("Another manual backup is running");
    }
    return lock;
  }

  private static Path captureAndSeal(Path db, Path dir, int retain) throws Exception {
    Path temp = Files.createTempFile(dir, "online-", ".sqlite");
    try {
      runOnlineBackup(db, temp);
      if (!healthy(temp)) {
        throw new IllegalStateException("Snapshot did not pass integrity_check");
      }
      return seal(dir, temp, retain);
    } finally {
      removeTemp(temp);
    }
  }

  private static void runOnlineBackup(Path db, Path temp) throws SQLException {
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + db.toUri() + "?mode=rw");
        Statement stmt = connection.createStatement()) {
      stmt.execute("PRAGMA busy_timeout=3000");
      try (ResultSet mode = stmt.executeQuery("PRAGMA auto_vacuum")) {
        if (mode.next() && mode.getInt(1) == 2) {
          mode.close();
          stmt.execute("PRAGMA incremental_vacuum(64)");
        }
      }
      int result =
          connection.unwrap(SQLiteConnection.class).getDatabase().backup("main", temp.toString(), null);
      if (result != 0) {
        throw new SQLException("backup " + result);
      }
    }
  }

  static SaveGuardianService.Inspection inspect(Path database, String name) throws Exception {
    if (!MANIFEST_PATTERN.matcher(name).matches()) {
      throw new IllegalArgumentException("snapshot_id");
    }
    Path root = manualDir(database);
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("snapshot_root");
    }
    Path manifest = root.resolve(name);
    byte[] index = checkedRead(manifest, MAX_INDEX_BYTES);
    if (!name.endsWith(hash(index) + ".idx")) {
      throw new IllegalArgumentException("snapshot_index");
    }
    return verifyPayload(root, manifest, index);
  }

  private static SaveGuardianService.Inspection verifyPayload(
      Path root, Path manifest, byte[] index) throws Exception {
    String[] ids = new String(index, StandardCharsets.US_ASCII).split("\n", -1);
    long size = 0;
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < ids.length; i++) {
      if (!HASH_PATTERN.matcher(ids[i]).matches()) {
        throw new IllegalArgumentException("snapshot_entry");
      }
      byte[] block = checkedRead(root.resolve(ids[i] + ".blk"), CHUNK);
      if ((i + 1 < ids.length && block.length != CHUNK) || !ids[i].equals(hash(block))) {
        throw new IllegalArgumentException("snapshot_block");
      }
      digest.update(block);
      size += block.length;
    }
    if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("rotated");
    }
    return new SaveGuardianService.Inspection(ids.length, size, HexFormat.of().formatHex(digest.digest()));
  }

  static List<Map<String, Object>> scanAllBackups(Path database) throws Exception {
    List<ScannedBackup> combined = new ArrayList<>();
    scanChannel(guardianDir(database), "guardian", combined);
    scanChannel(manualDir(database), "manual", combined);
    combined.sort(
        Comparator.comparingLong(ScannedBackup::modifiedMillis)
            .reversed()
            .thenComparing(ScannedBackup::manifest, Comparator.reverseOrder()));
    int limit = Math.min(combined.size(), MAX_LIST_ROWS);
    List<Map<String, Object>> out = new ArrayList<>(limit);
    for (int i = 0; i < limit; i++) {
      out.add(combined.get(i).row());
    }
    return out;
  }

  private static void scanChannel(Path dir, String channel, List<ScannedBackup> out)
      throws Exception {
    if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
      return;
    }
    List<Path> candidates;
    try (var files = Files.list(dir)) {
      candidates =
          files
              .filter(path -> path.getFileName().toString().endsWith(".idx"))
              .sorted(Comparator.reverseOrder())
              .limit(MAX_LIST_ROWS)
              .toList();
    } catch (NoSuchFileException ignored) {
      return;
    }
    for (Path path : candidates) {
      ScannedBackup entry = readManifestEntry(path, channel);
      if (entry != null) {
        out.add(entry);
      }
    }
  }

  private static ScannedBackup readManifestEntry(Path path, String channel) throws Exception {
    String name = path.getFileName().toString();
    if (!MANIFEST_PATTERN.matcher(name).matches()) {
      return null;
    }
    try {
      BasicFileAttributes attrs =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attrs.isRegularFile() || attrs.size() == 0L) {
        return null;
      }
      if (attrs.size() > MAX_INDEX_BYTES) {
        warnOversizedManifest(channel, name);
        return null;
      }
      byte[] content = readBoundedNoFollow(path, MAX_INDEX_BYTES);
      if (content == null) {
        warnOversizedManifest(channel, name);
        return null;
      }
      if (content.length == 0) {
        return null;
      }
      String digest = hash(content);
      long modified = attrs.lastModifiedTime().toMillis();
      Map<String, Object> row =
          Map.of(
              "manifest", name,
              "indexVerified", name.endsWith(digest + ".idx"),
              "size", (long) content.length,
              "channel", channel);
      return new ScannedBackup(modified, name, row);
    } catch (NoSuchFileException ignored) {
      return null;
    } catch (FileSystemException ex) {
      if (Files.isSymbolicLink(path)) {
        return null;
      }
      throw ex;
    }
  }

  private static byte[] readBoundedNoFollow(Path path, int maxBytes) throws IOException {
    try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS);
        ByteArrayOutputStream out = new ByteArrayOutputStream()) {
      byte[] buf = new byte[READ_BUFFER_SIZE];
      int total = 0;
      int read;
      while ((read = in.read(buf)) != -1) {
        total += read;
        if (total > maxBytes) {
          return null;
        }
        out.write(buf, 0, read);
      }
      return out.toByteArray();
    }
  }

  private static void warnOversizedManifest(String channel, String name) {
    long now = System.nanoTime();
    long prev = LAST_OVERSIZE_WARN_NS.get();
    if ((prev == 0L || now - prev >= OVERSIZE_WARN_INTERVAL_NS)
        && LAST_OVERSIZE_WARN_NS.compareAndSet(prev, now)) {
      log.warn(
          "Skipping oversized backup manifest channel={} name={} maxBytes={}",
          channel,
          name,
          MAX_INDEX_BYTES);
    }
  }

  private static String hash(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static boolean healthy(Path file) throws Exception {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new NoSuchFileException(file.toString());
    }
    if (Files.size(file) < 512) {
      return false;
    }
    try (Connection connection = DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro");
        Statement statement = connection.createStatement();
        ResultSet check = statement.executeQuery("PRAGMA integrity_check")) {
      return check.next() && "ok".equals(check.getString(1)) && !check.next();
    } catch (SQLException ex) {
      int code = ex.getErrorCode() & 255;
      if (code == 11 || code == 26) {
        return false;
      }
      throw ex;
    }
  }

  private static void store(Path dest, byte[] bytes) throws Exception {
    Path tmp = Files.createTempFile(dest.getParent(), "building-", ".tmp");
    try {
      Files.write(tmp, bytes);
      try (var file = FileChannel.open(tmp, WRITE)) {
        file.force(true);
      }
      Files.move(tmp, dest, StandardCopyOption.ATOMIC_MOVE);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  private static void removeTemp(Path tmp) throws IOException {
    for (String suffix : List.of("-shm", "-wal", "-journal", "")) {
      Files.deleteIfExists(Path.of(tmp + suffix));
    }
  }

  private static Path seal(Path dir, Path source, int retain) throws Exception {
    List<String> index = new ArrayList<>();
    try (var input = Files.newInputStream(source)) {
      for (; ; ) {
        byte[] bytes = input.readNBytes(CHUNK);
        if (bytes.length == 0) {
          break;
        }
        index.add(storeChunk(dir, bytes));
      }
    }
    byte[] body = String.join("\n", index).getBytes(StandardCharsets.US_ASCII);
    var prior = indexes(dir);
    long next =
        prior.isEmpty()
            ? 1
            : Long.parseLong(prior.getFirst().getFileName().toString().substring(0, 16)) + 1;
    Path manifest = dir.resolve(String.format(Locale.ROOT, "%016d-%s.idx", next, hash(body)));
    store(manifest, body);
    rotate(dir, retain);
    return manifest;
  }

  private static String storeChunk(Path dir, byte[] bytes) throws Exception {
    String digest = hash(bytes);
    Path block = dir.resolve(digest + ".blk");
    if (Files.isSymbolicLink(block)) {
      throw new IllegalStateException("Symlink");
    }
    if (!Files.exists(block)
        || Files.size(block) != bytes.length
        || !hash(Files.readAllBytes(block)).equals(digest)) {
      store(block, bytes);
    }
    return digest;
  }

  private static List<Path> indexes(Path dir) throws IOException {
    try (var paths = Files.list(dir)) {
      return paths
          .filter(path -> MANIFEST_PATTERN.matcher(path.getFileName().toString()).matches())
          .sorted(Comparator.reverseOrder())
          .toList();
    }
  }

  private static byte[] checkedRead(Path file, int maximum) throws IOException {
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("missing_chunk");
    }
    try (var in = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = in.readNBytes(maximum + 1);
      if (bytes.length == 0 || bytes.length > maximum) {
        throw new IllegalArgumentException("snapshot_size");
      }
      return bytes;
    }
  }

  private static List<String> verifyIndex(Path manifest) throws Exception {
    if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Snapshot index mismatch");
    }
    byte[] bytes = readBoundedNoFollow(manifest, MAX_INDEX_BYTES);
    if (bytes == null
        || bytes.length == 0
        || !manifest.getFileName().toString().endsWith(hash(bytes) + ".idx")) {
      throw new IOException("Snapshot index mismatch");
    }
    List<String> ids = List.of(new String(bytes, StandardCharsets.US_ASCII).split("\n", -1));
    if (ids.isEmpty() || ids.stream().anyMatch(id -> !HASH_PATTERN.matcher(id).matches())) {
      throw new IOException("Bad snapshot index");
    }
    return ids;
  }

  private static void rotate(Path dir, int retain) throws Exception {
    var all = indexes(dir);
    if (all.size() <= retain) {
      return;
    }
    Set<String> keep = new HashSet<>();
    for (Path currentPath : all.subList(0, retain)) {
      keep.addAll(verifyIndex(currentPath));
    }
    for (Path stale : all.subList(retain, all.size())) {
      Files.delete(stale);
    }
    try (var paths = Files.list(dir)) {
      for (Path entry : paths.toList()) {
        String name = entry.getFileName().toString();
        if (BLOCK_PATTERN.matcher(name).matches() && !keep.contains(name.substring(0, 64))) {
          Files.delete(entry);
        }
      }
    }
  }
}
