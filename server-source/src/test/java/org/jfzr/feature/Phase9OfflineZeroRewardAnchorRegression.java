// 【模块职责】回归验证 Phase9Offline 零奖励分支锚定 last_settle_at 后的跨入口累计与历史脏行自愈。
// 【上游入口与下游输出】在独立临时 SQLite 库中运行，直接调用 Phase9Offline 并断言水线、金币与回拨检测一致。
// 【线程模型与不变量】单线程顺序执行，不触碰正式库；验证 last_settle_at 单调不倒退且短间隔活跃不吞噬时长。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 Phase9Offline 后运行 python3 server-source/build.py 并执行本类。

package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;

public final class Phase9OfflineZeroRewardAnchorRegression {
  private static int assertions;

  private static final class MutableClock extends Clock {
    long epochSec = 1_740_000_000L;

    @Override
    public ZoneId getZone() {
      return ZoneOffset.UTC;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return Clock.fixed(instant(), zone);
    }

    @Override
    public Instant instant() {
      return Instant.ofEpochSecond(epochSec);
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static long scalar(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void seed(Database db) throws Exception {
    db.applySchema();
    Phase9Endgame.install(db);
    exec(
        db,
        "INSERT INTO account(id,login,password_hash) VALUES "
            + "(1,'subMin',''),(2,'crossEntry',''),(3,'dirtyRow',''),(4,'onlineEntry','')");
    exec(
        db,
        "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES "
            + "(1,1,0,'SubMinHero',2,30,5000),"
            + "(2,2,0,'CrossEntryHero',2,30,5000),"
            + "(3,3,0,'DirtyRowHero',2,30,5000),"
            + "(4,4,0,'OnlineEntryHero',2,30,5000)");
  }

  private static void verifySubMinuteAnchorAndRollback(Path dir, Database db) throws Exception {
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;
    Phase9Endgame game = new Phase9Endgame(db, 1, dir.toString(), clock);

    clock.epochSec = t0 + 45L;
    var step1 = Phase9Offline.settleOffline(game, t0);
    check(
        !step1.clockRollbackDetected()
            && step1.goldGranted() == 0L
            && step1.effectiveSeconds() == 0L
            && step1.settledAtEpochSec() == t0,
        "first 45s settleOffline returns 0 gold and settledAtEpochSec=t0");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=1") == t0
            && scalar(db, "SELECT high_water_at FROM p9_offline_settlement WHERE owner=1")
                == t0 + 45L
            && scalar(db, "SELECT total_claimed_seconds FROM p9_offline_settlement WHERE owner=1")
                == 0L,
        "first 45s settleOffline anchors last_settle_at=t0 and high_water_at=t0+45");

    clock.epochSec = t0 + 30L;
    var rollback = Phase9Offline.settleOffline(game, t0);
    check(
        rollback.clockRollbackDetected()
            && rollback.goldGranted() == 0L
            && rollback.settledAtEpochSec() == t0 + 45L,
        "clock rollback to t0+30 after sub-minute settle is still detected");

    // Monotonicity: sub-minute settle with earlier lastLogoutEpochSec keeps last_settle_at >= t0
    clock.epochSec = t0 + 50L;
    var mono = Phase9Offline.settleOffline(game, t0 - 100L);
    check(
        !mono.clockRollbackDetected()
            && mono.goldGranted() == 0L
            && mono.settledAtEpochSec() == t0
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=1") == t0,
        "sub-minute settle with earlier logout timestamp does not regress last_settle_at");
  }

  private static void verifyCrossEntryAccumulation(Path dir, Database db) throws Exception {
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;
    Phase9Endgame game = new Phase9Endgame(db, 2, dir.toString(), clock);

    clock.epochSec = t0 + 30L;
    var first = Phase9Offline.settleOffline(game, t0);
    check(
        !first.clockRollbackDetected()
            && first.goldGranted() == 0L
            && first.settledAtEpochSec() == t0
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=2") == t0,
        "initial +30s settleOffline anchors last_settle_at=t0");

    long goldSum = 0L;
    for (int i = 1; i <= 10; i++) {
      clock.epochSec = t0 + 30L + (45L * i);
      var summary = Phase9Offline.touchAndSettleOnSessionActive(game);
      check(
          !summary.initializedWatermark() && !summary.settlement().clockRollbackDetected(),
          "cross-entry step " + i + " completes without re-init or rollback");
      goldSum += summary.settlement().goldGranted();
    }
    check(goldSum == 80L, "30s + 10x45s (480s) grants exactly 80 gold");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=2") == 5080L
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=2")
                == t0 + 480L
            && scalar(db, "SELECT total_claimed_seconds FROM p9_offline_settlement WHERE owner=2")
                == 480L,
        "cross-entry DB gold, last_settle_at=t0+480, and total_claimed_seconds=480 match");
  }

