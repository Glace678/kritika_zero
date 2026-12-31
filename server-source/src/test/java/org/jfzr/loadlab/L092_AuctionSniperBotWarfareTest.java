// 【模块职责】验证 L092 拍卖行操作码级限流胶囊在单账号超频、同 IP 20 连接聚合、正常玩家突发、内存回收及 20 台 8ms 扫货并发对抗下的表现。
// 【上游入口与下游输出】独立 main 入口直接调用 L092_AuctionRateLimitGuard 与 FairPlayEnforcementEngine，断言 100% 脚本拦截与 0% 正常玩家误杀。
// 【线程模型与不变量】并发对抗用例使用固定线程池与发令栅栏，使用确定性虚拟时间与真实并发双验证，不触碰外部数据库或存量文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L092_AuctionRateLimitGuard 阈值或清理策略后编译并执行本测试类。

package org.jfzr.loadlab;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.Signal;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.AuctionOp;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.Config;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.Decision;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.DenyReason;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.RateSpec;
import org.jfzr.redteam.guards.L092_AuctionRateLimitGuard.ViolationEvent;

public final class L092_AuctionSniperBotWarfareTest {
  private static int assertions;

  private L092_AuctionSniperBotWarfareTest() {}

  private static void check(boolean cond, String message) {
    if (!cond) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    testOpcodeResolution();
    testSingleAccountOverFrequency();
    testCurrencyValidationCompatibility();
    testSameIpTwentyConnectionAggregation();
    testNormalPlayerBurstTolerance();
    testIdleBucketEvictionAndBoundedCapacity();
    testFairPlayViolationCallbackLinkage();
    testTwentySub10msSniperBotsVsNormalPlayersWarfare();
    System.out.println("L092_AuctionSniperBotWarfareTest PASS (" + assertions + " assertions)");
  }

