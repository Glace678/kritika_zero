// 【模块职责】只授权服务端已绑定、双表明确标记为练习、仍存活的单机角色使用冷却重置。
// 【上游入口与下游输出】房间绑定时固定角色与局号，SkillCast 在实际清理冷却前校验角色归属和两个配置源。
// 【线程模型与不变量】房间事件循环独占；同一局只解析一次练习配置，不在全局缓存场次、角色和文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁按关卡名猜测、信任上报角色或放开普通副本及竞技场。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.data.Database;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.session.StageRoom;
import org.w3c.dom.Element;

/** A reset is a practice-room action, not a skill, an MP refill or a new attack. */
final class PracticeResetGate {
  private static final String LOOKUP = """
      SELECT s.StageType, s.src_file, s.Practice_Enable, s.IsPractice
      FROM StageInfo s WHERE s.Id=? AND EXISTS (
        SELECT 1 FROM game_character c JOIN account a ON a.id=c.account_id
        WHERE c.id=? AND a.login=?)
      """;

  private final Database db;
  private final Path resources;
  private final Session actor;
  private final StageRoom room;
  private final String account;
  private final String stage;
  private final String run;
  private final int owner;
  private final int difficulty;
  private Boolean practice;

  PracticeResetGate(Database db, Path resources, Session actor) {
    this.db = db;
    this.resources = resources;
    this.actor = actor;
    room = actor.stageRoom();
    account = actor.account();
    stage = actor.currentStage();
    run = actor.dungeonRunId();
    owner = actor.characterId();
    difficulty = actor.dungeonDifficulty();
  }

  boolean permits(Database database, Session current) {
    if (current != actor || database != db || !liveBinding()) {
      return false;
    }
    if (practice == null) {
      practice = readPolicy();
    }
    return practice && liveBinding();
  }

  private boolean liveBinding() {
    var channel = actor.channel();
    double hp = actor.combatPlayerHp();
    return channel != null && channel.isActive() && channel.eventLoop().inEventLoop()
        && actor.stage() == Stage.GAME && actor.stageRoom() == room && db.solo().enabled()
        && actor.playerSerial() > 0 && owner > 0 && actor.characterId() == owner
        && account != null && !account.isBlank() && account.equals(actor.account())
        && stage != null && !stage.isBlank() && stage.equals(actor.currentStage())
        && run != null && !run.isBlank() && run.equals(actor.dungeonRunId())
        && actor.dungeonDifficulty() == difficulty && !actor.villageEntry()
        && !actor.shutdownRequested() && !actor.switchChannelRequested()
        && Double.isFinite(hp) && (hp > 0 || hp == -1);
  }

  private boolean readPolicy() {
    try (var connection = db.open();
        var stmt = connection.prepareStatement(LOOKUP)) {
      stmt.setString(1, stage);
      stmt.setInt(2, owner);
      stmt.setString(3, account);
      try (var rows = stmt.executeQuery()) {
        if (!rows.next() || !"STAGE".equals(rows.getString(1))) {
          return false;
        }
        String path = rows.getString(2);
        boolean nested = flag(rows.getString(3));
        boolean direct = flag(rows.getString(4));
        return !rows.next() && (nested || direct) && verifyXml(path, nested, direct);
      }
    } catch (Exception failure) {
      org.slf4j.LoggerFactory.getLogger(PracticeResetGate.class)
          .warn("Practice cooldown configuration unavailable: {}", failure.getClass().getSimpleName());
      return false;
    }
  }

  private static boolean flag(String value) {
    if (value == null || "false".equals(value)) {
      return false;
    }
    if (!"true".equals(value)) {
      throw new IllegalArgumentException("Unexpected practice value");
    }
    return true;
  }

  private boolean verifyXml(String relative, boolean nested, boolean direct) throws Exception {
    if (relative == null || !relative.startsWith("Stage/") || !relative.endsWith(".xml")) {
      return false;
    }
    var base = resources.resolve("Common/Database").toRealPath();
    var file = base.resolve(relative);
    if (!file.normalize().equals(file) || !file.startsWith(base.resolve("Stage"))
        || !file.toRealPath().equals(file) || !Files.isRegularFile(file)) {
      return false;
    }
    Element list = unique(CombatXml.load(file), "Stage");
    var matches = CombatXml.children(list, "item").stream()
        .filter(row -> stage.equals(CombatXml.val(row, "Id"))).toList();
    if (matches.size() != 1) {
      return false;
    }
    var row = matches.getFirst();
    var practiceInfo = unique(row, "Practice");
    var type = unique(row, "StageType");
    var id = unique(row, "Id");
    return "Apple::Sdb::StageInfo".equals(row.getAttribute("type"))
        && type != null && "STAGE".equals(type.getAttribute("value"))
        && id != null && stage.equals(id.getAttribute("value"))
        && (nested == enabled(practiceInfo, "Enable")) && (direct == enabled(row, "IsPractice"));
  }

  private static Element unique(Element parent, String field) {
    var children = CombatXml.children(parent, field);
    if (children.size() > 1) {
      throw new IllegalArgumentException("Repeated practice marker");
    }
    return children.isEmpty() ? null : children.getFirst();
  }

  private static boolean enabled(Element item, String name) {
    Element marker = unique(item, name);
    if (marker == null) {
      return false;
    }
    if (!"bool".equals(marker.getAttribute("type"))) {
      throw new IllegalArgumentException("Expected a practice flag");
    }
    return flag(marker.getAttribute("value"));
  }
}
