// 【模块职责】转入载具、等级奖励和铭刻等经识别的原生功能。
// 【上游入口与下游输出】P4FeatureRouter 调用；通过对应结构编码结果并执行已支持业务。
// 【线程模型与不变量】包形状成立不代表功能具备条件；不可凭回执更新无证字段。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更前核对具体请求和回复，并保留未经证实路径的拒绝。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Phase 8 binary-verified native gameplay router for: - ServantSystem: 0x1089 RideVehicle (Both @
 * 0x01619189) - DeadlySkillSystem: 0x4DF6 DeadlySkillModeChangePacket (Both @ 0x020d3ce0) -
 * LevelUpRewardSystem: 0x1F72 -> 0xCEF6, 0x60ED -> 0x7F33, 0x31BA -> 0xD5C6 - ImprintingSystem:
 * 0x2D1E -> 0xEAF6, 0xD823 -> 0xC0C1, 0xDE4F -> 0xDB9C, 0x1C9A -> 0xDEAA
 */
public final class Phase8GameplayRouter {
  private static final int OP_RIDE_VEHICLE = 0x1089;
  private static final int OP_DEADLY_SKILL_MODE = 0x4DF6;

  private static final int OP_LV_DAILY_C2S = 0x1F72, OP_LV_DAILY_S2C = 0xCEF6;
  private static final int OP_LV_POINT_C2S = 0x60ED, OP_LV_POINT_S2C = 0x7F33;
  private static final int OP_LV_REWARD_C2S = 0x31BA, OP_LV_REWARD_S2C = 0xD5C6;
  private static final int OP_IMP_EQUIP_C2S = 0x2D1E, OP_IMP_EQUIP_S2C = 0xEAF6;
  private static final int OP_IMP_UNEQUIP_C2S = 0xD823, OP_IMP_UNEQUIP_S2C = 0xC0C1;
  private static final int OP_IMP_COMPOSE_C2S = 0xDE4F, OP_IMP_COMPOSE_S2C = 0xDB9C;
  private static final int OP_IMP_DISASM_C2S = 0x1C9A, OP_IMP_DISASM_S2C = 0xDEAA;

  private static final String GAUGE_DATA_TYPE = "Apple::GaugeData";
  public static final long SERVER_MAX_AWAKENING_GAUGE = 1000L;
  public static final long MAX_GAUGE_INDEX = 3L;
  public static final int MAX_IMPRINTING_SLOT = 16;
  public static final int MAX_IMPRINTING_GRADE = 20;
  public static final int COMPOSE_COIN_COST_PER_UNIT = 10;
  public static final int DISASM_COIN_YIELD_PER_UNIT = 1;
  private static final ConcurrentHashMap<Integer, Long> AWAKENING_GAUGES = new ConcurrentHashMap<>();

  private Phase8GameplayRouter() {}

  static boolean handle(GameContext ctx, Session clientSession, Packet packet) {
    int op = packet.opcode();
    if (op != OP_RIDE_VEHICLE
        && op != OP_DEADLY_SKILL_MODE
        && op != OP_LV_DAILY_C2S
        && op != OP_LV_POINT_C2S
        && op != OP_LV_REWARD_C2S
        && op != OP_IMP_EQUIP_C2S
        && op != OP_IMP_UNEQUIP_C2S
        && op != OP_IMP_COMPOSE_C2S
        && op != OP_IMP_DISASM_C2S) {
      return false;
    }
    if (!ctx.database().solo().enabled()) {
      return false;
    }

    if (!WearSync.selected(ctx, clientSession)) {
      return true;
    }

    try {
      switch (op) {
        case OP_RIDE_VEHICLE -> handleRideVehicle(ctx, clientSession, packet);
        case OP_DEADLY_SKILL_MODE -> handleDeadlySkillMode(ctx, clientSession, packet);
        case OP_LV_DAILY_C2S -> handleLevelUpDaily(ctx, clientSession, packet);
        case OP_LV_POINT_C2S -> handleLevelUpPoint(ctx, clientSession, packet);
        case OP_LV_REWARD_C2S -> handleLevelUpReward(ctx, clientSession, packet);
        case OP_IMP_EQUIP_C2S -> handleImprintingEquip(ctx, clientSession, packet);
        case OP_IMP_UNEQUIP_C2S -> handleImprintingUnequip(ctx, clientSession, packet);
        case OP_IMP_COMPOSE_C2S -> handleImprintingCompose(ctx, clientSession, packet);
        case OP_IMP_DISASM_C2S -> handleImprintingDisassembly(ctx, clientSession, packet);
      }
    } catch (IllegalArgumentException | IndexOutOfBoundsException rejected) {
      sendError(ctx, clientSession, op);
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Phase 8 gameplay operation failed op=0x" + Integer.toHexString(op), failure);
    }
    return true;
  }

