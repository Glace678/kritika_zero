// 【模块职责】管理怪物掉落生成、复入恢复和地面拾取发布。
// 【上游入口与下游输出】GameHandler 注入移动、出生或拾取消息；结合房间击杀、掉落与背包 DAO 返回拾取结果。
// 【线程模型与不变量】目标按当前角色与地面记录验证；只有领取成功才同步移除及背包变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】掉落配置缺失不猜奖励；回归重复拾取、背包满和复入恢复。

package org.jfzr.game;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.util.List;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MonsterLootSync {
  private static final Logger log = LoggerFactory.getLogger(MonsterLootSync.class);

  private MonsterLootSync() {}

  public static void notePosition(Session clientSession, Packet packet) {
    if (clientSession != null
        && !clientSession.villageEntry()
        && LootPositionCodec.supports(packet.opcode())) {
      try {
        for (LootPositionCodec.Position currentPosition :
            LootPositionCodec.read(packet.opcode(), packet.body())) {
          if (clientSession.questNpcId(currentPosition.serial()) != null) {
            clientSession.lootPosition(currentPosition.serial(), currentPosition.vector());
          }
        }
      } catch (IllegalArgumentException illegalArgumentException) {
        log.warn(
                "[loot-position] Ignored invalid native report op={} length={}: {}",
                new Object[] {
                  Integer.toHexString(packet.opcode()),
                  packet.bodyLength(),
                  illegalArgumentException.getMessage()
                });
      }
    }
  }

  public static void noteSpawn(GameContext gameContext, Session clientSession, Packet packet) {
    if (clientSession != null
        && !clientSession.villageEntry()
        && (packet.opcode() == 63236 || packet.opcode() == 27988)) {
      try {
        if (packet.opcode() == 27988) {
          noteWaveLootPosition(gameContext, clientSession, packet);
        } else {
          notePopLootPosition(gameContext, clientSession, packet);
        }
      } catch (Exception failure) {
        log.warn("[loot] Missing actor geometry serial/scene: {}", failure.toString());
      }
    }
  }

  public static void drain(GameContext gameContext, Session clientSession) {
    List<Integer> deaths = clientSession.takeLootDeaths();
    if (deaths.isEmpty() || clientSession.villageEntry()
        || clientSession.characterId() <= 0 || clientSession.dungeonRunId() == null) {
      return;
    }
    MonsterLootDao loot = new MonsterLootDao(gameContext.database());
    for (int serial : deaths) {
      String npc = clientSession.questNpcId(serial);
      if (NpcClassifier.kindOf(npc) != NpcClassifier.Kind.HOSTILE
          || clientSession.isTrialMentor(serial)) {
        continue;
      }
      float[] position = clientSession.lootPosition(serial);
      if (position == null) {
        log.warn("[loot] No verified position for dead actor {} {}", serial, npc);
        continue;
      }
      publishLootDeath(gameContext, clientSession, loot, serial, npc, position);
    }
  }

  private static void noteWaveLootPosition(
      GameContext gameContext, Session clientSession, Packet packet) throws Exception {
    PacketReader packetReader = new PacketReader(packet.body());

    for (int index = 0; index < 4; index++) {
      QuestCodec.readString(packetReader);
    }

    int currentPosition = packetReader.position();
    ByteBuffer buffer = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    clientSession.lootPosition(
        buffer.getInt(currentPosition),
        new float[] {
          buffer.getFloat(currentPosition + 52),
          height(gameContext, clientSession),
          buffer.getFloat(currentPosition + 56)
        });
  }

  private static void notePopLootPosition(
      GameContext gameContext, Session clientSession, Packet packet) throws Exception {
    PacketReader currentPacketReader = new PacketReader(packet.body());
    int u32 = (int) currentPacketReader.u32();
    int currentU32 = (int) currentPacketReader.u32();

    try (Connection connection = gameContext.database().open()) {
      List<SdbSectorReader.Pop> popList =
          SdbSectorReader.popInfos(
              connection,
              SdbSectorReader.sectorRowId(
                  connection, clientSession.currentStage(), clientSession.combatSector()));
      SdbSectorReader.Pop pop =
          popList.stream().filter(inputPop -> inputPop.ordinal() == u32).findFirst().orElse(null);
      String text = pop == null ? null : pop.position();
      if (text == null) {
        SdbSectorReader.WaveEntry waveEntry =
            SdbSectorReader.waveGroups(
                    connection, clientSession.currentStage(), clientSession.combatSector())
                .stream()
                .flatMap(waveGroup -> waveGroup.entries().stream())
                .filter(inputWaveEntry -> inputWaveEntry.registryIndex() == u32)
                .findFirst()
                .orElse(null);
        if (waveEntry == null) {
          return;
        }

        text = waveEntry.position();
        clientSession.questNpc(currentU32, waveEntry.npcId());
      }

      double[] amounts = SdbSectorReader.parseVec(text);
      if (amounts != null && amounts.length == 2) {
        clientSession.lootPosition(
            currentU32,
            new float[] {
              (float) amounts[0], height(gameContext, clientSession), (float) amounts[1]
            });
      }

      return;
    }
  }

  private static void publishLootDeath(
      GameContext gameContext,
      Session clientSession,
      MonsterLootDao monsterLootDao,
      int number,
      String questNpcId,
      float[] floatArray) {
    try {
      List currentEntries =
          monsterLootDao.death(
              (long) clientSession.characterId(),
              clientSession.dungeonRunId(),
              clientSession.currentStage(),
              gameContext.stageLicenses().difficulty(clientSession.dungeonDifficulty()),
              clientSession.combatSector(),
              number,
              questNpcId,
              floatArray[0],
              floatArray[1],
              floatArray[2]);
      emit(gameContext, clientSession, currentEntries);
      log.info(
              "[loot] CN death run={} sector={} npc={} serial={} drops={}",
              new Object[] {
                clientSession.dungeonRunId(),
                clientSession.combatSector(),
                questNpcId,
                number,
                currentEntries.size()
              });
    } catch (Exception failure) {
      log.error(
              "[loot] CN drop configuration failed stage={} npc={}",
              new Object[] {clientSession.currentStage(), questNpcId, failure});
      gameContext.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("当前怪物掉落配置不完整，请联系管理员核对中国版掉落表")));
    }
  }

  public static void restore(GameContext context, Session session) {
    if (session.characterId() <= 0 || session.villageEntry() || session.dungeonRunId() == null) {
      return;
    }
    var loot = new MonsterLootDao(context.database());
    emit(context, session,
        loot.ground((long) session.characterId(), session.dungeonRunId(), session.combatSector()));
  }

  public static void purgeRunIfChanged(
      GameContext context, long characterId, String previousRunId, String nextRunId) {
    if (context == null || characterId <= 0L
        || previousRunId == null || previousRunId.isBlank()
        || previousRunId.equals(nextRunId)) {
      return;
    }
    try {
      new MonsterLootDao(context.database()).purgeRun(characterId, previousRunId);
    } catch (RuntimeException failure) {
      log.warn("[loot] purge run failed char={} run={}: {}",
          characterId, previousRunId, failure.getMessage());
    }
  }

  public static void purgeCharacterSafely(GameContext context, long characterId) {
    if (context != null) {
      purgeCharacterSafely(context.database(), characterId);
    }
  }

  public static void purgeCharacterSafely(org.jfzr.data.Database database, long characterId) {
    if (database == null || characterId <= 0L) {
      return;
    }
    try {
      new MonsterLootDao(database).purgeCharacter(characterId);
    } catch (RuntimeException failure) {
      log.warn("[loot] purge character failed char={}: {}", characterId, failure.getMessage());
    }
  }

  public static void purgeExpiredCharactersSafely(org.jfzr.data.Database database) {
    if (database == null) {
      return;
    }
    try {
      int deleted = new MonsterLootDao(database).purgeStaleCharacters();
      if (deleted > 0) {
        log.info("[loot] purged {} stale character loot rows on startup", deleted);
      }
    } catch (RuntimeException failure) {
      log.warn("[loot] startup purge stale characters failed: {}", failure.getMessage());
    }
  }

  private static void emit(GameContext context, Session session, List<MonsterLootDao.Ground> ground) {
    var unsent = ground.stream().filter(drop -> !session.lootActorSent(drop.serial())).toList();
    if (unsent.isEmpty()) {
      return;
    }
    byte[] payload = GroundDropFrames.encode(context.database(), session.playerSerial(), unsent);
    context.sendPacket(session, new Packet(GroundLootCodec.DROP, payload));
    unsent.forEach(drop -> session.markLootActorSent(drop.serial()));
  }

  public static void pickup(GameContext gameContext, QuestSync quests, Session clientSession, byte[] payload) {
    int number;
    try {
      number = GroundLootCodec.request(payload);
    } catch (IllegalArgumentException illegalArgumentException) {
      return;
    }

    int owner = clientSession.characterId();
    if (owner <= 0 || clientSession.villageEntry() || clientSession.dungeonRunId() == null) {
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }
    if (clientSession.combatPlayerHp() == 0.0) {
      rejectPickup(gameContext, clientSession, number, 1);
      return;
    }
    if (!clientSession.lootActorSent(number)) {
      log.warn("[loot] pickup rejected unseen actor character={} serial={}", owner, number);
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }
    float[] position = clientSession.scenePosition();
    if (!hasValidScenePosition(position)) {
      log.warn("[loot] pickup rejected invalid scene position character={} serial={}", owner, number);
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }

    MonsterLootDao.Claim claim;
    try {
      claim = new MonsterLootDao(gameContext.database())
          .claim(owner, clientSession.dungeonRunId(), clientSession.combatSector(), number,
              position[0], position[1], position[2]);
    } catch (IllegalStateException failure) {
      log.warn("[loot] pickup failed character={} serial={} cause={}",
          new Object[] {clientSession.characterId(), number, failure.getMessage()});
      rejectPickup(gameContext, clientSession, number, 2);
      return;
    }

    publishPickupResult(gameContext, quests, clientSession, owner, number, claim);
  }

  private static boolean hasValidScenePosition(float[] position) {
    return position != null
        && position.length >= 3
        && Float.isFinite(position[0])
        && Float.isFinite(position[1])
        && Float.isFinite(position[2]);
  }

  private static void rejectPickup(GameContext gameContext, Session clientSession, int number, int code) {
    gameContext.sendPacket(clientSession, new Packet(51373, GroundLootCodec.result(number, code)));
  }

  private static void publishPickupResult(
      GameContext gameContext,
      QuestSync quests,
      Session clientSession,
      int owner,
      int number,
      MonsterLootDao.Claim claim) {
    for (FeatureDb.InventoryChange inventoryChange : claim.changes()) {
      gameContext.sendPacket(
          clientSession, new Packet(60812, BackpackSender.buildAcquired(inventoryChange)));
    }

    if (claim.afterGold() != claim.beforeGold()) {
      CharacterDao.Character currentCharacter =
          gameContext.characters().findById((long) clientSession.characterId());
      gameContext.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  currentCharacter.name(), 3, claim.afterGold(), claim.beforeGold(), 1)));
    }

    gameContext.sendPacket(
        clientSession, new Packet(51373, GroundLootCodec.result(number, claim.result())));
    if (claim.result() == 0) {
      gameContext.sendPacket(clientSession, new Packet(63424, GroundLootCodec.remove(number)));
      quests.publishCommittedQuestChanges(clientSession, owner, claim.changedQuests());
    }

    log.info(
        "[loot] pickup character={} serial={} result={} replay={}",
        new Object[] {clientSession.characterId(), number, claim.result(), claim.replay()});
  }

  private static float height(GameContext context, Session session) throws java.sql.SQLException {
    try (var db = context.database().open();
        var find = db.prepareStatement("SELECT SectorCenterPosition FROM Sector WHERE row_id=?")) {
      find.setLong(1, SdbSectorReader.sectorRowId(db, session.currentStage(), session.combatSector()));
      try (var rows = find.executeQuery()) {
        if (rows.next()) {
          var center = SdbSectorReader.parseVec(rows.getString(1));
          if (center != null && center.length == 3 && Float.isFinite((float) center[1])) {
            return (float) center[1];
          }
        }
      }
    }
    // Only the cosmetic vertical drop location falls back, never loot, owner, or pickup permission.
    float[] position = session.scenePosition();
    if (position != null && position.length >= 2 && Float.isFinite(position[1])) {
      return position[1];
    }
    return 0.0F;
  }
}
