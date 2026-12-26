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
import org.jfzr.protocol.RoleListBuilder;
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

  private byte[] localizeIdentity(Session clientSession, byte[] frameBytes) {
    if (frameBytes != null && frameBytes.length >= 12) {
      String currentSessionLocalName = this.sessionLocalName(clientSession);
      if (currentSessionLocalName == null
          || currentSessionLocalName.isEmpty()
          || "\u6d6e\u751f\u5982\u68a6\u5f61".equals(currentSessionLocalName)) {
        return frameBytes;
      } else {
        return indexOfWstr(frameBytes, "\u6d6e\u751f\u5982\u68a6\u5f61") < 0
            ? frameBytes
            : RoleListBuilder.replaceAllWStrings(
                frameBytes, "\u6d6e\u751f\u5982\u68a6\u5f61", currentSessionLocalName);
      }
    } else {
      return frameBytes;
    }
  }

  private String sessionLocalName(Session clientSession) {
    try {
      int characterId = clientSession.characterId();
      if (characterId <= 0) {
        return null;
      } else {
        CharacterDao.Character currentCharacter = context.characters().findById((long) characterId);
        return currentCharacter != null ? currentCharacter.name() : null;
      }
    } catch (RuntimeException runtimeException) {
      return null;
    }
  }

  private static int indexOfWstr(byte[] frameBytes, String text) {
    if (text == null || text.isEmpty()) {
      return -1;
    }
    int encodedLength = text.length() + 1;
    for (int offset = 0; offset + 2 <= frameBytes.length; offset++) {
      int lengthField = frameBytes[offset] & 255 | (frameBytes[offset + 1] & 255) << 8;
      if (lengthField == encodedLength && matchesWstr(frameBytes, offset + 2, text)) {
        return offset;
      }
    }
    return -1;
  }

  private static boolean matchesWstr(byte[] frameBytes, int start, String text) {
    if (start + text.length() * 2 > frameBytes.length) {
      return false;
    }
    for (int index = 0; index < text.length(); index++) {
      int offset = start + index * 2;
      int codeUnit = frameBytes[offset] & 255 | (frameBytes[offset + 1] & 255) << 8;
      if (codeUnit != text.charAt(index)) {
        return false;
      }
    }
    return true;
  }

  int classIdOf(String inputClassCode) {
    if (inputClassCode != null && !inputClassCode.isBlank()) {
      try (Connection connection = context.database().open();
          PreparedStatement findClassInfo =
              connection.prepareStatement(
                  "SELECT ClassType FROM ClassInfo WHERE Id = ? LIMIT 1"); ) {
        findClassInfo.setString(1, inputClassCode);

        try (ResultSet rows = findClassInfo.executeQuery()) {
          if (rows.next()) {
            String storedClassId = rows.getString(1);
            return storedClassId == null ? 0 : Integer.parseInt(storedClassId.trim());
          }
        }
      } catch (Exception failure) {
        log.warn(
            "\u67e5 ClassInfo \u5931\u8d25 classCode={}: {}", inputClassCode, failure.toString());
      }

      log.warn("ClassInfo \u4e2d\u65e0\u804c\u4e1a\u7801 {}\uff0cclassId \u8bb0 0", inputClassCode);
      return 0;
    } else {
      return 0;
    }
  }

  String defaultStageOf(int inputClassId) {
    String classCode = this.classCodeOf(inputClassId);
    if (classCode != null
        && !classCode.isBlank()
        && !"UNKNOWN".equals(classCode)) {
      try (Connection connection = context.database().open();
          PreparedStatement findClassInfo =
              connection.prepareStatement(
                  "SELECT ci.DefaultStage FROM ClassInfo ci JOIN StageInfo t ON"
                      + " t.Id=ci.DefaultStage WHERE ci.Id=? ORDER BY ci.row_id,t.row_id"
                      + " LIMIT 1"); ) {
        findClassInfo.setString(1, classCode);

        try (ResultSet rows = findClassInfo.executeQuery()) {
          if (rows.next()) {
            String stageName = rows.getString(1);
            return stageName != null && !stageName.isBlank() ? stageName : null;
          } else {
            return null;
          }
        }
      } catch (Exception failure) {
        log.warn(
            "\u67e5 ClassInfo.DefaultStage \u5931\u8d25 classId={}: {}",
            inputClassId,
            failure.toString());
        return null;
      }
    } else {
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
