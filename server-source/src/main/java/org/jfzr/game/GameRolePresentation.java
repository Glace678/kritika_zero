// 【模块职责】处理角色姿态、本地化名称与职业展示。
// 【上游入口与下游输出】GameContext 为已选角色发布已有定义的场景数据。
// 【线程模型与不变量】仅发布当前角色视图，不把展示值写回角色属性。
// 【安全修改指南（供人类与轻量 AI 阅读）】以普通角色核对名字、职业及场景包字段。
// Published actor pose, localized role display and class presentation.
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import org.jfzr.data.RoleProtocolMigration;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.protocol.CombatHandler;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class GameRolePresentation {
  private static final Logger log = LoggerFactory.getLogger(GameContext.class);
  private final GameContext context;
  GameRolePresentation(GameContext context) { this.context = context; }

  void observeOutgoingActorFrame(Session clientSession, Packet inputPacket) {
    int npcSerial = 0;
    if (inputPacket.opcode() == 63236 && inputPacket.body().length >= 8) {
      int popInfoIndex = CombatHandler.readU32Static(inputPacket.body(), 0);
      int baseNpcSerial = CombatHandler.readU32Static(inputPacket.body(), 4);
      var roster = clientSession.baseNpcIds();
      if (roster.isEmpty()) {
        roster = context.stageInfos().baseNpcs(clientSession.currentStage(), clientSession.combatSector());
        clientSession.baseNpcIds(roster);
        clientSession.combatBossSector(
            context.stageInfos().bossSector(clientSession.currentStage(), clientSession.combatSector()));
      }
      // Bind the ordinal in the room's published layout, not a fresh database generation.
      String identity = popInfoIndex >= 0 && popInfoIndex < roster.size() ? roster.get(popInfoIndex) : null;
      clientSession.questNpc(baseNpcSerial, identity);
      npcSerial = baseNpcSerial;
    } else if (inputPacket.opcode() == 27988) {
      PacketReader packetReader = new PacketReader(inputPacket.body());

      for (int index = 0; index < 4; index++) {
        QuestCodec.readString(packetReader);
      }

      npcSerial = (int) packetReader.u32();
    }

    clientSession
        .stageRoom()
        .combat()
        .noteFrame(clientSession, 0, inputPacket.opcode(), inputPacket.body());
    MonsterLootSync.noteSpawn(context, clientSession, inputPacket);
    if (npcSerial != 0
        && context.stageInfos().bossNpc(
            clientSession.currentStage(),
            clientSession.combatSector(),
            clientSession.questNpcId(npcSerial))) {
      clientSession.stageRoom().combat().setBossSerial(npcSerial);
    }
  }

  int classIdOf(String inputClassCode) {
    if (inputClassCode == null || inputClassCode.isBlank()) {
      return 0;
    }
    try (var connection = context.database().open();
        var query = connection.prepareStatement("SELECT ClassType FROM ClassInfo WHERE Id = ? LIMIT 1")) {
      query.setString(1, inputClassCode);
      try (var rows = query.executeQuery()) {
        if (rows.next()) {
          String value = rows.getString(1);
          return value == null ? 0 : Integer.parseInt(value.trim());
        }
      }
    } catch (Exception failure) {
      log.warn("查 ClassInfo 失败 classCode={}: {}", inputClassCode, failure.toString());
    }
    log.warn("ClassInfo 中无职业码 {}，classId 记 0", inputClassCode);
    return 0;
  }

  String defaultStageOf(int inputClassId) {
    String code = classCodeOf(inputClassId);
    if (code == null || code.isBlank() || "UNKNOWN".equals(code)) {
      return null;
    }
    String sql = "SELECT ci.DefaultStage FROM ClassInfo ci JOIN StageInfo t ON t.Id=ci.DefaultStage "
        + "WHERE ci.Id=? ORDER BY ci.row_id,t.row_id LIMIT 1";
    try (var connection = context.database().open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, code);
      try (var rows = query.executeQuery()) {
        String stage = rows.next() ? rows.getString(1) : null;
        return stage == null || stage.isBlank() ? null : stage;
      }
    } catch (Exception failure) {
      log.warn("查 ClassInfo.DefaultStage 失败 classId={}: {}", inputClassId, failure.toString());
      return null;
    }
  }

  void seedAppearanceFromFrames(long characterId, String characterName) {
    CharacterDao.Character character = context.characters().findById(characterId);
    if (character != null && character.name().equals(characterName)) {
      RoleProtocolMigration.apply(context.database(), context.config().resourceRoot());
      context.equipment().ensureDefaults(character.id(), character.classId());
      log.info(
          "[seed] Existing character business state initialized without captured identities: {}",
          characterName);
    } else {
      throw new IllegalArgumentException("Unknown character identity");
    }
  }

  String classCodeOf(int inputClassId) {
    try (Connection connection = context.database().open();
        PreparedStatement findClassInfo =
            connection.prepareStatement("SELECT Id FROM ClassInfo WHERE ClassType = ? LIMIT 1"); ) {
      findClassInfo.setString(1, String.valueOf(inputClassId));

      try (ResultSet rows = findClassInfo.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }
    } catch (Exception failure) {
      log.warn("\u67e5 ClassInfo \u5931\u8d25 classId={}: {}", inputClassId, failure.toString());
    }

    log.warn(
        "ClassInfo \u4e2d\u65e0 ClassType={}\uff0c\u804c\u4e1a\u7801\u56de\u9000\u4e3a UNKNOWN",
        inputClassId);
    return "UNKNOWN";
  }
}
