// 【模块职责】回归验证单机 Phase 4 平衡热配置的严格布尔解析、禁跟符号链接与有界流读取。
// 【上游入口与下游输出】独立 CLI 测试入口，在临时目录写入受控配置文件并断言 SingleplayerBalanceProfile.resolve 行为。
// 【线程模型与不变量】单线程顺序执行，每个用例清理临时文件与系统属性，不污染外部环境。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后需同时执行 build.py 与本回归入口，确保 5 类安全护栏全部通过。

package org.jfzr.balance;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Properties;

public final class BalanceProfileHotloadRegression {
  private static final String FILE_PROP = "singleplayer.rebalance.phase4.profile.file";
  private static final String ENABLED_PROP = "singleplayer.rebalance.phase4.enabled";
  private static final int MAX_BYTES = BalanceProfileFiles.MAX_PROFILE_BYTES;

  private static int checks;

  private static void require(boolean cond, String msg) {
    checks++;
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  private static void waitPastCooldown() throws InterruptedException {
    Thread.sleep(1_100L);
  }

  private static void writeWithNewMtime(Path file, String content, long epochMillis)
      throws Exception {
    Files.writeString(file, content, StandardCharsets.UTF_8);
    Files.setLastModifiedTime(file, FileTime.from(Instant.ofEpochMilli(epochMillis)));
  }

  public static void main(String[] args) throws Exception {
    SoloBalance solo = SoloBalance.from(new Properties());
    Path tempDir = Files.createTempDirectory("balance-profile-hotload-");
    try {
      verifyParseStrictBooleanUnit();
      verifyCase1AndCase2HotFileBooleans(tempDir, solo);
      verifyCase3SymlinkRejected(tempDir, solo);
      verifyCase4BoundedReadLimit(tempDir, solo);
      verifyCase5SystemPropertyFailFast(solo);
      System.out.println("PASS balance_profile_hotload_regression checks=" + checks);
    } finally {
      System.clearProperty(FILE_PROP);
      System.clearProperty(ENABLED_PROP);
      deleteRecursively(tempDir);
    }
  }

  private static void verifyParseStrictBooleanUnit() {
    require(BalanceProfileFiles.parseStrictBoolean("true", ENABLED_PROP), "true");
    require(BalanceProfileFiles.parseStrictBoolean("  TRUE \t", ENABLED_PROP), "TRUE trimmed");
    require(!BalanceProfileFiles.parseStrictBoolean("false", ENABLED_PROP), "false");
    require(!BalanceProfileFiles.parseStrictBoolean(" FaLsE ", ENABLED_PROP), "FaLsE trimmed");
    for (String bad : new String[] {null, "", "   ", "yes", "no", "1", "0", "ture", "flase"}) {
      boolean threw = false;
      try {
        BalanceProfileFiles.parseStrictBoolean(bad, ENABLED_PROP);
      } catch (IllegalArgumentException expected) {
        threw = true;
      }
      require(threw, "Expected IllegalArgumentException for boolean value: " + bad);
    }
  }

  private static void verifyCase1AndCase2HotFileBooleans(Path tempDir, SoloBalance solo)
      throws Exception {
    Path prof = tempDir.resolve("hot-bool.properties");
    long baseTime = System.currentTimeMillis();
    writeWithNewMtime(
        prof,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.80
        """,
        baseTime);

    System.setProperty(FILE_PROP, prof.toString());
    System.clearProperty(ENABLED_PROP);
    try {
      SingleplayerBalanceProfile initial = SingleplayerBalanceProfile.resolve(solo);
      require(
          initial.active() && Math.abs(initial.armorReductionCap() - 0.80) < 1e-9,
          "Case 1 setup: valid profile must load with active=true, armor.cap=0.80");

      // Case 1a: dirty value 'yes' must preserve previous valid snapshot
      waitPastCooldown();
      writeWithNewMtime(
          prof,
          """
          phase4.profile.version=1
          singleplayer.rebalance.phase4.enabled=yes
          singleplayer.rebalance.phase4.armor.cap=0.70
          """,
          baseTime + 2_000L);
      SingleplayerBalanceProfile afterYes = SingleplayerBalanceProfile.resolve(solo);
      require(
          afterYes.active() && Math.abs(afterYes.armorReductionCap() - 0.80) < 1e-9,
          "Case 1a failed: dirty enabled=yes must keep previous snapshot");

      // Case 1b: dirty value '1' must preserve previous valid snapshot
      waitPastCooldown();
      writeWithNewMtime(
          prof,
          """
          phase4.profile.version=1
          singleplayer.rebalance.phase4.enabled=1
          singleplayer.rebalance.phase4.armor.cap=0.70
          """,
          baseTime + 4_000L);
      SingleplayerBalanceProfile afterOne = SingleplayerBalanceProfile.resolve(solo);
      require(
          afterOne.active() && Math.abs(afterOne.armorReductionCap() - 0.80) < 1e-9,
          "Case 1b failed: dirty enabled=1 must keep previous snapshot");

      // Case 2: valid enabled=false must switch to VANILLA (active=false)
      waitPastCooldown();
      writeWithNewMtime(
          prof,
          """
          phase4.profile.version=1
          singleplayer.rebalance.phase4.enabled=false
          singleplayer.rebalance.phase4.armor.cap=0.70
          """,
          baseTime + 6_000L);
      SingleplayerBalanceProfile afterFalse = SingleplayerBalanceProfile.resolve(solo);
      require(!afterFalse.active(), "Case 2 failed: valid enabled=false must return VANILLA");
    } finally {
      System.clearProperty(FILE_PROP);
    }
  }

  private static void verifyCase3SymlinkRejected(Path tempDir, SoloBalance solo) throws Exception {
    Path target = tempDir.resolve("symlink-target.properties");
    Files.writeString(
        target,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.77
        """,
        StandardCharsets.UTF_8);

    // Case 3a: symlink with no prior cache -> must reject and fall back to system properties
    Path freshLink = tempDir.resolve("fresh-link.properties");
    Files.createSymbolicLink(freshLink, target);
    System.setProperty(FILE_PROP, freshLink.toString());
    System.clearProperty(ENABLED_PROP);
    try {
      SingleplayerBalanceProfile fallback = SingleplayerBalanceProfile.resolve(solo);
      require(
          fallback.active()
              && Math.abs(
                      fallback.armorReductionCap()
                          - SingleplayerBalanceProfile.DEFAULT_PHASE4.armorReductionCap())
                  < 1e-9,
          "Case 3a failed: symlink without prior cache must fall back to DEFAULT_PHASE4");
    } finally {
      System.clearProperty(FILE_PROP);
    }

    // Case 3b: regular file cached first, then replaced by symlink -> must retain old cache
    Path swappedPath = tempDir.resolve("swapped-to-symlink.properties");
    Files.writeString(
        swappedPath,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.80
        """,
        StandardCharsets.UTF_8);
    System.setProperty(FILE_PROP, swappedPath.toString());
    try {
      SingleplayerBalanceProfile first = SingleplayerBalanceProfile.resolve(solo);
      require(
          first.active() && Math.abs(first.armorReductionCap() - 0.80) < 1e-9,
          "Case 3b setup failed: regular file did not load");

      waitPastCooldown();
      Files.delete(swappedPath);
      Files.createSymbolicLink(swappedPath, target);
      SingleplayerBalanceProfile afterSwap = SingleplayerBalanceProfile.resolve(solo);
      require(
          afterSwap.active() && Math.abs(afterSwap.armorReductionCap() - 0.80) < 1e-9,
          "Case 3b failed: symlink swap must preserve previous regular-file snapshot");
    } finally {
      System.clearProperty(FILE_PROP);
    }
  }

  private static void verifyCase4BoundedReadLimit(Path tempDir, SoloBalance solo) throws Exception {
    Path boundedFile = tempDir.resolve("bounded.properties");
    long baseTime = System.currentTimeMillis();
    writeWithNewMtime(
        boundedFile,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.81
        """,
        baseTime);

    System.setProperty(FILE_PROP, boundedFile.toString());
    System.clearProperty(ENABLED_PROP);
    try {
      SingleplayerBalanceProfile initial = SingleplayerBalanceProfile.resolve(solo);
      require(
          initial.active() && Math.abs(initial.armorReductionCap() - 0.81) < 1e-9,
          "Case 4 setup failed: initial file did not load");

      // Case 4a: MAX_BYTES + 1 must be rejected and preserve previous snapshot
      waitPastCooldown();
      String oversized = buildPaddedProfile(0.76, MAX_BYTES + 1);
      require(
          oversized.getBytes(StandardCharsets.UTF_8).length == MAX_BYTES + 1,
          "Case 4a fixture must be exactly MAX_BYTES + 1");
      writeWithNewMtime(boundedFile, oversized, baseTime + 2_000L);
      SingleplayerBalanceProfile afterOversized = SingleplayerBalanceProfile.resolve(solo);
      require(
          afterOversized.active() && Math.abs(afterOversized.armorReductionCap() - 0.81) < 1e-9,
          "Case 4a failed: MAX_BYTES + 1 file must be rejected and preserve previous snapshot");

      // Case 4b: exact MAX_BYTES valid profile must load cleanly
      waitPastCooldown();
      String exact = buildPaddedProfile(0.79, MAX_BYTES);
      require(
          exact.getBytes(StandardCharsets.UTF_8).length == MAX_BYTES,
          "Case 4b fixture must be exactly MAX_BYTES");
      writeWithNewMtime(boundedFile, exact, baseTime + 4_000L);
      SingleplayerBalanceProfile afterExact = SingleplayerBalanceProfile.resolve(solo);
      require(
          afterExact.active() && Math.abs(afterExact.armorReductionCap() - 0.79) < 1e-9,
          "Case 4b failed: exact MAX_BYTES file must load successfully");
    } finally {
      System.clearProperty(FILE_PROP);
    }
  }

  private static String buildPaddedProfile(double armorCap, int targetBytes) {
    String header =
        "phase4.profile.version=1\n"
            + "singleplayer.rebalance.phase4.enabled=true\n"
            + "singleplayer.rebalance.phase4.armor.cap="
            + armorCap
            + "\n#";
    int pad = targetBytes - header.getBytes(StandardCharsets.UTF_8).length;
    require(pad >= 0, "Header larger than targetBytes");
    return header + "a".repeat(pad);
  }

  private static void verifyCase5SystemPropertyFailFast(SoloBalance solo) {
    System.clearProperty(FILE_PROP);
    try {
      for (String dirty : new String[] {"yes", "1", "ture"}) {
        System.setProperty(ENABLED_PROP, dirty);
        boolean threw = false;
        try {
          SingleplayerBalanceProfile.resolve(solo);
        } catch (IllegalArgumentException expected) {
          threw = true;
        }
        require(threw, "Case 5 failed: dirty system property must throw IAE for: " + dirty);
        // Vanilla solo mode still returns VANILLA before checking properties
        require(
            !SingleplayerBalanceProfile.resolve(SoloBalance.VANILLA).active(),
            "Case 5 failed: SoloBalance.VANILLA must always return VANILLA");
      }

      System.setProperty(ENABLED_PROP, "false");
      require(
          !SingleplayerBalanceProfile.resolve(solo).active(),
          "Case 5 failed: enabled=false must return VANILLA");

      System.setProperty(ENABLED_PROP, "  FALSE ");
      require(
          !SingleplayerBalanceProfile.resolve(solo).active(),
          "Case 5 failed: enabled=FALSE must return VANILLA");

      System.clearProperty(ENABLED_PROP);
      SingleplayerBalanceProfile def = SingleplayerBalanceProfile.resolve(solo);
      require(
          def.active()
              && Math.abs(
                      def.armorReductionCap()
                          - SingleplayerBalanceProfile.DEFAULT_PHASE4.armorReductionCap())
                  < 1e-9,
          "Case 5 failed: unset system property must return DEFAULT_PHASE4");

      System.setProperty(ENABLED_PROP, "   ");
      require(
          SingleplayerBalanceProfile.resolve(solo).active(),
          "Case 5 failed: blank system property must default to active=true");
    } finally {
      System.clearProperty(ENABLED_PROP);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream
          .sorted(java.util.Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // Best-effort cleanup of temp directory in test harness.
                }
              });
    } catch (Exception ignored) {
      // Best-effort cleanup of temp directory in test harness.
    }
  }
}
