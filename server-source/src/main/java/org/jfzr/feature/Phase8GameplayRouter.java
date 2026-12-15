// 【模块职责】转入载具、等级奖励和铭刻等经识别的原生功能。
// 【上游入口与下游输出】P4FeatureRouter 调用；通过对应结构编码结果并执行已支持业务。
// 【线程模型与不变量】包形状成立不代表功能具备条件；不可凭回执更新无证字段。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更前核对具体请求和回复，并保留未经证实路径的拒绝。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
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
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 12, 12));
    packetReader.u32(); // client Result field
    packetReader.u32(); // Ignore client serial. Use session.playerSerial().
    int vehicleHash = (int) packetReader.u32();
    ctx.sendPacket(clientSession, rideVehicleReply(0, clientSession.playerSerial(), vehicleHash));
  }

  public static Packet rideVehicleReply(int result, int playerSerial, int vehicleHash) {
    return new Packet(
        OP_RIDE_VEHICLE,
        new PacketWriter().u32(result).u32(playerSerial).u32(vehicleHash).toByteArray());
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
    long fullGauge = packetReader.u32(),
        gaugeIndex = packetReader.u32(),
        point = packetReader.u32(),
        maxPoint = packetReader.u32();
    ctx.sendPacket(
        clientSession,
        deadlySkillModeReply(
            clientSession.playerSerial(), activated == 1, fullGauge, gaugeIndex, point, maxPoint));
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

  private static void handleLevelUpDaily(GameContext ctx, Session clientSession, Packet packet) {
    NativeRequestEnvelope.payload(packet, 0, 0);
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

  private static void handleLevelUpPoint(GameContext ctx, Session clientSession, Packet packet) {
    NativeRequestEnvelope.payload(packet, 0, 0);
    ctx.sendPacket(clientSession, levelUpPointReply(0));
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
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      int curLevel = 0;
      try (var findGameCharacter =
          connection.prepareStatement(
              "SELECT level FROM game_character WHERE id=? AND delete_at IS NULL")) {
        findGameCharacter.setLong(1, owner);
        try (var rows = findGameCharacter.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalArgumentException("Unknown character");
          }

          curLevel = rows.getInt(1);
        }
      }
      if (level > curLevel) {
        throw new IllegalArgumentException("Character level too low");
      }

      exec(
          connection,
          "INSERT INTO p8_levelup_reward(character_id,reward_level,claimed_at) VALUES(?,?,unixepoch()) ON CONFLICT DO NOTHING",
          owner,
          level);
      var out = new ArrayList<Integer>();
      try (var findP =
          connection.prepareStatement(
              "SELECT reward_level FROM p8_levelup_reward WHERE character_id=? ORDER BY reward_level")) {
        findP.setLong(1, owner);
        try (var currentRows = findP.executeQuery()) {
          while (currentRows.next()) {
            out.add(currentRows.getInt(1));
          }
        }
      }
      txn.commit();
      return List.copyOf(out);
    }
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
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 0 || grade > 20) {
      throw new IllegalArgumentException("Invalid imprinting equip");
    }

    int slotType = 0;
    try (var connection = ctx.database().open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      exec(
          connection,
          "INSERT INTO p8_imprinting_slot(character_id,slot_type,imprinting_id,imprinting_grade) VALUES(?,?,?,?) "
              + "ON CONFLICT(character_id,slot_type) DO UPDATE SET imprinting_id=excluded.imprinting_id,imprinting_grade=excluded.imprinting_grade",
          (long) clientSession.characterId(),
          slotType,
          id,
          grade);
      txn.commit();
    }
    ctx.sendPacket(
        clientSession, imprintingEquipReply(clientSession.playerSerial(), 0, slotType, id, grade));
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
    if (packetReader.remaining() != 0 || id.isBlank() || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting compose");
    }

    int coins = updateImprintingCoins(ctx.database(), clientSession.characterId(), 0);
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
    if (packetReader.remaining() != 0 || id.isBlank() || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting disassembly");
    }

    int coins = updateImprintingCoins(ctx.database(), clientSession.characterId(), count);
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

  public static int updateImprintingCoins(Database db, long owner, int delta) throws Exception {
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ensureSchema(connection);
      exec(
          connection,
          "INSERT INTO p8_imprinting_wallet(character_id,coin_count) VALUES(?,0) ON CONFLICT DO NOTHING",
          owner);
      if (delta != 0) {
        exec(
            connection,
            "UPDATE p8_imprinting_wallet SET coin_count=MAX(0,coin_count+?) WHERE character_id=?",
            delta,
            owner);
      }
      int coins = 0;
      try (var findP =
          connection.prepareStatement(
              "SELECT coin_count FROM p8_imprinting_wallet WHERE character_id=?")) {
        findP.setLong(1, owner);
        try (var rows = findP.executeQuery()) {
          if (rows.next()) {
            coins = rows.getInt(1);
          }
        }
      }
      txn.commit();
      return coins;
    }
  }

  private static void sendError(GameContext ctx, Session clientSession, int reqOp) {
    switch (reqOp) {
      case OP_RIDE_VEHICLE ->
          ctx.sendPacket(clientSession, rideVehicleReply(1, clientSession.playerSerial(), 0));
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