  private static void handleRideVehicle(GameContext ctx, Session clientSession, Packet packet) {
    VehicleValidationService.handleRideVehicle(
        ctx,
        clientSession,
        packet,
        (sender, reply) -> broadcastToSameStage(ctx, sender, reply));
  }

  private static void broadcastToSameStage(GameContext ctx, Session sender, Packet reply) {
    String stage = sender.currentStage();
    for (Session peer : ctx.sessions().byStage(org.jfzr.session.Stage.GAME)) {
      if (peer.channel() != null && peer.channel().isActive()
          && (peer == sender || (stage != null && stage.equals(peer.currentStage())))) {
        ctx.sendPacket(peer, reply);
      }
    }
  }

  public static Packet rideVehicleReply(int result, int playerSerial, int vehicleHash) {
    return new Packet(
        OP_RIDE_VEHICLE,
        new PacketWriter().u32(result).u32(playerSerial).u32(vehicleHash).toByteArray());
  }

  public static void setServerAwakeningGauge(int characterId, long point) {
    if (characterId <= 0) {
      return;
    }
    long clamped = Math.max(0L, Math.min(SERVER_MAX_AWAKENING_GAUGE, point));
    AWAKENING_GAUGES.put(characterId, clamped);
  }

  public static long serverAwakeningGauge(int characterId) {
    return characterId <= 0 ? 0L : AWAKENING_GAUGES.getOrDefault(characterId, 0L);
  }

