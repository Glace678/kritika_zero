// 【模块职责】回归验证 SoloBalance 与 SingleplayerBalanceProfile 全量边界校验及冷启动严格加载入口。
// 【上游入口与下游输出】独立 CLI 测试入口，覆盖 SoloBalance、SingleplayerBalanceProfile 与 BalanceProfileFiles。
// 【线程模型与不变量】单线程顺序执行，临时目录与系统属性在 finally 中彻底清理，不污染外部环境。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改平衡配置校验或冷启动加载逻辑后需同步执行 build.py 与本测试。

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.BalanceProfileFiles;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.balance.SingleplayerBalanceProfile.DifficultyScale;
import org.jfzr.balance.SingleplayerBalanceProfile.EconomyFeesBps;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.WorldTuning;
import org.jfzr.config.ServerConfig;

public final class L127BalanceProfileValidationTest {
  private static final String FILE_PROP = "singleplayer.rebalance.phase4.profile.file";
  private static final String ENABLED_PROP = "singleplayer.rebalance.phase4.enabled";
  private static final String SOLO_ENABLED_PROP = "singleplayer.rebalance.enabled";
  private static final String PITY_LIMIT_PROP = "singleplayer.rebalance.loot.pity-limit";
  private static final int MAX_PROFILE_BYTES = 256 * 1024;

  private static int checks;

  private L127BalanceProfileValidationTest() {}

  private static void require(boolean cond, String msg) {
    checks++;
    if (!cond) {
      throw new AssertionError(msg);
    }
  }

  private static void requireClose(double actual, double expected, String msg) {
    require(
        Double.isFinite(actual) && Math.abs(actual - expected) < 1e-12,
        msg + ": expected=" + expected + " actual=" + actual);
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }

