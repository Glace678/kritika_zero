// 【模块职责】验证时间分桶 RecoveryWindow 防微小包驱逐、单角色跨容器 OID 碰撞审计、经济/协议边界与风控注册表长窗保护及满容落盘硬上限。
// 【上游入口与下游输出】独立 main 入口直接驱动 FairPlayReportBridge、EconomyAndProtocolValidator、FairPlayEnforcementEngine 与 FairPlayRiskRegistry。
// 【线程模型与不变量】单进程隔离临时 SQLite 库执行全部场景，finally 清理会话态与临时目录，不污染仓储目录。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RecoveryWindow、inventoryForCharacter 或 FairPlayRiskRegistry 淘汰逻辑后必须重跑本测试。

package org.jfzr.hardening;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.jfzr.admin.AdminSupport;
import org.jfzr.data.Database;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayEnforcementEngine;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.FairPlayRiskRegistry;
import org.jfzr.fairplay.Signal;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L136RecoveryWindowAndInventoryAuditTest {
  private static int assertions;

  private L136RecoveryWindowAndInventoryAuditTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l136-recovery-oid-");
    try {
      verifyRecoveryWindowTinyPacketEvictionBlocked();
      verifyRecoveryWindowExpiryClockRollbackAndLegitHot();
      verifyCrossContainerOidAudit(tempDir);
      verifyEconomyAndProtocolBoundaryHardening();
      verifyRiskRegistryLongWindowProtectionAndAllHighRiskCap(tempDir);
      System.out.println(
          "L136RecoveryWindowAndInventoryAuditTest: ALL PASSED assertions=" + assertions);
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void verifyRecoveryWindowTinyPacketEvictionBlocked() {
    Session session = new Session("l136-recovery-bypass-session", null, Stage.GAME);
    session.account("recovery_attacker");
    session.characterId(5001);
    session.playerSerial(42);
    session.actorStatusValues(java.util.Map.of("MaxHp", 10_000.0, "MaxMp", 10_000.0));
    session.combatPlayerHp(1_000.0);
    session.combatPlayerMp(1_000.0);

    try {
      long acceptedHp = 0L;
      Signal secondRoundHp = null;
      for (int round = 0; round < 3; round++) {
        Signal bigHeal = FairPlayReportBridge.checkHeal(null, session, 42L, 5_000L, false);
        if (round == 0) {
          check(bigHeal.allowedEvent(), "第 1 轮 50% MaxHp 恢复应放行");
        } else if (round == 1) {
          secondRoundHp = bigHeal;
        }
        if (bigHeal.allowedEvent()) {
          acceptedHp += 5_000L;
        }
        for (int i = 0; i < 64; i++) {
          Signal tiny = FairPlayReportBridge.checkHeal(null, session, 42L, 1L, false);
          if (tiny.allowedEvent()) {
            acceptedHp += 1L;
          }
        }
      }
      check(
          secondRoundHp != null
              && !secondRoundHp.allowedEvent()
              && secondRoundHp.kind() == Signal.Kind.HP
              && secondRoundHp.weight() == 85,
          "64 个 delta=1 填充包后第 2 次 50% HP 恢复必须触发 HP(85) 告警，实际=" + secondRoundHp);
      check(
          acceptedHp <= 10_000L,
          "3 轮内允许放行的累计 HP 恢复量必须严格 <= 100% MaxHp(10000)，实际=" + acceptedHp);

      long acceptedMp = 0L;
      Signal secondRoundMp = null;
      for (int round = 0; round < 3; round++) {
        Signal bigMp = FairPlayReportBridge.checkMpDelta(null, session, 42, 5_000);
        if (round == 0) {
          check(bigMp.allowedEvent(), "第 1 轮 50% MaxMp 恢复应放行");
        } else if (round == 1) {
          secondRoundMp = bigMp;
        }
        if (bigMp.allowedEvent()) {
          acceptedMp += 5_000L;
        }
        for (int i = 0; i < 64; i++) {
          Signal tiny = FairPlayReportBridge.checkMpDelta(null, session, 42, 1);
          if (tiny.allowedEvent()) {
            acceptedMp += 1L;
          }
        }
      }
      check(
          secondRoundMp != null
              && !secondRoundMp.allowedEvent()
              && secondRoundMp.kind() == Signal.Kind.RESOURCE
              && secondRoundMp.weight() == 65,
          "64 个 delta=1 填充包后第 2 次 50% MP 恢复必须触发 RESOURCE(65) 告警，实际=" + secondRoundMp);
      check(
          acceptedMp <= 10_000L,
          "3 轮内允许放行的累计 MP 恢复量必须严格 <= 100% MaxMp(10000)，实际=" + acceptedMp);
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyRecoveryWindowExpiryClockRollbackAndLegitHot() throws Exception {
    Class<?> windowClass =
        Class.forName("org.jfzr.fairplay.FairPlayReportBridge$RecoveryWindow");
    Constructor<?> ctor = windowClass.getDeclaredConstructor();
    ctor.setAccessible(true);
    Method eval =
        FairPlayReportBridge.class.getDeclaredMethod(
            "evaluateRecoveryWindow",
            windowClass,
            long.class,
            long.class,
            double.class,
            Signal.Kind.class,
            int.class);
    eval.setAccessible(true);

    // 1. 突发窗口 (>1000ms) 与长窗 (>5000ms) 过期释放 + 时钟回退钳位
    Object window = ctor.newInstance();
    Signal s1 = (Signal) eval.invoke(null, window, 10_000L, 5_000L, 10_000.0, Signal.Kind.HP, 85);
    check(s1.allowedEvent(), "初始 50% 恢复应放行");

    Signal burstBlocked =
        (Signal) eval.invoke(null, window, 11_000L, 2_000L, 10_000.0, Signal.Kind.HP, 85);
    check(
        !burstBlocked.allowedEvent() && burstBlocked.kind() == Signal.Kind.HP,
        "1000ms 闭区间内 50%+20% 应触发突发门限拦截");

    Signal burstReleased =
        (Signal) eval.invoke(null, window, 11_001L, 2_000L, 10_000.0, Signal.Kind.HP, 85);
    check(burstReleased.allowedEvent(), "时间推进超过 1000ms 后突发窗口应释放");

    // 时钟回退不能绕过长窗累计（当前 longTotal=7000，尝试回退到 10000ms 再回 4000 应超 10000）
    Signal rollbackBlocked =
        (Signal) eval.invoke(null, window, 10_000L, 4_000L, 10_000.0, Signal.Kind.HP, 85);
    check(
        !rollbackBlocked.allowedEvent() && rollbackBlocked.kind() == Signal.Kind.HP,
        "时钟回退不得绕过长窗累计门限");

    // 推进超过 5000ms 后，10_000ms 桶过期，仅剩 11_001ms 桶的 2000，再回 5000 应放行
    Signal longReleased =
        (Signal) eval.invoke(null, window, 15_001L, 5_000L, 10_000.0, Signal.Kind.HP, 85);
    check(longReleased.allowedEvent(), "时间推进超过 5000ms 后过期桶应从长窗释放");

    // 2. 合法 HoT：每 100ms 回复 1% MaxHp (100)，持续 10 秒（100 tick）全程零误报
    Object hotWindow = ctor.newInstance();
    int falsePositives = 0;
    for (int tick = 0; tick < 100; tick++) {
      long nowMs = 20_000L + tick * 100L;
      Signal sig =
          (Signal) eval.invoke(null, hotWindow, nowMs, 100L, 10_000.0, Signal.Kind.HP, 85);
      if (!sig.allowedEvent()) {
        falsePositives++;
      }
    }
    check(falsePositives == 0, "合法 HoT (每 100ms 回复 1% 持续 10s) 误报数应为 0，实际=" + falsePositives);
  }

  private static void verifyCrossContainerOidAudit(Path dir) throws Exception {
    Path dbPath = dir.resolve("cross-container-oid.db");
    long wideOid = 0x0000_0003_8000_1234L;
    int wideLow = (int) wideOid;
    int wideHigh = (int) (wideOid >>> 32);

    try (Database db = new Database(dbPath.toString())) {
      try (Connection conn = db.open();
          Statement stmt = conn.createStatement()) {
        stmt.execute(
            "CREATE TABLE character_inventory("
                + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL,"
                + "item_serial INTEGER NOT NULL, item_serial_hi INTEGER DEFAULT 0)");
        stmt.execute(
            "CREATE TABLE track2_mail(id INTEGER PRIMARY KEY, owner INTEGER NOT NULL)");
        stmt.execute(
            "CREATE TABLE mail_attachments("
                + "attach_id INTEGER PRIMARY KEY, mail_id INTEGER NOT NULL,"
                + "item_uid INTEGER NOT NULL, state TEXT NOT NULL)");
        stmt.execute(
            "CREATE TABLE trade_escrow_items("
                + "escrow_id INTEGER PRIMARY KEY, owner_id INTEGER NOT NULL,"
                + "item_uid INTEGER NOT NULL, state TEXT NOT NULL)");

        // 角色 200 BAG 持有 OID 8888；角色 100 背包为空但 MAIL 持有 OID 8888
        stmt.execute("INSERT INTO character_inventory VALUES(1, 200, 8888, 0)");
        stmt.execute("INSERT INTO track2_mail VALUES(10, 100)");
        stmt.execute("INSERT INTO mail_attachments VALUES(1001, 10, 8888, 'HELD')");

        // 角色 201 BAG 持有高 32 位非零且低 32 位最高位为 1 的 64 位 OID；角色 101 ESCROW 持有相同 OID
        stmt.execute(
            "INSERT INTO character_inventory VALUES(2, 201, " + wideLow + ", " + wideHigh + ")");
        stmt.execute(
            "INSERT INTO trade_escrow_items VALUES(2001, 101, " + wideOid + ", 'HELD')");

        // 无辜角色 300 持有唯一 OID 9999
        stmt.execute("INSERT INTO character_inventory VALUES(3, 300, 9999, 0)");
      }

      Session mailHolder = createSession("l136-oid-mail-100", "acct_mail_100", 100);
      Session bagHolder = createSession("l136-oid-bag-200", "acct_bag_200", 200);
      Session escrowHolder = createSession("l136-oid-escrow-101", "acct_escrow_101", 101);
      Session wideBagHolder = createSession("l136-oid-bag-201", "acct_bag_201", 201);
      Session innocent = createSession("l136-oid-innocent-300", "acct_innocent_300", 300);

      try {
        var mailCollisions = FairPlayReportBridge.auditInventorySnapshot(db, mailHolder);
        var bagCollisions = FairPlayReportBridge.auditInventorySnapshot(db, bagHolder);
        check(
            !mailCollisions.isEmpty()
                && mailCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID
                && mailCollisions.getFirst().oid() == 8888L,
            "角色 100 仅在 MAIL 持有重复 OID 8888 时应检出 DUPLICATE_OID，实际=" + mailCollisions);
        check(
            !bagCollisions.isEmpty()
                && bagCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID
                && bagCollisions.getFirst().oid() == 8888L,
            "角色 200 在 BAG 持有重复 OID 8888 时应检出 DUPLICATE_OID，实际=" + bagCollisions);

        var escrowCollisions = FairPlayReportBridge.auditInventorySnapshot(db, escrowHolder);
        var wideBagCollisions = FairPlayReportBridge.auditInventorySnapshot(db, wideBagHolder);
        check(
            !escrowCollisions.isEmpty()
                && escrowCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID
                && escrowCollisions.getFirst().oid() == wideOid,
            "角色 101 仅在 ESCROW 持有 64 位重复 OID 时应检出 DUPLICATE_OID，实际=" + escrowCollisions);
        check(
            !wideBagCollisions.isEmpty()
                && wideBagCollisions.getFirst().signal().kind() == Signal.Kind.DUPLICATE_OID
                && wideBagCollisions.getFirst().oid() == wideOid,
            "角色 201 在 BAG 持有 64 位重复 OID 时应检出 DUPLICATE_OID，实际=" + wideBagCollisions);

        var innocentCollisions = FairPlayReportBridge.auditInventorySnapshot(db, innocent);
        check(innocentCollisions.isEmpty(), "无辜角色 300 审计应返回 0 碰撞");
        check(
            FairPlayReportBridge.lastSignal(innocent) == Signal.OK,
            "无辜角色 300 不应产生违规信号");
      } finally {
        FairPlayReportBridge.clear(mailHolder);
        FairPlayReportBridge.clear(bagHolder);
        FairPlayReportBridge.clear(escrowHolder);
        FairPlayReportBridge.clear(wideBagHolder);
        FairPlayReportBridge.clear(innocent);
      }
    }
  }

  private static void verifyEconomyAndProtocolBoundaryHardening() {
    EconomyAndProtocolValidator validator = new EconomyAndProtocolValidator();
    Signal negMax =
        validator.message(
            100L,
            1L,
            EconomyAndProtocolValidator.Scene.TOWN,
            EconomyAndProtocolValidator.Scene.TOWN,
            0L,
            -1L);
    check(
        !negMax.allowedEvent() && negMax.kind() == Signal.Kind.PHASE,
        "负 maximum 必须被 message 拒绝，实际=" + negMax);

    Signal firstMsg =
        validator.message(
            100L,
            1L,
            EconomyAndProtocolValidator.Scene.TOWN,
            EconomyAndProtocolValidator.Scene.TOWN,
            10L,
            100L);
    check(firstMsg.allowedEvent(), "首个合法 message 应放行");

    Signal hugeJumpMsg =
        validator.message(
            Long.MAX_VALUE - 10L,
            2L,
            EconomyAndProtocolValidator.Scene.TOWN,
            EconomyAndProtocolValidator.Scene.TOWN,
            10L,
            100L);
    check(hugeJumpMsg.allowedEvent(), "极大时间戳跳跃后 credits 应保持有限且封顶，不应异常");

    Signal firstBiz =
        validator.currency(100L, EconomyAndProtocolValidator.Source.MARKET, 1000L, -100L, 900L);
    check(firstBiz.allowedEvent(), "首个合法 MARKET 交易应放行");

    Signal hugeJumpBiz =
        validator.currency(
            Long.MAX_VALUE - 10L, EconomyAndProtocolValidator.Source.MARKET, 900L, -100L, 800L);
    check(hugeJumpBiz.allowedEvent(), "极大时间戳跳跃后 business 应保持有限且封顶，不应异常");
  }

  private static void verifyRiskRegistryLongWindowProtectionAndAllHighRiskCap(Path dir)
      throws Exception {
    Method engineForBounded =
        FairPlayRiskRegistry.class.getDeclaredMethod(
            "engineFor",
            Database.class,
            String.class,
            long.class,
            FairPlayEnforcementEngine.Policy.class,
            long.class,
            int.class,
            long.class);
    engineForBounded.setAccessible(true);

    Method longWindowWeight =
        FairPlayEnforcementEngine.class.getDeclaredMethod("longWindowWeight", long.class);
    longWindowWeight.setAccessible(true);

    Method hasActiveViolations =
        FairPlayEnforcementEngine.class.getDeclaredMethod("hasActiveViolations", long.class);
    hasActiveViolations.setAccessible(true);

    Method isLowRisk = FairPlayEnforcementEngine.class.getDeclaredMethod("isLowRisk");
    isLowRisk.setAccessible(true);

    Method currentScoreSnapshot =
        FairPlayEnforcementEngine.class.getDeclaredMethod("currentScoreSnapshot", long.class);
    currentScoreSnapshot.setAccessible(true);

    FairPlayEnforcementEngine.Policy policy = FairPlayEnforcementEngine.Policy.standard();
    Signal medViolation = new Signal(Signal.Kind.SPEED, 20, 1500.0, 600.0, false);
    Signal heavyViolation = new Signal(Signal.Kind.DAMAGE, 80, 9999.0, 1000.0, false);

    // 场景 A：15 分钟短窗过期但 60 分钟 longViolationWindow 活跃，在 20 个低危账号洪泛中存活
    Path dbPathA = dir.resolve("long-window-protect.db");
    long baseMs = 1_000_000L;
    long after20Min = baseMs + 20L * 60L * 1000L;
    long idleTtlMs = 60L * 60L * 1000L;
    try (Database db = new Database(dbPathA.toString())) {
      FairPlayEnforcementEngine longCheater =
          (FairPlayEnforcementEngine)
              engineForBounded.invoke(
                  null, db, "long_window_cheater", 7001L, policy, baseMs, 10, idleTtlMs);
      longCheater.assessMonotonic(7001L, baseMs, medViolation);
      longCheater.assessMonotonic(7001L, baseMs + 1_000L, medViolation);

      double lw = (double) longWindowWeight.invoke(longCheater, after20Min);
      boolean active = (boolean) hasActiveViolations.invoke(longCheater, after20Min);
      check(lw >= 40.0 && active, "20 分钟后短窗过期但 60 分钟长窗仍应视为活跃违规，lw=" + lw);

      for (int i = 0; i < 20; i++) {
        FairPlayEnforcementEngine low =
            (FairPlayEnforcementEngine)
                engineForBounded.invoke(
                    null,
                    db,
                    "low_flood_" + i,
                    8000L + i,
                    policy,
                    after20Min + i,
                    10,
                    idleTtlMs);
        low.assessMonotonic(8000L + i, after20Min + i, Signal.OK);
        check(FairPlayRiskRegistry.size(db) <= 10, "低危洪泛期间注册表容量必须严格 <= 10");
      }

      FairPlayEnforcementEngine survived =
          (FairPlayEnforcementEngine)
              engineForBounded.invoke(
                  null, db, "long_window_cheater", 7001L, policy, after20Min + 100L, 10, idleTtlMs);
      check(survived == longCheater, "60 分钟长窗活跃的高危账号不得被 evictLowRisk 误删");

      // 验证 reset() 同步清零 longViolationWindow
      survived.reset();
      check(
          (double) longWindowWeight.invoke(survived, after20Min + 100L) == 0.0,
          "reset() 后 longWindowWeight 必须清零");
      check(
          !(boolean) hasActiveViolations.invoke(survived, after20Min + 100L),
          "reset() 后 hasActiveViolations 必须为 false");
      check((boolean) isLowRisk.invoke(survived), "reset() 后 isLowRisk 必须为 true");
    }

    // 场景 B：15 个全员高危账号压测 maxEntries = 10，验证硬上限 + 最低综合风险且最旧优先淘汰 + 淘汰前落盘恢复
    Path dbPathB = dir.resolve("all-high-risk-cap.db");
    long nowMs = 5_000_000L;
    try (Database db = new Database(dbPathB.toString())) {
      // 插入 2 个相同低综合风险但不同 lastActiveMs 的高危账号（older 应先被淘汰）
      FairPlayEnforcementEngine oldestLowest =
          (FairPlayEnforcementEngine)
              engineForBounded.invoke(
                  null, db, "hr_tie_older", 9001L, policy, nowMs, 10, idleTtlMs);
      oldestLowest.assessMonotonic(9001L, nowMs, medViolation);

      FairPlayEnforcementEngine newerLowest =
          (FairPlayEnforcementEngine)
              engineForBounded.invoke(
                  null, db, "hr_tie_newer", 9002L, policy, nowMs + 50L, 10, idleTtlMs);
      newerLowest.assessMonotonic(9002L, nowMs, medViolation);

      // 插入 8 个更高风险账号填满 10 槽位
      for (int i = 0; i < 8; i++) {
        FairPlayEnforcementEngine heavy =
            (FairPlayEnforcementEngine)
                engineForBounded.invoke(
                    null, db, "hr_heavy_" + i, 9100L + i, policy, nowMs + 100L + i, 10, idleTtlMs);
        heavy.assessMonotonic(9100L + i, nowMs, heavyViolation);
      }
      check(FairPlayRiskRegistry.size(db) == 10, "填满 10 个高危账号后容量应为 10");

      // 再灌入 5 个高危账号（总计 15 个高危账号）
      for (int i = 0; i < 5; i++) {
        FairPlayEnforcementEngine extra =
            (FairPlayEnforcementEngine)
                engineForBounded.invoke(
                    null, db, "hr_extra_" + i, 9200L + i, policy, nowMs + 200L + i, 10, idleTtlMs);
        extra.assessMonotonic(9200L + i, nowMs, heavyViolation);
        check(
            FairPlayRiskRegistry.size(db) <= 10,
            "全员高危压测下注册表容量必须严格 <= 10，实际=" + FairPlayRiskRegistry.size(db));
      }

      // hr_tie_older 应已被淘汰并在移除前持久化至 p9_fairplay_risk_state
      try (Connection conn = db.open()) {
        long persistedCount =
            AdminSupport.scalar(
                conn,
                "SELECT COUNT(*) FROM p9_fairplay_risk_state WHERE account_key='hr_tie_older'");
        check(persistedCount == 1L, "被迫淘汰的高危账号 hr_tie_older 移除前必须先持久化快照");
      }

      // 重新查询 hr_tie_older，应是新实例但从 SQLite 恢复了分数
      FairPlayEnforcementEngine reloaded =
          (FairPlayEnforcementEngine)
              engineForBounded.invoke(
                  null, db, "hr_tie_older", 9001L, policy, nowMs + 500L, 10, idleTtlMs);
      check(reloaded != oldestLowest, "hr_tie_older 应已从内存淘汰并重新加载");
      double restoredScore = (double) currentScoreSnapshot.invoke(reloaded, nowMs);
      check(
          restoredScore >= 19.0,
          "重新查询被淘汰高危账号时应从 p9_fairplay_risk_state 恢复分数，实际=" + restoredScore);
    }
  }

  private static Session createSession(String id, String account, int charId) {
    Session session = new Session(id, null, Stage.GAME);
    session.account(account);
    session.characterId(charId);
    return session;
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void deleteRecursively(Path root) {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      stream
          .sorted(Comparator.reverseOrder())
          .forEach(
              path -> {
                try {
                  Files.deleteIfExists(path);
                } catch (Exception ignored) {
                  // 忽略临时目录清理异常
                }
              });
    } catch (Exception ignored) {
      // 忽略临时目录遍历异常
    }
  }
}
