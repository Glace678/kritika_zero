// 【模块职责】用真实强化事务核对失败后关停写连接、重新打开 SQLite 的持久状态。
// 【上游入口与下游输出】只使用 LedgerFixture 新建合成角色；输出正常强化次数、级别、失败数。
// 【线程模型与不变量】本机单线程运行，一件装备的身份与应付金额每次恢复均一致。
// 【安全修改指南】仅限合成空库；不要把连接重开称作系统断电或游戏客户端实测。
package org.jfzr.economy.zenith;

import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.SplittableRandom;
import org.jfzr.balance.EnhanceService;
import org.jfzr.data.Database;

public final class ForgeWalReopen {
  public static void main(String[] args) throws Exception {
    long seed = Long.parseLong(args[0]);
    try (var report = new PrintWriter(Files.newBufferedWriter(Path.of(args[1]),
             StandardCharsets.US_ASCII, StandardOpenOption.CREATE_NEW));
        var fx = new LedgerFixture(); var init = fx.db.open()) {
      exercise(seed, report, fx, init);
      if (report.checkError()) {
        throw new IllegalStateException("WAL evidence write failed");
      }
    }
  }

  private static void exercise(long seed, PrintWriter report, LedgerFixture fx,
      java.sql.Connection init) throws Exception {
      LedgerSchema.install(init);
      try (var sql = init.createStatement();
          var row = sql.executeQuery("PRAGMA journal_mode")) {
        fx.check(row.next() && "wal".equalsIgnoreCase(row.getString(1)), "requires WAL");
      }
      long uid = 0x400000069L;
      long equipment = fx.insert(1, 0, 0, uid, 3, 1);
      fx.insert(1, 3, 9, 0x500000069L, 4, 99);
      report.printf("gv65 %d %d wal%n", ProcessHandle.current().pid(), seed);
      var random = new SplittableRandom(seed);
      int failures = 0;
      int rolls = 0;
      int level = 0;
      int expectedMisses = 0;
      while (level < 15) {
        int previous = level;
        EnhanceService.Attempt result;
        try (var writer = new Database(fx.directory.resolve("fixture.db").toString(), fx.db.solo())) {
          result = new EnhanceService(writer, random).apply(1, 0, 0, 9, EnhanceService.MATERIAL);
        }
        level = result.level();
        int expectedLevel = previous;
        if (result.improved()) {
          expectedLevel++;
        }
        fx.check(result.item() == equipment && level == expectedLevel, "equipment identity");
        expectedMisses = result.improved() ? 0 : expectedMisses + 1;
        if (!result.improved()) {
          failures++;
        }
        fx.check(result.losses() == expectedMisses, "actual failure result");
        rolls++;
        verifyReopen(fx, equipment, uid, level, expectedMisses, result.gold(), 99 - rolls, report, rolls);
      }
      fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx") == rolls, "journal settlement count");
      fx.check(failures > 0 && level == 15, "missing failure or finish");
      System.out.printf("rolls=%d failures=%d maximum_level=%d survived=1 owner=1%n", rolls, failures, level);
  }

  private static void verifyReopen(LedgerFixture fx, long instance, long uid, int level,
      int misses, long gold, int stones, PrintWriter report, int rolls) throws Exception {
    try (var reopened = new Database(fx.directory.resolve("fixture.db").toString(), fx.db.solo());
        var connection = reopened.open();
        var statement = connection.prepareStatement("""
            SELECT v.stack_count,v.enhance_level,v.item_serial_hi,v.item_serial,
                   p.misses,c.gold,m.stack_count,p.item_uid,
                   (SELECT count(*) FROM economy_ledger_tx)
              FROM character_inventory v JOIN game_character c ON c.id=v.character_id
              JOIN character_inventory m ON m.character_id=v.character_id AND m.item_row_id=4
              JOIN economy_enhance_pity p ON p.instance_id=v.id AND p.level=v.enhance_level
             WHERE v.id=? AND v.character_id=1
            """)) {
      statement.setLong(1, instance);
      try (var row = statement.executeQuery()) {
        fx.check(row.next() && row.getInt(1) == 1 && row.getInt(2) == level, "equipment gone on reconnect");
        long identity = (row.getLong(3) << 32) | (row.getLong(4) & 0xffffffffL);
        fx.check(identity == uid && row.getLong(8) == uid, "persisted UID");
        fx.check(row.getInt(5) == misses && row.getLong(6) == gold && row.getInt(7) == stones, "persisted stock");
        fx.check(row.getInt(9) == rolls, "reopened ledger count");
        report.printf("%d %d %d %d %d %d %d%n", identity, row.getInt(1), row.getInt(2),
            row.getInt(5), row.getLong(6), row.getInt(7), row.getInt(9));
        fx.check(!row.next(), "duplicate reopened gear");
      }
    }
  }
}
