// 【模块职责】把确实已扣费的练习双斩交给原创物理房间一次，且让结果随实际房间失效。
// 【上游入口与下游输出】StageRoom 在正常的 GameHandler HP/MP 输出后触发；同局只读结果可供表现方读取。
// 【线程模型与不变量】本类只在角色房间所属事件线程写；原生后台线程只提交不可变结果回来。
// 【安全修改指南】不能根据客户端伤害、坐标或施法声明启用道具，不能改原版 NPC、存档或掉落。
package org.jfzr.session;

import java.util.Objects;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import org.jfzr.combat.SkillCast.PaidPractice;
import org.jfzr.game.VerifiedPracticeEntry;
import org.jfzr.game.VerifiedPracticeEntry.Pose;
import org.jfzr.physics.authored.PracticeSceneBackend;
import org.jfzr.physics.authored.ScenePhysics.Outcome;

public final class AuthoredPracticeScene {
  private static final long RESULT_GRACE = 50_000_000L;
  private static final int MAX_RESCHEDULES = 3;
  private static final long MIN_RESCHEDULE_DELAY_NANOS = 1_000L;
  public record View(long castId, Pose origin, Outcome localGeometry) {}
  private record Ticket(long epoch, String run, Pose origin, PaidPractice cast) {}

  private final StageRoom room;
  private final Session owner;
  private Ticket pending;
  private Ticket observed;
  private View view;
  private Ticket submitted;

  AuthoredPracticeScene(StageRoom room, Session owner) {
    this.room = room;
    this.owner = owner;
  }

  void paid(PracticeSceneBackend backend) {
    Pose origin = VerifiedPracticeEntry.currentPose(owner);
    PaidPractice paid = room.combat().paidPractice(owner, origin);
    if (paid == null || alreadySubmitted(paid)) {
      return;
    }
    var ticket = new Ticket(room.combat().settlementEpoch(), owner.dungeonRunId(), origin, paid);
    submitted = ticket;
    pending = ticket;
    observed = null;
    view = null;
    long initialDelay = Math.max(0L, paid.startNanos() - System.nanoTime());
    schedule(backend, ticket, 0, initialDelay);
  }

  private boolean alreadySubmitted(PaidPractice paid) {
    return submitted != null && sameRoom(submitted) && paid.castId() <= submitted.cast().castId();
  }

  private void schedule(PracticeSceneBackend backend, Ticket ticket, int reschedules, long delayNanos) {
    try {
      owner.channel().eventLoop().schedule(
          () -> activated(backend, ticket, reschedules), delayNanos, TimeUnit.NANOSECONDS);
    } catch (RejectedExecutionException closing) {
      expire(ticket);
    }
  }

  private void activated(PracticeSceneBackend backend, Ticket ticket, int reschedules) {
    long now = System.nanoTime();
    if (!samePaidActor(ticket) || now - ticket.cast().endNanos() >= 0) {
      expire(ticket);
      return;
    }
    long remaining = ticket.cast().startNanos() - now;
    if (remaining > 0) {
      if (reschedules >= MAX_RESCHEDULES) {
        expire(ticket);
        return;
      }
      schedule(backend, ticket, reschedules + 1, Math.max(MIN_RESCHEDULE_DELAY_NANOS, remaining));
      return;
    }
    if (!backend.queue(result -> room.runOnOwner(() -> publish(backend, ticket, result)))) {
      expire(ticket);
    }
  }

  private void publish(PracticeSceneBackend backend, Ticket ticket, Outcome result) {
    boolean active = samePaidActor(ticket)
        && System.nanoTime() - ticket.cast().endNanos() < RESULT_GRACE;
    expire(ticket);
    if (active && result != null) {
      observed = ticket;
      view = new View(ticket.cast().castId(), ticket.origin(), result);
      backend.observe(view.castId(), result);
    }
  }

  private void expire(Ticket ticket) {
    if (pending == ticket) {
      pending = null;
    }
  }

  View view() {
    if (observed == null || !sameRoom(observed)) {
      observed = null;
      view = null;
      return null;
    }
    return view;
  }

  private boolean samePaidActor(Ticket ticket) {
    if (pending != ticket || !sameRoom(ticket)) {
      return false;
    }
    return ticket.cast().equals(room.combat().paidPractice(owner, ticket.origin()));
  }

  private boolean sameRoom(Ticket ticket) {
    return !owner.isRevoked() && owner.stageRoom() == room
        && ticket.epoch() == room.combat().settlementEpoch()
        && Objects.equals(ticket.run(), owner.dungeonRunId())
        && ticket.origin().equals(VerifiedPracticeEntry.currentPose(owner));
  }
}
