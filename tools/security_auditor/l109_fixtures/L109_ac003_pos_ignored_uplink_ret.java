package org.jfzr.handler;

import org.jfzr.feature.P12CombatReports;
import org.jfzr.net.aoi.VillagePositionStream;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class L109_ac003_pos_ignored_uplink_ret {
  static boolean forwardMovement(
      Session session,
      Packet packet,
      VillagePositionStream villagePositions,
      float[] pos,
      long clientTs) {
    if (villagePositions != null) {
      villagePositions.onMovementUplink(session, packet);
    }
    P12CombatReports.recordVerifiedPositionSync(session, pos, clientTs);
    return true;
  }
}
