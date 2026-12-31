package org.jfzr.feature;

import org.jfzr.data.Database;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.fairplay.Signal;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

public final class L109_ac003_pos_soft_gate_pos_sync {
  private static void applyPositionSync(Database db, byte[] body, Session session) {
    PacketReader r = new PacketReader(body);
    r.u32();
    float[] pos = new float[] {
        CombatReportValues.readF32(r), CombatReportValues.readF32(r), CombatReportValues.readF32(r)};
    long clientTs = r.u32();
    Signal signal = FairPlayReportBridge.checkPosition(db, session, pos, clientTs);
    if (!signal.allowedEvent() && FairPlayReportBridge.enforceReportsEnabled()) {
      return;
    }
    session.scenePosition(pos);
  }
}
