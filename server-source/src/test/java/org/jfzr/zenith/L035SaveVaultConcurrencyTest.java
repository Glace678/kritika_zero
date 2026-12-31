// 【职责】验证 IncrementalSaveVaultService 符号链接/目录路径防线、控制字符拦截、16 线程乐观锁并发与槽位硬上限回滚。
// 【上下游】使用临时文件系统夹具实例化 IncrementalSaveVaultService，覆盖构造、CLI 命令解析与并发快照/恢复事务。
// 【线程模型与不变量】并发测试以 CountDownLatch 齐发 16 线程，断言仅一笔成功、版本严格单调递增、失败完整回滚。
// 【验证入口】执行 python3 server-source/build.py 后编译并运行 org.jfzr.zenith.L035SaveVaultConcurrencyTest。
package org.jfzr.zenith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.feature.room.IncrementalSaveVaultService;
import org.jfzr.feature.room.IncrementalSaveVaultService.OptimisticLockException;
import org.jfzr.feature.room.IncrementalSaveVaultService.VaultSnapshot;

public final class L035SaveVaultConcurrencyTest {
  private static final String SHA_LOWER =
      "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
  private static final String SHA_UPPER = SHA_LOWER.toUpperCase(Locale.ROOT);

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void requireThrows(
      Class<? extends Throwable> expected, ThrowingRunnable action, String message) {
    try {
      action.run();
    } catch (Throwable t) {
      if (expected.isInstance(t)) {
        return;
      }
      throw new AssertionError(message + " (unexpected " + t.getClass().getName() + ")", t);
    }
    throw new AssertionError(message + " (did not throw " + expected.getSimpleName() + ")");
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static String shaForIndex(int index) {
    String hex = String.format(Locale.ROOT, "%064x", index + 1);
    return hex.substring(hex.length() - 64);
  }

  private static Path[] createFixture(Path dir) throws IOException {
    Path python = dir.resolve("fake_python");
    Files.writeString(python, "#!/bin/sh\nexit 0\n", StandardCharsets.UTF_8);
    require(python.toFile().setExecutable(true), "fake_python must be executable");
    Path ctl = dir.resolve("kritika_ctl.py");
    Files.writeString(ctl, "# fixture\n", StandardCharsets.UTF_8);
    Path gameDb = dir.resolve("game.sqlite");
    Files.writeString(gameDb, "game-db-content", StandardCharsets.UTF_8);
    return new Path[] {python, ctl, gameDb};
  }

  private static void testPathHardening(Path dir, Path python, Path ctl, Path gameDb)
      throws IOException {
    Path symlinkToGame = dir.resolve("vault_link.sqlite");
    Files.createSymbolicLink(symlinkToGame, gameDb);
    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, symlinkToGame, 1),
        "symlink pointing to game.sqlite must be rejected");

