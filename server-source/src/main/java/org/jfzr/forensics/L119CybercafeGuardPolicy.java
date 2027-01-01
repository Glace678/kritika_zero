// 【模块职责】实现 L119 建边期行为熵硬门控与低权 IP/网段/设备辅助策略，严禁纯网络特征建边。
// 【上游入口与下游输出】由 L119BotClusterCorrelator 在候选边评估阶段调用，返回 EdgeGateDecision 与受限网络加分。
// 【线程模型与不变量】不可变策略对象；网络加分恒 <= 0.10，无行为触发必拒，avgBotLikelihood<0.45 或 syncRatio<0.25 必拒。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止放宽纯 IP 建边限制或移除高熵亲友团门控；变更后运行 L119BotClusterCorrelatorTest。

package org.jfzr.forensics;

import java.util.Objects;
import org.jfzr.forensics.L119ForensicModels.AccountProfile;
import org.jfzr.forensics.L119ForensicModels.BehaviorFingerprint;
import org.jfzr.forensics.L119ForensicModels.EdgeGateDecision;

/**
 * Three-layer anti-false-positive policy protecting cybercafe / dormitory friend groups from
 * IP-driven clustering.
 */
public final class L119CybercafeGuardPolicy {
  public static final long DEFAULT_SYNC_WINDOW_MS = 80L;
  public static final int DEFAULT_MIN_SYNC_HITS = 5;
  public static final double DEFAULT_MIN_SYNC_RATIO = 0.25;
  public static final double DEFAULT_STRONG_SYNC_OVERRIDE_RATIO = 0.85;
  public static final double DEFAULT_MIN_AVG_BOT_LIKELIHOOD = 0.45;
  public static final double DEFAULT_HIGH_ENTROPY_HUMAN_FLOOR_BITS = 4.0;
  public static final double DEFAULT_MAX_NETWORK_BONUS = 0.10;
  public static final double DEFAULT_SAME_IP_BONUS = 0.04;
  public static final double DEFAULT_SAME_SUBNET_BONUS = 0.02;
  public static final double DEFAULT_SAME_DEVICE_BONUS = 0.04;
  public static final int DEFAULT_FUNNEL_MIN_SENDERS = 3;
  public static final long DEFAULT_FUNNEL_LARGE_GOLD_THRESHOLD = 100_000L;
  public static final double DEFAULT_FUNNEL_ONE_WAY_RATIO = 0.85;
  public static final int DEFAULT_MIN_CLUSTER_SIZE = 3;

  private final long syncWindowMs;
  private final int minSyncHits;
  private final double minSyncRatio;
  private final double minAvgBotLikelihood;
  private final double highEntropyHumanFloorBits;
  private final double maxNetworkBonus;
  private final int funnelMinSenders;
  private final long funnelLargeGoldThreshold;
  private final double funnelOneWayRatio;
  private final int minClusterSize;

  public L119CybercafeGuardPolicy(
      long syncWindowMs,
      int minSyncHits,
      double minSyncRatio,
      double minAvgBotLikelihood,
      double highEntropyHumanFloorBits,
      double maxNetworkBonus,
      int funnelMinSenders,
      long funnelLargeGoldThreshold,
      double funnelOneWayRatio,
      int minClusterSize) {
    if (syncWindowMs <= 0L) {
      throw new IllegalArgumentException("syncWindowMs must be > 0");
    }
    requireFiniteInRange(maxNetworkBonus, 0.0, DEFAULT_MAX_NETWORK_BONUS, "maxNetworkBonus");
    requireFiniteInRange(minAvgBotLikelihood, 0.0, 1.0, "minAvgBotLikelihood");
    requireFiniteInRange(minSyncRatio, 0.0, 1.0, "minSyncRatio");
    requireFiniteNonNegative(highEntropyHumanFloorBits, "highEntropyHumanFloorBits");
    requireFiniteInRange(funnelOneWayRatio, 0.0, 1.0, "funnelOneWayRatio");
    this.syncWindowMs = syncWindowMs;
    this.minSyncHits = Math.max(1, minSyncHits);
    this.minSyncRatio = minSyncRatio;
    this.minAvgBotLikelihood = minAvgBotLikelihood;
    this.highEntropyHumanFloorBits = highEntropyHumanFloorBits;
    this.maxNetworkBonus = maxNetworkBonus;
    this.funnelMinSenders = Math.max(2, funnelMinSenders);
    this.funnelLargeGoldThreshold = Math.max(1L, funnelLargeGoldThreshold);
    this.funnelOneWayRatio = funnelOneWayRatio;
    this.minClusterSize = Math.max(2, minClusterSize);
  }

