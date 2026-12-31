// 【职责】机主本机 /save 操作台。复用唯一 Python 事务实现，不再复制一套玩家存档格式。
// 【上下游】启动时指定可信 Python、配对仓运维入口、游戏 SQLite 与独立私库；之后只收固定词法。
// 【不变量】命令不经过 shell，不接受聊天侧身份或路径，默认还原只预览；写入须提供独立当前 SHA。
// 【修改指南】不绑定远程管理端口，不在游戏聊天公开存档或余额，更不能把房码当管理权限。
package org.jfzr.feature.room;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

public final class IncrementalSaveVaultService {
  public static final int MAX_SLOTS = 30;
  public static final int MAX_PAYLOAD_BYTES = 1024 * 1024;

  public static final class OptimisticLockException extends IllegalStateException {
    public OptimisticLockException(String message) {
      super(message);
    }
  }

  public static final class VaultSnapshot {
    private final long snapshotId;
    private final long version;
    private final String payloadSha256;
    private final byte[] deltaPayload;

    private VaultSnapshot(long snapshotId, long version, String payloadSha256, byte[] deltaPayload) {
      this.snapshotId = snapshotId;
      this.version = version;
      this.payloadSha256 = payloadSha256;
      this.deltaPayload = deltaPayload.clone();
    }

    public long snapshotId() {
      return snapshotId;
    }

    public long version() {
      return version;
    }

    public String payloadSha256() {
      return payloadSha256;
    }

    public byte[] deltaPayload() {
      return deltaPayload.clone();
    }

    public int payloadBytes() {
      return deltaPayload.length;
    }
  }

  private final List<String> prefix;
  private final String source;
  private final ReentrantLock stateLock = new ReentrantLock(true);
  private final ArrayDeque<VaultSnapshot> slots = new ArrayDeque<>(MAX_SLOTS);
  private long version = 0L;
  private long nextSnapshotId = 1L;
  private String currentSha256 = "";

  public IncrementalSaveVaultService(Path python, Path ctl, Path game, Path vault, int character)
      throws IOException {
    if (python == null || ctl == null || game == null || vault == null) {
      throw new IllegalArgumentException("explicit local owner paths required");
    }
    Path exe = python.toRealPath();
    Path script = ctl.toRealPath();
    Path db = game.toRealPath();
    if (character <= 0
        || !Files.isRegularFile(script)
        || !script.getFileName().toString().equals("kritika_ctl.py")
        || !Files.isExecutable(exe)
        || !Files.isRegularFile(db)) {
      throw new IllegalArgumentException("explicit local owner paths required");
    }
    Path destination = resolveVaultDestination(vault, db);
    source = db.toString();
    prefix =
        List.of(
            exe.toString(),
            script.toString(),
            "save-vault",
            "--vault",
            destination.toString(),
            "--character",
            Integer.toString(character));
  }

