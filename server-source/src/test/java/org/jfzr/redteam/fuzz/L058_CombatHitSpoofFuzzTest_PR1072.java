/* 【模块职责】针对 VULN-5（OP_DEADLY_GAUGE 零战斗/高频刷满觉醒槽）验证 L058_DeadlyGaugeGuard 拦截率与合法充能兼容性。
 * 【上游入口与下游输出】独立 main 入口直接驱动 L058_DeadlyGaugeGuard，无数据库或网络依赖。
 * 【线程模型与不变量】每个用例独立清理角色配额桶；模糊测试验证服务端能量永不超过已授命中配额与觉醒上限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改 L058_DeadlyGaugeGuard 阈值时同步核对本套件的正反例与边界断言。
 */

package org.jfzr.redteam.fuzz;

import java.util.SplittableRandom;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L058_DeadlyGaugeGuard;
import org.jfzr.redteam.guards.L058_DeadlyGaugeGuard.RejectReason;
import org.jfzr.redteam.guards.L058_DeadlyGaugeGuard.ValidationResult;

public final class L058_CombatHitSpoofFuzzTest_PR1072 {
  private static final long MAX_GAUGE = 1000L;
  private static final long MS = 1_000_000L;
  private static final long SEC = 1_000_000_000L;

  private L058_CombatHitSpoofFuzzTest_PR1072() {}

  public static void main(String[] args) {
    L058_DeadlyGaugeGuard.clearAll();
    try {
      testVuln5ZeroCombatTenStepBurstBlocked();
      testHighFrequencyFloodTriggersRiskFlag();
      testWindowGainCapEnforcedAndRecovers();
      testLegitimateCombatHitProgressiveCharge();
      testAwakeningConsumptionAndBoundaryChecks();
      testQuotaTtlExpiryAndClearLifecycle();
      testDeterministicSpoofFuzzInvariant();
      System.out.println(
          "L058_CombatHitSpoofFuzzTest PASS: vuln5_10step=BLOCKED flood=FLAGGED"
              + " window_cap=OK legit_charge=OK lifecycle=OK fuzz=OK");
    } finally {
      L058_DeadlyGaugeGuard.clearAll();
    }
  }

  /** VULN-5 核心复现：零战斗状态下原地连发 10 次 +100 上报，必须 100% 拦截且最终能量保持 0。 */
  private static void testVuln5ZeroCombatTenStepBurstBlocked() {
    // 场景 A：外挂盲发 100..1000（原 VULN-5 探针序列），首包缺配额，后续因服务端保持 0 触发超步长拦截
    int charA = 58001;
    L058_DeadlyGaugeGuard.clear(charA);
    long serverGaugeA = 0L;
    long now = 10 * SEC;
    for (int step = 1; step <= 10; step++) {
      long spoofedNew = step * 100L;
      ValidationResult result =
          L058_DeadlyGaugeGuard.validateAndConsume(
              charA, serverGaugeA, spoofedNew, MAX_GAUGE, now);
      require(!result.allowed(), "零战斗盲爬第 " + step + " 步必须被拒绝");
      require(result.acceptedGauge() == 0L, "被拒后服务端能量必须保持 0");
      require(result.consumedQuota() == 0L, "被拒上报不得核销配额");
      require(result.riskFlagged(), "零战斗刷槽必须触发风控标记");
      require(!result.fairPlaySignal().allowedEvent(), "风控信号必须为非 OK");
      RejectReason expected =
          step == 1 ? RejectReason.INSUFFICIENT_HIT_QUOTA : RejectReason.STEP_EXCEEDED;
      require(result.rejectReason() == expected, "第 " + step + " 步拒绝原因不符: " + result.rejectReason());
      serverGaugeA = result.acceptedGauge();
      now += 5 * MS;
    }
    require(serverGaugeA == 0L, "零战斗 10 连发后最终觉醒能量必须维持 0");

    // 场景 B：外挂按服务端当前值持续连发 +100（毫秒级间隔），首包缺配额，后续命中间隔频控
    int charB = 58011;
    L058_DeadlyGaugeGuard.clear(charB);
    long serverGaugeB = 0L;
    for (int step = 1; step <= 10; step++) {
      ValidationResult result =
          L058_DeadlyGaugeGuard.validateAndConsume(
              charB, serverGaugeB, serverGaugeB + 100L, MAX_GAUGE, now);
      require(!result.allowed(), "零战斗高频 +100 第 " + step + " 步必须被拒绝");
      require(result.acceptedGauge() == 0L, "被拒后服务端能量必须保持 0");
      require(result.riskFlagged(), "零战斗高频刷槽必须触发风控标记");
      RejectReason expected =
          step == 1 ? RejectReason.INSUFFICIENT_HIT_QUOTA : RejectReason.RATE_LIMIT_INTERVAL;
      require(result.rejectReason() == expected, "高频第 " + step + " 步拒绝原因不符: " + result.rejectReason());
      serverGaugeB = result.acceptedGauge();
      now += 5 * MS;
    }
    require(serverGaugeB == 0L, "高频零战斗 10 连发后最终觉醒能量必须维持 0");
  }

