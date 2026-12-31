/* 【模块职责】封装自动对战双盲揭示门控、服务端熵混合战斗种子与账号级金币上限守卫。
 * 【上游入口与下游输出】供 CardSelection、AutoBattleRooms 与 RoomSql 接线调用；纯计算输出布尔判定、种子与截断金币。
 * 【线程模型与不变量】无共享可变状态，SecureRandom 线程安全；仅双方就位才揭示阵位，非排位或超额必返回 0 金币。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保持确定性复现契约（同入参同输出），接线时落盘 serverNonce；改后运行 L073_AutoBattleFairnessGuardTest。
 */

package org.jfzr.redteam.guards;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;

public final class L073_AutoBattleFairnessGuard {
  private static final byte[] SEED_DOMAIN =
      "JFZR-L073-AUTOBATTLE-SEED-V1".getBytes(StandardCharsets.UTF_8);
  private static final SecureRandom SERVER_ENTROPY = new SecureRandom();
  private static final HexFormat LOWER_HEX = HexFormat.of();

  private L073_AutoBattleFairnessGuard() {}

  /**
   * 仅当房主与客方均已锁定最终阵位（POSITIONED）后，才允许向客户端揭示对手阵位。
   */
  public static boolean shouldRevealOpponentPositions(
      boolean hostPositioned, boolean guestPositioned) {
    return hostPositioned && guestPositioned;
  }

  /**
   * 按双盲门控过滤对手阵位列表：未满足双方就位时返回空列表掩码态。
   */
  public static <T> List<T> filterOpponentPositions(
      List<T> opponentPositions, boolean hostPositioned, boolean guestPositioned) {
    if (!shouldRevealOpponentPositions(hostPositioned, guestPositioned)
        || opponentPositions == null
        || opponentPositions.isEmpty()) {
      return List.of();
    }
    return List.copyOf(opponentPositions);
  }

  /**
   * 生成 64 位服务端不可预测随机熵，调用方应随战斗记录落盘以保障战报可复现。
   */
  public static long nextServerNonce() {
    return SERVER_ENTROPY.nextLong();
  }

  /**
   * 将确定性布局哈希与服务端 64 位随机 nonce 经 SHA-256 域隔离混合，防止离线穷举种子。
   * 相同 (baseHash, serverNonce) 输入恒产出相同种子，确保携带 nonce 的战报完全可复现。
   */
  public static long deriveUnpredictableSeed(long baseHash, long serverNonce) {
    MessageDigest digest = sha256();
    digest.update(SEED_DOMAIN);
    ByteBuffer buf = ByteBuffer.allocate(Long.BYTES * 2);
    buf.putLong(baseHash).putLong(serverNonce);
    byte[] hash = digest.digest(buf.array());
    return ByteBuffer.wrap(hash, 0, Long.BYTES).getLong();
  }

  /**
   * 为 AutoBattleRooms.computeSeed 提供 32 位十六进制（128 位摘要）服务端熵混合种子。
   */
  public static String deriveUnpredictableSeedHex(String deterministicInput, long serverNonce) {
    MessageDigest digest = sha256();
    digest.update(SEED_DOMAIN);
    if (deterministicInput != null) {
      digest.update(deterministicInput.getBytes(StandardCharsets.UTF_8));
    }
    ByteBuffer nonceBuf = ByteBuffer.allocate(Long.BYTES);
    nonceBuf.putLong(serverNonce);
    byte[] hash = digest.digest(nonceBuf.array());
    return LOWER_HEX.formatHex(hash, 0, 16);
  }

  /**
   * 计算账号维度当日受限金币奖励：非排位局强制返回 0，排位局按账号剩余日额度截断且防负数/溢出。
   */
  public static long computeCappedRewardGold(
      boolean rated, long accountTodayGold, long dailyCap, long requestedGold) {
    if (!rated || dailyCap <= 0L || requestedGold <= 0L) {
      return 0L;
    }
    if (accountTodayGold < 0L || accountTodayGold >= dailyCap) {
      return 0L;
    }
    long remaining = dailyCap - accountTodayGold;
    return Math.min(requestedGold, remaining);
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException unreachable) {
      throw new IllegalStateException("SHA-256 unavailable", unreachable);
    }
  }
}
