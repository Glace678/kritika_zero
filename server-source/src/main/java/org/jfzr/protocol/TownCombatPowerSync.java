/* 【模块职责】把城镇角色的当前战力写入原生展示字段。
 * 【上游入口与下游输出】GameContext 发送与改写城镇快照，必要时发布 0x140C 的战力显示。
 * 【线程模型与不变量】展示不充当战斗攻防输入；只修改可定位的字段，不写装备或属性来源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改偏移后跑 p4_feature_completion_e2e.py，核对更换装备后的城镇显示。
 */

package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Arrays;
import java.util.Map;
import java.util.OptionalLong;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TownCombatPowerSync {
  private static final Logger log = LoggerFactory.getLogger(TownCombatPowerSync.class);

  private TownCombatPowerSync() {}

  public static long computeAuthoritativeCombatPower(
      GameContext gameContext, Session clientSession, CharacterDao.Character character) {
    return computeAuthoritativeCombatPower(gameContext, clientSession, character, true);
  }

  public static long computeAuthoritativeCombatPower(
      Database database,
      EquipmentDao equipmentDao,
      PlayerStatusCalculator statusCalculator,
      Session clientSession,
      CharacterDao.Character character) {
    if (database == null || equipmentDao == null || statusCalculator == null || character == null) {
      throw new IllegalArgumentException("Invalid authoritative combat power input");
    }
    String classCode = resolveClassCode(database, character.classId());
    return computeFromComponents(
        database, equipmentDao, statusCalculator, classCode, clientSession, character, true);
  }

  public static OptionalLong resolveAuthoritativeCombatPower(
      GameContext gameContext, Database database, Session clientSession, long characterId) {
    if (characterId <= 0L) {
      return OptionalLong.empty();
    }
    try {
      if (gameContext != null) {
        CharacterDao.Character character = gameContext.characters().findById(characterId);
        if (character == null) {
          return OptionalLong.empty();
        }
        return OptionalLong.of(
            computeAuthoritativeCombatPower(gameContext, clientSession, character, true));
      }
      if (database == null) {
        return OptionalLong.empty();
      }
      CharacterDao.Character character = new CharacterDao(database).findById(characterId);
      if (character == null) {
        return OptionalLong.empty();
      }
      EquipmentDao equipmentDao = new EquipmentDao(database);
      PlayerStatusCalculator calculator = new PlayerStatusCalculator(database, null);
      return OptionalLong.of(
          computeAuthoritativeCombatPower(
              database, equipmentDao, calculator, clientSession, character));
    } catch (RuntimeException failure) {
      log.debug(
          "[town-combat-power] authoritative calculation unavailable char={}: {}",
          characterId,
          failure.getMessage());
      return OptionalLong.empty();
    }
  }

  private static long computeAuthoritativeCombatPower(
      GameContext gameContext,
      Session clientSession,
      CharacterDao.Character character,
      boolean syncSession) {
    if (gameContext == null || character == null) {
      throw new IllegalArgumentException("Invalid authoritative combat power input");
    }
    String classCode = gameContext.classCodeOf(character.classId());
    return computeFromComponents(
        gameContext.database(),
        gameContext.equipment(),
        gameContext.playerStatuses(),
        classCode,
        clientSession,
        character,
        syncSession);
  }

  private static long computeFromComponents(
      Database database,
      EquipmentDao equipmentDao,
      PlayerStatusCalculator statusCalculator,
      String classCode,
      Session clientSession,
      CharacterDao.Character character,
      boolean syncSession) {
    EquipmentSnapshot snapshot = equipmentDao.snapshot(character.id());
    String publishedRevision =
        clientSession == null ? null : clientSession.actorStatusPublishedRevision();
    Map<String, Double> sessionValues =
        clientSession == null ? Map.of() : clientSession.actorStatusValues();
    PlayerStatusCalculator.Result fresh =
        statusCalculator.freshStatus(
            classCode, character.level(), snapshot, publishedRevision, sessionValues);
    if (syncSession && clientSession != null) {
      boolean revisionChanged =
          publishedRevision == null || !publishedRevision.equals(fresh.revision());
      if (revisionChanged || sessionValues == null || sessionValues.isEmpty()) {
        clientSession.actorStatusValues(fresh.values());
        clientSession.actorStatusPublishedRevision(fresh.revision());
      }
    }
    float amount =
        new StageCombatPowerCalculator(database)
            .calculate(classCode, character.level(), fresh.values());
    if (!Float.isFinite(amount) || amount < 0.0F) {
      throw new IllegalStateException("Invalid native combat power");
    }
    return (long) amount;
  }

  private static String resolveClassCode(Database database, int classId) {
    try (Connection connection = database.open();
        PreparedStatement statement =
            connection.prepareStatement("SELECT Id FROM ClassInfo WHERE ClassType = ? LIMIT 1")) {
      statement.setString(1, String.valueOf(classId));
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }
    } catch (Exception failure) {
      log.debug("[town-combat-power] ClassInfo lookup failed classId={}: {}", classId, failure.getMessage());
    }
    return "UNKNOWN";
  }

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 8730
        && clientSession.characterId() > 0
        && clientSession.playerSerial() != 0
        && !clientSession.actorStatusValues().isEmpty()) {
      StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
      if (bundle.serial() == clientSession.playerSerial()) {
        CharacterDao.Character character =
            gameContext.characters().findById((long) clientSession.characterId());
        if (character != null) {
          long amount =
              computeAuthoritativeCombatPower(gameContext, clientSession, character, false);
          gameContext.sendRaw(
              clientSession,
              new Packet(5132, new PacketWriter().u64(amount).toByteArray()));
        }
      }
    }
  }

  public static Packet rewrite(GameContext gameContext, Packet packet) {
    if (packet.opcode() != 15724) {
      return packet;
    } else {
      PacketReader packetReader = new PacketReader(packet.body());
      String string = QuestCodec.readString(packetReader);
      String currentString = QuestCodec.readString(packetReader);
      if (gameContext.characters().findByLoginAndName(string, currentString) == null) {
        return packet;
      } else {
        int currentVillageDpsOffset = villageDpsOffset(packet.body());
        byte[] clone = (byte[]) packet.body().clone();
        Arrays.fill(clone, currentVillageDpsOffset, currentVillageDpsOffset + 8, (byte) 0);
        return new Packet(packet.opcode(), clone);
      }
    }
  }

  public static int villageDpsOffset(byte[] payload) {
    int index = InventoryCapacitySync.dynamicExpansionOffset(payload) + 4;
    int number = -1;

    for (int currentIndex = index + 24; currentIndex + 8 <= payload.length; currentIndex++) {
      PacketReader packetReader = new PacketReader(payload, currentIndex);
      if (packetReader.u16() == OpcodeHash.hash16("ReceiveDpsRankRewardDateTimes")
          && packetReader.u16() == OpcodeHash.hash16("associative_array")) {
        long u32 = packetReader.u32();
        if (u32 <= 4096L && u32 * 12L <= (long) packetReader.remaining()) {
          if (number >= 0) {
            throw new IllegalArgumentException("Ambiguous village DPS scalar tail");
          }

          number = currentIndex - 20;
        }
      }
    }

    if (number < 0) {
      throw new IllegalArgumentException("Missing village DPS scalar tail");
    } else {
      return number;
    }
  }
}