  private static <T extends Throwable> void requireThrows(
      Class<T> type, ThrowingRunnable action, String label) {
    checks++;
    try {
      action.run();
      throw new AssertionError("Expected " + type.getSimpleName() + " for " + label);
    } catch (Throwable thrown) {
      if (!type.isInstance(thrown)) {
        throw new AssertionError(
            "Expected " + type.getSimpleName() + " for " + label + " but got " + thrown, thrown);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l127-balance-validation-");
    try {
      verifySoloBalanceFromAndWorldValidation();
      verifySoloBalanceNullGuards();
      verifyArmorReductionBoundsAndNonFinite();
      verifyDifficultyKeyNormalization();
      verifyScaleFeeBoundsAndOverflow();
      verifyStrictColdStartLoading(tempDir);
      verifyParentSymlinkRejected(tempDir);
      verifyServerConfigStartupFailClosed(tempDir);
      verifyColdStartHotFallback(tempDir);
      System.out.println("PASS L127BalanceProfileValidationTest checks=" + checks);
    } finally {
      System.clearProperty(FILE_PROP);
      System.clearProperty(ENABLED_PROP);
      System.clearProperty(SOLO_ENABLED_PROP);
      System.clearProperty(PITY_LIMIT_PROP);
      deleteRecursively(tempDir);
    }
  }

  private static void verifySoloBalanceFromAndWorldValidation() {
    SoloBalance emptyDefault = SoloBalance.from(new Properties());
    require(emptyDefault.enabled(), "空 Properties 应保持默认启用且不抛异常");
    require(emptyDefault.world() != null, "空 Properties 应生成有效 WorldTuning");

    for (String bad : new String[] {"yes", "no", "1", "0", "ture", "", "   "}) {
      Properties props = new Properties();
      props.setProperty(SOLO_ENABLED_PROP, bad);
      requireThrows(
          IllegalArgumentException.class,
          () -> SoloBalance.from(props),
          "SoloBalance.from dirty enabled=" + bad);
    }

    Properties disabledValid = new Properties();
    disabledValid.setProperty(SOLO_ENABLED_PROP, "  FaLsE ");
    SoloBalance disabled = SoloBalance.from(disabledValid);
    require(!disabled.enabled(), "大小写与空白包裹的 false 应正确解析为关闭");
    require(disabled.world().equals(WorldTuning.DEFAULT), "关闭档位应保留 WorldTuning.DEFAULT");

    Properties disabledDirtyPity = new Properties();
    disabledDirtyPity.setProperty(SOLO_ENABLED_PROP, "false");
    disabledDirtyPity.setProperty(PITY_LIMIT_PROP, "-999");
    requireThrows(
        IllegalArgumentException.class,
        () -> SoloBalance.from(disabledDirtyPity),
        "enabled=false 携带非法 pity-limit=-999 必须拒绝");

    Properties disabledDirtyKills = new Properties();
    disabledDirtyKills.setProperty(SOLO_ENABLED_PROP, "false");
    disabledDirtyKills.setProperty("singleplayer.rebalance.xp.kills.1-15", "1");
    requireThrows(
        IllegalArgumentException.class,
        () -> SoloBalance.from(disabledDirtyKills),
        "enabled=false 携带非法 xp.kills 必须拒绝");
  }

  private static void verifySoloBalanceNullGuards() {
    requireThrows(
        NullPointerException.class,
        () -> new SoloBalance(true, 12, 8, 12, 2, 12, 300, null),
        "SoloBalance 构造器 world=null 必须拒绝");

    SoloBalance enabled = SoloBalance.from(new Properties());
    requireThrows(
        IllegalArgumentException.class,
        () -> enabled.bonus(null, 50, true),
        "启用态 bonus(null, ...) 必须抛 IAE");
    requireThrows(
        IllegalArgumentException.class,
        () -> SoloBalance.VANILLA.bonus(null, 50, false),
        "关闭态 bonus(null, ...) 必须抛 IAE");

    SoloBalance.Bonus normalBonus = enabled.bonus("SSS", 1, false);
    require(normalBonus.gold() > 0 && normalBonus.cash() > 0, "合法 tier 应正常计算奖励");
    require(SoloBalance.VANILLA.bonus("SSS", 1, true).gold() == 0, "VANILLA 奖励应为 0");
  }

  private static void verifyArmorReductionBoundsAndNonFinite() {
    SingleplayerBalanceProfile p4 = SingleplayerBalanceProfile.DEFAULT_PHASE4;
    SingleplayerBalanceProfile vanilla = SingleplayerBalanceProfile.VANILLA;

    double[] badNatives = {
      Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, -0.5, -100.0, 1.5, 99.0
    };
    double[] expectedClamped = {0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1.0};

    for (int i = 0; i < badNatives.length; i++) {
      double bad = badNatives[i];
      double exp = expectedClamped[i];
      requireClose(vanilla.armorReduction(60, 1000.0, 500.0, bad), exp, "inactive branch " + bad);
      requireClose(p4.armorReduction(1, 1000.0, 500.0, bad), exp, "low-level branch " + bad);
      requireClose(
          p4.armorReduction(60, Double.NaN, 500.0, bad), exp, "non-finite armor branch " + bad);
      requireClose(
          p4.armorReduction(60, 1000.0, Double.POSITIVE_INFINITY, bad),
          exp,
          "non-finite basisK branch " + bad);
    }

    double valid = p4.armorReduction(60, 500.0, 400.0, 0.25);
    require(Double.isFinite(valid) && valid > 0.0 && valid <= p4.armorReductionCap(), "正常路径有效");
    requireClose(vanilla.armorReduction(60, 500.0, 400.0, 0.42), 0.42, "原版合法减伤应透传");
  }

  private static void verifyDifficultyKeyNormalization() {
    DifficultyScale customNormal = new DifficultyScale(1.5, 1.2, 1.8);
    DifficultyScale customHell = new DifficultyScale(0.6, 0.7, 2.0);
    SingleplayerBalanceProfile profile =
        buildProfileWithDifficulties(Map.of("normal", customNormal, "  hell  ", customHell));

    requireClose(profile.difficultyHpRate("NORMAL"), 1.5, "小写 normal 键归一化后应命中 NORMAL");
    requireClose(profile.difficultyHpRate("normal"), 1.5, "小写查询应命中归一化键");
    requireClose(profile.difficultyExtraGoldRate("HELL"), 2.0, "带空白 hell 键归一化后应命中 HELL");

    Map<String, DifficultyScale> colliding = new HashMap<>();
    colliding.put("normal", customNormal);
    colliding.put("NORMAL", new DifficultyScale(2.0, 2.0, 2.0));
    requireThrows(
        IllegalArgumentException.class,
        () -> buildProfileWithDifficulties(colliding),
        "冲突重复键 normal/NORMAL 必须抛 IAE");

    Map<String, DifficultyScale> blankKey = new HashMap<>();
    blankKey.put("   ", customNormal);
    requireThrows(
        IllegalArgumentException.class,
        () -> buildProfileWithDifficulties(blankKey),
        "空白难度键必须抛 IAE");

    Map<String, DifficultyScale> nullKey = new HashMap<>();
    nullKey.put(null, customNormal);
    requireThrows(
        IllegalArgumentException.class,
        () -> buildProfileWithDifficulties(nullKey),
        "null 难度键必须抛 IAE");

    Map<String, DifficultyScale> nullVal = new HashMap<>();
    nullVal.put("NORMAL", null);
    requireThrows(
        IllegalArgumentException.class,
        () -> buildProfileWithDifficulties(nullVal),
        "null 难度值必须抛 IAE");
  }

  private static SingleplayerBalanceProfile buildProfileWithDifficulties(
      Map<String, DifficultyScale> difficulties) {
    return new SingleplayerBalanceProfile(
        true,
        15,
        0.85,
        1.25,
        2.2,
        0.25,
        2.8,
        1.0,
        1.75,
        difficulties,
        EconomyFeesBps.DEFAULT,
        1.15,
        0.45,
        0.30,
        0.20,
        0.20);
  }

  private static void verifyScaleFeeBoundsAndOverflow() {
    EconomyFeesBps fees = EconomyFeesBps.DEFAULT;
    for (int badBps : new int[] {-1, -10_000, Integer.MIN_VALUE, 50_001, Integer.MAX_VALUE}) {
      requireThrows(
          IllegalArgumentException.class,
          () -> fees.scaleFee(1_000L, badBps),
          "非法 bps=" + badBps + " 必须拒绝");
      requireThrows(
          IllegalArgumentException.class,
          () -> fees.scaleFee(0L, badBps),
          "nativeFee=0 时非法 bps=" + badBps + " 同样必须拒绝");
    }

    require(fees.scaleFee(1_000L, 0) == 0L, "bps=0 应返回 0");
    require(fees.scaleFee(0L, 10_000) == 0L, "nativeFee=0 应返回 0");
    require(fees.scaleFee(1_234L, 10_000) == 1_234L, "bps=10000 应原样返回");
    require(fees.scaleFee(1L, 1) == 1L, "正费用最小保底 1");
    require(
        fees.scaleFee(1_000_000_000_000_000L, 20_000) == 2_000_000_000_000_000L,
        "大额费用不因中间乘法误溢出");
    require(
        fees.scaleFee(Long.MAX_VALUE, 50_000) == Long.MAX_VALUE,
        "真实超出 Long.MAX_VALUE 应饱和截断至 Long.MAX_VALUE");
  }

  private static void verifyStrictColdStartLoading(Path tempDir) throws Exception {
    Path validFile = tempDir.resolve("valid.properties");
    Files.writeString(
        validFile,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.78
        """,
        StandardCharsets.UTF_8);
    SingleplayerBalanceProfile loaded = BalanceProfileFiles.loadStrict(validFile);
    require(loaded.active(), "合法配置应严格加载成功");
    requireClose(loaded.armorReductionCap(), 0.78, "合法配置 armor.cap 应生效");

    Path validDisabled = tempDir.resolve("valid-disabled.properties");
    Files.writeString(
        validDisabled,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=false
        """,
        StandardCharsets.UTF_8);
    require(!BalanceProfileFiles.loadStrict(validDisabled).active(), "合法关闭配置应返回 VANILLA");

    Path symlink = tempDir.resolve("link.properties");
    Files.createSymbolicLink(symlink, validFile);
    requireThrows(
        IOException.class,
        () -> BalanceProfileFiles.loadStrict(symlink),
        "loadStrict 必须拒绝符号链接");

    requireThrows(
        IOException.class,
        () -> BalanceProfileFiles.loadStrict(tempDir.resolve("missing.properties")),
        "loadStrict 必须拒绝不存在文件");

    Path oversized = tempDir.resolve("oversized.properties");
    String header = "phase4.profile.version=1\nsingleplayer.rebalance.phase4.enabled=true\n#";
    int pad = (MAX_PROFILE_BYTES + 1) - header.getBytes(StandardCharsets.UTF_8).length;
    Files.writeString(oversized, header + "x".repeat(pad), StandardCharsets.UTF_8);
    requireThrows(
        IOException.class,
        () -> BalanceProfileFiles.loadStrict(oversized),
        "loadStrict 必须拒绝超大文件");

    verifyStrictRejectsCorruptContents(tempDir);
  }

  private static void verifyStrictRejectsCorruptContents(Path tempDir) throws Exception {
    Path badBool = tempDir.resolve("bad-bool.properties");
    Files.writeString(
        badBool,
        "phase4.profile.version=1\nsingleplayer.rebalance.phase4.enabled=yes\n",
        StandardCharsets.UTF_8);
    requireThrows(
        IllegalArgumentException.class,
        () -> BalanceProfileFiles.loadStrict(badBool),
        "loadStrict 必须拒绝 enabled=yes");

    Path badBps = tempDir.resolve("bad-bps.properties");
    Files.writeString(
        badBps,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=false
        singleplayer.rebalance.phase4.fee.enhance-bps=-100
        """,
        StandardCharsets.UTF_8);
    requireThrows(
        IllegalArgumentException.class,
        () -> BalanceProfileFiles.loadStrict(badBps),
        "loadStrict 在 enabled=false 时也必须拒绝负 bps");

    Path badSyntax = tempDir.resolve("bad-syntax.properties");
    Files.writeString(
        badSyntax,
        "phase4.profile.version=1\nsingleplayer.rebalance.phase4.enabled=true\nbad=\\uZZZZ\n",
        StandardCharsets.UTF_8);
    requireThrows(
        IllegalArgumentException.class,
        () -> BalanceProfileFiles.loadStrict(badSyntax),
        "loadStrict 必须拒绝非法转义语法");

    SoloBalance solo = SoloBalance.from(new Properties());
    System.setProperty(FILE_PROP, badBps.toString());
    try {
      requireThrows(
          IllegalArgumentException.class,
          () -> BalanceProfileFiles.resolveStrict(solo),
          "resolveStrict 遇到损坏文件必须确定性抛出而非回退 DEFAULT_PHASE4");
    } finally {
      System.clearProperty(FILE_PROP);
    }
  }

  private static void verifyParentSymlinkRejected(Path tempDir) throws Exception {
    Path realDir = tempDir.resolve("real_dir");
    Files.createDirectories(realDir);
    Path targetFile = realDir.resolve("custom.properties");
    Files.writeString(
        targetFile,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.72
        """,
        StandardCharsets.UTF_8);

    Path dirLink = tempDir.resolve("dir_link");
    Files.createSymbolicLink(dirLink, realDir);
    Path viaParentLink = dirLink.resolve("custom.properties");

    requireThrows(
        IOException.class,
        () -> BalanceProfileFiles.loadStrict(viaParentLink),
        "loadStrict 必须拦截父目录符号链接");

    Path viaTraversalLink = dirLink.resolve("..").resolve("real_dir").resolve("custom.properties");
    requireThrows(
        IOException.class,
        () -> BalanceProfileFiles.loadStrict(viaTraversalLink),
        "loadStrict 必须拦截含 .. 的父目录符号链接路径");

    SoloBalance solo = SoloBalance.from(new Properties());
    System.setProperty(FILE_PROP, viaParentLink.toString());
    try {
      SingleplayerBalanceProfile resolved = SingleplayerBalanceProfile.resolve(solo);
      require(
          Math.abs(resolved.armorReductionCap() - 0.72) > 1e-6,
          "resolve 不得加载经由父目录符号链接指向的外部档位");
    } finally {
      System.clearProperty(FILE_PROP);
    }
  }

  private static void verifyServerConfigStartupFailClosed(Path tempDir) throws Exception {
    System.clearProperty(FILE_PROP);
    ServerConfig defaultConfig = ServerConfig.load();
    require(defaultConfig.soloBalance() != null, "未配置外部档位时 ServerConfig.load 应正常返回");

    Path nanFile = tempDir.resolve("nan-armor.properties");
    Files.writeString(
        nanFile,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=NaN
        """,
        StandardCharsets.UTF_8);
    System.setProperty(FILE_PROP, nanFile.toString());
    try {
      requireThrows(
          IllegalArgumentException.class,
          ServerConfig::load,
          "armor.cap=NaN 时 ServerConfig.load 必须启动即抛出异常");
    } finally {
      System.clearProperty(FILE_PROP);
    }

    Path missingFile = tempDir.resolve("startup-missing.properties");
    System.setProperty(FILE_PROP, missingFile.toString());
    try {
      requireThrows(
          IllegalStateException.class,
          ServerConfig::load,
          "外部档位缺失时 ServerConfig.load 必须启动即抛出异常");
    } finally {
      System.clearProperty(FILE_PROP);
    }

    System.setProperty(SOLO_ENABLED_PROP, "false");
    System.setProperty(FILE_PROP, nanFile.toString());
    try {
      ServerConfig disabledConfig = ServerConfig.load();
      require(!disabledConfig.soloBalance().enabled(), "singleplayer.rebalance.enabled=false 应保持原有默认行为");
    } finally {
      System.clearProperty(SOLO_ENABLED_PROP);
      System.clearProperty(FILE_PROP);
    }
  }

  private static void verifyColdStartHotFallback(Path tempDir) throws Exception {
    Path coldStartFile = tempDir.resolve("cold-start-valid.properties");
    long baseTime = System.currentTimeMillis();
    Files.writeString(
        coldStartFile,
        """
        phase4.profile.version=1
        singleplayer.rebalance.phase4.enabled=true
        singleplayer.rebalance.phase4.armor.cap=0.74
        """,
        StandardCharsets.UTF_8);
    Files.setLastModifiedTime(coldStartFile, FileTime.from(Instant.ofEpochMilli(baseTime)));

    System.setProperty(FILE_PROP, coldStartFile.toString());
    try {
      ServerConfig loadedConfig = ServerConfig.load();
      SingleplayerBalanceProfile initial =
          SingleplayerBalanceProfile.resolve(loadedConfig.soloBalance());
      require(initial.active(), "冷启动合法档位应激活");
      requireClose(initial.armorReductionCap(), 0.74, "冷启动合法档位 armor.cap 应生效");

      Thread.sleep(1_100L);
      Files.writeString(
          coldStartFile,
          """
          phase4.profile.version=1
          singleplayer.rebalance.phase4.enabled=true
          singleplayer.rebalance.phase4.armor.cap=NaN
          """,
          StandardCharsets.UTF_8);
      Files.setLastModifiedTime(
          coldStartFile, FileTime.from(Instant.ofEpochMilli(baseTime + 2_000L)));

      SingleplayerBalanceProfile afterCorrupt =
          SingleplayerBalanceProfile.resolve(loadedConfig.soloBalance());
      require(afterCorrupt.active(), "运行期破坏文件后应继续保留冷启动有效快照");
      requireClose(
          afterCorrupt.armorReductionCap(),
          0.74,
          "运行期破坏文件后不得回退 DEFAULT_PHASE4，而应保留冷启动 armor.cap=0.74");
    } finally {
      System.clearProperty(FILE_PROP);
    }
  }

  private static void deleteRecursively(Path root) {
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException ignored) {
                  // Best-effort temp cleanup in test harness.
                }
              });
    } catch (IOException ignored) {
      // Best-effort temp cleanup in test harness.
    }
  }
}
