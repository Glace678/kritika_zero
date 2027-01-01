// 【模块职责】按技能学习账本回滚角色技能与返还实际花费 SP。
// 【上游入口与下游输出】SkillActions 与消耗品路径调用；读取 character_skill_spending 和上次重置游标。
// 【线程模型与不变量】处理对应角色账本；默认技能和未花费点数不凭等级退款。
// 【安全修改指南（供人类与轻量 AI 阅读）】复核二次使用、异常顺序及物品和 SP 一次性事务。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.jfzr.combat.SkillBlessings;
import org.jfzr.data.dao.*;
import org.jfzr.economy.TradeModels;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Local native RESET_SKILLS consumable. The spending journal is authoritative; never mint refund SP
 * from an estimate.
 */
final class SkillResetSync {
  private SkillResetSync() {}

  record Result(
      FeatureDb.InvRow stone,
      int oldSp,
      int newSp,
      Map<String, Integer> levels,
      Set<Integer> cleared) {}

  private static final String INPUT =
      """
      SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice, d.definition_xml, v.expire_time
      FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
      JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab
      JOIN consumable_item_definition d ON d.item_id=v.item_id
      WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 AND i.UsableInfo_UseEffect='RESET_SKILLS'
      """;

  private static void publishSkillReset(GameContext ctx, Session clientSession, Result result) {
    SkillBlessings.clearForCharacter(clientSession.characterId());
    int skillTabIndex = SkillGrowthSync.resolveSkillTabIndex(ctx, clientSession.characterId());
    FeatureDb.InvRow before = result.stone();
    ctx.sendPacket(
        clientSession, new Packet(60812, ConsumableUseCodec.used(before, before.count() - 1)));
    for (var entry : result.levels().entrySet()) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              6821,
              ClassPromotionSync.skillLevel(
                  ctx.database(),
                  (long) clientSession.characterId(),
                  entry.getKey(),
                  entry.getValue(),
                  clientSession.playerSerial(),
                  skillTabIndex)));
    }

    for (int slot : result.cleared()) {
      ctx.sendPacket(clientSession, new Packet(6267, QuickSlotBuilder.build(slot, "SKILL", null)));
    }

    var role = ctx.characters().findById(clientSession.characterId());
    ctx.sendRaw(
        clientSession,
        new Packet(
            9317, ProgressionSync.playerInfo(role.name(), 2, result.newSp(), result.oldSp(), 0)));
    ctx.sendPacket(
        clientSession,
        new Packet(
            0xFE35,
            new PacketWriter()
                .u32(0)
                .u32(Integer.toUnsignedLong(skillTabIndex))
                .u32(Integer.toUnsignedLong(clientSession.playerSerial()))
                .toByteArray()));
    byte[] response =
        ConsumableUseCodec.reply(
            ctx,
            clientSession,
            new ConsumableUseDao.Outcome(
                "OK", "RESET_SKILLS", before, before.count() - 1, List.of(), ""));
    // The common item serializer owns the variable-length item. Verify the fixed zero-reward suffix
    // prior to setting the effect.
    byte[] tail =
        new PacketWriter()
            .fieldTag("UseItemOutputItems")
            .fieldTag("array")
            .u32(0)
            .fieldTag("RecoveredFatigues")
            .fieldTag("associative_array")
            .u32(0)
            .fieldTag("BlockExpiration")
            .u16(30425)
            .u64(0)
            .toByteArray();
    int pos = response.length - tail.length - 4;
    if (pos < 0 || !Arrays.equals(tail, 0, tail.length, response, pos + 4, response.length)) {
      throw new IllegalStateException("UseItem envelope does not match RESET_SKILLS layout");
    }

    response[pos] = 5;
    ctx.sendPacket(clientSession, new Packet(0x3725, response));
  }

  private static boolean isTownSafe(Session clientSession) {
    if (!clientSession.villageEntry()) {
      return false;
    }
    String runId = clientSession.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return false;
    }
    var room = clientSession.stageRoom();
    if (room == null) {
      return true;
    }
    var combat = room.combat();
    return combat == null
        || (combat.playerSerial() <= 0 && combat.monsterSerials().isEmpty());
  }

  private static void resetSpecialAttackState(GameContext ctx, Session clientSession) {
    P12WaveStateDao stateDao =
        new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    SpecialAttackStateService.resetActiveSession(
        stateDao, clientSession.characterId(), System.currentTimeMillis());
  }

  static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    if (packet.opcode() != 0xBBC1 || clientSession.characterId() <= 0) {
      return false;
    }

    ConsumableUseCodec.Request input;
    try {
      input = ConsumableUseCodec.request(packet.body());
    } catch (IllegalArgumentException invalid) {
      return false;
    }
    Result result;
    try (var connection = ctx.database().open()) {
      result =
          applyIfReset(connection, clientSession, input, true, () -> WearSync.selected(ctx, clientSession));
      if (result == null) {
        return false;
      }
    } catch (IllegalArgumentException rejected) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              0x3725,
              ConsumableUseCodec.reply(
                  ctx,
                  clientSession,
                  new ConsumableUseDao.Outcome("INVALID_DATA", "", null, 0, List.of(), ""))));
      return true;
    } catch (Exception currentFailure) {
      throw new IllegalStateException("Apply skill reset transaction", currentFailure);
    }
    resetSpecialAttackState(ctx, clientSession);
    publishSkillReset(ctx, clientSession, result);
    clientSession.actorStatusPublishedRevision(null);
    ActorEquipmentStatusSync.publish(ctx, clientSession);
    return true;
  }

  /** Non-reset items fall through without competing for a writer. Recheck ownership after acquiring it. */
  static Result applyIfReset(Connection connection, Session owner, ConsumableUseCodec.Request input)
      throws Exception {
    return applyIfReset(connection, owner, input, false, () -> true);
  }

  private static Result applyIfReset(
      Connection connection,
      Session owner,
      ConsumableUseCodec.Request input,
      boolean requireTownSafe,
      BooleanSupplier ownedCheck)
      throws Exception {
    try (var item = connection.prepareStatement(INPUT)) {
      item.setLong(1, owner.characterId());
      item.setInt(2, input.tab());
      item.setInt(3, input.slot());
      try (var initial = item.executeQuery()) {
        if (!initial.next()) {
          return null;
        }
      }
      if (requireTownSafe && !isTownSafe(owner)) {
        throw new IllegalArgumentException("Skill reset is only allowed in town");
      }
      if (!ownedCheck.getAsBoolean()) {
        throw new IllegalArgumentException("No owned character");
      }
      try (var transaction = new WriteTxn(connection)) {
        var result = reset(connection, item, owner, input);
        transaction.commit();
        return result;
      }
    }
  }

  static boolean hasLivingHp(double hp) {
    return Double.isFinite(hp) && (hp > 0.0 || hp == -1.0);
  }

  private static FeatureDb.InvRow checkedResetStone(
      PreparedStatement query, Session clientSession, ConsumableUseCodec.Request in)
      throws Exception {
    FeatureDb.InvRow stone;
    try (ResultSet rs = query.executeQuery()) {
      if (!rs.next() || rs.getInt(4) < 1) {
        throw new IllegalArgumentException("Reset stone unavailable");
      }

      stone = FeatureDb.InvRow.fromBagResultSet(rs, in.tab(), in.slot());
      var use = QuestRulesDao.parse(rs.getString(6)).child("UsableInfo");
      if (!"RESET_SKILLS".equals(use.value("UseEffect"))
          || !use.child("Params").pairs().isEmpty()
          || !use.child("PlayerInfoStates").empty()
          || !use.child("DailyUseCountLimit").empty()
          || !(use.value("CooldownCategory").isBlank()
              || use.value("CooldownCategory").equals("NONE"))
          || (clientSession.villageEntry()
              && "false".equalsIgnoreCase(use.value("CanUseInVillage")))
          || !use.value("LimitLevel").replace(" ", "").matches("(\\(0,0\\))?")
          || (rs.getString(7) != null
              && !rs.getString(7).isBlank()
              && !Set.of("0", "1900-01-01 00:00:00").contains(rs.getString(7)))) {
        throw new IllegalArgumentException("Unverified conditional reset item");
      }
    }
    return stone;
  }

  private record SpendingHistory(
      int before,
      int refund,
      long high,
      Map<String, Integer> levels,
      Map<String, Integer> previous) {}

  private static SpendingHistory readSpendingHistory(Connection connection, long characterId)
      throws Exception {
    int before = CharacterProgressionDao.state(connection, characterId).skillPoints();
    int refund = 0;
    long high = 0;
    var levels = new LinkedHashMap<String, Integer>();
    var previous = new HashMap<String, Integer>();
    String select = """
        SELECT id,skill_id,old_level,new_level,sp_cost FROM character_skill_spending WHERE character_id=?
        AND id>coalesce((SELECT last_id FROM character_skill_reset_mark WHERE character_id=?),0) ORDER BY id
        """;
    try (var query = connection.prepareStatement(select)) {
      query.setLong(1, characterId);
      query.setLong(2, characterId);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          high = rows.getLong(1);
          String skill = rows.getString(2);
          int old = rows.getInt(3);
          int next = rows.getInt(4);
          int cost = rows.getInt(5);
          if (old < 0 || next <= old || cost < 0 || previous.getOrDefault(skill, old) != old) {
            throw new IllegalArgumentException("Ambiguous spending history");
          }
          levels.putIfAbsent(skill, old);
          previous.put(skill, next);
          refund = Math.addExact(refund, cost);
        }
      }
    }
    return new SpendingHistory(before, refund, high, levels, previous);
  }

  private static boolean matchesAutoGrowth(
      Connection connection, long characterId, String skill, int expected, int actual)
      throws SQLException {
    if (actual <= expected) {
      return false;
    }
    String rule = """
        SELECT ch.level,s.SkillDetailInfo_MinLevelToLearn,s.SkillDetailInfo_LearnInterval,
               s.SkillDetailInfo_MaxLevel,s.SkillDetailInfo_AutoLearnSkillLevel,s.SkillDetailInfo_LimitedLevel
        FROM skill_level_growth_rule rule JOIN Skill s ON s.Id=rule.skill_id
        JOIN game_character ch ON ch.id=? JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=ch.class_id
        WHERE rule.enabled=1 AND rule.skill_id=?
          AND (s.OwnerClassType=ci.Id OR ('|'||s.UsableClassTypeList||'|') LIKE ('%|'||ci.Id||'|%'))
          AND s.SkillType='PASSIVE' AND CAST(s.SkillDetailInfo_SpToLearn AS INTEGER)=0
        """;
    try (var query = connection.prepareStatement(rule)) {
      query.setLong(1, characterId);
      query.setString(2, skill);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return false;
        }
        int maximum = rows.getInt(4);
        int limit = rows.getInt(6);
        int target = SkillGrowthDao.level(
            rows.getInt(1), rows.getInt(2), rows.getInt(3), maximum, rows.getInt(5),
            limit == 0 ? maximum : limit);
        if (target != actual) {
          return false;
        }
      }
    }
    String event = """
        SELECT 1 FROM character_skill_growth_event
        WHERE character_id=? AND skill_id=? AND new_level=? AND (old_level IS NULL OR old_level>=?)
        LIMIT 1
        """;
    try (var query = connection.prepareStatement(event)) {
      query.setLong(1, characterId);
      query.setString(2, skill);
      query.setInt(3, actual);
      query.setInt(4, expected);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private record PaidSkillMatch(boolean activePresent, Integer slot) {}

  private static boolean matchesSnapshotLevel(
      Connection connection, long characterId, String skill, int expected) throws SQLException {
    if (!TradeModels.tableExists(connection, SkillTabSnapshotStore.TABLE_NAME)) {
      return false;
    }
    String sql =
        "SELECT level FROM " + SkillTabSnapshotStore.TABLE_NAME
            + " WHERE character_id=? AND skill_id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, characterId);
      query.setString(2, skill);
      return hasMatchingSnapshotRow(connection, characterId, skill, expected, query);
    }
  }

  private static boolean hasMatchingSnapshotRow(
      Connection connection, long characterId, String skill, int expected, PreparedStatement query)
      throws SQLException {
    try (var rows = query.executeQuery()) {
      while (rows.next()) {
        int snapLevel = rows.getInt(1);
        if (snapLevel == expected
            || matchesAutoGrowth(connection, characterId, skill, expected, snapLevel)) {
          return true;
        }
      }
    }
    return false;
  }

  private static PaidSkillMatch paidSlot(
      Connection connection, long characterId, PreparedStatement query, String skill, int expected)
      throws SQLException {
    query.setString(2, skill);
    try (var rows = query.executeQuery()) {
      if (!rows.next()) {
        if (matchesSnapshotLevel(connection, characterId, skill, expected)) {
          return new PaidSkillMatch(false, null);
        }
        throw new IllegalArgumentException("Skill changed outside paid history");
      }
      int actual = rows.getInt(1);
      int slotValue = rows.getInt(2);
      Integer slot = rows.wasNull() ? null : slotValue;
      if (actual == expected || matchesAutoGrowth(connection, characterId, skill, expected, actual)) {
        return new PaidSkillMatch(true, slot);
      }
      if (actual < expected && matchesSnapshotLevel(connection, characterId, skill, expected)) {
        return new PaidSkillMatch(true, slot);
      }
      throw new IllegalArgumentException("Skill changed outside paid history");
    }
  }

  private static void restorePaidSkillLevels(Connection connection, long characterId,
      SpendingHistory history, Set<Integer> cleared) throws SQLException {
    String current = "SELECT level,slot_order FROM character_skill WHERE character_id=? AND skill_id=?";
    String restore = "UPDATE character_skill SET level=?,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND skill_id=?";
    String remove = "DELETE FROM character_skill WHERE character_id=? AND skill_id=?";
    try (var read = connection.prepareStatement(current);
        var save = connection.prepareStatement(restore);
        var delete = connection.prepareStatement(remove)) {
      read.setLong(1, characterId);
      save.setLong(2, characterId);
      delete.setLong(1, characterId);
      for (var skill : history.levels().entrySet()) {
        String name = skill.getKey();
        PaidSkillMatch match =
            paidSlot(connection, characterId, read, name, history.previous().get(name));
        if (!match.activePresent()) {
          continue;
        }
        int base = skill.getValue();
        int changed;
        if (base > 0) {
          save.setInt(1, base);
          save.setString(3, name);
          changed = save.executeUpdate();
        } else {
          delete.setString(2, name);
          changed = delete.executeUpdate();
          if (match.slot() != null) {
            cleared.add(match.slot());
          }
        }
        if (changed != 1) {
          throw new SQLException("Skill changed during reset");
        }
      }
    }
  }

  private static void synchronizedLevels(Connection connection, long characterId,
      Map<String, Integer> levels) throws Exception {
    SkillGrowthDao.synchronize(connection, characterId);
    String select = "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?";
    try (var query = connection.prepareStatement(select)) {
      query.setLong(1, characterId);
      for (var skill : levels.entrySet()) {
        query.setString(2, skill.getKey());
        try (var rows = query.executeQuery()) {
          skill.setValue(rows.next() ? rows.getInt(1) : 0);
        }
      }
    }
  }

  private static void recordRefund(Connection connection, long characterId, int after, long high)
      throws SQLException {
    String points = "UPDATE character_progression SET skill_points=? WHERE character_id=?";
    String mark = """
        INSERT INTO character_skill_reset_mark(character_id,last_id) VALUES(?,?)
        ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id
        """;
    try (var save = connection.prepareStatement(points); var cursor = connection.prepareStatement(mark)) {
      save.setInt(1, after);
      save.setLong(2, characterId);
      if (save.executeUpdate() != 1) {
        throw new SQLException("Missing progression row");
      }
      cursor.setLong(1, characterId);
      cursor.setLong(2, high);
      if (cursor.executeUpdate() != 1) {
        throw new SQLException("Skill reset cursor was not recorded");
      }
    }
    String receipt = """
        SELECT 1 FROM character_progression p JOIN character_skill_reset_mark m
          ON m.character_id=p.character_id
        WHERE p.character_id=? AND p.skill_points=? AND m.last_id=?
        """;
    try (var query = connection.prepareStatement(receipt)) {
      query.setLong(1, characterId);
      query.setInt(2, after);
      query.setLong(3, high);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Skill reset receipt differs from recorded refund");
        }
      }
    }
  }

  private static void consumeStone(Connection connection, long characterId, FeatureDb.InvRow stone)
      throws SQLException {
    String mutate = stone.count() == 1
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
        : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=? AND stack_count=?";
    try (var change = connection.prepareStatement(mutate)) {
      change.setLong(1, stone.id());
      change.setLong(2, characterId);
      change.setInt(3, stone.count());
      if (change.executeUpdate() != 1) {
        throw new SQLException("Reset stone changed during transaction");
      }
    }
    verifyStoneDebit(connection, characterId, stone);
  }

  private static void verifyStoneDebit(Connection connection, long role, FeatureDb.InvRow stone)
      throws SQLException {
    int remaining = stone.count() - 1;
    try (var query = connection.prepareStatement(
        "SELECT character_id,stack_count FROM character_inventory WHERE id=?")) {
      query.setLong(1, stone.id());
      try (var rows = query.executeQuery()) {
        boolean present = rows.next();
        boolean exact = remaining == 0 ? !present
            : present && rows.getLong(1) == role && rows.getInt(2) == remaining;
        if (!exact) {
          throw new SQLException("Reset stone debit differs from the requested count");
        }
      }
    }
  }

  private static Result reset(
      Connection connection,
      PreparedStatement query,
      Session clientSession,
      ConsumableUseCodec.Request in)
      throws Exception {
    long characterId = clientSession.characterId();
    if (!clientSession.villageEntry()
        || !hasLivingHp(clientSession.combatPlayerHp())
        || in.slot() < 0
        || in.slot() >= InventoryCapacityDao.capacity(connection, characterId, in.tab())) {
      throw new IllegalArgumentException("Invalid slot or actor");
    }
    var stone = checkedResetStone(query, clientSession, in);
    var history = readSpendingHistory(connection, characterId);
    if (history.levels().isEmpty()) {
      throw new IllegalArgumentException("No purchased levels to reset");
    }
    var cleared = new LinkedHashSet<Integer>();
    restorePaidSkillLevels(connection, characterId, history, cleared);
    SkillTabSnapshotStore.clearSnapshots(connection, characterId);
    synchronizedLevels(connection, characterId, history.levels());
    int after = Math.addExact(history.before(), history.refund());
    recordRefund(connection, characterId, after, history.high());
    consumeStone(connection, characterId, stone);
    return new Result(stone, history.before(), after, history.levels(), cleared);
  }
}
