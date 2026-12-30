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
import org.jfzr.economy.EconomyTransaction;
import org.jfzr.economy.TradeModels;
import org.jfzr.economy.zenith.EnhancementJournal;
import org.jfzr.economy.zenith.EnhancementPrd;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.game.EnhanceSync.ConsumedRune;
import org.jfzr.game.EnhanceSync.RuneEnhanceResult;
import org.jfzr.util.InventoryTabIndex;

final class RuneEnhancement {
  static final int MAX_PROTECTION_RUNES_PER_ATTEMPT = 1;
  static final int MAX_BONUS_RUNES_PER_ATTEMPT = 8;
  static final int MAX_RUNE_BONUS_BPS = 2500;
  static final int MAX_TOTAL_RUNES_PER_ATTEMPT =
      MAX_BONUS_RUNES_PER_ATTEMPT + MAX_PROTECTION_RUNES_PER_ATTEMPT;

  private static final int EQUIPMENT_TAB = InventoryTabIndex.of("EQUIPMENT_TAB");
  private static final int CONSUME_TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final int MATERIAL_TAB = InventoryTabIndex.of("MATERIAL_TAB");

  private RuneEnhancement() {}

  static RuneEnhanceResult apply(
      Connection conn,
      boolean soloEnabled,
      long owner,
      int tab,
      int slot,
      boolean worn,
      int materialTab,
      int stoneSlot,
      String stoneId,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag,
      RandomGenerator rng,
      List<String> grades)
      throws SQLException {
    Target target = readEnhanceTarget(conn, owner, tab, slot, worn);
    int curEnh = target.level();
    if (curEnh < 0 || curEnh >= 20) {
      throw new IllegalArgumentException("Enhancement at cap");
    }
    int fee = soloEnabled
        ? SoloEconomy.enhanceFee(target.itemLevel(), curEnh)
        : EnhanceService.vanillaEnhanceFee(target.itemLevel(), target.grade(), curEnh);
    if (target.gold() < fee) {
      throw new IllegalArgumentException("Insufficient gold");
    }
    Stone stone = readSlotItem(conn, owner, materialTab, stoneSlot, stoneId, target);
    if (stone.id() == target.id() || stone.count() < 1) {
      throw new IllegalArgumentException("Invalid enhance stone");
    }
    RuneSelection selection = readRunes(conn, owner, target, stone.id(), runeIndexes);
    if (protectFlag && !selection.hasProtection()) {
      throw new IllegalArgumentException("Protection flag set without a valid protection scroll");
    }
    int misses = EnhanceInventoryWrites.readMisses(conn, target.id(), owner);
    EnhancementJournal journal = openJournal(conn, owner, target.id(), stone, stoneId, selection.runes());
    if (journal != null) {
      misses = journal.prior(curEnh, misses);
    }
    Roll roll = rollOutcome(conn, soloEnabled, journal != null, curEnh, misses, selection.bonusBps(), rng);
    var outcome = EnhanceService.settleOutcome(
        soloEnabled, curEnh, misses, roll.improved(), selection.hasProtection());
    commitWrites(
        conn, owner, target, stone, selection.runes(), fee,
        outcome.nextLevel(), outcome.blessing(), outcome.legacyBlessing(), journal);
    EnhancementPrd.Forecast forecast =
        soloEnabled && journal != null && !roll.improved() && !outcome.downgraded() && outcome.nextLevel() < 15
            ? EnhancementPrd.profile(outcome.nextLevel()).forecast(outcome.blessing())
            : null;
    var changed = org.jfzr.data.dao.QuestRuntimeDao.recordSuccessfulEnhancement(
        conn, owner, target.id(), curEnh, outcome.nextLevel(), grades == null ? List.of() : grades);
    int reportedLosses = journal != null ? outcome.blessing() : outcome.legacyBlessing();
    var attempt = new EnhanceService.Attempt(
        target.id(), outcome.nextLevel(), reportedLosses, roll.improved(), fee, target.gold() - fee,
        stone.tab(), stoneSlot, target.wornSlot(), forecast, changed, outcome.downgraded());
    return new RuneEnhanceResult(attempt, curEnh, roll.chanceBps(), selection.bonusBps(),
        outcome.protectedApplied(), outcome.downgraded(), List.copyOf(selection.runes()));
  }

