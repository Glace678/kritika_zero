// 【模块职责】衔接原生强化请求、服务回执和装备背包通知。
// 【上游入口与下游输出】GameHandler 路由请求，EnhanceService 处理强化，0x18AE 发布强化结果。
// 【线程模型与不变量】按当前角色及装备目标处理；装备通知从结算后行读取，不据提示重算。
// 【安全修改指南（供人类与轻量 AI 阅读）】改协议前核对强化前置、失败保留原等级及背包读回。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.random.RandomGenerator;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloEconomy;
import org.jfzr.data.Database;
import org.jfzr.feature.*;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

public final class EnhanceSync {
  private static final int MAX_RUNE_ENTRIES = 8;

  public record ConsumedRune(long inventoryId, int tab, int slot, String itemId, int usedCount, int remaining) {}

  public record RuneEnhanceResult(
      EnhanceService.Attempt attempt,
      int previousLevel,
      int chanceBps,
      int bonusBps,
      boolean protectedApplied,
      boolean downgraded,
      List<ConsumedRune> consumedRunes) {}

  private record ParsedRequest(
      int tab, int slot, int stone, String material, Map<Integer, Integer> runeIndexes, boolean protectFlag) {}

  public static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    if (packet.opcode() != 0xE61E) {
      return false;
    }
    if (!ctx.database().solo().enabled()
        || !clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.combatPlayerHp() == 0) {
      return true;
    }
    ParsedRequest req = parseRequest(packet.body());
    if (req == null) {
      return true;
    }
    executeRequest(ctx, clientSession, req);
    return true;
  }

  private static ParsedRequest parseRequest(byte[] body) {
    if (body.length < 34 || body.length > 512) {
      return null;
    }
    try {
      var reader = new PacketReader(body);
      int tab = (int) reader.u32();
      int slot = (int) reader.u32();
      Map<Integer, Integer> runes = readRuneIndexes(reader);
      if (runes == null) {
        return null;
      }
      int stone = (int) reader.u32();
      reader.u32();
      reader.u32();
      int protectByte = reader.u8();
      if (protectByte > 1) {
        return null;
      }
      String material = QuestCodec.readString(reader);
      if (reader.u8() != 0 || (reader.remaining() != 0 && reader.remaining() != 3)) {
        return null;
      }
      return new ParsedRequest(tab, slot, stone, material, runes, protectByte == 1);
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return null;
    }
  }

  private static Map<Integer, Integer> readRuneIndexes(PacketReader reader) {
    int runeTag = reader.u16();
    int runeKind = reader.u16();
    // JFZR.exe (0x0143c590) uses std::map<uint32,int32> (52878); accept 14652 for legacy fixtures.
    if (runeTag != OpcodeHash.hash16("RuneIndexes") || (runeKind != 52878 && runeKind != 14652)) {
      return null;
    }
    long count = reader.u32();
    if (count < 0 || count > MAX_RUNE_ENTRIES) {
      return null;
    }
    Map<Integer, Integer> runes = new LinkedHashMap<>();
    for (int i = 0; i < count; i++) {
      int runeSlot = (int) reader.u32();
      int qty = runeKind == 52878 ? (int) reader.u32() : 1;
      if (runeSlot < 0 || qty < 1 || qty > 10 || runes.containsKey(runeSlot)) {
        return null;
      }
      runes.put(runeSlot, qty);
    }
    return Map.copyOf(runes);
  }

  private static void executeRequest(GameContext ctx, Session clientSession, ParsedRequest req) {
    try {
      int owner = clientSession.characterId();
      var grades = QuestGradeOrder.forContext(ctx);
      EnhanceService.Attempt attempt;
      List<ConsumedRune> consumedRunes = List.of();
      if (req.runeIndexes().isEmpty() && !req.protectFlag()) {
        attempt = new EnhanceService(ctx.database(), ThreadLocalRandom.current(), grades)
            .apply(owner, req.tab(), req.slot(), req.stone(), req.material());
      } else {
        RuneEnhanceResult res = applyWithRunes(
            ctx.database(), owner, req.tab(), req.slot(), req.stone(), req.material(),
            req.runeIndexes(), req.protectFlag(), ThreadLocalRandom.current(), grades);
        attempt = res.attempt();
        consumedRunes = res.consumedRunes();
      }
      var inv = new FeatureDb(ctx.database()).inventory(owner);
      publishTarget(ctx, clientSession, attempt, inv);
      publishConsumedRunes(ctx, clientSession, consumedRunes, inv);
      publishMaterialAndResult(ctx, clientSession, attempt, inv);
      new QuestSync(ctx).publishCommittedQuestChanges(clientSession, owner, attempt.changedQuests());
    } catch (IllegalArgumentException ex) {
      ctx.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("强化条件不满足，请检查装备、金币、强化石或符文。")));
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Local enhancement transaction failed", sqlFailure);
    }
  }

  private static void publishConsumedRunes(
      GameContext ctx, Session clientSession, List<ConsumedRune> runes, List<FeatureDb.InvRow> inv) {
    for (ConsumedRune rune : runes) {
      var stack = inv.stream()
          .filter(row -> row.tab() == rune.tab() && row.slot() == rune.slot() && !row.equipped())
          .findFirst()
          .orElse(null);
      byte[] payload = stack == null
          ? BackpackSender.buildEmpty(rune.tab(), rune.slot())
          : BackpackSender.buildDefinition(stack, stack.count());
      ctx.sendPacket(clientSession, new Packet(60812, payload));
    }
  }

  private static void publishMaterialAndResult(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      java.util.List<FeatureDb.InvRow> inv) {
    var materialStack =
        inv.stream()
            .filter(
                row ->
                    row.tab() == attempt.materialTab()
                        && row.slot() == attempt.materialSlot()
                        && !row.equipped())
            .findFirst()
            .orElse(null);
    ctx.sendPacket(
        clientSession,
        new Packet(
            60812,
            materialStack == null
                ? BackpackSender.buildEmpty(attempt.materialTab(), attempt.materialSlot())
                : BackpackSender.buildDefinition(materialStack, materialStack.count())));
    GoldSender.send(ctx, clientSession, attempt.gold());
    // Dated client enum registration: SUCCESS=0, FAILED=1, DESTROYED=2. Never send DESTROYED.
    var packetWriter =
        new PacketWriter()
            .u32(attempt.improved() ? 0 : 1)
            .fieldTag("RewardItems")
            .u16(14652)
            .u32(0)
            .fieldTag("BlockExpiration")
            .u16(30425)
            .u64(0)
            .u32(attempt.losses())
            .u32(attempt.level());
    ctx.sendPacket(clientSession, new Packet(0x18AE, packetWriter.toByteArray()));
    if (!attempt.improved()) {
      ctx.sendPacket(
          clientSession,
          new Packet(3695, RoleListBuilder.wstr(failureNotice(attempt))));
    }
  }

  private static String percent(int basisPoints) {
    return String.format(java.util.Locale.ROOT, "%d.%02d%%", basisPoints / 100, basisPoints % 100);
  }

  /** 保留原有结果包字节布局；只有使用统一账本的未升级回执才有下一次的精确预报。 */
  public static String failureNotice(EnhanceService.Attempt attempt) {
    if (attempt.improved()) {
      throw new IllegalArgumentException("No miss notice for a success");
    }
    String prefix = "强化未升级，装备和原等级保留。祝福次数：" + attempt.losses();
    var pity = attempt.forecast();
    if (pity == null) {
      return prefix;
    }
    if (pity.guaranteed()) {
      return prefix + "。匠神充能：" + percent(pity.chargeBps()) + "，下一次必定成功。";
    }
    return prefix + "。匠神充能：" + percent(pity.chargeBps()) + "，下次成功率：" + percent(pity.chanceBps()) + "。";
  }

  // Only the caller owning the authenticated session can publish this committed mutation.
  public static void publishTarget(
      GameContext ctx,
      Session clientSession,
      EnhanceService.Attempt attempt,
      java.util.List<FeatureDb.InvRow> bag) {
    if (attempt.wornSlot() == null) {
      var row =
          bag.stream()
              .filter(invRow -> invRow.id() == attempt.item() && !invRow.equipped())
              .findFirst()
              .orElseThrow();
      ctx.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildDefinition(row, row.count())));
      return;
    }
    var snap = ctx.equipment().snapshot(clientSession.characterId());
    var entry = snap.item(attempt.wornSlot());
    if (entry == null || entry.inventoryId() != attempt.item()) {
      throw new IllegalStateException("Equipped item changed before publication");
    }

    var role = ctx.characters().findById(clientSession.characterId());
    if (role == null) {
      throw new IllegalStateException("Unknown equipment owner");
    }

    clientSession.equipmentSnapshot(snap);
    // The ordinary SetEquipmentSlots publication also recalculates player status and town combat
    // power.
    ctx.sendPacket(
        clientSession,
        EquipmentSync.delta(
            snap, role.name(), clientSession.playerSerial(), attempt.wornSlot(), true));
    clientSession.equipmentPublishedRevision(snap.revision());
  }

  public static RuneEnhanceResult applyWithRunes(
      Database db,
      long characterId,
      int tab,
      int slot,
      int stoneSlot,
      String stoneId,
      Map<Integer, Integer> runeIndexes,
      boolean protectFlag,
      RandomGenerator rng,
      List<String> questGrades)
      throws SQLException {
    if (characterId <= 0 || tab < 0 || slot < 0 || stoneSlot < 0 || stoneId == null || stoneId.isBlank()) {
      throw new IllegalArgumentException("Invalid rune enhance parameters");
    }
    try (Connection conn = db.open();
        Statement tx = conn.createStatement()) {
      tx.execute("BEGIN IMMEDIATE");
      try {
        RuneEnhanceResult res =
            runLockedRuneEnhance(conn, characterId, tab, slot, stoneSlot, stoneId, runeIndexes, protectFlag, rng, questGrades);
        tx.execute("COMMIT");
        return res;
      } catch (Exception ex) {
        try {
          tx.execute("ROLLBACK");
        } catch (SQLException rollbackErr) {
          ex.addSuppressed(rollbackErr);
        }
        throw ex;
      }
    }
  }

  public static int runeBonusBps(String itemId) {
    String lower = itemId == null ? "" : itemId.toLowerCase(Locale.ROOT);
    if (lower.contains("goldrune")) {
      return 2500;
    }
    if (lower.contains("purplerune")) {
      return 1500;
    }
    if (lower.contains("bluerune")) {
      return 1000;
    }
    if (lower.contains("greenrune")) {
      return 600;
    }
    if (lower.contains("whiterune")) {
      return 300;
    }
    if (lower.contains("rune")) {
      return 500;
    }
    return 0;
  }

  public static boolean isProtectionItem(String itemId) {
    String lower = itemId == null ? "" : itemId.toLowerCase(Locale.ROOT);
    return lower.contains("protect") || lower.contains("shield") || lower.contains("safeguard");
  }

  private static RuneEnhanceResult runLockedRuneEnhance(
      Connection conn, long owner, int tab, int slot, int stoneSlot, String stoneId,
      Map<Integer, Integer> runeIndexes, boolean protectFlag, RandomGenerator rng, List<String> grades)
      throws SQLException {
    long[] target = readEnhanceTarget(conn, owner, tab, slot);
    long targetId = target[0], curEnh = target[1], itemLevel = target[2], gold = target[3];
    if (curEnh < 0 || curEnh >= 20) {
      throw new IllegalArgumentException("Enhancement at cap");
    }
    int fee = SoloEconomy.enhanceFee((int) itemLevel, (int) curEnh);
    if (gold < fee) {
      throw new IllegalArgumentException("Insufficient gold");
    }
    long[] stone = readSlotItem(conn, owner, stoneSlot, stoneId);
    if (stone[0] == targetId || stone[1] < 1) {
      throw new IllegalArgumentException("Invalid enhance stone");
    }
    List<ConsumedRune> runes = consumeRunes(conn, owner, targetId, runeIndexes);
    int bonusBps = 0;
    boolean hasProtection = false;
    for (ConsumedRune rune : runes) {
      bonusBps += runeBonusBps(rune.itemId()) * rune.usedCount();
      hasProtection = hasProtection || isProtectionItem(rune.itemId());
    }
    if (protectFlag && !hasProtection) {
      throw new IllegalArgumentException("Protection flag set without a valid protection scroll");
    }
    int misses = readMisses(conn, targetId, owner);
    int chanceBps = Math.min(10000, SoloEconomy.enhanceChance((int) curEnh, misses) + bonusBps);
    boolean improved = rng.nextInt(10000) < chanceBps;
    boolean downgraded = !improved && !hasProtection && curEnh >= 10;
    int next = (int) curEnh;
    if (improved) {
      next = (int) curEnh + 1;
    } else if (downgraded) {
      next = (int) curEnh - 1;
    }
    int blessing = improved ? 0 : Math.min(10, misses + 1);
    execUpdate(conn, "UPDATE game_character SET gold=gold-? WHERE id=? AND gold>=?", fee, owner, fee);
    decrementStack(conn, owner, stone[0], (int) stone[1], 1);
    execUpdate(conn, "UPDATE character_inventory SET enhance_level=? WHERE id=? AND character_id=?", next, targetId, owner);
    execUpdate(conn,
        "INSERT INTO solo_enhance_blessing(instance_id,character_id,misses) VALUES(?,?,?) "
            + "ON CONFLICT(instance_id) DO UPDATE SET misses=excluded.misses,character_id=excluded.character_id",
        targetId, owner, blessing);
    var changed = org.jfzr.data.dao.QuestRuntimeDao.recordSuccessfulEnhancement(
        conn, owner, targetId, (int) curEnh, next, grades == null ? List.of() : grades);
    var attempt = new EnhanceService.Attempt(
        targetId, next, blessing, improved, fee, gold - fee, (int) stone[2], stoneSlot, null, null, changed);
    return new RuneEnhanceResult(attempt, (int) curEnh, chanceBps, bonusBps, hasProtection && !improved, downgraded, List.copyOf(runes));
  }

  private static long[] readEnhanceTarget(Connection conn, long owner, int tab, int slot) throws SQLException {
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
        return new long[] {rs.getLong(1), rs.getInt(2), rs.getInt(3), rs.getLong(4)};
      }
    }
  }

  private static long[] readSlotItem(Connection conn, long owner, int slot, String itemId) throws SQLException {
    String sql = "SELECT id,stack_count,tab FROM character_inventory WHERE character_id=? AND item_id=? AND slot_index=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, itemId);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Missing material: " + itemId);
        }
        return new long[] {rs.getLong(1), rs.getInt(2), rs.getInt(3)};
      }
    }
  }

  private static List<ConsumedRune> consumeRunes(
      Connection conn, long owner, long targetId, Map<Integer, Integer> runeIndexes) throws SQLException {
    if (runeIndexes == null || runeIndexes.isEmpty()) {
      return List.of();
    }
    List<ConsumedRune> out = new ArrayList<>();
    String sql = "SELECT id,item_id,stack_count,tab FROM character_inventory WHERE character_id=? AND slot_index=? AND equipped=0";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (Map.Entry<Integer, Integer> entry : runeIndexes.entrySet()) {
        ps.setLong(1, owner);
        ps.setInt(2, entry.getKey());
        try (ResultSet rs = ps.executeQuery()) {
          if (!rs.next()) {
            throw new IllegalArgumentException("Missing enhance rune at slot " + entry.getKey());
          }
          long id = rs.getLong(1);
          String itemId = rs.getString(2);
          int stack = rs.getInt(3);
          int tab = rs.getInt(4);
          int used = entry.getValue();
          if (id == targetId || used < 1 || stack < used || (runeBonusBps(itemId) == 0 && !isProtectionItem(itemId))) {
            throw new IllegalArgumentException("Invalid enhance rune item: " + itemId);
          }
          decrementStack(conn, owner, id, stack, used);
          out.add(new ConsumedRune(id, tab, entry.getKey(), itemId, used, stack - used));
        }
      }
    }
    return out;
  }

  private static int readMisses(Connection conn, long itemId, long owner) throws SQLException {
    String sql = "SELECT misses FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, itemId);
      ps.setLong(2, owner);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void decrementStack(Connection conn, long owner, long id, int stack, int used)
      throws SQLException {
    String sql = stack == used
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?"
        : "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=? AND stack_count=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      if (stack == used) {
        ps.setLong(1, id);
        ps.setLong(2, owner);
        ps.setInt(3, stack);
      } else {
        ps.setInt(1, used);
        ps.setLong(2, id);
        ps.setLong(3, owner);
        ps.setInt(4, stack);
      }
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Enhance material stack changed concurrently");
      }
    }
  }

  private static void execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      ps.executeUpdate();
    }
  }

  private EnhanceSync() {}
}
