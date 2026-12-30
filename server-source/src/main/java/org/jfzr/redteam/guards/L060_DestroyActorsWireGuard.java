// 【模块职责】为 0x8C56 DestroyActors 协议提供独立无状态的序列号硬上限裁剪、房间归属过滤与有界日志摘要。
// 【上游入口与下游输出】次日接线后由 StageCombatWire.buildDestroyActorsReply 调用；输出受控条数、已去重序列号数组与有界摘要文本。
// 【线程模型与不变量】无状态 final 工具类、零外部依赖、天然线程安全；单包序列号上限 64、应答上限 272 字节、日志摘要上限 16 条。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更常量或裁剪逻辑后，运行 runSelfTest() 与 L060_DestroyActorsAmplificationFuzzTest 回归。

package org.jfzr.redteam.guards;

import java.util.Arrays;
import java.util.function.IntPredicate;

/**
 * 0x8C56 (DestroyActors) -> 0xF7C0 协议放大防御胶囊。
 *
 * <p>严格限制单帧可回显与记录的销毁序列号数量，防止恶意客户端在单帧 65,535 字节载荷中塞入上万个伪造序列号触发
 * 应答放大与单行巨型 INFO 日志洪泛。
 */
public final class L060_DestroyActorsWireGuard {

  /** 单帧 0x8C56 允许处理与回显的最大销毁序列号数量。 */
  public static final int MAX_DESTROY_SERIALS_PER_PACKET = 64;

  /** 单条 INFO 日志摘要最多输出的序列号数量，超出部分折叠为 {@code ... (+N more)}。 */
  public static final int MAX_LOGGED_SERIALS = 16;

  /** 合法 0x8C56 载荷最小字节长度（与 StageCombatWire 基线保持一致）。 */
  public static final int MIN_DESTROY_PAYLOAD_BYTES = 12;

  /** 0xF7C0 确认应答最大字节长度：16 字节包头尾 + 64 * 4 字节序列号。 */
  public static final int MAX_REPLY_BYTES = 272;

  private static final int REPLY_FRAMING_BYTES = 16;

  private L060_DestroyActorsWireGuard() {}

  /**
   * 对客户端声明的销毁数量与载荷实际可容纳序列号数执行防溢出裁剪并封顶至 {@link #MAX_DESTROY_SERIALS_PER_PACKET}。
   *
   * @param declaredCount 客户端包头声明的无符号 32 位数量（由 {@link Integer#toUnsignedLong(int)} 传入）
   * @param payloadAvailableSerials 按载荷长度计算出的可用序列号槽位数（可能为负值）
   * @return 落在 {@code [0, MAX_DESTROY_SERIALS_PER_PACKET]} 区间内的安全数量
   */
  public static int clampDestroyedCount(long declaredCount, int payloadAvailableSerials) {
    if (declaredCount <= 0L || payloadAvailableSerials <= 0) {
      return 0;
    }
    int cappedSlots = Math.min(payloadAvailableSerials, MAX_DESTROY_SERIALS_PER_PACKET);
    return (int) Math.min(declaredCount, (long) cappedSlots);
  }

  /**
   * 按原始顺序去重、过滤非当前房间归属实体，并封顶至 {@link #MAX_DESTROY_SERIALS_PER_PACKET} 条。
   *
   * <p>若 {@code roomEntityPredicate} 为 {@code null}，采取 fail-closed 策略返回空数组。
   *
   * @param candidateSerials 候选销毁序列号数组
   * @param roomEntityPredicate 房间实体归属判定谓词
   * @return 去重、归属有效且长度不超过 64 的序列号数组
   */
  public static int[] filterRoomOwnedSerials(
      int[] candidateSerials, IntPredicate roomEntityPredicate) {
    if (candidateSerials == null || candidateSerials.length == 0 || roomEntityPredicate == null) {
      return new int[0];
    }
    int[] accepted = new int[Math.min(candidateSerials.length, MAX_DESTROY_SERIALS_PER_PACKET)];
    int count = 0;
    for (int serial : candidateSerials) {
      if (count >= MAX_DESTROY_SERIALS_PER_PACKET) {
        break;
      }
      if (!roomEntityPredicate.test(serial) || containsBefore(accepted, count, serial)) {
        continue;
      }
      accepted[count++] = serial;
    }
    return Arrays.copyOf(accepted, count);
  }