  private static void testOpcodeResolution() {
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x4498).orElse(null) == AuctionOp.SEARCH, "0x4498 -> SEARCH");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x5D37).orElse(null) == AuctionOp.SEARCH, "0x5D37 -> SEARCH");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0xB1CA).orElse(null) == AuctionOp.SEARCH, "0xB1CA -> SEARCH");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x3894).orElse(null) == AuctionOp.SEARCH, "0x3894 -> SEARCH");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x7373).orElse(null) == AuctionOp.LIST, "0x7373 -> LIST");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x3356).orElse(null) == AuctionOp.BUYOUT, "0x3356 -> BUYOUT");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x9E6C).orElse(null) == AuctionOp.CANCEL, "0x9E6C -> CANCEL");
    check(L092_AuctionRateLimitGuard.resolveOpcode(0x12A6).isEmpty(), "非拍卖操作码不应映射");
  }

  private static void testSingleAccountOverFrequency() {
    List<ViolationEvent> events = new CopyOnWriteArrayList<>();
    L092_AuctionRateLimitGuard guard = new L092_AuctionRateLimitGuard(Config.standard(), events::add);
    long now = 10_000L;

    // 默认 SEARCH 账号突发上限为 6，第 7 次连续请求必须被单账号限流拦截
    for (int i = 0; i < 6; i++) {
      Decision d = guard.tryAcquire("sniper_solo", "10.0.1.10", AuctionOp.SEARCH, now + i * 8L);
      check(d.allowed(), "前 6 次突发检索应放行, i=" + i);
    }
    Decision denied = guard.tryAcquire("sniper_solo", "10.0.1.10", AuctionOp.SEARCH, now + 48L);
    check(!denied.allowed(), "单账号 8ms 连续超频必须被拒绝");
    check(denied.reason() == DenyReason.ACCOUNT_OP_LIMIT, "拒绝原因应为 ACCOUNT_OP_LIMIT");
    check(denied.signal().kind() == Signal.Kind.RATE, "违约信号类型应为 RATE");
    check(events.size() == 1, "应触发 1 条违约事件");

    // BUYOUT 账号突发上限为 4，第 5 次必须被拦截
    for (int i = 0; i < 4; i++) {
      Decision d = guard.tryAcquire("sniper_buy", "10.0.1.11", AuctionOp.BUYOUT, now + i * 5L);
      check(d.allowed(), "前 4 次突发买断应放行, i=" + i);
    }
    Decision deniedBuy = guard.tryAcquire("sniper_buy", "10.0.1.11", AuctionOp.BUYOUT, now + 20L);
    check(!deniedBuy.allowed() && deniedBuy.reason() == DenyReason.ACCOUNT_OP_LIMIT, "买断超频应被拦截");
  }

  private static void testCurrencyValidationCompatibility() {
    List<ViolationEvent> events = new CopyOnWriteArrayList<>();
    L092_AuctionRateLimitGuard guard = new L092_AuctionRateLimitGuard(Config.standard(), events::add);
    long now = 50_000L;

    Decision ok =
        guard.tryAcquireWithCurrency("acct_gold", "10.0.2.1", AuctionOp.BUYOUT, now, 10_000L, -2_500L, 7_500L);
    check(ok.allowed(), "账目守恒的一口价扣款应放行");

    // 账目不守恒（10000 - 2500 != 9000）必须复用 EconomyAndProtocolValidator.currency 返回 CURRENCY 违约
    Decision mismatch =
        guard.tryAcquireWithCurrency(
            "acct_gold", "10.0.2.1", AuctionOp.BUYOUT, now + 600L, 10_000L, -2_500L, 9_000L);
    check(!mismatch.allowed(), "账目不守恒必须被拒绝");
    check(mismatch.reason() == DenyReason.CURRENCY_VALIDATION, "拒绝原因应为 CURRENCY_VALIDATION");
    check(mismatch.signal().kind() == Signal.Kind.CURRENCY, "信号类型应复用 EconomyAndProtocolValidator.CURRENCY");
    check(events.size() == 1 && events.getFirst().signal().weight() == 85, "违约权重应保持 85");

    // 验证 EconomyAndProtocolValidator.MARKET 30 次突发桶在高频放宽配置下也能独立兜底触发
    EnumMap<AuctionOp, RateSpec> looseAccount = new EnumMap<>(AuctionOp.class);
    EnumMap<AuctionOp, RateSpec> looseIp = new EnumMap<>(AuctionOp.class);
    for (AuctionOp op : AuctionOp.values()) {
      looseAccount.put(op, new RateSpec(500.0, 500.0));
      looseIp.put(op, new RateSpec(500.0, 500.0));
    }
    Config looseCfg = new Config(looseAccount, looseIp, new RateSpec(1000.0, 1000.0), 60_000L, 128, 128, 64);
    L092_AuctionRateLimitGuard looseGuard = new L092_AuctionRateLimitGuard(looseCfg, null);
    int currencyDenied = 0;
    for (int i = 0; i < 35; i++) {
      Decision d =
          looseGuard.tryAcquireWithCurrency("acct_market_burst", "10.0.2.2", AuctionOp.BUYOUT, now + i, 1000L, -10L, 990L);
      if (!d.allowed() && d.reason() == DenyReason.CURRENCY_VALIDATION) {
        currencyDenied++;
      }
    }
    check(currencyDenied == 5, "EconomyAndProtocolValidator MARKET 30 突发桶应拦截第 31~35 次请求, 实测=" + currencyDenied);
  }

  private static void testSameIpTwentyConnectionAggregation() {
    L092_AuctionRateLimitGuard guard = new L092_AuctionRateLimitGuard();
    String sharedIp = "198.51.100.20";
    long baseMs = 100_000L;

    // 20 个不同小号共享同一 IP（规避 ConnectionQuota 32 连接上限），每个账号仅以 2 req/s（低于单账号 4 req/s 上限）轮询
    // 聚合速率达 40 req/s > IP SEARCH 上限 12 req/s，必须触发 IP 维度限流
    int throttledAccounts = 0;
    int ipReasonHits = 0;
    for (int bot = 0; bot < 20; bot++) {
      boolean botHit = false;
      for (int req = 0; req < 4; req++) {
        long ts = baseMs + req * 500L + bot;
        Decision d = guard.tryAcquire("alt_acct_" + bot, sharedIp, AuctionOp.SEARCH, ts);
        if (!d.allowed()) {
          botHit = true;
          if (d.reason() == DenyReason.IP_OP_LIMIT || d.reason() == DenyReason.IP_AGGREGATE_LIMIT) {
            ipReasonHits++;
          }
        }
      }
      if (botHit) {
        throttledAccounts++;
      }
    }
    check(ipReasonHits > 0, "同 IP 多小号拆分轮询必须命中 IP_OP_LIMIT 或 IP_AGGREGATE_LIMIT");
    check(throttledAccounts >= 10, "同 IP 20 连接聚合超频应大面积拦截拆号脚本, 实测=" + throttledAccounts);
  }

  private static void testNormalPlayerBurstTolerance() {
    L092_AuctionRateLimitGuard guard = new L092_AuctionRateLimitGuard();
    long now = 200_000L;
    int total = 0;
    int allowed = 0;

    // 模拟正常玩家连续 30 秒内以 1~2 req/s 翻页检索、偶尔一口价购买、上架和撤单，含短时 3 连点翻页
    for (int sec = 0; sec < 30; sec++) {
      long secBase = now + sec * 1000L;
      AuctionOp[] actions =
          sec % 5 == 0
              ? new AuctionOp[] {AuctionOp.SEARCH, AuctionOp.SEARCH, AuctionOp.BUYOUT}
              : new AuctionOp[] {AuctionOp.SEARCH, sec % 3 == 0 ? AuctionOp.LIST : AuctionOp.CANCEL};
      for (int i = 0; i < actions.length; i++) {
        Decision d = guard.tryAcquire("normal_player_1", "203.0.113.10", actions[i], secBase + i * 350L);
        total++;
        if (d.allowed()) {
          allowed++;
        }
      }
    }
    check(allowed == total, "正常玩家低频浏览与短突发应 0 误杀: " + allowed + "/" + total);
  }

  private static void testIdleBucketEvictionAndBoundedCapacity() {
    Config smallCfg =
        new Config(
            Config.standard().accountLimits(),
            Config.standard().ipOpLimits(),
            Config.standard().ipAggregateLimit(),
            5_000L,
            64,
            32,
            16);
    L092_AuctionRateLimitGuard guard = new L092_AuctionRateLimitGuard(smallCfg, null);
    long base = 300_000L;

    // 攻击者伪造 500 个随机账号与 200 个随机 IP 发起洪泛
    for (int i = 0; i < 500; i++) {
      guard.tryAcquire("spoof_acct_" + i, "192.0.2." + (i % 200), AuctionOp.SEARCH, base + i);
    }
    check(
        guard.trackedAccountCount() <= 64 + 16,
        "账号桶数量必须受有界容量保护, 实测=" + guard.trackedAccountCount());
    check(
        guard.trackedIpCount() <= 32 + 16,
        "IP 桶数量必须受有界容量保护, 实测=" + guard.trackedIpCount());

    // 超过空闲 TTL 后触发清理，空闲桶全部释放
    int evicted = guard.evictIdle(base + 20_000L);
    check(evicted > 0, "超过 idleTtlMs 后应回收空闲桶");
    check(guard.trackedAccountCount() == 0 && guard.trackedIpCount() == 0, "空闲桶回收后计数应归零");
  }

  private static void testFairPlayViolationCallbackLinkage() {
    FairPlayEnforcementEngine engine =
        new FairPlayEnforcementEngine(FairPlayEnforcementEngine.Policy.standard());
    List<FairPlayEnforcementEngine.Decision> fairPlayDecisions = new ArrayList<>();
    L092_AuctionRateLimitGuard guard =
        new L092_AuctionRateLimitGuard(
            Config.standard(),
            event -> {
              FairPlayEnforcementEngine.Decision fp =
                  engine.assessMonotonic(9001L, event.timestampMs(), event.signal());
              fairPlayDecisions.add(fp);
            });

    long now = 400_000L;
    for (int i = 0; i < 15; i++) {
      guard.tryAcquire("bot_fp", "198.51.100.99", AuctionOp.SEARCH, now + i * 8L);
    }
    check(!fairPlayDecisions.isEmpty(), "超频违约事件必须成功送达 FairPlayEnforcementEngine");
    FairPlayEnforcementEngine.Decision last = fairPlayDecisions.getLast();
    check(!last.accept(), "FairPlayEnforcementEngine 对 RATE 违约应输出 accept=false");
    check(
        last.grade().ordinal() >= FairPlayEnforcementEngine.Grade.QUARANTINE.ordinal(),
        "持续 8ms 扫货违约应升级风控等级至 QUARANTINE 及以上, 实测=" + last.grade());
  }

  private static void testTwentySub10msSniperBotsVsNormalPlayersWarfare() throws Exception {
    final int botCount = 20;
    final int normalCount = 10;
    final int botRequestsEach = 40; // 40 * 8ms = 320ms 亚 10ms 扫货冲锋
    final int normalRequestsEach = 20; // 20 次请求按 600ms 间隔（约 1.67 req/s <= 2 req/s）
    final long virtualStartMs = 1_000_000L;

    AtomicInteger violationCount = new AtomicInteger();
    L092_AuctionRateLimitGuard guard =
        new L092_AuctionRateLimitGuard(Config.standard(), ignored -> violationCount.incrementAndGet());

    ExecutorService pool = Executors.newFixedThreadPool(botCount + normalCount);
    CountDownLatch startGate = new CountDownLatch(1);
    CountDownLatch doneGate = new CountDownLatch(botCount + normalCount);

    AtomicInteger throttledBots = new AtomicInteger();
    AtomicInteger botTotalDenied = new AtomicInteger();
    AtomicInteger normalTotalAllowed = new AtomicInteger();
    AtomicInteger normalTotalDenied = new AtomicInteger();

    for (int b = 0; b < botCount; b++) {
      final int botId = b;
      // 模拟 20 台扫货脚本分 2 个代理出口 IP（每 IP 10 连接，低于 ConnectionQuota 32 上限）
      final String botIp = "198.51.100." + (1 + (botId / 10));
      final String botAcct = "sniper_bot_" + botId;
      pool.submit(
          () -> {
            try {
              startGate.await();
              boolean hitThrottle = false;
              for (int r = 0; r < botRequestsEach; r++) {
                long ts = virtualStartMs + r * 8L;
                AuctionOp op = (r % 5 == 4) ? AuctionOp.BUYOUT : AuctionOp.SEARCH;
                Decision d = guard.tryAcquire(botAcct, botIp, op, ts);
                if (!d.allowed()) {
                  hitThrottle = true;
                  botTotalDenied.incrementAndGet();
                }
              }
              if (hitThrottle) {
                throttledBots.incrementAndGet();
              }
            } catch (InterruptedException ex) {
              Thread.currentThread().interrupt();
            } finally {
              doneGate.countDown();
            }
          });
    }

    for (int p = 0; p < normalCount; p++) {
      final int playerId = p;
      final String playerIp = "203.0.113." + (50 + playerId);
      final String playerAcct = "legit_player_" + playerId;
      pool.submit(
          () -> {
            try {
              startGate.await();
              for (int r = 0; r < normalRequestsEach; r++) {
                long ts = virtualStartMs + r * 600L;
                AuctionOp op = (r % 4 == 3) ? AuctionOp.BUYOUT : AuctionOp.SEARCH;
                Decision d = guard.tryAcquire(playerAcct, playerIp, op, ts);
                if (d.allowed()) {
                  normalTotalAllowed.incrementAndGet();
                } else {
                  normalTotalDenied.incrementAndGet();
                }
              }
            } catch (InterruptedException ex) {
              Thread.currentThread().interrupt();
            } finally {
              doneGate.countDown();
            }
          });
    }

    startGate.countDown();
    boolean finished = doneGate.await(15, TimeUnit.SECONDS);
    pool.shutdownNow();
    check(finished, "并发实弹压测应在 15 秒内完成");

    double botTriggerRate = (throttledBots.get() * 100.0) / botCount;
    int normalTotal = normalTotalAllowed.get() + normalTotalDenied.get();
    double normalSuccessRate = (normalTotalAllowed.get() * 100.0) / normalTotal;
    double normalFalsePositiveRate = (normalTotalDenied.get() * 100.0) / normalTotal;

    System.out.printf(
        "WARFARE_METRICS throttled_bots=%d/%d trigger_rate=%.2f%% bot_denied=%d violations=%d normal_success=%.2f%% normal_fp=%.2f%%%n",
        throttledBots.get(),
        botCount,
        botTriggerRate,
        botTotalDenied.get(),
        violationCount.get(),
        normalSuccessRate,
        normalFalsePositiveRate);

    check(throttledBots.get() == botCount, "20 台亚 10ms 扫货脚本限流触发率必须达到 100% (20/20)");
    check(normalTotalDenied.get() == 0, "正常玩家低频浏览与成交误杀率必须为 0%");
    check(normalSuccessRate >= 99.0, "正常玩家请求成功率必须 >= 99%");
    check(violationCount.get() == botTotalDenied.get(), "每次脚本拦截均应产出对应违约遥测事件");
  }
}
