/* 【模块职责】保存本局最近已完成的门到门转场，解决多个来路共用同一返回门的歧义。
 * 【上游入口与下游输出】GameHandler 发出真实转场后登记；尾帧和加载确认齐备后才给 StageInfoDao 返回来路。
 * 【线程模型与不变量】事件循环单写，不保留跨局可重放凭据；未确认、取消、重开与换人均无来路可用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整加载确认顺序时同时测试两种顺序、单边确认与九个多来源门。
 */

package org.jfzr.world.stage;

import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.StageInfoDao;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph.Endpoint;

public final class StageTransferHistory {
  private record Crossing(
      Session owner, int character, int player, String run, int difficulty, long entry,
      Endpoint origin, Endpoint target) {
    boolean matches(Session session) {
      return owner == session && character == session.characterId() && player == session.playerSerial()
          && run.equals(session.dungeonRunId()) && difficulty == session.dungeonDifficulty()
          && entry == session.stageRoom().combat().sectorEntryGeneration()
          && !session.villageEntry() && target.stage().equals(session.currentStage())
          && target.sector().equals(session.combatSector());
    }
  }

  private record LoadEnd(
      Session owner, int character, int player, String run, int difficulty, long entry, String stage,
      String sector) {
    boolean current(Session session) {
      return owner == session && character == session.characterId() && player == session.playerSerial()
          && difficulty == session.dungeonDifficulty() && Objects.equals(run, session.dungeonRunId())
          && entry == session.stageRoom().combat().sectorEntryGeneration()
          && Objects.equals(stage, session.currentStage()) && Objects.equals(sector, session.combatSector());
    }
  }

  private LoadEnd pending;
  private LoadEnd completion;
  private io.netty.util.concurrent.ScheduledFuture<?> entryTail;
  private Crossing crossing;
  private boolean tail;
  private boolean actors;

  public void cancel() {
    pending = null;
    completion = null;
    cancelEntryTail();
    crossing = null;
    tail = false;
    actors = false;
  }

  public void resetRun(Session session) {
    if (!owned(session)) {
      throw new IllegalStateException("Reset requires the owning room event loop");
    }
    cancel();
    session.stageRoom().waves().reset(session);
    if (session.gate() != null) {
      session.gate().discard("stage run reset");
    }
    session.clearedSectors().clear();
    session.clearWaveAckCounts();
    session.monsterDeathOpenedDoor(false);
    session.pendingSectorName(null);
    session.pendingSectorTail(null);
    session.pendingReopenGate(null);
    session.pendingLoadEndBody(null);
    session.changeSectorLoadEndSent(false);
  }

  private boolean owned(Session session) {
    return session.stageRoom().transfers() == this && session.channel().isActive()
        && session.channel().eventLoop().inEventLoop();
  }

  /** 以对象身份标记一次回调；即使来回走到同一门或同名楼层也不能复活旧回调。 */
  public void deferLoadEnd(Session session, long delayMillis, Runnable send) {
    if (!owned(session) || session.changeSectorLoadEndSent()) {
      return;
    }
    var marker = captureLoadEnd(session);
    pending = marker;
    session.channel().eventLoop().schedule(() -> {
      if (pending != marker) {
        return;
      }
      pending = null;
      if (owned(session) && marker.current(session) && !session.changeSectorLoadEndSent()) {
        send.run();
        session.changeSectorLoadEndSent(true);
      }
    }, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
  }

  /** 全员加载完成只属于这次房间与扇区；等待期间换图或重开时连同脚本计时一并撤销。 */
  public void deferAllLoaded(Session session, long delayMillis, Runnable send) {
    if (!owned(session)) {
      return;
    }
    var marker = captureLoadEnd(session);
    var loaded = session.stageRoom().waves().onAllLoaded(session);
    completion = marker;
    session.channel().eventLoop().schedule(() -> {
      if (completion != marker) {
        return;
      }
      completion = null;
      if (owned(session) && marker.current(session)) {
        send.run();
        if (owned(session) && marker.current(session)) {
          loaded.run();
        }
      }
    }, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
  }

  /** 初始进图的延迟业务帧只属于排队时的房间、角色、局和扇区。 */
  public void deferEntryTail(Session session, long delayMillis, Runnable send) {
    if (!owned(session)) {
      return;
    }

    cancelEntryTail();
    var marker = captureLoadEnd(session);
    entryTail = session.channel().eventLoop().schedule(() -> {
      entryTail = null;
      if (owned(session) && marker.current(session)) {
        send.run();
      }
    }, Math.max(0L, delayMillis), TimeUnit.MILLISECONDS);
  }

  private static LoadEnd captureLoadEnd(Session session) {
    long entry = session.stageRoom().combat().sectorEntryGeneration();
    return new LoadEnd(session, session.characterId(), session.playerSerial(), session.dungeonRunId(),
        session.dungeonDifficulty(), entry, session.currentStage(), session.combatSector());
  }

  private void cancelEntryTail() {
    if (entryTail != null) {
      entryTail.cancel(false);
      entryTail = null;
    }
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
    long entry = session.stageRoom().combat().sectorEntryGeneration();
    crossing = new Crossing(session, session.characterId(), session.playerSerial(), run,
        session.dungeonDifficulty(), entry, from, to);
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

  public Endpoint confirmedTarget(Session session) {
    if (!matches(session) || !tail || !actors || session.pendingSectorName() != null
        || session.pendingSectorTail() != null) {
      return null;
    }
    return crossing.target();
  }

  public Endpoint previous(Session session, String gate) {
    var target = confirmedTarget(session);
    if (target == null || !target.gate().equals(gate)) {
      return null;
    }
    return crossing.origin();
  }
}