  public static L119CybercafeGuardPolicy defaults() {
    return new L119CybercafeGuardPolicy(
        DEFAULT_SYNC_WINDOW_MS,
        DEFAULT_MIN_SYNC_HITS,
        DEFAULT_MIN_SYNC_RATIO,
        DEFAULT_MIN_AVG_BOT_LIKELIHOOD,
        DEFAULT_HIGH_ENTROPY_HUMAN_FLOOR_BITS,
        DEFAULT_MAX_NETWORK_BONUS,
        DEFAULT_FUNNEL_MIN_SENDERS,
        DEFAULT_FUNNEL_LARGE_GOLD_THRESHOLD,
        DEFAULT_FUNNEL_ONE_WAY_RATIO,
        DEFAULT_MIN_CLUSTER_SIZE);
  }

  public long syncWindowMs() {
    return syncWindowMs;
  }

  public int minSyncHits() {
    return minSyncHits;
  }

  public double minSyncRatio() {
    return minSyncRatio;
  }

  public double minAvgBotLikelihood() {
    return minAvgBotLikelihood;
  }

  public double highEntropyHumanFloorBits() {
    return highEntropyHumanFloorBits;
  }

  public double maxNetworkBonus() {
    return maxNetworkBonus;
  }

  public int funnelMinSenders() {
    return funnelMinSenders;
  }

  public long funnelLargeGoldThreshold() {
    return funnelLargeGoldThreshold;
  }

  public double funnelOneWayRatio() {
    return funnelOneWayRatio;
  }

  public int minClusterSize() {
    return minClusterSize;
  }

  /**
   * Computes auxiliary network/device bonus strictly capped at {@link #maxNetworkBonus()} (0.10).
   * Network features NEVER trigger edge creation on their own.
   */
  public double computeNetworkBonus(AccountProfile a, AccountProfile b) {
    if (a == null || b == null) {
      return 0.0;
    }
    double bonus = 0.0;
    if (isSameExactIp(a.remoteIp(), b.remoteIp())) {
      bonus += DEFAULT_SAME_IP_BONUS + DEFAULT_SAME_SUBNET_BONUS;
    } else if (isSameSubnet24(a.remoteIp(), b.remoteIp())) {
      bonus += DEFAULT_SAME_SUBNET_BONUS;
    }
    if (!a.deviceHash().isEmpty() && a.deviceHash().equals(b.deviceHash())) {
      bonus += DEFAULT_SAME_DEVICE_BONUS;
    }
    return Math.min(maxNetworkBonus, bonus);
  }

  /**
   * Evaluates Guardrail 1 (no pure network edge) and Guardrail 2 (dual-channel sync & gold-funnel
   * gating).
   */
  public EdgeGateDecision evaluateEdgeGate(
      BehaviorFingerprint a,
      BehaviorFingerprint b,
      double syncRatio,
      boolean hasSyncBurst,
      boolean hasGoldFunnel,
      double networkBonus) {
    boolean strongActiveSync =
        hasSyncBurst && Double.isFinite(syncRatio) && syncRatio >= DEFAULT_STRONG_SYNC_OVERRIDE_RATIO;
    return evaluateEdgeGate(
        a, b, syncRatio, hasSyncBurst, hasGoldFunnel, networkBonus, strongActiveSync);
  }

