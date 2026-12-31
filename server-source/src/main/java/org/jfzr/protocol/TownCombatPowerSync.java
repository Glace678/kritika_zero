/* 【模块职责】把城镇角色的当前战力写入原生展示字段。
 * 【上游入口与下游输出】GameContext 发送与改写城镇快照，必要时发布 0x140C 的战力显示。
 * 【线程模型与不变量】展示不充当战斗攻防输入；只修改可定位的字段，不写装备或属性来源。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改偏移后跑 p4_feature_completion_e2e.py，核对更换装备后的城镇显示。
 */

package org.jfzr.protocol;

import java.nio.file.Files;
import java.nio.file.Path;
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

  public static OptionalLong computeAuthoritativeCombatPower(
      GameContext gameContext, Session clientSession, CharacterDao.Character character) {
    if (gameContext == null
        || character == null
        || character.level() < 1
        || gameContext.database() == null
        || gameContext.playerStatuses() == null
        || gameContext.equipment() == null) {
      return OptionalLong.empty();
    }
    String classCode = null;
    try {
      classCode = gameContext.classCodeOf(character.classId());
      EquipmentSnapshot snapshot = gameContext.equipment().snapshot(character.id());
      return computeAuthoritativeCombatPower(
          gameContext.database(),
          gameContext.playerStatuses(),
          clientSession,
          character.id(),
          classCode,
          character.level(),
          snapshot);
    } catch (RuntimeException failure) {
      log.warn(
          "[town-combat-power] authoritative calculation unavailable characterId={}, classCode={}, level={}: {}",
          character.id(),
          classCode,
          character.level(),
          failure.getMessage());
      return OptionalLong.empty();
    }
  }

  public static OptionalLong computeAuthoritativeCombatPower(
      Database database, Session clientSession, int characterId) {
    if (database == null || characterId <= 0) {
      return OptionalLong.empty();
    }
    try {
      CharacterDao.Character character = new CharacterDao(database).findById((long) characterId);
      if (character == null || character.level() < 1) {
        return OptionalLong.empty();
      }
      String resourceRoot = resolveResourceRoot(database);
      String classCode = resolveClassCode(database, character.classId());
      EquipmentSnapshot snapshot = new EquipmentDao(database, resourceRoot).snapshot(character.id());
      PlayerStatusCalculator calculator = new PlayerStatusCalculator(database, resourceRoot);
      return computeAuthoritativeCombatPower(
          database, calculator, clientSession, character.id(), classCode, character.level(), snapshot);
    } catch (RuntimeException failure) {
      log.debug(
          "[town-combat-power] authoritative calculation unavailable char={}: {}",
          characterId,
          failure.getMessage());
      return OptionalLong.empty();
    }
  }

  private static OptionalLong computeAuthoritativeCombatPower(
      Database database,
      PlayerStatusCalculator calculator,
      Session clientSession,
      long characterId,
      String classCode,
      int level,
      EquipmentSnapshot snapshot) {
    String publishedRevision =
        clientSession == null ? null : clientSession.actorStatusPublishedRevision();
    Map<String, Double> sessionValues =
        clientSession == null ? Map.of() : clientSession.actorStatusValues();
    PlayerStatusCalculator.Result fresh =
        calculator.freshStatus(classCode, level, snapshot, publishedRevision, sessionValues);
    if (clientSession != null && !fresh.revision().equals(publishedRevision)) {
      clientSession.actorStatusValues(fresh.values());
      clientSession.actorStatusPublishedRevision(fresh.revision());
    }
    return calculateValidatedPower(database, characterId, classCode, level, fresh.values());
  }

  private static OptionalLong calculateValidatedPower(
      Database database, long characterId, String classCode, int level, Map<String, Double> stats) {
    if (database == null || level < 1 || stats == null) {
      return OptionalLong.empty();
    }
    try {
      float amount =
          new StageCombatPowerCalculator(database).calculateAuthoritative(classCode, level, stats);
      if (!Float.isFinite(amount) || amount < 0.0F || amount >= (float) Long.MAX_VALUE) {
        log.warn(
            "[town-combat-power] authoritative combat power out of long range characterId={}, classCode={}, level={}, amount={}",
            characterId,
            classCode,
            level,
            amount);
        return OptionalLong.empty();
      }
      return OptionalLong.of((long) amount);
    } catch (RuntimeException failure) {
      log.warn(
          "[town-combat-power] authoritative calculation unavailable characterId={}, classCode={}, level={}: {}",
          characterId,
          classCode,
          level,
          failure.getMessage());
      return OptionalLong.empty();
    }
  }

  private static String resolveClassCode(Database database, int classId) {
    try (Connection connection = database.open();
        PreparedStatement stmt =
            connection.prepareStatement("SELECT Id FROM ClassInfo WHERE ClassType = ? LIMIT 1")) {
      stmt.setString(1, String.valueOf(classId));
      try (ResultSet rows = stmt.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }
    } catch (Exception ignored) {
      return "UNKNOWN";
    }
    return "UNKNOWN";
  }

  private static String resolveResourceRoot(Database database) {
    String prop = System.getProperty("jfzr.resourceRoot");
    if (hasFormulaDir(prop)) {
      return prop;
    }
    String env = System.getenv("JFZR_RESOURCE_ROOT");
    if (hasFormulaDir(env)) {
      return env;
    }
    Path dbParent = database.file() == null ? null : database.file().getParent();
    if (dbParent != null) {
      Path relative = dbParent.resolve("../../Resource").normalize();
      if (hasFormulaDir(relative.toString())) {
        return relative.toString();
      }
    }
    for (String fallback : new String[] {"resource-minimal", "../resource-minimal"}) {
      if (hasFormulaDir(fallback)) {
        return Path.of(fallback).toAbsolutePath().normalize().toString();
      }
    }
    return null;
  }

  private static boolean hasFormulaDir(String candidate) {
    if (candidate == null || candidate.isBlank()) {
      return false;
    }
    return Files.isDirectory(Path.of(candidate).resolve("Common/Script/Formula"));
  }

  public static void afterPacket(GameContext gameContext, Session clientSession, Packet packet) {
    if (gameContext == null
        || clientSession == null
        || packet == null
        || packet.opcode() != 8730
        || clientSession.characterId() <= 0
        || clientSession.playerSerial() == 0
        || clientSession.actorStatusValues().isEmpty()) {
      return;
    }
    String classCode = null;
    int level = 0;
    try {
      StatusBundleCodec.Bundle bundle = StatusBundleCodec.parse(packet.body());
      if (bundle.serial() != clientSession.playerSerial()) {
        return;
      }
      CharacterDao.Character character =
          gameContext.characters().findById((long) clientSession.characterId());
      if (character == null) {
        return;
      }
      classCode = gameContext.classCodeOf(character.classId());
      level = character.level();
      OptionalLong power =
          calculateValidatedPower(
              gameContext.database(),
              character.id(),
              classCode,
              level,
              clientSession.actorStatusValues());
      if (power.isEmpty()) {
        log.warn(
            "[town-combat-power] skip 0x140C sync due to unavailable authoritative power characterId={}, classCode={}, level={}",
            character.id(),
            classCode,
            level);
        return;
      }
      gameContext.sendRaw(
          clientSession,
          new Packet(5132, new PacketWriter().u64(power.getAsLong()).toByteArray()));
    } catch (RuntimeException failure) {
      log.warn(
          "[town-combat-power] skip 0x140C sync due to runtime failure characterId={}, classCode={}, level={}: {}",
          clientSession.characterId(),
          classCode,
          level,
          failure.getMessage());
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