  /** 高频超速刷包：即使预注入了合法命中配额，间隔低于 100ms 的连发也必须 100% 触发风控且不消耗配额。 */
  private static void testHighFrequencyFloodTriggersRiskFlag() {
    int charId = 58002;
    L058_DeadlyGaugeGuard.clear(charId);
    long now = 20 * SEC;

    for (int i = 0; i < 6; i++) {
      L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    }
    long initialQuota = L058_DeadlyGaugeGuard.availableQuota(charId, now);
    require(initialQuota == L058_DeadlyGaugeGuard.MAX_STORED_QUOTA, "预注入配额应达到桶上限");

    ValidationResult first =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 0L, 50L, MAX_GAUGE, now);
    require(first.allowed() && first.acceptedGauge() == 50L, "首包合法充能应放行");
    long quotaAfterFirst = first.remainingQuota();

    for (int burst = 1; burst <= 5; burst++) {
      now += 15 * MS;
      ValidationResult flood =
          L058_DeadlyGaugeGuard.validateAndConsume(charId, 50L, 100L, MAX_GAUGE, now);
      require(!flood.allowed(), "高频超速包必须被拒");
      require(flood.rejectReason() == RejectReason.RATE_LIMIT_INTERVAL, "拒绝原因应为间隔频控");
      require(flood.riskFlagged(), "高频超速包必须触发风控");
      require(flood.fairPlaySignal().kind() == Signal.Kind.RATE, "频控信号类型应为 RATE");
      require(flood.remainingQuota() == quotaAfterFirst, "被频控拦截时不得扣减合法配额");
    }
  }

  /** 单位时间窗上限：1 秒内累计增量超过 250 时触发窗口限流，跨窗后恢复正常充能。 */
  private static void testWindowGainCapEnforcedAndRecovers() {
    int charId = 58003;
    L058_DeadlyGaugeGuard.clear(charId);
    long now = 30 * SEC;

    for (int i = 0; i < 10; i++) {
      L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    }
    ValidationResult r1 =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 0L, 100L, MAX_GAUGE, now);
    require(r1.allowed() && r1.acceptedGauge() == 100L, "窗内第 1 步 +100 应放行");

    now += 150 * MS;
    ValidationResult r2 =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 100L, 200L, MAX_GAUGE, now);
    require(r2.allowed() && r2.acceptedGauge() == 200L, "窗内第 2 步 +100 应放行");

    now += 150 * MS;
    ValidationResult r3 =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 200L, 300L, MAX_GAUGE, now);
    require(!r3.allowed(), "1 秒内超过 250 上限的第 3 步 +100 必须被拒");
    require(r3.rejectReason() == RejectReason.RATE_LIMIT_WINDOW_CAP, "应返回窗口上限原因");
    require(r3.riskFlagged(), "窗口超限应触发风控");

    now += 1_050 * MS;
    L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    ValidationResult r4 =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 200L, 300L, MAX_GAUGE, now);
    require(r4.allowed() && r4.acceptedGauge() == 300L, "新时间窗开始后合法充能应恢复放行");
  }

  /** 正常战斗命中对照：服务端命中注入配额，客户端按合理节奏渐进同步至 1000 满槽 100% 放行。 */
  private static void testLegitimateCombatHitProgressiveCharge() {
    int charId = 58004;
    L058_DeadlyGaugeGuard.clear(charId);
    long serverGauge = 0L;
    long now = 40 * SEC;

    for (int cycle = 0; cycle < 20; cycle++) {
      L058_DeadlyGaugeGuard.recordCombatHit(charId, 18_000.0, now);
      long target = serverGauge + 50L;
      ValidationResult result =
          L058_DeadlyGaugeGuard.validateAndConsume(charId, serverGauge, target, MAX_GAUGE, now);
      require(result.allowed(), "合法命中后的第 " + (cycle + 1) + " 次 +50 必须 100% 放行");
      require(!result.riskFlagged(), "合法充能不得触发风控标记");
      require(result.fairPlaySignal().allowedEvent(), "合法充能风控信号必须为 OK");
      require(result.consumedQuota() == 50L, "应精确核销 50 配额");
      serverGauge = result.acceptedGauge();
      now += 250 * MS;
    }

    require(serverGauge == MAX_GAUGE, "正常连招命中应顺利充能至满槽 1000");
  }

  /** 原版技能消耗/下降与越界/超步长校验：不阻断觉醒释放消耗，严格拦截超步长与越界值。 */
  private static void testAwakeningConsumptionAndBoundaryChecks() {
    int charId = 58005;
    L058_DeadlyGaugeGuard.clear(charId);
    long now = 50 * SEC;

    ValidationResult consume =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 1000L, 0L, MAX_GAUGE, now);
    require(consume.allowed() && consume.acceptedGauge() == 0L, "觉醒技能消耗下降无需命中配额");
    require(!consume.riskFlagged(), "正常消耗不得触发风控");

    L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    ValidationResult bigStep =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 0L, 101L, MAX_GAUGE, now);
    require(!bigStep.allowed() && bigStep.rejectReason() == RejectReason.STEP_EXCEEDED, "单步 >100 必须拦截");
    require(bigStep.riskFlagged(), "单步超限应触发风控");

    ValidationResult overflow =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 950L, 1050L, MAX_GAUGE, now + 200 * MS);
    require(!overflow.allowed() && overflow.rejectReason() == RejectReason.INVALID_GAUGE_RANGE, "超过上限必须拦截");
    require(overflow.riskFlagged(), "越界上报应触发风控");

    ValidationResult badChar =
        L058_DeadlyGaugeGuard.validateAndConsume(0, 0L, 50L, MAX_GAUGE, now);
    require(!badChar.allowed() && badChar.rejectReason() == RejectReason.INVALID_CHARACTER, "无效角色 ID 应拒绝");
  }

  /** 配额 TTL 过期与切图/登出 clear(charId) 生命周期校验。 */
  private static void testQuotaTtlExpiryAndClearLifecycle() {
    int charId = 58006;
    L058_DeadlyGaugeGuard.clear(charId);
    long now = 60 * SEC;

    L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, now);
    require(L058_DeadlyGaugeGuard.availableQuota(charId, now) == 50L, "命中后应获得 50 配额");

    long afterTtl = now + L058_DeadlyGaugeGuard.QUOTA_TTL_NANOS + 1L;
    ValidationResult stale =
        L058_DeadlyGaugeGuard.validateAndConsume(charId, 0L, 50L, MAX_GAUGE, afterTtl);
    require(!stale.allowed() && stale.rejectReason() == RejectReason.INSUFFICIENT_HIT_QUOTA, "脱战超时配额必须失效");
    require(stale.riskFlagged(), "脱战超时刷槽应触发风控");

    L058_DeadlyGaugeGuard.recordCombatHit(charId, 20_000.0, afterTtl);
    require(L058_DeadlyGaugeGuard.availableQuota(charId, afterTtl) == 50L, "重新命中应刷新配额");
    L058_DeadlyGaugeGuard.clear(charId);
    require(L058_DeadlyGaugeGuard.availableQuota(charId, afterTtl) == 0L, "clear(charId) 后配额必须清零释放");
  }

  /** 确定性模糊测试：随机混合合法命中、高频伪造、越界与重置，验证能量守恒不变量。 */
  private static void testDeterministicSpoofFuzzInvariant() {
    int charId = 58007;
    L058_DeadlyGaugeGuard.clear(charId);
    SplittableRandom rng = new SplittableRandom(0x5800_CAFE_1234L);
    long now = 100 * SEC;
    long serverGauge = 0L;
    long totalEarnedQuota = 0L;
    long totalAcceptedGain = 0L;

    for (int i = 0; i < 1000; i++) {
      now += rng.nextLong(1L, 300L) * MS;
      int op = rng.nextInt(10);
      if (op < 3) {
        double dmg = rng.nextDouble(-500.0, 25_000.0);
        long before = L058_DeadlyGaugeGuard.availableQuota(charId, now);
        L058_DeadlyGaugeGuard.recordCombatHit(charId, dmg, now);
        long after = L058_DeadlyGaugeGuard.availableQuota(charId, now);
        if (after > before) {
          totalEarnedQuota += (after - before);
        }
        continue;
      }
      long reported = rng.nextLong(-50L, MAX_GAUGE + 200L);
      ValidationResult res =
          L058_DeadlyGaugeGuard.validateAndConsume(charId, serverGauge, reported, MAX_GAUGE, now);
      if (res.allowed() && res.acceptedGauge() > serverGauge) {
        totalAcceptedGain += (res.acceptedGauge() - serverGauge);
      }
      serverGauge = res.acceptedGauge();
      require(serverGauge >= 0L && serverGauge <= MAX_GAUGE, "模糊测试服务端能量越界: " + serverGauge);
      require(
          totalAcceptedGain <= totalEarnedQuota,
          "能量守恒破坏: acceptedGain=" + totalAcceptedGain + " > earnedQuota=" + totalEarnedQuota);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L058_CombatHitSpoofFuzzTest FAILED: " + message);
    }
  }
}