  /**
   * Evaluates dual-channel gating with explicit client-active strong-sync signal to block
   * random-delay master-controller bypasses without weakening server-broadcast protection.
   */
  public EdgeGateDecision evaluateEdgeGate(
      BehaviorFingerprint a,
      BehaviorFingerprint b,
      double syncRatio,
      boolean hasSyncBurst,
      boolean hasGoldFunnel,
      double networkBonus,
      boolean strongActiveSync) {
    Objects.requireNonNull(a, "fingerprint a");
    Objects.requireNonNull(b, "fingerprint b");
    if (!Double.isFinite(syncRatio)) {
      throw new IllegalArgumentException("syncRatio must be finite");
    }
    if (!Double.isFinite(networkBonus)) {
      throw new IllegalArgumentException("networkBonus must be finite");
    }
    double clampedBonus = Math.min(maxNetworkBonus, Math.max(0.0, networkBonus));
    double avgBotLikelihood = (a.botLikelihood() + b.botLikelihood()) * 0.5;

    if (!hasSyncBurst && !hasGoldFunnel) {
      return EdgeGateDecision.reject(
          "NO_BEHAVIORAL_TRIGGER", avgBotLikelihood, syncRatio, clampedBonus);
    }

    String syncReject = null;
    if (hasSyncBurst) {
      syncReject = evaluateSyncChannel(a, b, syncRatio, avgBotLikelihood, strongActiveSync);
      if (syncReject == null) {
        return EdgeGateDecision.accept(avgBotLikelihood, syncRatio, clampedBonus);
      }
    }

    if (hasGoldFunnel) {
      String funnelReject = evaluateGoldFunnelChannel(a, b, avgBotLikelihood);
      if (funnelReject == null) {
        return EdgeGateDecision.accept(avgBotLikelihood, syncRatio, clampedBonus);
      }
      if (syncReject == null) {
        return EdgeGateDecision.reject(funnelReject, avgBotLikelihood, syncRatio, clampedBonus);
      }
    }

    return EdgeGateDecision.reject(syncReject, avgBotLikelihood, syncRatio, clampedBonus);
  }

  private String evaluateSyncChannel(
      BehaviorFingerprint a,
      BehaviorFingerprint b,
      double syncRatio,
      double avgBotLikelihood,
      boolean strongActiveSync) {
    if (syncRatio < minSyncRatio) {
      return "LOW_SYNC_RATIO";
    }
    if (strongActiveSync && syncRatio >= DEFAULT_STRONG_SYNC_OVERRIDE_RATIO) {
      return null;
    }
    if (isHighEntropyHumanPair(a, b)) {
      return "HIGH_ENTROPY_HUMAN_PAIR";
    }
    if (avgBotLikelihood < minAvgBotLikelihood) {
      return "LOW_BOT_LIKELIHOOD";
    }
    return null;
  }

  private String evaluateGoldFunnelChannel(
      BehaviorFingerprint a, BehaviorFingerprint b, double avgBotLikelihood) {
    if (isHighEntropyHumanPair(a, b)) {
      return "HIGH_ENTROPY_HUMAN_PAIR";
    }
    boolean aSparse = a.actionCount() < L119BehaviorSignalExtractor.MIN_ACTIONS_FOR_SIGNAL;
    boolean bSparse = b.actionCount() < L119BehaviorSignalExtractor.MIN_ACTIONS_FOR_SIGNAL;
    double effectiveLikelihood =
        (aSparse != bSparse)
            ? Math.max(a.botLikelihood(), b.botLikelihood())
            : avgBotLikelihood;
    if (effectiveLikelihood < minAvgBotLikelihood) {
      return "LOW_BOT_LIKELIHOOD";
    }
    return null;
  }

  private boolean isHighEntropyHumanPair(BehaviorFingerprint a, BehaviorFingerprint b) {
    return a.iaiEntropyBits() > highEntropyHumanFloorBits
        && b.iaiEntropyBits() > highEntropyHumanFloorBits;
  }

  private static void requireFiniteInRange(double value, double min, double max, String name) {
    if (!Double.isFinite(value) || value < min || value > max) {
      throw new IllegalArgumentException(name + " must be finite and within [" + min + ", " + max + "]");
    }
  }

  private static void requireFiniteNonNegative(double value, String name) {
    if (!Double.isFinite(value) || value < 0.0) {
      throw new IllegalArgumentException(name + " must be finite and >= 0");
    }
  }

  public static boolean isSameExactIp(String ipA, String ipB) {
    return isValidAddress(ipA) && isValidAddress(ipB) && ipA.equals(ipB);
  }

  public static boolean isSameSubnet24(String ipA, String ipB) {
    String subnetA = extractIpv4Subnet24(ipA);
    String subnetB = extractIpv4Subnet24(ipB);
    return !subnetA.isEmpty() && subnetA.equals(subnetB);
  }

  public static String extractIpv4Subnet24(String ip) {
    if (!isValidAddress(ip)) {
      return "";
    }
    String[] parts = ip.split("\\.");
    if (parts.length != 4) {
      return "";
    }
    return parts[0] + "." + parts[1] + "." + parts[2];
  }

  private static boolean isValidAddress(String ip) {
    return ip != null && !ip.isBlank() && !"unknown".equalsIgnoreCase(ip.trim());
  }
}
