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
    EnhanceService.assertNoActiveTradeEscrow(conn, owner);
    EnhanceService.EnhanceTarget target = EnhanceService.readTarget(conn, owner, tab, slot, worn);
    int curEnh = target.enhancement();
    int fee = soloEnabled
        ? SoloEconomy.enhanceFee(target.itemLevel(), curEnh)
        : EnhanceService.vanillaEnhanceFee(
            target.itemLevel(),
            target.grade(),
            curEnh,
            EnhanceService.equipPartCode(target.equipPart()));
    if (target.gold() < fee) {
      throw new IllegalArgumentException("Insufficient gold");
    }
    Stone stone = readSlotItem(conn, owner, materialTab, stoneSlot, stoneId, target);
    if (stone.id() == target.item() || stone.count() < 1) {
      throw new IllegalArgumentException("Invalid enhance stone");
    }
    RuneSelection selection = readRunes(conn, owner, target, stone.id(), runeIndexes, protectFlag);
    if (protectFlag && !selection.hasProtection()) {
      throw new IllegalArgumentException("Protection flag set without a valid protection scroll");
    }
    EnhanceService.assertNoActiveTradeEscrow(conn, owner);
    int legacyMisses = EnhanceInventoryWrites.readMisses(conn, target.item(), owner);
    boolean useJournal = UnifiedGameLedgerRepository.enabled() && StockIdentity.hasIdentityColumns(conn);
    int misses = useJournal
        ? readPriorMisses(conn, owner, target.item(), curEnh, legacyMisses)
        : legacyMisses;
    var roll = EnhanceService.rollEnhanceOutcome(conn, soloEnabled, useJournal, curEnh, misses, selection.bonusBps(), rng);
    var outcome = EnhanceService.settleOutcome(
        soloEnabled, curEnh, misses, roll.improved(), selection.hasProtection());
    // Protection scrolls are only consumed when a vanilla >= +10 failure actually triggers anti-downgrade.
    boolean consumeProtection = !soloEnabled && curEnh >= 10 && !roll.improved() && selection.hasProtection();
    List<ConsumedRune> consumed = selection.consumedRunes(consumeProtection);
    EnhancementJournal journal = useJournal
        ? openJournal(conn, owner, target.item(), stone, stoneId, consumed)
        : null;
    if (journal != null) {
      journal.prior(curEnh, legacyMisses);
    }
    commitWrites(
        conn, owner, target, stone, consumed, fee,
        outcome.nextLevel(), outcome.blessing(), outcome.legacyBlessing(), journal);
    EnhancementPrd.Forecast forecast =
        EnhanceService.resolveSoloForecast(
            soloEnabled,
            journal != null,
            outcome.nextLevel(),
            outcome.blessing(),
            roll.improved(),
            outcome.downgraded());
    var changed = org.jfzr.data.dao.QuestRuntimeDao.recordSuccessfulEnhancement(
        conn, owner, target.item(), curEnh, outcome.nextLevel(), grades == null ? List.of() : grades);
    int reportedLosses = EnhanceService.reportedBlessing(outcome, journal != null);
    var attempt = new EnhanceService.Attempt(
        target.item(), outcome.nextLevel(), reportedLosses, roll.improved(), fee, target.gold() - fee,
        stone.tab(), stoneSlot, target.wornSlot(), forecast, changed, outcome.downgraded());
    return new RuneEnhanceResult(attempt, curEnh, roll.chanceBps(), selection.bonusBps(),
        outcome.protectedApplied(), outcome.downgraded(), List.copyOf(consumed));
  }

  private record Stone(long id, int count, int tab) {}
  private record Roll(boolean improved, int chanceBps) {}
  private record ResolvedRune(ConsumedRune consumed, int bonusBps, boolean protection) {}
  private record RuneCandidate(
      long id, int tab, int slot, String itemId, int stack, int bonusBps, boolean protection) {}
  private record SlotCandidates(int slot, int used, List<RuneCandidate> candidates) {}

  private record RuneSelection(List<ResolvedRune> resolved, int bonusBps, boolean hasProtection) {
    List<ConsumedRune> consumedRunes(boolean consumeProtection) {
      List<ConsumedRune> out = new ArrayList<>(resolved.size());
      for (ResolvedRune entry : resolved) {
        if (!entry.protection() || consumeProtection) {
          out.add(entry.consumed());
        }
      }
      return out;
    }
  }

  private static int readPriorMisses(
      Connection conn, long owner, long targetId, int curEnh, int legacyMisses) throws SQLException {
    if (!TradeModels.tableExists(conn, "economy_enhance_pity")) {
      if (legacyMisses < 0 || legacyMisses > 10) {
        throw new IllegalArgumentException("Inconsistent pity progress");
      }
      return legacyMisses;
    }
    long gearUid = StockIdentity.owned(conn, owner, targetId);
    String sql = "SELECT misses FROM economy_enhance_pity WHERE instance_id=? AND item_uid=? AND level=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, targetId);
      ps.setLong(2, gearUid);
      ps.setInt(3, curEnh);
      try (ResultSet rs = ps.executeQuery()) {
        long value = rs.next() ? rs.getLong(1) : legacyMisses;
        if (value < 0 || value > 100 || Math.min(value, 10) != legacyMisses) {
          throw new IllegalArgumentException("Inconsistent pity progress");
        }
        return (int) value;
      }
    }
  }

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

  private static void commitWrites(
      Connection conn, long owner, EnhanceService.EnhanceTarget target, Stone stone, List<ConsumedRune> runes,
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
        next, target.item(), owner, target.enhancement());
    EnhanceInventoryWrites.updateOne(conn,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) "
            + "ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id",
        target.item(), owner, legacyBlessing);
    if (journal != null) {
      journal.apply(next, blessing, fee, target.gold() - fee);
    }
  }

  private static Stone readSlotItem(
      Connection conn, long owner, int materialTab, int slot, String itemId, EnhanceService.EnhanceTarget target)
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
            + EnhanceService.expireFilter(conn, "");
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
      Connection conn,
      long owner,
      EnhanceService.EnhanceTarget target,
      long stoneId,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag)
      throws SQLException {
    if (runeIndexes == null || runeIndexes.isEmpty()) {
      return new RuneSelection(List.of(), 0, false);
    }
    List<SlotCandidates> slotCandidates = collectSlotCandidates(conn, owner, target, runeIndexes);
    List<ResolvedRune> out = new ArrayList<>(slotCandidates.size());
    int bonusBps = 0;
    int bonusRuneCount = 0;
    int protectionCount = 0;
    Set<Long> consumedIds = new HashSet<>();
    for (int i = 0; i < slotCandidates.size(); i++) {
      SlotCandidates sc = slotCandidates.get(i);
      boolean preferProtection =
          protectFlag
              && protectionCount == 0
              && sc.used() <= MAX_PROTECTION_RUNES_PER_ATTEMPT
              && !hasOtherProtectionOnlySlot(slotCandidates, i);
      ResolvedRune resolved =
          resolveSlotCandidate(target, stoneId, consumedIds, sc, preferProtection);
      ConsumedRune rune = resolved.consumed();
      out.add(resolved);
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
    return new RuneSelection(out, bonusBps, protectionCount > 0);
  }

  private static List<SlotCandidates> collectSlotCandidates(
      Connection conn,
      long owner,
      EnhanceService.EnhanceTarget target,
      Map<Integer, Integer> runeIndexes)
      throws SQLException {
    String sql =
        "SELECT id,item_id,stack_count,tab,item_row_id FROM character_inventory "
            + "WHERE character_id=? AND tab IN (?,?) AND slot_index=? AND equipped=0"
            + EnhanceService.expireFilter(conn, "");
    List<SlotCandidates> collected = new ArrayList<>(runeIndexes.size());
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : runeIndexes.entrySet()) {
        Integer slot = entry.getKey();
        Integer used = entry.getValue();
        if (slot == null || slot < 0 || used == null || used < 1) {
          throw new IllegalArgumentException("Invalid enhance rune slot or count");
        }
        ps.setLong(1, owner);
        ps.setInt(2, CONSUME_TAB);
        ps.setInt(3, MATERIAL_TAB);
        ps.setInt(4, slot);
        collected.add(new SlotCandidates(slot, used, readSlotCandidates(conn, target, slot, ps)));
      }
    }
    return collected;
  }

  private static boolean hasOtherProtectionOnlySlot(List<SlotCandidates> all, int currentIdx) {
    for (int i = 0; i < all.size(); i++) {
      if (i == currentIdx) {
        continue;
      }
      List<RuneCandidate> cands = all.get(i).candidates();
      if (!cands.isEmpty() && cands.stream().allMatch(RuneCandidate::protection)) {
        return true;
      }
    }
    return false;
  }

  private static ResolvedRune resolveSlotCandidate(
      EnhanceService.EnhanceTarget target,
      long stoneId,
      Set<Long> consumedIds,
      SlotCandidates sc,
      boolean preferProtection) {
    RuneCandidate chosen = selectPreferredCandidate(sc.candidates(), preferProtection);
    if (chosen.id() == target.item() || chosen.id() == stoneId || !consumedIds.add(chosen.id())) {
      throw new IllegalArgumentException("Rune slot conflicts with enhance material");
    }
    if (sc.used() < 1 || chosen.stack() < sc.used()) {
      throw new IllegalArgumentException("Invalid enhance rune item: " + chosen.itemId());
    }
    ConsumedRune consumed =
        new ConsumedRune(
            chosen.id(), chosen.tab(), sc.slot(), chosen.itemId(), sc.used(), chosen.stack() - sc.used());
    return new ResolvedRune(consumed, chosen.bonusBps(), chosen.protection());
  }

  private static RuneCandidate selectPreferredCandidate(
      List<RuneCandidate> candidates, boolean preferProtection) {
    if (candidates.size() == 1) {
      return candidates.get(0);
    }
    List<RuneCandidate> filtered = new ArrayList<>(candidates.size());
    for (RuneCandidate c : candidates) {
      boolean matchesContext = preferProtection ? c.protection() : (!c.protection() && c.bonusBps() > 0);
      if (matchesContext) {
        filtered.add(c);
      }
    }
    List<RuneCandidate> pool = filtered.isEmpty() ? candidates : filtered;
    RuneCandidate best = pool.get(0);
    for (int i = 1; i < pool.size(); i++) {
      if (isHigherTabPriority(pool.get(i), best)) {
        best = pool.get(i);
      }
    }
    return best;
  }

  private static boolean isHigherTabPriority(RuneCandidate candidate, RuneCandidate current) {
    int candRank = candidate.tab() == CONSUME_TAB ? 0 : 1;
    int currRank = current.tab() == CONSUME_TAB ? 0 : 1;
    if (candRank != currRank) {
      return candRank < currRank;
    }
    return candidate.id() < current.id();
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

  private static List<RuneCandidate> readSlotCandidates(
      Connection conn, EnhanceService.EnhanceTarget target, int slot, PreparedStatement ps)
      throws SQLException {
    List<RuneCandidate> candidates = new ArrayList<>(2);
    String firstNonRune = null;
    try (ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        long id = rs.getLong(1);
        String itemId = rs.getString(2);
        int stack = rs.getInt(3);
        int tab = rs.getInt(4);
        long itemRowId = rs.getLong(5);
        int itemBonusBps =
            runeBonusBps(conn, itemRowId, itemId, target.itemLevel(), target.enhancement(), target.equipPart());
        boolean protection =
            isProtectionItem(conn, itemRowId, itemId, target.itemLevel(), target.enhancement(), target.equipPart());
        if (itemBonusBps == 0 && !protection) {
          if (firstNonRune == null) {
            firstNonRune = itemId;
          }
          continue;
        }
        candidates.add(new RuneCandidate(id, tab, slot, itemId, stack, itemBonusBps, protection));
      }
    }
    if (!candidates.isEmpty()) {
      return candidates;
    }
    if (firstNonRune != null) {
      throw new IllegalArgumentException("Invalid enhance rune item: " + firstNonRune);
    }
    throw new IllegalArgumentException("Missing enhance rune at slot " + slot);
  }
}