  private record Target(
      long id, int level, int itemLevel, String grade, long gold, String wornSlot, String equipPart) {}
  private record Stone(long id, int count, int tab) {}
  private record Roll(boolean improved, int chanceBps) {}
  private record RuneSelection(List<ConsumedRune> runes, int bonusBps, boolean hasProtection) {}
  private record ResolvedRune(ConsumedRune consumed, int bonusBps, boolean protection) {}

  private static EnhancementJournal openJournal(
      Connection conn, long owner, long targetId, Stone stone, String stoneId, List<ConsumedRune> runes)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || !StockIdentity.hasIdentityColumns(conn)) {
      return null;
    }
    List<EnhancementJournal.ConsumedItem> items = new ArrayList<>(runes.size());
    for (ConsumedRune rune : runes) {
      items.add(new EnhancementJournal.ConsumedItem(
          rune.inventoryId(), rune.itemId(), rune.usedCount(), rune.remaining()));
    }
    return new EnhancementJournal(conn, owner, targetId, stone.id(), stoneId, stone.count(), items);
  }

  private static Roll rollOutcome(
      Connection conn, boolean soloEnabled, boolean usePrd, int curEnh, int misses, int bonusBps, RandomGenerator rng)
      throws SQLException {
    if (!soloEnabled) {
      int chanceBps = Math.min(10000, EnhanceService.vanillaChanceBps(conn, curEnh) + bonusBps);
      return new Roll(rng.nextInt(10000) < chanceBps, chanceBps);
    }
    if (usePrd && curEnh < 15) {
      double baseChance = EnhancementPrd.profile(curEnh).chance(misses);
      double chance = Math.min(1.0, baseChance + bonusBps / 10000.0);
      int chanceBps = (int) Math.min(10000L, Math.round(chance * 10000.0));
      return new Roll(rng.nextDouble() < chance, chanceBps);
    }
    int chanceBps = Math.min(10000, SoloEconomy.enhanceChance(curEnh, misses) + bonusBps);
    return new Roll(rng.nextInt(10000) < chanceBps, chanceBps);
  }

  private static void commitWrites(
      Connection conn, long owner, Target target, Stone stone, List<ConsumedRune> runes,
      int fee, int next, int blessing, int legacyBlessing, EnhancementJournal journal)
      throws SQLException {
    EnhanceInventoryWrites.updateOne(
        conn,
        "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?"
            + EconomyTransaction.activeCharacterClause(conn, ""),
        fee, owner, fee);
    EnhanceInventoryWrites.decrementStack(conn, owner, stone.id(), stone.count(), 1);
    for (ConsumedRune rune : runes) {
      EnhanceInventoryWrites.decrementStack(
          conn, owner, rune.inventoryId(), rune.remaining() + rune.usedCount(), rune.usedCount());
    }
    EnhanceInventoryWrites.updateOne(
        conn,
        "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=? AND enhance_level=?",
        next, target.id(), owner, target.level());
    EnhanceInventoryWrites.updateOne(conn,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) "
            + "ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id",
        target.id(), owner, legacyBlessing);
    if (journal != null) {
      journal.apply(next, blessing, fee, target.gold() - fee);
    }
  }

  private static Target readEnhanceTarget(
      Connection conn, long owner, int tab, int slot, boolean worn) throws SQLException {
    if (!worn && tab != EQUIPMENT_TAB) {
      throw new IllegalArgumentException("Unsupported enhance target tab: " + tab);
    }
    String targetClause =
        worn
            ? " JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id"
                + " JOIN equipment_slot_map m ON m.slot=e.slot AND m.enabled=1 AND m.equip_tab='BASIC'"
                + " WHERE v.character_id=? AND m.tab_index=? AND m.slot_index=? AND v.equipped=1"
            : " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0";
    String inventoryTabFilter =
        TradeModels.columnExists(conn, "ItemInfo", "InventoryTab")
            ? " AND i.InventoryTab='EQUIPMENT_TAB'"
            : "";
    String sql =
        "SELECT v.id,v.enhance_level,CAST(COALESCE(NULLIF(i.ItemLevel,''),'1') AS INTEGER),"
            + "i.EquipInfo_EquipPart,i.EnhanceInfo_Enable,ch.gold,"
            + (worn ? "m.slot," : "NULL,")
            + EnhanceService.gradeColumnExpr(conn)
            + " FROM character_inventory v JOIN game_character ch ON ch.id=v.character_id"
            + EconomyTransaction.activeCharacterClause(conn, "ch")
            + " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id"
            + targetClause
            + inventoryTabFilter
            + " AND v.stack_count=1"
            + expireFilter(conn, "v.");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, worn ? tab : EQUIPMENT_TAB);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("No eligible equipment at slot " + slot);
        }
        long id = rs.getLong(1);
        int curEnh = rs.getInt(2);
        int itemLevel = rs.getInt(3);
        String part = rs.getString(4);
        String flag = rs.getString(5);
        long gold = rs.getLong(6);
        String wornSlot = rs.getString(7);
        String grade = rs.getString(8);
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous equipment location");
        }
        EnhanceService.validateEnhanceablePart(part, flag, curEnh);
        return new Target(id, curEnh, itemLevel, grade, gold, wornSlot, part);
      }
    }
  }

  private static Stone readSlotItem(
      Connection conn, long owner, int materialTab, int slot, String itemId, Target target)
      throws SQLException {
    if (itemId == null || itemId.isBlank()) {
      throw new IllegalArgumentException("Unsupported enhance stone: " + itemId);
    }
    if (materialTab >= 0 && materialTab != CONSUME_TAB && materialTab != MATERIAL_TAB) {
      throw new IllegalArgumentException("Unsupported enhance stone tab: " + materialTab);
    }
    String tabFilter = materialTab >= 0 ? "tab=?" : "tab IN (?,?)";
    String sql =
        "SELECT id,stack_count,tab,item_row_id FROM character_inventory "
            + "WHERE character_id=? AND " + tabFilter + " AND item_id=? AND slot_index=? AND equipped=0"
            + expireFilter(conn, "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      int idx = 2;
      if (materialTab >= 0) {
        ps.setInt(idx++, materialTab);
      } else {
        ps.setInt(idx++, CONSUME_TAB);
        ps.setInt(idx++, MATERIAL_TAB);
      }
      ps.setString(idx++, itemId);
      ps.setInt(idx, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Missing material: " + itemId);
        }
        Stone stone = new Stone(rs.getLong(1), rs.getInt(2), rs.getInt(3));
        long itemRowId = rs.getLong(4);
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous enhance stone at slot " + slot);
        }
        if (!EnhanceService.isEnhanceStone(
            conn, itemRowId, itemId, target.itemLevel(), target.equipPart())) {
          throw new IllegalArgumentException("Unsupported enhance stone: " + itemId);
        }
        return stone;
      }
    }
  }

  private static RuneSelection readRunes(
      Connection conn, long owner, Target target, long stoneId, Map<Integer, Integer> runeIndexes)
      throws SQLException {
    if (runeIndexes == null || runeIndexes.isEmpty()) {
      return new RuneSelection(List.of(), 0, false);
    }
    List<ConsumedRune> out = new ArrayList<>();
    int bonusBps = 0;
    int bonusRuneCount = 0;
    int protectionCount = 0;
    Set<Long> consumedIds = new HashSet<>();
    String sql =
        "SELECT id,item_id,stack_count,tab,item_row_id FROM character_inventory "
            + "WHERE character_id=? AND tab IN (?,?) AND slot_index=? AND equipped=0"
            + expireFilter(conn, "");
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : runeIndexes.entrySet()) {
        ResolvedRune resolved =
            readValidatedRune(conn, owner, target, stoneId, consumedIds, entry, ps);
        ConsumedRune rune = resolved.consumed();
        out.add(rune);
        if (resolved.bonusBps() > 0) {
          bonusRuneCount = safeAdd(bonusRuneCount, rune.usedCount());
          bonusBps = safeAdd(bonusBps, safeMultiply(resolved.bonusBps(), rune.usedCount()));
          checkBonusLimits(bonusRuneCount, bonusBps);
        }
        if (resolved.protection()) {
          protectionCount = safeAdd(protectionCount, rune.usedCount());
          checkProtectionLimit(protectionCount);
        }
      }
    }
    return new RuneSelection(out, bonusBps, protectionCount > 0);
  }

  private static void checkBonusLimits(int bonusRuneCount, int bonusBps) {
    if (bonusRuneCount > MAX_BONUS_RUNES_PER_ATTEMPT || bonusBps > MAX_RUNE_BONUS_BPS) {
      throw new IllegalArgumentException("Enhance rune bonus limit exceeded");
    }
  }

  private static void checkProtectionLimit(int protectionCount) {
    if (protectionCount > MAX_PROTECTION_RUNES_PER_ATTEMPT) {
      throw new IllegalArgumentException("At most one protection scroll is allowed per attempt");
    }
  }

  private static ResolvedRune readValidatedRune(
      Connection conn,
      long owner,
      Target target,
      long stoneId,
      Set<Long> consumedIds,
      Map.Entry<Integer, Integer> entry,
      PreparedStatement ps)
      throws SQLException {
    Integer slot = entry.getKey();
    Integer used = entry.getValue();
    if (slot == null || slot < 0 || used == null || used < 1) {
      throw new IllegalArgumentException("Invalid enhance rune slot or count");
    }
    ps.setLong(1, owner);
    ps.setInt(2, CONSUME_TAB);
    ps.setInt(3, MATERIAL_TAB);
    ps.setInt(4, slot);
    return readRune(conn, target, stoneId, consumedIds, slot, used, ps);
  }

  private static int safeAdd(int left, int right) {
    try {
      return Math.addExact(left, right);
    } catch (ArithmeticException ex) {
      throw new IllegalArgumentException("Enhance rune total overflow", ex);
    }
  }

  private static int safeMultiply(int left, int right) {
    try {
      return Math.multiplyExact(left, right);
    } catch (ArithmeticException ex) {
      throw new IllegalArgumentException("Enhance rune bonus overflow", ex);
    }
  }

  private static ResolvedRune readRune(
      Connection conn,
      Target target,
      long stoneId,
      Set<Long> consumedIds,
      int slot,
      int used,
      PreparedStatement ps)
      throws SQLException {
    ResolvedRune matched = null;
    String firstNonRune = null;
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long id = rs.getLong(1);
        String itemId = rs.getString(2);
        int stack = rs.getInt(3);
        int tab = rs.getInt(4);
        long itemRowId = rs.getLong(5);
        int itemBonusBps =
            runeBonusBps(conn, itemRowId, itemId, target.itemLevel(), target.level(), target.equipPart());
        boolean protection =
            isProtectionItem(conn, itemRowId, itemId, target.itemLevel(), target.level(), target.equipPart());
        if (itemBonusBps == 0 && !protection) {
          if (firstNonRune == null) {
            firstNonRune = itemId;
          }
          continue;
        }
        if (matched != null) {
          throw new IllegalArgumentException("Ambiguous enhance rune at slot " + slot);
        }
        if (id == target.id() || id == stoneId || !consumedIds.add(id)) {
          throw new IllegalArgumentException("Rune slot conflicts with enhance material");
        }
        if (used < 1 || stack < used) {
          throw new IllegalArgumentException("Invalid enhance rune item: " + itemId);
        }
        matched = new ResolvedRune(
            new ConsumedRune(id, tab, slot, itemId, used, stack - used), itemBonusBps, protection);
      }
    }
    if (matched != null) {
      return matched;
    }
    if (firstNonRune != null) {
      throw new IllegalArgumentException("Invalid enhance rune item: " + firstNonRune);
    }
    throw new IllegalArgumentException("Missing enhance rune at slot " + slot);
  }

  private static String expireFilter(Connection conn, String prefix) throws SQLException {
    if (!TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
      return "";
    }
    return " AND (COALESCE(" + prefix + "expire_time,'')='' OR julianday(" + prefix
        + "expire_time)>julianday('now'))";
  }
}
