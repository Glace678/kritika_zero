// 【模块职责】读取单机档位配置及版本并保留上一次有效热配置。
// 【上游入口与下游输出】SingleplayerBalanceProfile 透传入口，返回不可变档位。
// 【线程模型与不变量】缓存以文件路径、修改时间与长度标识，完整快照原子发布。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改解析需同时验证原版默认、有效覆盖与错误热配置回退。

package org.jfzr.balance;

import java.io.IOException;
import java.io.InputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Objects;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.jfzr.balance.SingleplayerBalanceProfile.EconomyFeesBps;
import org.jfzr.balance.SingleplayerBalanceProfile.FeedbackTuning;
import static org.jfzr.balance.SingleplayerBalanceProfile.DEFAULT_PHASE4;
import static org.jfzr.balance.SingleplayerBalanceProfile.VANILLA;

public final class BalanceProfileFiles {
  private BalanceProfileFiles() {}

  static final int MAX_PROFILE_BYTES = 256 * 1024;
  private static final String ENABLED_KEY = "singleplayer.rebalance.phase4.enabled";
  private static final Logger log = LoggerFactory.getLogger(SingleplayerBalanceProfile.class);
  private static final AtomicReference<CachedFile> HOT_CACHE = new AtomicReference<>();

  private record CachedFile(
      Path path,
      long mtimeMillis,
      long size,
      long checkedNanos,
      SingleplayerBalanceProfile profile) {}


  static SingleplayerBalanceProfile resolve(SoloBalance solo) {
    if (solo == null || !solo.enabled()) {
      return VANILLA;
    }

    String fileProp = System.getProperty("singleplayer.rebalance.phase4.profile.file", "").trim();
    if (!fileProp.isEmpty()) {
      SingleplayerBalanceProfile loaded = loadHot(Path.of(fileProp));
      if (loaded != null) {
        return loaded;
      }
    }
    String enabledProp = System.getProperty(ENABLED_KEY);
    if (enabledProp != null
        && !enabledProp.isBlank()
        && !parseStrictBoolean(enabledProp, ENABLED_KEY)) {
      return VANILLA;
    }

    return fromProperties(System.getProperties(), DEFAULT_PHASE4);
  }

  public static SingleplayerBalanceProfile resolveStrict(SoloBalance solo) throws IOException {
    if (solo == null || !solo.enabled()) {
      return VANILLA;
    }

    String fileProp = System.getProperty("singleplayer.rebalance.phase4.profile.file", "").trim();
    if (!fileProp.isEmpty()) {
      return loadStrict(Path.of(fileProp));
    }
    String enabledProp = System.getProperty(ENABLED_KEY);
    if (enabledProp != null
        && !enabledProp.isBlank()
        && !parseStrictBoolean(enabledProp, ENABLED_KEY)) {
      return VANILLA;
    }

    return fromProperties(System.getProperties(), DEFAULT_PHASE4);
  }