  private static void verifyLegacyDirtyRowSelfHeal(Path dir, Database db) throws Exception {
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;
    exec(
        db,
        "INSERT INTO p9_offline_settlement(owner,last_settle_at,high_water_at,total_claimed_seconds,updated_at) "
            + "VALUES(3,0,"
            + (t0 + 30L)
            + ",0,0)");
    Phase9Endgame game = new Phase9Endgame(db, 3, dir.toString(), clock);

    clock.epochSec = t0 + 75L;
    var heal = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(
        !heal.initializedWatermark()
            && !heal.settlement().clockRollbackDetected()
            && heal.settlement().goldGranted() == 0L
            && heal.settlement().settledAtEpochSec() == t0 + 30L,
        "dirty row +45s session active anchors settledAtEpochSec to t0+30");
    check(
        scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=3") == t0 + 30L
            && scalar(db, "SELECT high_water_at FROM p9_offline_settlement WHERE owner=3")
                == t0 + 75L,
        "dirty row persists healed last_settle_at=t0+30 and high_water_at=t0+75");

    clock.epochSec = t0 + 120L;
    var step2 = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(
        step2.settlement().goldGranted() == 10L
            && step2.settlement().settledAtEpochSec() == t0 + 90L,
        "healed row settles 60s for 10 gold and preserves 30s remainder");

    clock.epochSec = t0 + 150L;
    var step3 = Phase9Offline.touchAndSettleOnSessionActive(game);
    check(
        step3.settlement().goldGranted() == 10L
            && step3.settlement().settledAtEpochSec() == t0 + 150L
            && scalar(db, "SELECT gold FROM game_character WHERE id=3") == 5020L
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=3")
                == t0 + 150L,
        "healed row completes second minute for 20 total gold");
  }

  private static void verifyOnlineSessionParity(Path dir, Database db) throws Exception {
    MutableClock clock = new MutableClock();
    long t0 = clock.epochSec;
    Phase9Endgame game = new Phase9Endgame(db, 4, dir.toString(), clock);

    clock.epochSec = t0 + 30L;
    Phase9Offline.settleOffline(game, t0);
    clock.epochSec = t0 + 75L;
    var online = Phase9Offline.touchAndSettleForOnlineSession(game);
    check(
        !online.summary().initializedWatermark()
            && online.summary().settlement().goldGranted() == 10L
            && online.goldAfter() == 5010L
            && scalar(db, "SELECT last_settle_at FROM p9_offline_settlement WHERE owner=4")
                == t0 + 60L,
        "touchAndSettleForOnlineSession accumulates sub-minute settleOffline without swallowing");
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("p9-offline-zero-reward-anchor-");
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dir.resolve("test.db").toString(), SoloBalance.from(props))) {
      seed(db);
      verifySubMinuteAnchorAndRollback(dir, db);
      verifyCrossEntryAccumulation(dir, db);
      verifyLegacyDirtyRowSelfHeal(dir, db);
      verifyOnlineSessionParity(dir, db);
    }
    System.out.println("PASS: Phase9OfflineZeroRewardAnchorRegression assertions=" + assertions);
  }
}