    Path danglingSymlink = dir.resolve("dangling_vault.sqlite");
    Files.createSymbolicLink(danglingSymlink, dir.resolve("does_not_exist.sqlite"));
    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, danglingSymlink, 1),
        "dangling symlink as vault must be rejected");

    Path hardLinkToGame = dir.resolve("hardlink_game.sqlite");
    Files.createLink(hardLinkToGame, gameDb);
    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, hardLinkToGame, 1),
        "hard link to game.sqlite must be rejected");

    Path vaultDir = dir.resolve("vault_dir");
    Files.createDirectory(vaultDir);
    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, vaultDir, 1),
        "directory path as vault must be rejected");

    Path parentLink = dir.resolve("parent_link");
    Files.createSymbolicLink(parentLink, dir);
    Path aliasedGame = parentLink.resolve("game.sqlite");
    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, aliasedGame, 1),
        "vault path aliasing game.sqlite via symlinked parent must be rejected");

    Path missingParentVault = dir.resolve("nonexistent_dir").resolve("vault.sqlite");
    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, missingParentVault, 1),
        "vault with non-existent parent directory must be rejected");

    requireThrows(
        IllegalArgumentException.class,
        () -> new IncrementalSaveVaultService(python, ctl, gameDb, null, 1),
        "null vault path must be rejected");

    Path validNewVault = dir.resolve("private_vault_new.sqlite");
    IncrementalSaveVaultService created =
        new IncrementalSaveVaultService(python, ctl, gameDb, validNewVault, 7);
    require(created.currentVersion() == 0L, "initial version must be 0");

    Path existingVault = dir.resolve("private_vault_existing.sqlite");
    Files.writeString(existingVault, "existing-vault", StandardCharsets.UTF_8);
    IncrementalSaveVaultService existing =
        new IncrementalSaveVaultService(python, ctl, gameDb, existingVault, 7);
    require(existing.slotCount() == 0, "existing vault starts with 0 in-memory slots");
  }

  private static void testCommandSanitizationAndCliCompatibility(IncrementalSaveVaultService svc) {
    requireThrows(
        IllegalArgumentException.class,
        () -> svc.command("/save\r\nsnapshot"),
        "CRLF control characters in command must be rejected");
    requireThrows(
        IllegalArgumentException.class,
        () -> svc.command("/save snapshot\n"),
        "LF control character in command must be rejected");
    requireThrows(
        IllegalArgumentException.class,
        () -> svc.command("/save list\0"),
        "NUL control character in command must be rejected");
    requireThrows(
        IllegalArgumentException.class,
        () -> svc.command("/save\tsnapshot"),
        "TAB control character in command must be rejected");

    List<String> lowerRestore = svc.command("/save restore 12 " + SHA_LOWER);
    List<String> upperRestore = svc.command("/save restore 12 " + SHA_UPPER);
    require(
        lowerRestore.equals(upperRestore),
        "uppercase and lowercase 64-hex SHA-256 must normalize identically");
    require(
        upperRestore.contains(SHA_LOWER) && upperRestore.contains("--apply"),
        "restore CLI args must contain normalized lowercase SHA-256 and --apply");

    List<String> snapCmd = svc.command("/save snapshot");
    require(snapCmd.contains("snapshot") && snapCmd.contains("--game-db"), "snapshot CLI intact");
    List<String> listCmd = svc.command("/save list");
    require(listCmd.get(listCmd.size() - 1).equals("list"), "list CLI intact");
    List<String> verifyCmd = svc.command("/save verify 3");
    require(verifyCmd.contains("verify") && verifyCmd.contains("3"), "verify CLI intact");
    List<String> previewCmd = svc.command("/save preview 3");
    require(
        previewCmd.contains("restore") && !previewCmd.contains("--apply"),
        "preview CLI must not include --apply");
  }

  private static void testConcurrentCommitRace(IncrementalSaveVaultService svc, ExecutorService pool)
      throws Exception {
    int threads = 16;
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicInteger success = new AtomicInteger();
    AtomicInteger conflict = new AtomicInteger();
    long baseVersion = svc.currentVersion();
    for (int i = 0; i < threads; i++) {
      final int idx = i;
      pool.submit(
          () -> {
            try {
              start.await();
              svc.commitSnapshot(
                  baseVersion,
                  shaForIndex(idx),
                  ("delta-" + idx).getBytes(StandardCharsets.UTF_8));
              success.incrementAndGet();
            } catch (OptimisticLockException expected) {
              conflict.incrementAndGet();
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
            } finally {
              done.countDown();
            }
          });
    }
    start.countDown();
    require(done.await(10, TimeUnit.SECONDS), "concurrent commits must finish");
    require(success.get() == 1, "exactly 1 concurrent commit must succeed");
    require(conflict.get() == threads - 1, "15 concurrent commits must hit optimistic lock");
    require(svc.currentVersion() == baseVersion + 1L, "version must increment by 1");
  }

  private static void testConcurrentRestoreRace(
      IncrementalSaveVaultService svc, ExecutorService pool) throws Exception {
    VaultSnapshot first = svc.snapshots().get(0);
    VaultSnapshot second =
        svc.commitSnapshot(
            svc.currentVersion(),
            shaForIndex(99),
            "delta-second".getBytes(StandardCharsets.UTF_8));
    long baseVersion = svc.currentVersion();
    String expectedCurrent = second.payloadSha256();
    int threads = 16;
    CountDownLatch start = new CountDownLatch(1);
    CountDownLatch done = new CountDownLatch(threads);
    AtomicInteger success = new AtomicInteger();
    AtomicInteger conflict = new AtomicInteger();
    for (int i = 0; i < threads; i++) {
      pool.submit(
          () -> {
            try {
              start.await();
              svc.restoreSnapshot(baseVersion, first.snapshotId(), expectedCurrent);
              success.incrementAndGet();
            } catch (OptimisticLockException expected) {
              conflict.incrementAndGet();
            } catch (InterruptedException ie) {
              Thread.currentThread().interrupt();
            } finally {
              done.countDown();
            }
          });
    }
    start.countDown();
    require(done.await(10, TimeUnit.SECONDS), "concurrent restores must finish");
    require(success.get() == 1, "exactly 1 concurrent restore must succeed");
    require(conflict.get() == threads - 1, "15 concurrent restores must hit optimistic lock");
    require(
        svc.currentVersion() == baseVersion + 1L,
        "version must monotonically increment on restore");
    require(
        svc.currentSha256().equals(first.payloadSha256()),
        "currentSha256 must match restored snapshot");
  }

  private static IncrementalSaveVaultService testSlotHardCap(
      Path dir, Path python, Path ctl, Path gameDb) throws IOException {
    IncrementalSaveVaultService svc =
        new IncrementalSaveVaultService(
            python, ctl, gameDb, dir.resolve("slot_cap_vault.sqlite"), 9);
    for (int i = 0; i < IncrementalSaveVaultService.MAX_SLOTS + 10; i++) {
      long expected = svc.currentVersion();
      byte[] raw = ("payload-" + i).getBytes(StandardCharsets.UTF_8);
      VaultSnapshot snap = svc.commitSnapshot(expected, shaForIndex(i), raw);
      raw[0] = 'X';
      require(snap.deltaPayload()[0] == 'p', "stored payload must be defensively copied");
      require(snap.version() == expected + 1L, "version must be strictly monotonic");
    }
    require(
        svc.slotCount() == IncrementalSaveVaultService.MAX_SLOTS,
        "slot count must be strictly capped at MAX_SLOTS");
    List<VaultSnapshot> remaining = svc.snapshots();
    require(
        remaining.get(0).snapshotId() == 11L,
        "oldest 10 slots must be evicted deterministically");
    require(remaining.get(remaining.size() - 1).snapshotId() == 40L, "latest slot must be id 40");
    return svc;
  }

  private static void testFaultRollbackAndValidation(IncrementalSaveVaultService svc) {
    long versionBefore = svc.currentVersion();
    String shaBefore = svc.currentSha256();
    int slotsBefore = svc.slotCount();
    List<VaultSnapshot> snapshotsBefore = svc.snapshots();

    requireThrows(
        RuntimeException.class,
        () ->
            svc.commitSnapshot(
                versionBefore,
                shaForIndex(500),
                "fault-payload".getBytes(StandardCharsets.UTF_8),
                candidate -> {
                  throw new RuntimeException("injected commit persistence failure");
                }),
        "injected commit failure must propagate");
    require(svc.currentVersion() == versionBefore, "failed commit must not advance version");
    require(svc.currentSha256().equals(shaBefore), "failed commit must not alter sha");
    require(svc.slotCount() == slotsBefore, "failed commit must not alter slot count");
    require(svc.snapshots().equals(snapshotsBefore), "failed commit must not pollute snapshots");

    requireThrows(
        RuntimeException.class,
        () ->
            svc.restoreSnapshot(
                versionBefore,
                snapshotsBefore.get(0).snapshotId(),
                shaBefore.toUpperCase(Locale.ROOT),
                candidate -> {
                  throw new RuntimeException("injected restore persistence failure");
                }),
        "injected restore failure must propagate");
    require(svc.currentVersion() == versionBefore, "failed restore must not advance version");
    require(svc.currentSha256().equals(shaBefore), "failed restore must not alter sha");

    requireThrows(
        OptimisticLockException.class,
        () -> svc.restoreSnapshot(versionBefore, snapshotsBefore.get(0).snapshotId(), SHA_LOWER),
        "mismatched expectedCurrentSha256 must fail with OptimisticLockException");
    requireThrows(
        IllegalArgumentException.class,
        () -> svc.restoreSnapshot(versionBefore, 1L, shaBefore),
        "evicted snapshot id 1 must not be restorable");
    requireThrows(
        IllegalArgumentException.class,
        () ->
            svc.commitSnapshot(
                versionBefore,
                shaForIndex(501),
                new byte[IncrementalSaveVaultService.MAX_PAYLOAD_BYTES + 1]),
        "oversized delta payload must be rejected");
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l035-save-vault-test-");
    Path[] fixture = createFixture(tempDir);
    Path python = fixture[0];
    Path ctl = fixture[1];
    Path gameDb = fixture[2];

    testPathHardening(tempDir, python, ctl, gameDb);
    IncrementalSaveVaultService svc =
        new IncrementalSaveVaultService(
            python, ctl, gameDb, tempDir.resolve("concurrency_vault.sqlite"), 11);
    testCommandSanitizationAndCliCompatibility(svc);
    ExecutorService pool = Executors.newFixedThreadPool(16);
    try {
      testConcurrentCommitRace(svc, pool);
      testConcurrentRestoreRace(svc, pool);
    } finally {
      pool.shutdownNow();
      pool.awaitTermination(5, TimeUnit.SECONDS);
    }
    IncrementalSaveVaultService cappedSvc = testSlotHardCap(tempDir, python, ctl, gameDb);
    testFaultRollbackAndValidation(cappedSvc);
    System.out.println("L035SaveVaultConcurrencyTest PASSED");
  }
}
