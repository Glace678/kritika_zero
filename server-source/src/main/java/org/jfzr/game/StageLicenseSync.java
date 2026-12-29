// 【模块职责】将持久副本许可重投影为列表和单项变更。
// 【上游入口与下游输出】GameHandler、QuestSync、StageSettlementSync 触发，读取 StageLicenseDao，发布 0x53F6 和 0x907E。
// 【线程模型与不变量】按会话角色读取许可；重写展示帧不会自行授予新许可。
// 【安全修改指南（供人类与轻量 AI 阅读）】改列表前比对实际持久值，覆盖等级锁、空许可和刷新。

package org.jfzr.game;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.StageLicenseCodec;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLicenseSync {
  private static final Logger log = LoggerFactory.getLogger(StageLicenseSync.class);

  private StageLicenseSync() {}

  public static Packet rewrite(GameContext gameContext, Session clientSession, Packet packet) {
    if (packet.opcode() == 3064) {
      return rewriteRoleLicenses(gameContext, clientSession, packet);
    }

    if (packet.opcode() == 21494 && clientSession.characterId() > 0) {
      return new Packet(
          packet.opcode(),
          StageLicenseCodec.licenses(
              gameContext.stageLicenses().refresh((long) clientSession.characterId())));
    }

    if (packet.opcode() == 36249 && clientSession.currentStage() != null) {
      var combat = clientSession.stageRoom().combat();
      var tower = combat.hasTower() ? combat.tower() : null;
      int number =
          tower == null
              ? gameContext
                  .stageInfos()
                  .effectiveStageLevel(clientSession.currentStage(), clientSession.characterId())
              : tower.level();
      return new Packet(
          packet.opcode(),
          StageLicenseCodec.start(
              packet.body(),
              clientSession.currentStage(),
              clientSession.dungeonDifficulty(),
              number));
    }

    return packet;
  }

  private static Packet rewriteRoleLicenses(
      GameContext gameContext, Session clientSession, Packet packet) {
    if (clientSession.account().isBlank()) {
      return packet;
    }

    PacketReader packetReader = new PacketReader(packet.body());
    QuestCodec.readString(packetReader);
    String characterName = QuestCodec.readString(packetReader);
    CharacterDao.Character character =
        gameContext.characters().findByLoginAndName(clientSession.account(), characterName);
    if (character == null) {
      return packet;
    }

    List<StageLicenseDao.License> entries = gameContext.stageLicenses().refresh(character.id());
    if (character.id() == (long) clientSession.characterId()) {
      Map<String, Integer> orderedLookup = new LinkedHashMap<>();
      for (StageLicenseDao.License currentLicense : entries) {
        orderedLookup.put(currentLicense.stageId(), currentLicense.wire());
      }
      clientSession.stageLicenseWires(character.id(), orderedLookup);
    }

    return new Packet(
        packet.opcode(),
        StageLicenseCodec.partial(clientSession.account(), characterName, entries));
  }

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() <= 0) {
      return;
    }

    List<StageLicenseDao.License> entries =
        gameContext.stageLicenses().refresh((long) clientSession.characterId());
    Map<String, Integer> lookup =
        clientSession.stageLicenseCharacterId() == (long) clientSession.characterId()
            ? clientSession.stageLicenseWires()
            : Map.of();
    Map<String, Integer> orderedLookup = new LinkedHashMap<>();

    for (StageLicenseDao.License currentLicense : entries) {
      orderedLookup.put(currentLicense.stageId(), currentLicense.wire());
      if (!Objects.equals(lookup.get(currentLicense.stageId()), currentLicense.wire())) {
        gameContext.sendPacket(
            clientSession, new Packet(36990, StageLicenseCodec.changed(currentLicense)));
      }
    }

    clientSession.stageLicenseWires((long) clientSession.characterId(), orderedLookup);
    gameContext.sendPacket(clientSession, new Packet(21494, StageLicenseCodec.licenses(entries)));
    log.info(
        "[stage-license] char={} synchronized {} persistent stage licenses",
        clientSession.characterId(),
        entries.size());
  }
}
