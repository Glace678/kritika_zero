/*
 * 【模块职责】保存本局最近已完成的门到门转场，解决多个来路共用同一返回门的歧义。
 * 【上游入口与下游输出】GameHandler 发出真实转场后登记；尾帧和加载确认齐备后才给 StageInfoDao 返回来路。
 * 【线程模型与不变量】事件循环单写，不保留跨局可重放凭据；未确认、取消、重开与换人均无来路可用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整加载确认顺序时同时测试两种顺序、单边确认与九个多来源门。
 */
package org.jfzr.world.stage;

import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph.Endpoint;

public final class StageTransferHistory {
  private record Crossing(
      Session owner, int character, int player, String run, int difficulty, Endpoint origin, Endpoint target) {
    boolean matches(Session session) {
      return owner == session && character == session.characterId() && player == session.playerSerial()
          && run.equals(session.dungeonRunId()) && difficulty == session.dungeonDifficulty()
          && !session.villageEntry() && target.stage().equals(session.currentStage())
          && target.sector().equals(session.combatSector());
    }
  }

  private Crossing crossing;
  private boolean tail;
  private boolean actors;

  public void cancel() {
    crossing = null;
    tail = false;
    actors = false;
  }

  private boolean owned(Session session) {
    return session.stageRoom().transfers() == this && session.channel().isActive()
        && session.channel().eventLoop().inEventLoop();
  }

  public void begin(
      Session session, String fromSector, String fromGate, StageInfoDao.Destination destination) {
    cancel();
    String run = session.dungeonRunId();
    if (!owned(session) || run == null || run.isBlank() || session.villageEntry()
        || session.characterId() <= 0 || session.playerSerial() == 0
        || !destination.sectorId().equals(session.pendingSectorName())
        || !destination.sectorId().equals(session.combatSector())
        || !destination.stageId().equals(session.currentStage())) {
      return;
    }
    var from = new Endpoint(destination.stageId(), fromSector, fromGate);
    var to = new Endpoint(destination.stageId(), destination.sectorId(), destination.gateId());
    crossing = new Crossing(session, session.characterId(), session.playerSerial(), run,
        session.dungeonDifficulty(), from, to);
  }

  private boolean matches(Session session) {
    if (!owned(session)) {
      return false;
    }
    if (crossing != null && !crossing.matches(session)) {
      cancel();
    }
    return crossing != null;
  }

  public void tailSent(Session session) {
    if (matches(session) && session.pendingSectorTail() == null) {
      tail = true;
    }
  }

  public void actorsLoaded(Session session) {
    if (matches(session) && session.pendingSectorName() == null) {
      actors = true;
    }
  }

  public Endpoint previous(Session session, String gate) {
    if (!matches(session) || !tail || !actors || session.pendingSectorName() != null
        || session.pendingSectorTail() != null || !crossing.target().gate().equals(gate)) {
      return null;
    }
    return crossing.origin();
  }
}
