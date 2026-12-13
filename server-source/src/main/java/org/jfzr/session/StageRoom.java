package org.jfzr.session;

import org.jfzr.protocol.StageCombatState;

/**
 * Strong ownership, not a process-wide table keyed by account, channel, or worker thread. Rooms can
 * outlive a single member when party support explicitly shares an instance.
 */
public final class StageRoom {
  private final StageCombatState combat = new StageCombatState();
  private final org.jfzr.balance.RunMetrics metrics = new org.jfzr.balance.RunMetrics();

  public org.jfzr.balance.RunMetrics metrics() {
    return metrics;
  }

  public StageCombatState combat() {
    return combat;
  }
}
