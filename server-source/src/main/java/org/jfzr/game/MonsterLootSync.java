// 【模块职责】管理怪物掉落生成、复入恢复和地面拾取发布。
// 【上游入口与下游输出】GameHandler 注入移动、出生或拾取消息；结合房间击杀、掉落与背包 DAO 返回拾取结果。
// 【线程模型与不变量】目标按当前角色与地面记录验证；只有领取成功才同步移除及背包变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】掉落配置缺失不猜奖励；回归重复拾取、背包满和复入恢复。

package org.jfzr.game;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.MonsterLootDao;
import org.jfzr.feature.BackpackSender;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.EquipmentCodec;
import org.jfzr.protocol.GroundLootCodec;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.LootPositionCodec;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.StageSettlementCodec;
import org.jfzr.session.Session;
import org.slf4j.LoggerFactory;

public final class MonsterLootSync {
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
        LoggerFactory.getLogger(MonsterLootSync.class)
            .warn(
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
        LoggerFactory.getLogger(MonsterLootSync.class)
            .warn("[loot] Missing actor geometry serial/scene: {}", failure.toString());
      }
    }
  }

  public static void drain(GameContext gameContext, Session clientSession) {
    List entries = clientSession.takeLootDeaths();
    if (!clientSession.villageEntry()
        && clientSession.characterId() > 0
        && clientSession.dungeonRunId() != null) {
      MonsterLootDao monsterLootDao = new MonsterLootDao(gameContext.database());

      for (int number : (java.lang.Iterable<Integer>) (java.lang.Iterable<?>) (entries)) {
        String questNpcId = clientSession.questNpcId(number);
        if (NpcClassifier.kindOf(questNpcId) == NpcClassifier.Kind.HOSTILE
            && !clientSession.isTrialMentor(number)) {
          float[] floatArray = clientSession.lootPosition(number);
          if (floatArray == null) {
            LoggerFactory.getLogger(MonsterLootSync.class)
                .warn("[loot] No verified position for dead actor {} {}", number, questNpcId);
          } else {
            publishLootDeath(
                gameContext, clientSession, monsterLootDao, number, questNpcId, floatArray);
          }
        }
      }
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
      LoggerFactory.getLogger(MonsterLootSync.class)
          .info(
              "[loot] CN death run={} sector={} npc={} serial={} drops={}",
              new Object[] {
                clientSession.dungeonRunId(),
                clientSession.combatSector(),
                questNpcId,
                number,
                currentEntries.size()
              });
    } catch (Exception failure) {
      LoggerFactory.getLogger(MonsterLootSync.class)
          .error(
              "[loot] CN drop configuration failed stage={} npc={}",
              new Object[] {clientSession.currentStage(), questNpcId, failure});
      gameContext.sendPacket(
          clientSession, new Packet(3695, RoleListBuilder.wstr("当前怪物掉落配置不完整，请联系管理员核对中国版掉落表")));
    }
  }

  public static void restore(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0
        && !clientSession.villageEntry()
        && clientSession.dungeonRunId() != null) {
      emit(
          gameContext,
          clientSession,
          new MonsterLootDao(gameContext.database())
              .ground(
                  (long) clientSession.characterId(),
                  clientSession.dungeonRunId(),
                  clientSession.combatSector()));
    }
  }

  private static void emit(
      GameContext gameContext, Session clientSession, List<MonsterLootDao.Ground> groundList) {
    List<MonsterLootDao.Ground> currentGroundList =
        groundList.stream()
            .filter(inputGround -> !clientSession.lootActorSent(inputGround.serial()))
            .toList();
    if (!currentGroundList.isEmpty()) {
      gameContext.sendPacket(
          clientSession,
          new Packet(
              30112,
              GroundLootCodec.drops(
                  currentGroundList.stream()
                      .map(localGround -> wire(gameContext, clientSession, localGround))
                      .toList())));
      currentGroundList.forEach(ground2 -> clientSession.markLootActorSent(ground2.serial()));
    }
  }

  public static void pickup(GameContext gameContext, QuestSync quests, Session clientSession, byte[] payload) {
    int number;
    try {
      number = GroundLootCodec.request(payload);
    } catch (IllegalArgumentException illegalArgumentException) {
      return;
    }

    int owner = clientSession.characterId();
    if (owner > 0
        && !clientSession.villageEntry()
        && clientSession.dungeonRunId() != null) {
      if (clientSession.combatPlayerHp() == 0.0) {
        gameContext.sendPacket(clientSession, new Packet(51373, GroundLootCodec.result(number, 1)));
      } else {
        MonsterLootDao.Claim claim =
            new MonsterLootDao(gameContext.database())
                .claim(
                    owner,
                    clientSession.dungeonRunId(),
                    clientSession.combatSector(),
                    number);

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

        LoggerFactory.getLogger(MonsterLootSync.class)
            .info(
                "[loot] pickup character={} serial={} result={} replay={}",
                new Object[] {clientSession.characterId(), number, claim.result(), claim.replay()});
      }
    } else {
      gameContext.sendPacket(clientSession, new Packet(51373, GroundLootCodec.result(number, 2)));
    }
  }

  private static GroundLootCodec.Drop wire(
      GameContext gameContext, Session clientSession, MonsterLootDao.Ground inputGround) {
    MonsterLootDao.Item currentItem = inputGround.item();
    TreeMap sortedLookup = new TreeMap();
    currentItem
        .status()
        .forEach((wireKey, doubleValue) -> sortedLookup.put(wireKey, doubleValue.floatValue()));
    float amount = 0.0F;

    try (Connection connection = gameContext.database().open();
        PreparedStatement findItemInfo =
            connection.prepareStatement(
                "SELECT EquipInfo_MaxDurability FROM ItemInfo WHERE Id=? ORDER BY row_id"
                    + " LIMIT 1"); ) {
      findItemInfo.setString(1, currentItem.id());

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (rows.next()) {
          amount = rows.getFloat(1);
        }
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read ground item durability failed", failure);
    }

    EquipmentCodec.Weapon weapon =
        new EquipmentCodec.Weapon(
            ItemHash.of(currentItem.id()),
            (long) inputGround.serial(),
            currentItem.count(),
            currentItem.grade(),
            amount,
            amount,
            currentItem.enhanceLevel(),
            sortedLookup,
            Map.of());
    return new GroundLootCodec.Drop(
        inputGround.serial(),
        inputGround.x(),
        inputGround.y(),
        inputGround.z(),
        0.0F,
        0.0F,
        1.0F,
        clientSession.playerSerial(),
        inputGround.rank(),
        StageSettlementCodec.item(weapon, currentItem.gold()));
  }

  private static float height(GameContext gameContext, Session clientSession) throws Exception {
    float amount;
    try (Connection connection = gameContext.database().open();
        PreparedStatement findSector =
            connection.prepareStatement(
                "SELECT SectorCenterPosition FROM Sector WHERE row_id=?"); ) {
      findSector.setLong(
          1,
          SdbSectorReader.sectorRowId(
              connection, clientSession.currentStage(), clientSession.combatSector()));

      try (ResultSet rows = findSector.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Missing sector geometry");
        }

        double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
        if (amounts == null || amounts.length != 3) {
          throw new IllegalArgumentException("Missing sector height");
        }

        amount = (float) amounts[1];
      }
    }

    return amount;
  }
}