  private static Path resolveVaultDestination(Path vault, Path db) throws IOException {
    Path normalized = vault.toAbsolutePath().normalize();
    if (normalized.getFileName() == null
        || Files.isSymbolicLink(normalized)
        || Files.isDirectory(normalized, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("vault path must not be a symbolic link or directory");
    }
    if (Files.exists(normalized, LinkOption.NOFOLLOW_LINKS)) {
      if (!Files.isRegularFile(normalized, LinkOption.NOFOLLOW_LINKS)) {
        throw new IllegalArgumentException("existing vault path must be a regular file");
      }
      Path realVault = normalized.toRealPath();
      if (Files.isSameFile(db, realVault) || db.equals(realVault)) {
        throw new IllegalArgumentException("vault path must not reference game database");
      }
      return realVault;
    }
    Path parent = normalized.getParent();
    if (parent == null || !Files.isDirectory(parent)) {
      throw new IllegalArgumentException("vault parent directory must exist");
    }
    Path realParent = parent.toRealPath();
    if (!Files.isDirectory(realParent, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("vault parent must be a real directory");
    }
    Path canonical = realParent.resolve(normalized.getFileName()).normalize();
    if (db.equals(canonical)
        || (Files.exists(canonical, LinkOption.NOFOLLOW_LINKS)
            && Files.isSameFile(db, canonical))) {
      throw new IllegalArgumentException("vault path must not reference game database");
    }
    return canonical;
  }

  public List<String> command(String line) {
    if (line == null
        || line.length() > 110
        || line.chars().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException("invalid /save");
    }
    String[] parts = line.strip().split("\\s+");
    if (parts.length < 2 || !parts[0].equals("/save")) {
      throw new IllegalArgumentException("expected /save");
    }
    List<String> out = new ArrayList<>(prefix);
    switch (parts[1]) {
      case "snapshot" -> {
        exact(parts, 2);
        out.addAll(List.of("snapshot", "--game-db", source));
      }
      case "list" -> {
        exact(parts, 2);
        out.add("list");
      }
      case "verify" -> {
        exact(parts, 3);
        out.addAll(List.of("verify", "--snapshot", number(parts[2])));
      }
      case "preview" -> {
        exact(parts, 3);
        out.addAll(List.of("restore", "--snapshot", number(parts[2]), "--game-db", source));
      }
      case "restore" -> {
        exact(parts, 4);
        String normalizedSha = normalizeSha256(parts[3], "current SHA-256 is required");
        out.addAll(
            List.of(
                "restore",
                "--snapshot",
                number(parts[2]),
                "--game-db",
                source,
                "--expected-current-sha256",
                normalizedSha,
                "--apply"));
      }
      default -> throw new IllegalArgumentException("unknown /save operation");
    }
    return List.copyOf(out);
  }

  public VaultSnapshot commitSnapshot(
      long expectedVersion, String payloadSha256, byte[] deltaPayload) {
    return commitSnapshot(expectedVersion, payloadSha256, deltaPayload, snapshot -> {});
  }

  public VaultSnapshot commitSnapshot(
      long expectedVersion,
      String payloadSha256,
      byte[] deltaPayload,
      Consumer<VaultSnapshot> persistenceHook) {
    String normalizedSha = normalizeSha256(payloadSha256, "payload SHA-256 is required");
    if (deltaPayload == null || deltaPayload.length > MAX_PAYLOAD_BYTES) {
      throw new IllegalArgumentException("delta payload size out of bounds");
    }
    if (persistenceHook == null) {
      throw new IllegalArgumentException("persistence hook is required");
    }
    byte[] payloadCopy = deltaPayload.clone();
    stateLock.lock();
    try {
      if (expectedVersion != version) {
        throw new OptimisticLockException(
            "version conflict: expected=" + expectedVersion + ", actual=" + version);
      }
      long candidateVersion = version + 1L;
      long candidateId = nextSnapshotId;
      VaultSnapshot candidate =
          new VaultSnapshot(candidateId, candidateVersion, normalizedSha, payloadCopy);
      persistenceHook.accept(candidate);
      if (slots.size() >= MAX_SLOTS) {
        slots.removeFirst();
      }
      slots.addLast(candidate);
      version = candidateVersion;
      nextSnapshotId = candidateId + 1L;
      currentSha256 = normalizedSha;
      return candidate;
    } finally {
      stateLock.unlock();
    }
  }

  public VaultSnapshot restoreSnapshot(
      long expectedVersion, long snapshotId, String expectedCurrentSha256) {
    return restoreSnapshot(expectedVersion, snapshotId, expectedCurrentSha256, snapshot -> {});
  }

  public VaultSnapshot restoreSnapshot(
      long expectedVersion,
      long snapshotId,
      String expectedCurrentSha256,
      Consumer<VaultSnapshot> persistenceHook) {
    if (snapshotId <= 0) {
      throw new IllegalArgumentException("positive snapshot number required");
    }
    String normalizedExpected =
        normalizeSha256(expectedCurrentSha256, "expected current SHA-256 is required");
    if (persistenceHook == null) {
      throw new IllegalArgumentException("persistence hook is required");
    }
    stateLock.lock();
    try {
      if (expectedVersion != version) {
        throw new OptimisticLockException(
            "version conflict: expected=" + expectedVersion + ", actual=" + version);
      }
      if (currentSha256.isEmpty() || !currentSha256.equals(normalizedExpected)) {
        throw new OptimisticLockException("current SHA-256 mismatch");
      }
      VaultSnapshot target = findSlot(snapshotId);
      long candidateVersion = version + 1L;
      VaultSnapshot restored =
          new VaultSnapshot(
              target.snapshotId(), candidateVersion, target.payloadSha256(), target.deltaPayload());
      persistenceHook.accept(restored);
      version = candidateVersion;
      currentSha256 = target.payloadSha256();
      return restored;
    } finally {
      stateLock.unlock();
    }
  }

  public long currentVersion() {
    stateLock.lock();
    try {
      return version;
    } finally {
      stateLock.unlock();
    }
  }

  public String currentSha256() {
    stateLock.lock();
    try {
      return currentSha256;
    } finally {
      stateLock.unlock();
    }
  }

  public int slotCount() {
    stateLock.lock();
    try {
      return slots.size();
    } finally {
      stateLock.unlock();
    }
  }

  public List<VaultSnapshot> snapshots() {
    stateLock.lock();
    try {
      return List.copyOf(slots);
    } finally {
      stateLock.unlock();
    }
  }

  private VaultSnapshot findSlot(long snapshotId) {
    for (VaultSnapshot snapshot : slots) {
      if (snapshot.snapshotId() == snapshotId) {
        return snapshot;
      }
    }
    throw new IllegalArgumentException("snapshot not found: " + snapshotId);
  }

  private static String normalizeSha256(String value, String message) {
    if (value == null) {
      throw new IllegalArgumentException(message);
    }
    String normalized = value.toLowerCase(Locale.ROOT);
    if (!normalized.matches("[a-f0-9]{64}")) {
      throw new IllegalArgumentException(message);
    }
    return normalized;
  }

  private static void exact(String[] p, int n) {
    if (p.length != n) {
      throw new IllegalArgumentException("unexpected number of arguments");
    }
  }

  private static String number(String s) {
    if (!s.matches("[1-9][0-9]{0,17}")) {
      throw new IllegalArgumentException("positive snapshot number required");
    }
    return s;
  }

  public static void main(String[] args) throws Exception {
    if (args.length != 5) {
      throw new IllegalArgumentException("PYTHON CTL GAME_DB PRIVATE_VAULT CHARACTER");
    }
    var service =
        new IncrementalSaveVaultService(
            Path.of(args[0]),
            Path.of(args[1]),
            Path.of(args[2]),
            Path.of(args[3]),
            Integer.parseInt(args[4]));
    try (var in =
        new BufferedReader(
            new InputStreamReader(System.in, java.nio.charset.StandardCharsets.UTF_8))) {
      for (String s; (s = in.readLine()) != null; ) {
        var cmd = service.command(s);
        var p =
            new ProcessBuilder(cmd)
                .redirectOutput(ProcessBuilder.Redirect.INHERIT)
                .redirectError(ProcessBuilder.Redirect.INHERIT)
                .start();
        if (p.waitFor() != 0) {
          throw new IOException("private save operator action was not completed");
        }
      }
    }
  }
}