  private static void handleDeadlySkillMode(GameContext ctx, Session clientSession, Packet packet) {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 25, 25));
    packetReader.u32(); // client Serial (overridden with authoritative session.playerSerial())
    int activated = packetReader.u8();
    if (activated > 1) {
      throw new IllegalArgumentException("Invalid Activated bool");
    }
    if (packetReader.u16() != OpcodeHash.hash16("GaugeData")
        || packetReader.u16() != OpcodeHash.hash16(GAUGE_DATA_TYPE)) {
      throw new IllegalArgumentException("Invalid GaugeData header");
    }
    long reqFullGauge = packetReader.u32();
    long gaugeIndex = packetReader.u32();
    long reqPoint = packetReader.u32();
    long reqMaxPoint = packetReader.u32();
    long nextPoint =
        validateAndConsumeAwakeningGauge(
            clientSession.characterId(), activated == 1, reqFullGauge, gaugeIndex, reqPoint, reqMaxPoint);
    ctx.sendPacket(
        clientSession,
        deadlySkillModeReply(
            clientSession.playerSerial(),
            activated == 1,
            SERVER_MAX_AWAKENING_GAUGE,
            gaugeIndex,
            nextPoint,
            SERVER_MAX_AWAKENING_GAUGE));
  }

  public static long validateAndConsumeAwakeningGauge(
      int characterId,
      boolean activated,
      long reqFullGauge,
      long gaugeIndex,
      long reqPoint,
      long reqMaxPoint) {
    if (characterId <= 0 || gaugeIndex > MAX_GAUGE_INDEX) {
      throw new IllegalArgumentException("Invalid awakening target or gauge index");
    }
    long current = serverAwakeningGauge(characterId);
    if (reqPoint > current || reqMaxPoint > SERVER_MAX_AWAKENING_GAUGE || reqFullGauge > SERVER_MAX_AWAKENING_GAUGE) {
      throw new IllegalArgumentException("Forged awakening gauge values rejected");
    }
    if (activated && current < SERVER_MAX_AWAKENING_GAUGE) {
      throw new IllegalArgumentException("Awakening gauge below server threshold");
    }
    long next = activated ? 0L : current;
    AWAKENING_GAUGES.put(characterId, next);
    return next;
  }

  public static Packet deadlySkillModeReply(
      int serial, boolean activated, long fullGauge, long gaugeIndex, long point, long maxPoint) {
    return new Packet(
        OP_DEADLY_SKILL_MODE,
        new PacketWriter()
            .u32(serial)
            .u8(activated ? 1 : 0)
            .fieldTag("GaugeData")
            .fieldTag(GAUGE_DATA_TYPE)
            .u32(fullGauge)
            .u32(gaugeIndex)
            .u32(point)
            .u32(maxPoint)
            .toByteArray());
  }

  private static void ensureSchema(Connection connection) throws SQLException {
    try (var st = connection.createStatement()) {
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_levelup_reward (
                    character_id INTEGER NOT NULL,
                    reward_level INTEGER NOT NULL,
                    claimed_at INTEGER NOT NULL,
                    PRIMARY KEY (character_id, reward_level)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_imprinting_slot (
                    character_id INTEGER NOT NULL,
                    slot_type INTEGER NOT NULL,
                    imprinting_id TEXT NOT NULL,
                    imprinting_grade INTEGER NOT NULL,
                    PRIMARY KEY (character_id, slot_type)
                )
                """);
      st.execute(
          """
                CREATE TABLE IF NOT EXISTS p8_imprinting_wallet (
                    character_id INTEGER PRIMARY KEY,
                    coin_count INTEGER NOT NULL DEFAULT 0 CHECK(coin_count >= 0)
                )
                """);
    }
  }

  private static void handleLevelUpDaily(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    NativeRequestEnvelope.payload(packet, 0, 0);
    String dayKey = java.time.LocalDate.now(ZoneOffset.UTC).toString();
    ProgressionRewardGrantor.grantDailyLevelUpReward(
        ctx.database(), clientSession.characterId(), dayKey);
    long nowTicks = RoleProtocolDefaults.micros(LocalDateTime.now(ZoneOffset.UTC));
    ctx.sendPacket(clientSession, levelUpDailyReply(nowTicks, 0));
  }

  public static Packet levelUpDailyReply(long ticks, int result) {
    return new Packet(
        OP_LV_DAILY_S2C,
        new PacketWriter()
            .fieldTag("LastReceivedDailyLevelUpRewardTime")
            .u16(Phase8EconomyCodec.DATETIME_TAG)
            .u64(ticks)
            .u32(result)
            .toByteArray());
  }

  private static void handleLevelUpPoint(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    NativeRequestEnvelope.payload(packet, 0, 0);
    int milestone = Math.max(10, resolveLevel(ctx.database(), clientSession.characterId()) * 10);
    ProgressionRewardGrantor.grantLevelPointReward(
        ctx.database(), clientSession.characterId(), milestone);
    ctx.sendPacket(clientSession, levelUpPointReply(0));
  }

  private static int resolveLevel(Database db, long owner) throws SQLException {
    try (var connection = db.open();
        var ps =
            connection.prepareStatement(
                "SELECT level FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, owner);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
      }
    }
  }

  public static Packet levelUpPointReply(int result) {
    return new Packet(
        OP_LV_POINT_S2C,
        new PacketWriter()
            .fieldTag("RewardItems")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(0)
            .u32(result)
            .toByteArray());
  }

  private static void handleLevelUpReward(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int level = (int) packetReader.u32();
    if (level < 1 || level > 100) {
      throw new IllegalArgumentException("Invalid reward level");
    }

    long owner = clientSession.characterId();
    var claimedLevels = claimLevelReward(ctx.database(), owner, level);
    ctx.sendPacket(clientSession, levelUpRewardReply(claimedLevels, 0));
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      return statement.executeUpdate();
    }
  }

  public static List<Integer> claimLevelReward(Database db, long owner, int level)
      throws Exception {
    ProgressionRewardGrantor.grantLevelReward(db, owner, level);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      exec(
          connection,
          "INSERT INTO p8_levelup_reward(character_id,reward_level,claimed_at) VALUES(?,?,unixepoch()) ON CONFLICT DO NOTHING",
          owner,
          level);
      txn.commit();
    }
    return ProgressionRewardGrantor.claimedLevelRewards(db, owner);
  }

  public static Packet levelUpRewardReply(List<Integer> receivedLevels, int result) {
    var packetWriter =
        new PacketWriter()
            .fieldTag("ReceivedLevelRewards")
            .u16(Phase8EconomyCodec.ARRAY_TAG)
            .u32(receivedLevels.size());
    for (int lv : receivedLevels) {
      packetWriter.u32(lv);
    }

    packetWriter.u32(result);
    return new Packet(OP_LV_REWARD_S2C, packetWriter.toByteArray());
  }

  private static void handleImprintingEquip(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 6, 512));
    String id = QuestCodec.readString(packetReader);
    int grade = (int) packetReader.u32();
    int requestedSlot = packetReader.remaining() == 4 ? (int) packetReader.u32() : -1;
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE) {
      throw new IllegalArgumentException("Invalid imprinting equip");
    }
    int slotType = equipImprinting(ctx.database(), clientSession.characterId(), requestedSlot, id, grade);
    ctx.sendPacket(
        clientSession, imprintingEquipReply(clientSession.playerSerial(), 0, slotType, id, grade));
  }

  public static int equipImprinting(
      Database db, long owner, int requestedSlot, String id, int grade) throws Exception {
    if (owner <= 0L || id == null || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE) {
      throw new IllegalArgumentException("Invalid imprinting equip parameters");
    }
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      requireActiveCharacter(connection, owner);
      requireInventoryTable(connection);
      int slotType = resolveAndValidateImprintingSlot(connection, requestedSlot, id);
      requireOwnedImprintingItem(connection, owner, id, grade, 1, false);
      exec(
          connection,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade) VALUES(?,?,?,?) "
              + "ON CONFLICT(character_id,slot_type) DO UPDATE SET imprinting_id=excluded.imprinting_id,imprinting_grade=excluded.imprinting_grade",
          owner,
          slotType,
          id,
          grade);
      txn.commit();
      return slotType;
    }
  }

  public static Packet imprintingEquipReply(
      int playerSerial, int result, int slotType, String id, int grade) {
    return new Packet(
        OP_IMP_EQUIP_S2C,
        new PacketWriter()
            .u32(playerSerial)
            .u32(result)
            .u32(slotType)
            .bytes(RoleListBuilder.wstr(id == null ? "" : id))
            .u32(grade)
            .toByteArray());
  }

  private static void handleImprintingUnequip(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int slotType = (int) packetReader.u32();
    if (slotType < 0 || slotType > 16) {
      throw new IllegalArgumentException("Invalid imprinting slotType");
    }

    try (var connection = ctx.database().open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      exec(
          connection,
          "DELETE FROM p8_imprinting_slot WHERE character_id=? AND slot_type=?",
          (long) clientSession.characterId(),
          slotType);
      txn.commit();
    }
    ctx.sendPacket(
        clientSession, imprintingUnequipReply(clientSession.playerSerial(), 0, slotType));
  }

  public static Packet imprintingUnequipReply(int playerSerial, int result, int slotType) {
    return new Packet(
        OP_IMP_UNEQUIP_S2C,
        new PacketWriter().u32(playerSerial).u32(result).u32(slotType).toByteArray());
  }

  private static void handleImprintingCompose(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 10, 512));
    String id = QuestCodec.readString(packetReader);
    int grade = (int) packetReader.u32();
    int count = (int) packetReader.u32();
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE
        || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting compose");
    }
    int coins = composeImprinting(ctx.database(), clientSession.characterId(), id, grade, count);
    ctx.sendPacket(
        clientSession,
        new Packet(
            OP_IMP_COMPOSE_S2C,
            new PacketWriter()
                .u32(0)
                .bytes(RoleListBuilder.wstr(id))
                .u32(grade)
                .u32(count)
                .u32(coins)
                .toByteArray()));
  }

  private static void handleImprintingDisassembly(
      GameContext ctx, Session clientSession, Packet packet) throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 10, 512));
    String id = QuestCodec.readString(packetReader);
    int grade = (int) packetReader.u32();
    int count = (int) packetReader.u32();
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 0 || grade > MAX_IMPRINTING_GRADE
        || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting disassembly");
    }
    int coins = disassembleImprinting(ctx.database(), clientSession.characterId(), id, grade, count);
    ctx.sendPacket(
        clientSession,
        new Packet(
            OP_IMP_DISASM_S2C,
            new PacketWriter()
                .u32(0)
                .bytes(RoleListBuilder.wstr(id))
                .u32(grade)
                .u32(count)
                .u32(coins)
                .toByteArray()));
  }

  public static int composeImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    validateImprintingRequest(owner, id, grade, count);
    long costLong = Math.multiplyExact((long) count, (long) COMPOSE_COIN_COST_PER_UNIT * (grade + 1L));
    int coinCost = Math.toIntExact(costLong);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      requireActiveCharacter(connection, owner);
      requireInventoryTable(connection);
      verifyImprintingCatalogIfPresent(connection, id);
      if (grade > 0) {
        consumeOwnedImprintingItems(connection, owner, id, grade - 1, Math.multiplyExact(count, 2));
      }
      int remainingCoins = deductImprintingCoinsInTx(connection, owner, coinCost);
      grantComposedImprintingInTx(connection, owner, id, grade, count);
      txn.commit();
      return remainingCoins;
    }
  }

  public static int disassembleImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    validateImprintingRequest(owner, id, grade, count);
    int rewardCoins = Math.multiplyExact(count, DISASM_COIN_YIELD_PER_UNIT);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      requireActiveCharacter(connection, owner);
      requireInventoryTable(connection);
      consumeOwnedImprintingItems(connection, owner, id, grade, count);
      int coins = creditImprintingCoinsInTx(connection, owner, rewardCoins);
      txn.commit();
      return coins;
    }
  }

  private static void validateImprintingRequest(long owner, String id, int grade, int count) {
    if (owner <= 0L
        || id == null
        || id.isBlank()
        || grade < 0
        || grade > MAX_IMPRINTING_GRADE
        || count < 1
        || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting request");
    }
  }

  private static void requireActiveCharacter(Connection connection, long owner)
      throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown character");
        }
      }
    }
  }

  private static void requireInventoryTable(Connection connection) throws SQLException {
    if (!tableExists(connection, "character_inventory")) {
      throw new IllegalArgumentException("Inventory table unavailable");
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      stmt.setString(1, tableName);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int resolveAndValidateImprintingSlot(
      Connection connection, int requestedSlot, String id) throws SQLException {
    int derivedSlot = 0;
    if (tableExists(connection, "ImprintingInfo")) {
      try (PreparedStatement stmt =
          connection.prepareStatement("SELECT BigImprintingTag FROM ImprintingInfo WHERE Id=? LIMIT 1")) {
        stmt.setString(1, id);
        try (ResultSet rows = stmt.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalArgumentException("Unknown imprinting id");
          }
          String bigTag = rows.getString(1);
          derivedSlot = bigTag != null && !bigTag.isBlank() ? 1 : 0;
        }
      }
    }
    int slotType = requestedSlot >= 0 ? requestedSlot : derivedSlot;
    if (slotType < 0 || slotType > MAX_IMPRINTING_SLOT) {
      throw new IllegalArgumentException("Invalid imprinting slotType");
    }
    return slotType;
  }

  private static void verifyImprintingCatalogIfPresent(Connection connection, String id)
      throws SQLException {
    if (!tableExists(connection, "ImprintingInfo")) {
      return;
    }
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT 1 FROM ImprintingInfo WHERE Id=? LIMIT 1")) {
      stmt.setString(1, id);
      try (ResultSet rows = stmt.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown imprinting id");
        }
      }
    }
  }

  private static void requireOwnedImprintingItem(
      Connection connection, long owner, String id, int grade, int needed, boolean unequippedOnly)
      throws SQLException {
    String sql =
        unequippedOnly
            ? "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=? AND enhance_level=? AND equipped=0"
            : "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory"
                + " WHERE character_id=? AND item_id=? AND enhance_level=?";
    try (PreparedStatement stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      try (ResultSet rows = stmt.executeQuery()) {
        long owned = rows.next() ? rows.getLong(1) : 0L;
        if (owned < needed) {
          throw new IllegalArgumentException("Insufficient owned imprinting items");
        }
      }
    }
  }

  private static void consumeOwnedImprintingItems(
      Connection connection, long owner, String id, int grade, int count) throws SQLException {
    requireOwnedImprintingItem(connection, owner, id, grade, count, true);
    int remaining = count;
    String selectSql =
        "SELECT id, stack_count FROM character_inventory"
            + " WHERE character_id=? AND item_id=? AND enhance_level=? AND equipped=0 ORDER BY id ASC";
    try (PreparedStatement stmt = connection.prepareStatement(selectSql)) {
      stmt.setLong(1, owner);
      stmt.setString(2, id);
      stmt.setInt(3, grade);
      try (ResultSet rows = stmt.executeQuery()) {
        while (rows.next() && remaining > 0) {
          long rowId = rows.getLong(1);
          int stack = rows.getInt(2);
          int take = Math.min(remaining, stack);
          if (take >= stack) {
            exec(connection, "DELETE FROM character_inventory WHERE id=? AND character_id=?", rowId, owner);
          } else {
            exec(
                connection,
                "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=?",
                take,
                rowId,
                owner);
          }
          remaining -= take;
        }
      }
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Failed to consume imprinting items");
    }
  }

  private static void grantComposedImprintingInTx(
      Connection connection, long owner, String id, int grade, int count) throws SQLException {
    int updated =
        exec(
            connection,
            "UPDATE character_inventory SET stack_count=stack_count+?"
                + " WHERE id=(SELECT id FROM character_inventory WHERE character_id=? AND item_id=?"
                + " AND enhance_level=? AND equipped=0 ORDER BY id ASC LIMIT 1)",
            count,
            owner,
            id,
            grade);
    if (updated == 1) {
      return;
    }
    int nextSlot = 0;
    try (PreparedStatement stmt =
        connection.prepareStatement(
            "SELECT COALESCE(MAX(slot_index), -1) + 1 FROM character_inventory WHERE character_id=? AND tab=3")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          nextSlot = rows.getInt(1);
        }
      }
    }
    exec(
        connection,
        "INSERT INTO character_inventory(character_id,item_row_id,item_id,tab,slot_index,stack_count,equipped,enhance_level)"
            + " VALUES(?,0,?,3,?,?,0,?)",
        owner,
        id,
        nextSlot,
        count,
        grade);
  }

  private static int deductImprintingCoinsInTx(Connection connection, long owner, int cost)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
        owner);
    int changed =
        exec(
            connection,
            "UPDATE p8_imprinting_wallet SET coin_count=coin_count-? WHERE character_id=? AND coin_count>=?",
            cost,
            owner,
            cost);
    if (changed != 1) {
      throw new IllegalArgumentException("Insufficient imprinting coins");
    }
    return readImprintingCoins(connection, owner);
  }

  private static int creditImprintingCoinsInTx(Connection connection, long owner, int delta)
      throws SQLException {
    exec(
        connection,
        "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
        owner);
    exec(
        connection,
        "UPDATE p8_imprinting_wallet SET coin_count=coin_count+? WHERE character_id=?",
        delta,
        owner);
    return readImprintingCoins(connection, owner);
  }

  private static int readImprintingCoins(Connection connection, long owner) throws SQLException {
    try (PreparedStatement stmt =
        connection.prepareStatement("SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=?")) {
      stmt.setLong(1, owner);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  public static int updateImprintingCoins(Database db, long owner, int delta) throws Exception {
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      int coins;
      if (delta < 0) {
        coins = deductImprintingCoinsInTx(connection, owner, Math.negateExact(delta));
      } else if (delta > 0) {
        coins = creditImprintingCoinsInTx(connection, owner, delta);
      } else {
        exec(
            connection,
            "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
            owner);
        coins = readImprintingCoins(connection, owner);
      }
      txn.commit();
      return coins;
    }
  }

  private static void sendError(GameContext ctx, Session clientSession, int reqOp) {
    switch (reqOp) {
      case OP_RIDE_VEHICLE ->
          ctx.sendPacket(clientSession, rideVehicleReply(1, clientSession.playerSerial(), 0));
      case OP_DEADLY_SKILL_MODE ->
          ctx.sendPacket(
              clientSession,
              deadlySkillModeReply(
                  clientSession.playerSerial(),
                  false,
                  SERVER_MAX_AWAKENING_GAUGE,
                  0L,
                  serverAwakeningGauge(clientSession.characterId()),
                  SERVER_MAX_AWAKENING_GAUGE));
      case OP_LV_DAILY_C2S -> ctx.sendPacket(clientSession, levelUpDailyReply(0L, 1));
      case OP_LV_POINT_C2S -> ctx.sendPacket(clientSession, levelUpPointReply(1));
      case OP_LV_REWARD_C2S -> ctx.sendPacket(clientSession, levelUpRewardReply(List.of(), 1));
      case OP_IMP_EQUIP_C2S ->
          ctx.sendPacket(
              clientSession, imprintingEquipReply(clientSession.playerSerial(), 1, 0, "", 0));
      case OP_IMP_UNEQUIP_C2S ->
          ctx.sendPacket(clientSession, imprintingUnequipReply(clientSession.playerSerial(), 1, 0));
      case OP_IMP_COMPOSE_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(
                  OP_IMP_COMPOSE_S2C,
                  new PacketWriter()
                      .u32(1)
                      .bytes(RoleListBuilder.wstr(""))
                      .u32(0)
                      .u32(0)
                      .u32(0)
                      .toByteArray()));
      case OP_IMP_DISASM_C2S ->
          ctx.sendPacket(
              clientSession,
              new Packet(
                  OP_IMP_DISASM_S2C,
                  new PacketWriter()
                      .u32(1)
                      .bytes(RoleListBuilder.wstr(""))
                      .u32(0)
                      .u32(0)
                      .u32(0)
                      .toByteArray()));
    }
  }
}
