// 【模块职责】按技能学习账本回滚角色技能与返还实际花费 SP。
// 【上游入口与下游输出】SkillActions 与消耗品路径调用；读取 character_skill_spending 和上次重置游标。
// 【线程模型与不变量】处理对应角色账本；默认技能和未花费点数不凭等级退款。
// 【安全修改指南（供人类与轻量 AI 阅读）】复核二次使用、异常顺序及物品和 SP 一次性事务。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.*;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Local native RESET_SKILLS consumable. The spending journal is authoritative; never mint refund SP
 * from an estimate.
 */
final class SkillResetSync {
  private SkillResetSync() {}

  private record Result(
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
    FeatureDb.InvRow before = result.stone();
    ctx.sendPacket(
        clientSession, new Packet(60812, ConsumableUseCodec.used(before, before.count() - 1)));
    for (var entry : result.levels().entrySet()) {
      ctx.sendPacket(
          clientSession,
          new Packet(
              6821,
              ClassPromotionSync.skillLevel(
                  entry.getKey(), entry.getValue(), clientSession.playerSerial(), 0)));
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
                .u32(0)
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
    try (Connection connection = ctx.database().open();
        PreparedStatement statement = connection.prepareStatement(INPUT)) {
      statement.setLong(1, clientSession.characterId());
      statement.setInt(2, input.tab());
      statement.setInt(3, input.slot());
      try (ResultSet row = statement.executeQuery()) {
        if (!row.next()) {
          return false;
        }
      }
      try (Statement tx = connection.createStatement()) {
        tx.execute("BEGIN IMMEDIATE");
        try {
          result = reset(connection, statement, clientSession, input);
          tx.execute("COMMIT");
        } catch (Exception failure) {
          tx.execute("ROLLBACK");
          throw failure;
        }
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
    publishSkillReset(ctx, clientSession, result);
    return true;
  }

  private static FeatureDb.InvRow checkedResetStone(
      PreparedStatement query, Session clientSession, ConsumableUseCodec.Request in)
      throws Exception {
    FeatureDb.InvRow stone;
    try (ResultSet rs = query.executeQuery()) {
      if (!rs.next() || rs.getInt(4) < 1) {
        throw new IllegalArgumentException("Reset stone unavailable");
      }

      stone =
          new FeatureDb.InvRow(
              rs.getLong(1),
              in.slot(),
              in.tab(),
              rs.getLong(2),
              rs.getString(3),
              rs.getInt(4),
              false,
              rs.getString(5));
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

  private static SpendingHistory readSpendingHistory(Connection connection, long cid)
      throws Exception {
    int before = CharacterProgressionDao.state(connection, cid).skillPoints(), refund = 0;
    long high = 0;
    Map<String, Integer> levels = new LinkedHashMap<>(), previous = new HashMap<>();
    try (PreparedStatement findCharacterSkillSpending =
        connection.prepareStatement(
            """
            SELECT id,skill_id,old_level,new_level,sp_cost FROM character_skill_spending WHERE character_id=?
            AND id>coalesce((SELECT last_id FROM character_skill_reset_mark WHERE character_id=?),0) ORDER BY id
            """)) {
      findCharacterSkillSpending.setLong(1, cid);
      findCharacterSkillSpending.setLong(2, cid);
      try (ResultSet rows = findCharacterSkillSpending.executeQuery()) {
        while (rows.next()) {
          high = rows.getLong(1);
          String id = rows.getString(2);
          int old = rows.getInt(3), next = rows.getInt(4), spent = rows.getInt(5);
          if (old < 0 || next <= old || spent < 0 || previous.getOrDefault(id, old) != old) {
            throw new IllegalArgumentException("Ambiguous spending history");
          }

          levels.putIfAbsent(id, old);
          previous.put(id, next);
          refund = Math.addExact(refund, spent);
        }
      }
    }
    return new SpendingHistory(before, refund, high, levels, previous);
  }

  private static void restorePaidSkillLevels(
      Connection connection,
      long cid,
      Map<String, Integer> levels,
      Map<String, Integer> previous,
      Set<Integer> cleared)
      throws SQLException {
    for (var entry : levels.entrySet()) {
      String id = entry.getKey();
      int base = entry.getValue();
      Integer slot;
      try (PreparedStatement findCharacterSkill =
          connection.prepareStatement(
              "SELECT level,slot_order FROM character_skill WHERE character_id=? AND skill_id=?")) {
        findCharacterSkill.setLong(1, cid);
        findCharacterSkill.setString(2, id);
        try (ResultSet currentRows = findCharacterSkill.executeQuery()) {
          if (!currentRows.next() || currentRows.getInt(1) != previous.get(id)) {
            throw new IllegalArgumentException("Skill changed outside paid history");
          }

          int n = currentRows.getInt(2);
          slot = currentRows.wasNull() ? null : n;
        }
      }
      try (PreparedStatement deleteCharacterSkill =
          connection.prepareStatement(
              base > 0
                  ? "UPDATE character_skill SET level=?,updated_at=CURRENT_TIMESTAMP WHERE"
                      + " character_id=? AND skill_id=?"
                  : "DELETE FROM character_skill WHERE character_id=? AND skill_id=?")) {
        int i = 0;
        if (base > 0) {
          deleteCharacterSkill.setInt(++i, base);
        }
        deleteCharacterSkill.setLong(++i, cid);
        deleteCharacterSkill.setString(++i, id);
        if (deleteCharacterSkill.executeUpdate() != 1) {
          throw new SQLException("Skill changed during reset");
        }
      }
      if (base == 0 && slot != null) {
        cleared.add(slot);
      }
    }
  }

  private static Result reset(
      Connection connection,
      PreparedStatement query,
      Session clientSession,
      ConsumableUseCodec.Request in)
      throws Exception {
    long cid = clientSession.characterId();
    FeatureDb.InvRow stone;
    if (clientSession.combatPlayerHp() == 0
        || in.slot() < 0
        || in.slot() >= InventoryCapacityDao.capacity(connection, cid, in.tab())) {
      throw new IllegalArgumentException("Invalid slot or actor");
    }

    stone = checkedResetStone(query, clientSession, in);
    var history = readSpendingHistory(connection, cid);
    int before = history.before(), refund = history.refund();
    long high = history.high();
    Map<String, Integer> levels = history.levels(), previous = history.previous();
    Set<Integer> cleared = new LinkedHashSet<>();
    if (levels.isEmpty()) {
      throw new IllegalArgumentException("No purchased levels to reset");
    }

    restorePaidSkillLevels(connection, cid, levels, previous, cleared);
    SkillGrowthDao.synchronize(connection, cid);
    for (var currentEntry : levels.entrySet()) {
      try (PreparedStatement currentFindCharacterSkill =
          connection.prepareStatement(
              "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
        currentFindCharacterSkill.setLong(1, cid);
        currentFindCharacterSkill.setString(2, currentEntry.getKey());
        try (ResultSet localRows = currentFindCharacterSkill.executeQuery()) {
          currentEntry.setValue(localRows.next() ? localRows.getInt(1) : 0);
        }
      }
    }

    int after = Math.addExact(before, refund);
    try (PreparedStatement updateCharacterProgression =
        connection.prepareStatement(
            "UPDATE character_progression SET skill_points=? WHERE character_id=?")) {
      updateCharacterProgression.setInt(1, after);
      updateCharacterProgression.setLong(2, cid);
      if (updateCharacterProgression.executeUpdate() != 1) {
        throw new SQLException("Missing progression row");
      }
    }
    try (PreparedStatement insertCharacterSkillResetMark =
        connection.prepareStatement(
            "INSERT INTO character_skill_reset_mark(character_id,last_id) VALUES(?,?) ON"
                + " CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id")) {
      insertCharacterSkillResetMark.setLong(1, cid);
      insertCharacterSkillResetMark.setLong(2, high);
      insertCharacterSkillResetMark.executeUpdate();
    }
    try (PreparedStatement deleteCharacterInventory =
        connection.prepareStatement(
            stone.count() == 1
                ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
                : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND"
                    + " character_id=? AND stack_count=?")) {
      deleteCharacterInventory.setLong(1, stone.id());
      deleteCharacterInventory.setLong(2, cid);
      deleteCharacterInventory.setInt(3, stone.count());
      if (deleteCharacterInventory.executeUpdate() != 1) {
        throw new SQLException("Reset stone changed during transaction");
      }
    }
    return new Result(stone, before, after, levels, cleared);
  }
}
