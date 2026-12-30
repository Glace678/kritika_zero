/* 【模块职责】维护 SQLite 在线快照以及完整性验证后的存档恢复。
 * 【上游入口与下游输出】Bootstrap 决定恢复，ConsoleData 可检查密封清单；快照以 256 KiB 哈希块保存。
 * 【线程模型与不变量】定时快照和恢复以实例锁串行；恢复候选先检查，原文件隔离后才安装。
 * 【安全修改指南（供人类与轻量 AI 阅读）】只在合成库测坏块和不可恢复原件保留，禁止在实际存档运行快照或恢复。
 */

package org.jfzr.data;

import static java.nio.file.StandardOpenOption.*;

import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteConnection;

/**
 * Optional single-instance offline save protection. The live DB is never copied by reading its bare
 * file while WAL is active. Use SQLite online backup, then content-addressed 256KiB chunks. A
 * sealed index is published last. Corrupt saves are quarantined, never overwritten in place.
 */
public final class SaveGuardianService implements AutoCloseable {
  private static final int CHUNK = 262144;
  private final Path db, dir;
  private final int retain;
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          task -> {
            Thread thread = new Thread(task, "p9-save-snapshot");
            thread.setPriority(Thread.MIN_PRIORITY);
            thread.setDaemon(true);
            return thread;
          });
  private final FileChannel channel;
  private final FileLock lock;

  public SaveGuardianService(Path path, int retain) throws Exception {
    if (retain < 2 || retain > 64) {
      throw new IllegalArgumentException("retain");
    }

    this.db = path.toAbsolutePath().normalize();
    this.retain = retain;
    dir = db.resolveSibling(db.getFileName() + ".guard");
    if (Files.isSymbolicLink(db) || Files.isSymbolicLink(dir)) {
      throw new IllegalArgumentException("Symlink");
    }

    Files.createDirectories(dir);
    channel = FileChannel.open(dir.resolve("single.lock"), CREATE, WRITE);
    try {
      lock = channel.tryLock();
      if (lock == null) {
        throw new IllegalStateException("Another save guardian is running");
      }

    } catch (Exception ex) {
      channel.close();
      throw ex;
    }
  }

  public void start() {
    int minutes = Math.clamp(Integer.getInteger("jfzr.p9.snapshotMinutes", 30), 5, 1440);
    scheduler.scheduleWithFixedDelay(
        () -> {
          try {
            snapshot();
          } catch (Exception ex) {
            LoggerFactory.getLogger(getClass()).warn("Save snapshot failed", ex);
          }
        },
        1,
        minutes,
        TimeUnit.MINUTES);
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

    try (Connection connection =
            DriverManager.getConnection("jdbc:sqlite:" + file.toUri() + "?mode=ro");
        Statement statement = connection.createStatement();
        ResultSet check = statement.executeQuery("PRAGMA integrity_check")) {
      return check.next() && "ok".equals(check.getString(1)) && !check.next();
    } catch (SQLException ex) {
      // SQLITE_CORRUPT and SQLITE_NOTADB only. Permission, BUSY, IOERR, etc. are NOT corruption.
      if ((ex.getErrorCode() & 255) == 11 || (ex.getErrorCode() & 255) == 26) {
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

  public synchronized Path snapshot() throws Exception {
    if (!lock.isValid() || !Files.isRegularFile(db, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalStateException("No local save");
    }

    Path temp = Files.createTempFile(dir, "online-", ".sqlite");
    try {
      try (Connection connection =
              DriverManager.getConnection("jdbc:sqlite:" + db.toUri() + "?mode=rw");
          Statement stmt = connection.createStatement()) {
        stmt.execute("PRAGMA busy_timeout=3000");
        boolean incremental;
        try (ResultSet mode = stmt.executeQuery("PRAGMA auto_vacuum")) {
          incremental = mode.next() && mode.getInt(1) == 2;
        }
        if (incremental) {
          stmt.execute("PRAGMA incremental_vacuum(64)");
        }
        int result =
            connection
                .unwrap(SQLiteConnection.class)
                .getDatabase()
                .backup("main", temp.toString(), null);
        if (result != 0) {
          throw new SQLException("backup " + result);
        }
      }
      if (!healthy(temp)) {
        throw new IllegalStateException("Snapshot did not pass integrity_check");
      }

      return seal(temp);
    } finally {
      removeTemp(temp);
    }
  }

  private static void removeTemp(Path tmp) throws Exception {
    for (String suffix : List.of("-shm", "-wal", "-journal", "")) {
      Files.deleteIfExists(Path.of(tmp + suffix));
    }
  }

  private Path seal(Path source) throws Exception {
    List<String> index = new ArrayList<>();
    try (var input = Files.newInputStream(source)) {
      for (; ; ) {
        byte[] bytes = input.readNBytes(CHUNK);
        if (bytes.length == 0) {
          break;
        }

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

        index.add(digest);
      }
    }
    byte[] body = String.join("\n", index).getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    var prior = indexes();
    long next =
        prior.isEmpty()
            ? 1
            : Long.parseLong(prior.getFirst().getFileName().toString().substring(0, 16)) + 1;
    Path manifest =
        dir.resolve(String.format(java.util.Locale.ROOT, "%016d-%s.idx", next, hash(body)));
    store(manifest, body);
    rotate(manifest, index);
    return manifest;
  }

  private List<Path> indexes() throws Exception {
    try (var paths = Files.list(dir)) {
      return paths
          .filter(
              inputPath ->
                  inputPath.getFileName().toString().matches("[0-9]{16}-[0-9a-f]{64}\\.idx"))
          .sorted(Comparator.reverseOrder())
          .toList();
    }
  }

  /** Verify exactly one sealed snapshot, with no installation, temporary file or live DB access. */
  public record Inspection(int blocks, long bytes, String sha256) {}

  public static Inspection inspect(Path database, String name) throws Exception {
    if (!name.matches("[0-9]{16}-[0-9a-f]{64}[.]idx")) {
      throw new IllegalArgumentException("snapshot_id");
    }

    Path root = database.resolveSibling(database.getFileName() + ".guard");
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("snapshot_root");
    }

    Path manifest = root.resolve(name);
    byte[] index = checkedRead(manifest, 16_777_216);
    if (!name.endsWith(hash(index) + ".idx")) {
      throw new IllegalArgumentException("snapshot_index");
    }

    String[] ids = new String(index, java.nio.charset.StandardCharsets.US_ASCII).split("\n", -1);
    long size = 0;
    var digest = MessageDigest.getInstance("SHA-256");
    var format = java.util.regex.Pattern.compile("[0-9a-f]{64}");
    for (int i = 0; i < ids.length; i++) {
      if (!format.matcher(ids[i]).matches()) {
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

    return new Inspection(ids.length, size, HexFormat.of().formatHex(digest.digest()));
  }

  private static byte[] checkedRead(Path file, int maximum) throws java.io.IOException {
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

  private List<String> verifyIndex(Path manifest) throws Exception {
    byte[] index = checkedRead(manifest, 16_777_216);
    if (!manifest.getFileName().toString().endsWith(hash(index) + ".idx")) {
      throw new java.io.IOException("Snapshot index mismatch");
    }
    String body = new String(index, java.nio.charset.StandardCharsets.US_ASCII);
    List<String> ids = List.of(body.split("\n", -1));
    if (ids.stream().anyMatch(id -> !id.matches("[0-9a-f]{64}"))) {
      throw new java.io.IOException("Bad snapshot index");
    }
    return ids;
  }

private void rotate(Path newest, List<String> sealed) throws Exception {
    var all = indexes();
    if (all.size() <= retain) {
      return;
    }

    Set<String> keep = retainedBlocks(all.subList(0, retain), newest, sealed);
    if (keep == null) {
      return;
    }

    for (Path localPath : all.subList(retain, all.size())) {
      Files.delete(localPath);
    }

    try (var paths = Files.list(dir)) {
      for (Path path2 : paths.toList()) {
        String name = path2.getFileName().toString();
        if (name.matches("[0-9a-f]{64}\\.blk") && !keep.contains(name.substring(0, 64))) {
          Files.delete(path2);
        }
      }
    }
  }

  private Set<String> retainedBlocks(List<Path> snapshots, Path newest, List<String> sealed) throws Exception {
    Set<String> keep = new HashSet<>(sealed);
    try {
      for (Path manifest : snapshots) {
        if (manifest.equals(newest)) {
          continue;
        }
        // A well-formed index is not proof that its blocks can restore a save.
        inspect(db, manifest.getFileName().toString());
        keep.addAll(verifyIndex(manifest));
      }
    } catch (java.io.IOException | IllegalArgumentException incomplete) {
      LoggerFactory.getLogger(getClass())
          .warn("Keeping older save snapshots until the retained set is complete", incomplete);
      return null;
    }
    return keep;
  }

  private boolean rebuild(Path manifest, Path candidate) throws Exception {
    var ids = verifyIndex(manifest);
    try (var out = Files.newOutputStream(candidate)) {
      for (int position = 0; position < ids.size(); position++) {
        String id = ids.get(position);
        byte[] bytes = checkedRead(dir.resolve(id + ".blk"), CHUNK);
        if ((position + 1 < ids.size() && bytes.length != CHUNK) || !id.equals(hash(bytes))) {
          return false;
        }
        out.write(bytes);
      }
    }
    try (var fileChannel = FileChannel.open(candidate, WRITE)) {
      fileChannel.force(true);
    }
    return healthy(candidate);
  }

  /** Only call during single-player boot, before any gameplay DB handle is opened. */
  public synchronized boolean recoverIfNeeded() throws Exception {
    if (!lock.isValid() || Files.isSymbolicLink(db)) {
      throw new IllegalStateException("Save lock");
    }

    if (Files.exists(db) && healthy(db)) {
      return false;
    }

    var snapshots = indexes();
    if (snapshots.isEmpty() && Files.notExists(db)) {
      return false;
    }

    for (Path manifest : snapshots) {
      if (recoverSnapshot(manifest)) {
        return true;
      }
    }
    throw new IllegalStateException("No verified snapshot; original preserved");
  }

  private boolean recoverSnapshot(Path manifest) throws Exception {
    Path candidate = Files.createTempFile(dir, "recovered-", ".sqlite");
    try {
      if (!validRecoveryCandidate(manifest, candidate)) {
        return false;
      }
      install(candidate);
      return true;
    } finally {
      removeTemp(candidate);
    }
  }

  private boolean validRecoveryCandidate(Path manifest, Path candidate) throws Exception {
    try {
      return rebuild(manifest, candidate);
    } catch (java.io.IOException | IllegalArgumentException invalid) {
      LoggerFactory.getLogger(getClass())
          .warn("Ignoring incomplete local snapshot: {}", manifest.getFileName(), invalid);
      return false;
    }
  }

  private void install(Path candidate) throws Exception {
    Path quarantine = Files.createTempDirectory(dir, "damaged-");
    List<Path> moved = new ArrayList<>();
    try {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Path old = Path.of(db + suffix);
        if (Files.isSymbolicLink(old)) {
          throw new IllegalStateException("Symlink");
        }

        if (!Files.exists(old)) {
          continue;
        }

        Files.move(old, quarantine.resolve(old.getFileName()), StandardCopyOption.ATOMIC_MOVE);
        moved.add(old);
      }
      Files.move(candidate, db, StandardCopyOption.ATOMIC_MOVE);
    } catch (Exception ex) {
      for (Path currentPath : moved.reversed()) {
        Files.move(quarantine.resolve(currentPath.getFileName()), currentPath);
      }

      throw ex;
    }
  }

  @Override
  public synchronized void close() throws java.io.IOException {
    scheduler.shutdownNow();
    lock.release();
    channel.close();
  }
}
