// 【模块职责】在调用方即时写事务内结算装备强化、材料、符文、祝福与任务进度。
// 【上游入口与下游输出】EnhanceSync 提供角色与请求；结果描述实际落盘的等级和道具。
// 【线程模型与不变量】同一连接按原顺序扣账，抽样一次，任何失败由调用方整体回滚。
// 【修改指南】区分普通失败、保护和降级；不得改动既有概率、费用或随机序列。
package org.jfzr.game;

import static org.jfzr.game.EnhanceSync.isProtectionItem;
import static org.jfzr.game.EnhanceSync.runeBonusBps;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.game.EnhanceSync.ConsumedRune;
import org.jfzr.game.EnhanceSync.RuneEnhanceResult;

final class RuneEnhancement {
  private static final int CONSUME_TAB = 1;

  private RuneEnhancement() {}

  static RuneEnhanceResult apply(
      Connection conn, long owner, int tab, int slot, int stoneSlot, String stoneId,
      Map<Integer, Integer> runeIndexes, boolean protectFlag, RandomGenerator rng, List<String> grades)
      throws SQLException {
    Target target = readEnhanceTarget(conn, owner, tab, slot);
    long targetId = target.id(), gold = target.gold();
    int curEnh = target.level(), itemLevel = target.itemLevel();
    if (curEnh < 0 || curEnh >= 20) {
      throw new IllegalArgumentException("Enhancement at cap");
    }
    int fee = SoloEconomy.enhanceFee(itemLevel, curEnh);
    if (gold < fee) {
      throw new IllegalArgumentException("Insufficient gold");
    }
    Stone stone = readSlotItem(conn, owner, stoneSlot, stoneId);
    if (stone.id() == targetId || stone.count() < 1) {
      throw new IllegalArgumentException("Invalid enhance stone");
    }
    List<ConsumedRune> runes = consumeRunes(conn, owner, targetId, stone.id(), runeIndexes);
    int bonusBps = 0;
    boolean hasProtection = false;
    for (ConsumedRune rune : runes) {
      bonusBps += runeBonusBps(rune.itemId()) * rune.usedCount();
      hasProtection = hasProtection || isProtectionItem(rune.itemId());
    }
    if (protectFlag && !hasProtection) {
      throw new IllegalArgumentException("Protection flag set without a valid protection scroll");
    }
    int misses = EnhanceInventoryWrites.readMisses(conn, targetId, owner);
    int chanceBps = Math.min(10000, SoloEconomy.enhanceChance(curEnh, misses) + bonusBps);
    boolean improved = rng.nextInt(10000) < chanceBps;
    boolean downgraded = !improved && !hasProtection && curEnh >= 10;
    int next = curEnh;
    if (improved) {
      next = curEnh + 1;
    } else if (downgraded) {
      next = curEnh - 1;
    }
    int blessing = improved ? 0 : Math.min(10, misses + 1);
    EnhanceInventoryWrites.updateOne(
        conn, "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?", fee, owner, fee);
    EnhanceInventoryWrites.decrementStack(conn, owner, stone.id(), stone.count(), 1);
    EnhanceInventoryWrites.updateOne(
        conn, "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=?",
        next, targetId, owner);
    EnhanceInventoryWrites.updateOne(conn,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) "
            + "ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id",
        targetId, owner, blessing);
    var changed = org.jfzr.data.dao.QuestRuntimeDao.recordSuccessfulEnhancement(
        conn, owner, targetId, curEnh, next, grades == null ? List.of() : grades);
    var attempt = new EnhanceService.Attempt(
        targetId, next, blessing, improved, fee, gold - fee, stone.tab(), stoneSlot, null, null, changed);
    return new RuneEnhanceResult(attempt, curEnh, chanceBps, bonusBps,
        hasProtection && !improved, downgraded, List.copyOf(runes));
  }

  private record Target(long id, int level, int itemLevel, long gold) {}
  private record Stone(long id, int count, int tab) {}

  private static Target readEnhanceTarget(Connection conn, long owner, int tab, int slot) throws SQLException {
    String sql =
        "SELECT v.id,v.enhance_level,CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),ch.gold "
            + "FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id "
            + "JOIN ItemInfo i ON i.row_id=v.item_row_id "
            + "WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 AND v.stack_count=1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("No eligible equipment at slot " + slot);
        }
        return new Target(rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4));
      }
    }
  }

  private static Stone readSlotItem(Connection conn, long owner, int slot, String itemId) throws SQLException {
    String sql =
        "SELECT id,stack_count,tab FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND item_id=? AND slot_index=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, CONSUME_TAB);
      ps.setString(3, itemId);
      ps.setInt(4, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Missing material: " + itemId);
        }
        Stone stone = new Stone(rs.getLong(1), rs.getInt(2), rs.getInt(3));
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous enhance material at slot " + slot);
        }
        return stone;
      }
    }
  }

  private static List<ConsumedRune> consumeRunes(
      Connection conn, long owner, long targetId, long stoneId, Map<Integer, Integer> runeIndexes)
      throws SQLException {
    if (runeIndexes == null || runeIndexes.isEmpty()) {
      return List.of();
    }
    List<ConsumedRune> out = new ArrayList<>();
    Set<Long> consumedIds = new HashSet<>();
    String sql =
        "SELECT id,item_id,stack_count,tab FROM character_inventory "
            + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : runeIndexes.entrySet()) {
        ps.setLong(1, owner);
        ps.setInt(2, CONSUME_TAB);
        ps.setInt(3, entry.getKey());
        out.add(consumeRune(conn, owner, targetId, stoneId, consumedIds, entry, ps));
      }
    }
    return out;
  }

  private static ConsumedRune consumeRune(
      Connection conn,
      long owner,
      long targetId,
      long stoneId,
      Set<Long> consumedIds,
      Map.Entry<Integer, Integer> entry,
      PreparedStatement ps)
      throws SQLException {
    try (ResultSet rs = ps.executeQuery()) {
      if (!rs.next()) {
        throw new IllegalArgumentException("Missing enhance rune at slot " + entry.getKey());
      }
      long id = rs.getLong(1);
      String itemId = rs.getString(2);
      int stack = rs.getInt(3);
      int tab = rs.getInt(4);
      if (rs.next()) {
        throw new IllegalArgumentException("Ambiguous enhance rune at slot " + entry.getKey());
      }
      int used = entry.getValue();
      if (id == targetId || id == stoneId || !consumedIds.add(id)) {
        throw new IllegalArgumentException("Rune slot conflicts with enhance material");
      }
      boolean isRune = runeBonusBps(itemId) != 0 || isProtectionItem(itemId);
      if (used < 1 || stack < used || !isRune) {
        throw new IllegalArgumentException("Invalid enhance rune item: " + itemId);
      }
      EnhanceInventoryWrites.decrementStack(conn, owner, id, stack, used);
      return new ConsumedRune(id, tab, entry.getKey(), itemId, used, stack - used);
    }
  }
}
