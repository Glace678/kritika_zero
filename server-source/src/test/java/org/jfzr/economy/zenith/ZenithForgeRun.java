/*
 * 【模块职责】用真实 EnhanceService 驱动独立装备从 +0 到 +15，核对每一步库存、金币、保底和玩家提示。
 * 【上游入口与下游输出】由跨端对照器连同 LedgerFixture 编译；仅在新临时目录输出 TSV 与摘要。
 * 【线程模型与不变量】一个进程一份空库；每条链都使用新的角色与 UID，不复位已完成装备。
 * 【安全修改指南（供人类与轻量 AI 阅读）】不可用概率模拟替代原事务；不要关闭外键或修改旧表十次上限。
 */
package org.jfzr.economy.zenith;

import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.PreparedStatement;
import java.util.Locale;
import java.util.SplittableRandom;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.game.EnhanceSync;
import org.jfzr.data.dao.P12WaveStateDao;

public final class ZenithForgeRun {
  private static final int GOLD = 1_000_000;
  private static final int STONES = 99;
  private static final String STATE = """
      SELECT gear.enhance_level, gear.stack_count, gear.item_serial, gear.item_serial_hi,
             stone.stack_count, pity.misses, pity.item_uid, old.misses, ch.gold
      FROM character_inventory gear
      JOIN character_inventory stone ON stone.character_id=gear.character_id AND stone.item_row_id=4
      JOIN game_character ch ON ch.id=gear.character_id
      JOIN solo_enhance_blessing old ON old.instance_id=gear.id AND old.character_id=gear.character_id
      JOIN economy_enhance_pity pity ON pity.instance_id=gear.id AND pity.level=gear.enhance_level
      WHERE gear.id=? AND gear.character_id=? AND gear.item_row_id=3
      """;

  private final LedgerFixture fx;
  private final BufferedWriter log;
  private final PreparedStatement state;
  private int draws;
  private int longStreaks;
  private int guarantees;

  private ZenithForgeRun(LedgerFixture fx, PreparedStatement state, BufferedWriter log) {
    this.fx = fx;
    this.state = state;
    this.log = log;
  }