  public static SingleplayerBalanceProfile loadStrict(Path path) throws IOException {
    Objects.requireNonNull(path, "path");
    BasicFileAttributes attrs =
        Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
      throw new IOException("Non-regular or symlink Phase 4 profile file: " + path);
    }
    return parseProfileBytes(readBoundedBytes(path));
  }

  private static SingleplayerBalanceProfile loadHot(Path path) {
    long now = System.nanoTime();
    CachedFile prev = HOT_CACHE.get();
    if (prev != null && prev.path.equals(path) && (now - prev.checkedNanos) < 1_000_000_000L) {
      return prev.profile;
    }
    try {
      BasicFileAttributes attrs =
          Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attrs.isRegularFile() || attrs.isSymbolicLink()) {
        log.warn("[balance] Ignored non-regular or symlink Phase 4 profile file {}", path);
        return prev != null && prev.path.equals(path) ? prev.profile : null;
      }

      long mtime = attrs.lastModifiedTime().toMillis();
      long attrSize = attrs.size();
      if (prev != null
          && prev.path.equals(path)
          && prev.mtimeMillis == mtime
          && prev.size == attrSize) {
        HOT_CACHE.set(new CachedFile(path, mtime, attrSize, now, prev.profile));
        return prev.profile;
      }

      byte[] bytes = readBoundedBytes(path);
      SingleplayerBalanceProfile parsed = parseProfileBytes(bytes);
      HOT_CACHE.set(new CachedFile(path, mtime, bytes.length, now, parsed));
      return parsed;
    } catch (Exception bad) {
      log.warn("[balance] Ignored invalid Phase 4 profile file {}: {}", path, bad.getMessage());
      return prev != null && prev.path.equals(path) ? prev.profile : null;
    }
  }

  private static SingleplayerBalanceProfile parseProfileBytes(byte[] bytes) throws IOException {
    Properties props = new Properties();
    props.load(new StringReader(new String(bytes, StandardCharsets.UTF_8)));
    if (!"1".equals(props.getProperty("phase4.profile.version", "").trim())) {
      throw new IllegalArgumentException("Missing or unsupported phase4.profile.version=1");
    }
    String explicit = props.getProperty(ENABLED_KEY);
    if (explicit == null || explicit.isBlank()) {
      throw new IllegalArgumentException("Profile file must explicitly set " + ENABLED_KEY);
    }
    boolean enabled = parseStrictBoolean(explicit, ENABLED_KEY);
    SingleplayerBalanceProfile parsed = fromProperties(props, DEFAULT_PHASE4);
    return enabled ? parsed : VANILLA;
  }

  private static byte[] readBoundedBytes(Path path) throws IOException {
    try (InputStream in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      byte[] bytes = in.readNBytes(MAX_PROFILE_BYTES + 1);
      if (bytes.length > MAX_PROFILE_BYTES) {
        throw new IOException("Oversized profile file");
      }
      return bytes;
    }
  }

  static boolean parseStrictBoolean(String raw, String key) {
    if (raw == null) {
      throw new IllegalArgumentException("Invalid boolean for " + key + ": null");
    }
    String trimmed = raw.trim();
    if ("true".equalsIgnoreCase(trimmed)) {
      return true;
    }
    if ("false".equalsIgnoreCase(trimmed)) {
      return false;
    }
    throw new IllegalArgumentException("Invalid boolean for " + key + ": " + raw);
  }

  static SingleplayerBalanceProfile fromProperties(
      Properties props, SingleplayerBalanceProfile base) {
    if (props == null) {
      return base;
    }

    double cap = dbl(props, "singleplayer.rebalance.phase4.armor.cap", base.armorReductionCap());
    double kMul =
        dbl(props, "singleplayer.rebalance.phase4.armor.k-multiplier", base.armorKMultiplier());
    double knee = dbl(props, "singleplayer.rebalance.phase4.crit.knee", base.critKnee());
    double slope = dbl(props, "singleplayer.rebalance.phase4.crit.tail-slope", base.critTailSlope());
    double hardCap = dbl(props, "singleplayer.rebalance.phase4.crit.hard-cap", base.critHardCap());
    double backMax = dbl(props, "singleplayer.rebalance.phase4.back.max", base.backAttackMax());
    double vuln =
        dbl(
            props,
            "jfzr.toughness.vulnerableMultiplier",
            dbl(
                props,
                "singleplayer.rebalance.phase4.toughness.vulnerable-multiplier",
                base.toughnessVulnerableMultiplier()));
    EconomyFeesBps fees =
        new EconomyFeesBps(
            integer(props, "singleplayer.rebalance.phase4.fee.enhance-bps", base.fees().enhanceBps()),
            integer(props, "singleplayer.rebalance.phase4.fee.salvage-bps", base.fees().salvageBps()),
            integer(props, "singleplayer.rebalance.phase4.fee.repair-bps", base.fees().repairBps()),
            integer(props, "singleplayer.rebalance.phase4.fee.craft-bps", base.fees().craftBps()),
            integer(
                props, "singleplayer.rebalance.phase4.fee.appraise-bps", base.fees().appraiseBps()));
    return new SingleplayerBalanceProfile(
        true,
        base.armorCurveMinLevel(),
        cap,
        kMul,
        knee,
        slope,
        hardCap,
        base.backAttackMin(),
        backMax,
        base.difficultyScales(),
        fees,
        vuln,
        dbl(props, "singleplayer.rebalance.p6.feedback.normal-share", base.toughnessNormalHpShare()),
        dbl(props, "singleplayer.rebalance.p6.feedback.named-share", base.toughnessNamedHpShare()),
        dbl(props, "singleplayer.rebalance.p6.feedback.boss-share", base.toughnessBossHpShare()),
        base.autoGoldVariance(),
        FeedbackTuning.read(props, base.feedback()));
  }

  static double dbl(Properties inputProperties, String dblKey, double d) {
    String property = inputProperties.getProperty(dblKey);
    return property == null || property.isBlank() ? d : Double.parseDouble(property.trim());
  }

  static int integer(Properties inputProperties, String integerKey, int d) {
    String property = inputProperties.getProperty(integerKey);
    return property == null || property.isBlank() ? d : Integer.parseInt(property.trim());
  }
}