  /**
   * 格式化有界序列号日志摘要，最多输出前 {@link #MAX_LOGGED_SERIALS} 个序列号，超出部分追加 {@code ... (+N more)}。
   *
   * @param serials 待展示的序列号数组（可为 {@code null}）
   * @param totalCount 总序列号数量（用于标注被省略的真实总数）
   * @return 长度严格有界的单行日志摘要
   */
  public static String formatBoundedSerialSummary(int[] serials, int totalCount) {
    int safeTotal = Math.max(0, totalCount);
    if (serials == null || serials.length == 0) {
      return safeTotal > 0 ? "... (+" + safeTotal + " more)" : "";
    }
    int limit = Math.min(serials.length, MAX_LOGGED_SERIALS);
    int effectiveTotal = Math.max(safeTotal, serials.length);
    StringBuilder summary = new StringBuilder(limit * 12 + 24);
    for (int i = 0; i < limit; i++) {
      if (i > 0) {
        summary.append(',');
      }
      summary.append(serials[i]);
    }
    int omitted = effectiveTotal - limit;
    if (omitted > 0) {
      summary.append(" ... (+").append(omitted).append(" more)");
    }
    return summary.toString();
  }

  /**
   * 内置确定性自检入口，校验常量不变量、裁剪防溢出、去重过滤与日志摘要边界。
   *
   * @return 全部断言通过时返回 {@code true}；否则抛出 {@link AssertionError}
   */
  public static boolean runSelfTest() {
    require(
        MAX_REPLY_BYTES == REPLY_FRAMING_BYTES + MAX_DESTROY_SERIALS_PER_PACKET * 4,
        "MAX_REPLY_BYTES must equal 16 + 64 * 4");
    verifyClampSelfTest();
    verifyFilterSelfTest();
    verifySummarySelfTest();
    return true;
  }

  private static void verifyClampSelfTest() {
    require(clampDestroyedCount(-1L, 10) == 0, "negative declaredCount must clamp to 0");
    require(clampDestroyedCount(10L, -3) == 0, "negative available slots must clamp to 0");
    require(clampDestroyedCount(0xFFFFFFFFL, 10_000) == 64, "u32 max must cap at 64");
    require(clampDestroyedCount(Long.MAX_VALUE, 100) == 64, "Long.MAX_VALUE must cap at 64");
    require(clampDestroyedCount(64L, 64) == 64, "legal 64 serials must not be truncated");
    require(clampDestroyedCount(12L, 40) == 12, "legal 12 serials must be preserved");
  }

  private static void verifyFilterSelfTest() {
    int[] candidates = new int[100];
    for (int i = 0; i < candidates.length; i++) {
      candidates[i] = i < 10 ? 1001 : 2000 + i;
    }
    int[] filtered = filterRoomOwnedSerials(candidates, s -> s >= 1000 && s != 2015);
    require(filtered.length == MAX_DESTROY_SERIALS_PER_PACKET, "filtered length must cap at 64");
    require(filtered[0] == 1001 && filtered[1] == 2010, "dedup must preserve first-seen order");
    require(filterRoomOwnedSerials(candidates, null).length == 0, "null predicate must fail closed");
  }

  private static void verifySummarySelfTest() {
    int[] exact = new int[] {1, 2, 3};
    require("1,2,3".equals(formatBoundedSerialSummary(exact, 3)), "exact summary mismatch");
    int[] large = new int[20];
    for (int i = 0; i < large.length; i++) {
      large[i] = i + 1;
    }
    String bounded = formatBoundedSerialSummary(large, 10_000);
    require(bounded.endsWith("... (+9984 more)"), "bounded summary suffix mismatch: " + bounded);
    require(!bounded.contains(",17"), "summary must not log serials beyond MAX_LOGGED_SERIALS");
  }

  private static boolean containsBefore(int[] values, int length, int target) {
    for (int i = 0; i < length; i++) {
      if (values[i] == target) {
        return true;
      }
    }
    return false;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L060_DestroyActorsWireGuard self-test failed: " + message);
    }
  }
}