  private static BufferedWriter open(Path out, String name) throws Exception {
    return Files.newBufferedWriter(out.resolve(name), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
  }

  public static void main(String[] args) throws Exception {
    long seed = Long.parseLong(args[0]);
    int owners = Integer.parseInt(args[1]);
    Path out = Path.of(args[2]);
    if (owners < 1 || owners > 10000 || !UnifiedGameLedgerRepository.enabled()) {
      throw new IllegalArgumentException("Expected isolated journal mode and a bounded sample");
    }
    try (var births = open(out, "profiles.tsv");
        var log = open(out, "attempts.tsv");
        var fx = new LedgerFixture(true)) {
      var setup = new P12WaveStateDao(fx.db, fx.lane);
      setup.runAtomic(true, connection -> {
        LedgerSchema.install(connection);
        return null;
      });
      inspectProfiles(births);
      try (var status = fx.observer.prepareStatement(STATE)) {
        new ZenithForgeRun(fx, status, log).exercise(seed, owners);
      }
    }
  }

  private static void inspectProfiles(BufferedWriter out) throws Exception {
    for (int level = 0; level < 15; level++) {
      var profile = EnhancementPrd.profile(level);
      for (int misses = 0; misses <= 18; misses++) {
        var quote = profile.forecast(misses);
        out.write(level + "\t" + misses + "\t" + profile.chance(misses) + "\t" + quote.chargeBps()
            + "\t" + quote.chanceBps() + "\t" + SoloEconomy.enhanceChance(level, misses)
            + "\t" + SoloEconomy.enhanceFee(30, level) + "\t" + profile.target() + "\t" + profile.cap() + "\n");
      }
    }
    var legacy = new EnhanceService.Attempt(1, 3, 1, false, 0, 0, 3, 9, null);
    if (!EnhanceSync.failureNotice(legacy).equals("强化未升级，装备和原等级保留。祝福次数：1")) {
      throw new AssertionError("Legacy notice changed");
    }
  }

  private void exercise(long seed, int owners) throws Exception {
    var generator = new SplittableRandom(seed);
    for (int i = 0; i < owners; i++) {
      follow(i + 1000, generator.nextLong());
    }
    fx.audit();
    fx.check(fx.value("SELECT count(*) FROM economy_ledger_tx") == draws, "transaction count");
    fx.check(fx.value("SELECT count(*) FROM economy_double_entry_journal") == 4L * draws, "journal count");
    long completed = fx.value("SELECT count(*) FROM character_inventory WHERE item_row_id=3 AND enhance_level=15");
    fx.check(completed == owners, "missing completed equipment");
    System.out.printf(Locale.ROOT,
        "{\"pid\":%d,\"seed\":%d,\"owners\":%d,\"draws\":%d,\"completed\":%d,"
            + "\"long_streaks\":%d,\"guarantees\":%d,\"checks\":%d}%n",
        ProcessHandle.current().pid(), seed, owners, draws, completed, longStreaks, guarantees, fx.checks());
  }

  private void follow(int owner, long seed) throws Exception {
    fx.exec("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES(?,?,?,?,0)",
        owner, "forge-" + owner, owner, GOLD);
    long uid = 0x400000000L + owner;
    long gear = fx.insert(owner, 0, 0, uid, 3, 1);
    fx.insert(owner, 3, 9, 0x500000000L + owner, 4, STONES);
    state.setLong(1, gear);
    state.setInt(2, owner);
    var service = new EnhanceService(fx.db, new SplittableRandom(seed));
    var audit = new SplittableRandom(seed);
    int level = 0;
    int misses = 0;
    int money = GOLD;
    int stones = STONES;
    while (level < 15) {
      var profile = EnhancementPrd.profile(level);
      fx.check(misses < profile.cap() && stones > 1, "hard pity exhausted");
      double draw = audit.nextDouble();
      boolean success = draw < profile.chance(misses);
      var result = service.apply(owner, 0, 0, 9, EnhanceService.MATERIAL);
      fx.check(result.item() == gear && result.improved() == success, "unexpected outcome");
      money -= SoloEconomy.enhanceFee(30, level);
      int next = level + (success ? 1 : 0);
      int nextMisses = success ? 0 : misses + 1;
      fx.check(result.gold() == money && result.level() == next && result.losses() == nextMisses, "result");
      verifyStock(uid, next, nextMisses, money, --stones);
      verifyNotice(result);
      log.write(owner + "\t" + level + "\t" + misses + "\t" + draw + "\t" + next
          + "\t" + nextMisses + "\t" + money + "\t" + stones + "\n");
      draws++;
      level = next;
      misses = nextMisses;
    }
  }

  private void verifyNotice(EnhanceService.Attempt result) {
    if (result.improved()) {
      fx.check(result.forecast() == null, "stale success receipt");
      return;
    }
    var predicted = EnhancementPrd.profile(result.level()).forecast(result.losses());
    var text = EnhanceSync.failureNotice(result);
    fx.check(predicted.equals(result.forecast()) && text.contains("匠神充能"), "missing forecast");
    fx.check(text.contains("下一次必定成功") == predicted.guaranteed(), "wrong guarantee");
    if (predicted.guaranteed()) {
      guarantees++;
    }
    if (result.losses() > 10) {
      longStreaks++;
    }
  }

  private void verifyStock(long uid, int level, int misses, int gold, int stones) throws Exception {
    try (var rows = state.executeQuery()) {
      fx.check(rows.next() && rows.getInt(1) == level && rows.getInt(2) == 1, "missing or downgraded gear");
      long stored = (rows.getLong(4) << 32) | (rows.getLong(3) & 0xffffffffL);
      fx.check(stored == uid && rows.getLong(7) == uid, "identity mismatch");
      fx.check(rows.getInt(5) == stones && rows.getInt(9) == gold, "incorrect debit");
      fx.check(rows.getInt(6) == misses && rows.getInt(8) == Math.min(misses, 10), "pity mismatch");
      fx.check(!rows.next(), "duplicate row");
    }
  }
}
