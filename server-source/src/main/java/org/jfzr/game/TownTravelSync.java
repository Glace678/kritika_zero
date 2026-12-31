// 【模块职责】处理村庄传送的起点、目标和回执。
// 【上游入口与下游输出】GameHandler 转入原生传送，按当前村庄与目的地构造 0x487D 等结果。
// 【线程模型与不变量】使用当前角色和场景记录；拒绝回应不能写入未证目的地。
// 【安全修改指南（供人类与轻量 AI 阅读）】追加路线须覆盖允许目的地和不满足条件的请求。

package org.jfzr.game;

import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class TownTravelSync {
  private TownTravelSync() {}

  public static boolean onPacket(GameContext gameContext, Session clientSession, Packet packet) {
    int opcode = packet.opcode();
    if (opcode != 60968 && opcode != 59232) {
      return false;
    }
    String requested;
    try {
      requested = readRequestedVillage(packet);
    } catch (RuntimeException invalidRequest) {
      fail(gameContext, clientSession, opcode, "城镇传送请求无效");
      return true;
    }
    String village = resolveVillage(gameContext, clientSession, opcode, requested);
    if (village == null || village.isBlank()) {
      fail(gameContext, clientSession, opcode, "城镇传送请求无效");
      return true;
    }
    var character = gameContext.characters().findById(clientSession.characterId());
    var stage = gameContext.stageLicenses().stageByHash(ItemHash.of(village));
    if (stage == null || !village.equals(stage.id())) {
      fail(gameContext, clientSession, opcode, "城镇传送请求无效");
      return true;
    }
    if (!canTravel(gameContext, clientSession, character, stage)) {
      fail(gameContext, clientSession, opcode, "尚未解锁该城镇，所需等级：" + stage.minimumLevel());
      return true;
    }
    String canonicalVillage = stage.id();
    String sector = gameContext.stageInfos().startingSector(canonicalVillage);
    if (sector == null || sector.isBlank()) {
      fail(gameContext, clientSession, opcode, "城镇传送请求无效");
      return true;
    }
    // 落盘成功后才离开旧房间；失败时角色仍可在原处重试。
    gameContext.progress().recordVillageEnter(character.id(), canonicalVillage);
    if (opcode == 59232) {
      resetVillageTravelState(gameContext, clientSession, canonicalVillage, sector);
      gameContext.sendPacket(clientSession, new Packet(58399, new PacketWriter().u32(0L).toByteArray()));
      gameContext.sendPacket(clientSession, new Packet(18557, reply(0, canonicalVillage, sector)));
    } else {
      completeVillageTravel(gameContext, clientSession, canonicalVillage, sector);
    }
    return true;
  }

  public static void completeVillageTravel(
      GameContext gameContext, Session clientSession, String targetVillage, String startingSector) {
    resetVillageTravelState(gameContext, clientSession, targetVillage, startingSector);
    gameContext.sendPacket(
        clientSession, new Packet(18557, reply(0, targetVillage, startingSector)));
  }

  private static String readRequestedVillage(Packet packet) {
    PacketReader fields = new PacketReader(packet.body());
    String requested = QuestCodec.readString(fields);
    if (fields.remaining() != 0 && fields.remaining() != 3) {
      throw new IllegalArgumentException("Unexpected town request tail");
    }
    return requested;
  }

  private static String resolveVillage(GameContext game, Session session, int opcode, String requested) {
    if (opcode == 59232) {
      return requested;
    }
    var target = game.stageInfos().destination(session.currentStage(), session.combatSector(), requested);
    return target == null ? null : target.stageId();
  }

  private static boolean canTravel(GameContext game, Session session,
      CharacterDao.Character character, StageLicenseDao.Stage stage) {
    if (character == null || !session.villageEntry() || stage == null || !"VILLAGE".equals(stage.type())) {
      return false;
    }
    return game.stageLicenses().refresh(character.id()).stream()
        .anyMatch(license -> license.stageId().equals(stage.id()));
  }

  private static void resetVillageTravelState(
      GameContext gameContext, Session clientSession, String destinationStage, String startingSector) {
    String previousRunId = clientSession.dungeonRunId();
    long previousCharacterId = clientSession.characterId();
    clientSession.pendingVillageReturn(null);
    clientSession.dungeonRunId(null);
    MonsterLootSync.purgeRunIfChanged(gameContext, previousCharacterId, previousRunId, null);
    clientSession.dungeonRunStartedAtMillis(0L);
    clientSession.villageASent(false);
    clientSession.villageCSent(false);
    clientSession.identityFrameSent(false);
    clientSession.loadRound(0);
    clientSession.postEnterSent(false);
    clientSession.round1TailSent(false);
    clientSession.nextStageEntry(false);
    clientSession.sceneIdentity(null);
    clientSession.scenePosition(null);
    clientSession.sceneDirection(null);
    clientSession.sectorResetStage(null);
    clientSession.clearedSectors().clear();
    clientSession.pendingSectorTail(null);
    clientSession.pendingSectorName(null);
    clientSession.pendingLoadEndBody(null);
    clientSession.pendingSpawnBodies(null);
    clientSession.pendingReopenGate(null);
    clientSession.changeSectorLoadEndSent(false);
    clientSession.beginVillageTravel(destinationStage, startingSector);
    if (clientSession.gate() != null) {
      clientSession.gate().discard("village travel");
    }
    clientSession.leaveStageRoom();
  }

  private static void fail(
      GameContext gameContext, Session clientSession, int failIndex, String failKey) {
    gameContext.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr(failKey)));
    if (failIndex == 59232) {
      gameContext.sendPacket(
          clientSession, new Packet(58399, new PacketWriter().u32(5L).toByteArray()));
    } else {
      gameContext.sendPacket(clientSession, new Packet(18557, reply(1, "", "")));
    }
  }

  public static byte[] reply(int replyIndex, String replyKey, String inputReplyKey) {
    return new PacketWriter()
        .u32((long) replyIndex)
        .bytes(RoleListBuilder.wstr(replyKey))
        .bytes(RoleListBuilder.wstr(inputReplyKey))
        .u32(System.currentTimeMillis())
        .u8(0)
        .fieldTag("BlockExpiration")
        .fieldTag("Apple::DateTime")
        .u64(0L)
        .toByteArray();
  }
}
