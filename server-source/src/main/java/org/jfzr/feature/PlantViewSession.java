// 【模块职责】只记录当前会话里正在展示的一个自有植物与上次召出时钟。
// 【上下游】正常已选角色会话、已验证的植物槽与原表冷却；不写花园、库存或角色数据库。
// 【不变量】新会话或切换角色不继承上个角色的显示状态；重复隐藏不会移除或奖励植物。
// 【修改指南】此对象不分配植物和位置；无可靠位置时不假装游戏已自动按距离收回。
package org.jfzr.feature;

import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.session.Session;

final class PlantViewSession {
  private static final Map<Session, PlantViewSession> SCENES = new WeakHashMap<>();
  private static final AtomicInteger NEXT_NPC_SERIAL = new AtomicInteger(0x4000_0000);
  private final long owner;
  private long lastShowMs;
  private boolean hasShown;
  private int activeSlot = -1;
  private String activeKind = "";
  private int activeNpcSerial;

  PlantViewSession(long owner) {
    this.owner = owner;
  }

  private static int nextNpcSerial() {
    while (true) {
      int current = NEXT_NPC_SERIAL.get();
      int next = current >= 0x7FFF_FFFE ? 0x4000_0001 : current + 1;
      if (NEXT_NPC_SERIAL.compareAndSet(current, next)) {
        return next;
      }
    }
  }

  static synchronized PlantViewSession forSession(Session session, long owner) {
    PlantViewSession current = SCENES.get(session);
    if (current == null || current.owner != owner) {
      current = new PlantViewSession(owner);
      SCENES.put(session, current);
    }
    return current;
  }

  synchronized void requireCanShow(int slot, String kind, long nowMs, long cooldownMs) {
    Phase9Endgame.require(
        slot >= 0
            && slot < Phase9HomesteadActivities.MAX_GARDEN_SLOTS
            && kind != null
            && !kind.isBlank()
            && cooldownMs >= 0);
    if (activeSlot == slot && activeKind.equals(kind) && activeNpcSerial > 0) {
      return;
    }
    if (hasShown && (nowMs < lastShowMs || nowMs - lastShowMs < cooldownMs)) {
      throw new IllegalArgumentException("plant summon is on cooldown");
    }
  }

  synchronized int show(int slot, String kind, long nowMs, long cooldownMs) {
    requireCanShow(slot, kind, nowMs, cooldownMs);
    if (activeSlot == slot && activeKind.equals(kind) && activeNpcSerial > 0) {
      return activeNpcSerial;
    }
    activeSlot = slot;
    activeKind = kind;
    activeNpcSerial = nextNpcSerial();
    lastShowMs = nowMs;
    hasShown = true;
    return activeNpcSerial;
  }

  synchronized void dismiss(int slot) {
    if (slot < 0) {
      return;
    }
    if (activeSlot == slot) {
      activeSlot = -1;
      activeKind = "";
      activeNpcSerial = 0;
    }
  }

  synchronized int displayedSlot() {
    return activeSlot;
  }

  synchronized int displayedNpcSerial() {
    return activeNpcSerial;
  }
}
