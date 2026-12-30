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
        case OP_LV_DAILY_C2S -> LevelRewardActions.handleLevelUpDaily(ctx, clientSession, packet);
        case OP_LV_POINT_C2S -> LevelRewardActions.handleLevelUpPoint(ctx, clientSession, packet);
        case OP_LV_REWARD_C2S -> LevelRewardActions.handleLevelUpReward(ctx, clientSession, packet);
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
        clientSession.villageEntry(),
        VehicleValidationService.isSessionAlive(clientSession),
        (sender, reply) -> broadcastToSameStage(ctx, sender, reply));
  }

  public static void broadcastToSameStage(GameContext ctx, Session sender, Packet reply) {
    if (ctx == null || sender == null || reply == null) {
      return;
    }
    boolean deliveredToSender = false;
    for (Session peer : ctx.sessions().byStage(org.jfzr.session.Stage.GAME)) {
      if (peer.channel() != null
          && peer.channel().isActive()
          && shouldReceiveVehicleBroadcast(sender, peer)) {
        ctx.sendPacket(peer, reply);
        if (peer == sender) {
          deliveredToSender = true;
        }
      }
    }
    if (!deliveredToSender && sender.channel() != null && sender.channel().isActive()) {
      ctx.sendPacket(sender, reply);
    }
  }

  public static boolean shouldReceiveVehicleBroadcast(Session sender, Session peer) {
    if (sender == null || peer == null) {
      return false;
    }
    if (peer == sender) {
      return true;
    }
    if (sender.villageEntry() != peer.villageEntry()) {
      return false;
    }
    String stage = sender.currentStage();
    if (stage == null || stage.isBlank() || !stage.equals(peer.currentStage())) {
      return false;
    }
    if (sender.villageEntry()) {
      return true;
    }
    String runId = sender.dungeonRunId();
    return runId != null && !runId.isBlank() && runId.equals(peer.dungeonRunId());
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
    if (reqPoint > current || reqMaxPoint > SERVER_MAX_AWAKENING_GAUGE
        || reqFullGauge > SERVER_MAX_AWAKENING_GAUGE) {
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

  public static List<Integer> claimLevelReward(Database db, long owner, int level)
      throws Exception {
    return LevelRewardActions.claimLevelReward(db, owner, level);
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
    int slotType = ImprintingStore.equipImprinting(
        ctx.database(), clientSession.characterId(), requestedSlot, id, grade);
    ctx.sendPacket(
        clientSession, imprintingEquipReply(clientSession.playerSerial(), 0, slotType, id, grade));
  }

  public static int equipImprinting(
      Database db, long owner, int requestedSlot, String id, int grade) throws Exception {
    return ImprintingStore.equipImprinting(db, owner, requestedSlot, id, grade);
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
    if (slotType < 0 || slotType > MAX_IMPRINTING_SLOT) {
      throw new IllegalArgumentException("Invalid imprinting slotType");
    }
    ImprintingStore.unequipImprinting(ctx.database(), clientSession.characterId(), slotType);
    ctx.sendPacket(
        clientSession, imprintingUnequipReply(clientSession.playerSerial(), 0, slotType));
  }

  public static void unequipImprinting(Database db, long owner, int slotType) throws Exception {
    ImprintingStore.unequipImprinting(db, owner, slotType);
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
    if (packetReader.remaining() != 0 || id.isBlank() || grade < 1 || grade > MAX_IMPRINTING_GRADE
        || count < 1 || count > 100) {
      throw new IllegalArgumentException("Invalid imprinting compose");
    }
    int coins = ImprintingStore.composeImprinting(ctx.database(), clientSession.characterId(), id, grade, count);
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
    int coins = ImprintingStore.disassembleImprinting(
        ctx.database(), clientSession.characterId(), id, grade, count);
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
    return ImprintingStore.composeImprinting(db, owner, id, grade, count);
  }

  public static int disassembleImprinting(
      Database db, long owner, String id, int grade, int count) throws Exception {
    return ImprintingStore.disassembleImprinting(db, owner, id, grade, count);
  }

  public static int updateImprintingCoins(Database db, long owner, int delta) throws Exception {
    return ImprintingCoins.updateImprintingCoins(db, owner, delta);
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
