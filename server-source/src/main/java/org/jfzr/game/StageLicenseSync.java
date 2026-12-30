// 【模块职责】将持久副本许可重投影为列表和单项变更。
// 【上游入口与下游输出】GameHandler、QuestSync、StageSettlementSync 触发，读取 StageLicenseDao，发布 0x53F6 和 0x907E。
// 【线程模型与不变量】按会话角色读取许可；重写展示帧不会自行授予新许可。
// 【安全修改指南（供人类与轻量 AI 阅读）】改列表前比对实际持久值，覆盖等级锁、空许可和刷新。

package org.jfzr.game;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    if (packet.opcode() == 3064 && !clientSession.account().isBlank()) {
      return rewriteCharacter(gameContext, clientSession, packet);
    }
    if (packet.opcode() == 21494 && clientSession.characterId() > 0) {
      return new Packet(packet.opcode(),
          StageLicenseCodec.licenses(gameContext.stageLicenses().refresh(clientSession.characterId())));
    }
    if (packet.opcode() == 36249 && clientSession.currentStage() != null) {
      return rewriteStart(gameContext, clientSession, packet);
    }
    return packet;
  }

  private static Packet rewriteCharacter(GameContext context, Session session, Packet packet) {
    var reader = new PacketReader(packet.body());
    QuestCodec.readString(reader);
    String name = QuestCodec.readString(reader);
    var character = context.characters().findByLoginAndName(session.account(), name);
    if (character == null) {
      return packet;
    }
    List<StageLicenseDao.License> entries = context.stageLicenses().refresh(character.id());
    if (character.id() == session.characterId()) {
      var ordered = new LinkedHashMap<String, Integer>();
      for (var license : entries) {
        ordered.put(license.stageId(), license.wire());
      }
      session.stageLicenseWires(character.id(), ordered);
    }
    return new Packet(packet.opcode(), StageLicenseCodec.partial(session.account(), name, entries));
  }

  private static Packet rewriteStart(GameContext context, Session session, Packet packet) {
    var combat = session.stageRoom().combat();
    var tower = combat.hasTower() ? combat.tower() : null;
    int level = tower == null
        ? context.stageInfos().effectiveStageLevel(session.currentStage(), session.characterId())
        : tower.level();
    return new Packet(packet.opcode(), StageLicenseCodec.start(packet.body(),
        session.currentStage(), session.dungeonDifficulty(), level));
  }

  public static void publish(GameContext context, Session session) {
    if (session.characterId() <= 0) {
      return;
    }
    List<StageLicenseDao.License> entries = context.stageLicenses().refresh(session.characterId());
    Map<String, Integer> lookup = session.stageLicenseCharacterId() == session.characterId()
        ? session.stageLicenseWires() : Map.of();
    var ordered = new LinkedHashMap<String, Integer>();
    for (var license : entries) {
      ordered.put(license.stageId(), license.wire());
      if (!Objects.equals(lookup.get(license.stageId()), license.wire())) {
        context.sendPacket(session, new Packet(36990, StageLicenseCodec.changed(license)));
      }
    }
    session.stageLicenseWires(session.characterId(), ordered);
    context.sendPacket(session, new Packet(21494, StageLicenseCodec.licenses(entries)));
    log.info("[stage-license] char={} synchronized {} persistent stage licenses",
        session.characterId(), entries.size());
  }
}
