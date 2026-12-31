package org.jfzr.combat;

import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

public final class L109_ac003_pos_raw_client_damage {
  static void applyRawClientHit(Session session, byte[] body, StageTargetDamage targetDamage) {
    PacketReader reader = new PacketReader(body);
    int targetSerial = (int) reader.u32();
    int claimedDamage = (int) reader.u32();
    boolean claimedCrit = reader.u32() != 0L;
    targetDamage.damageTarget(session, targetSerial, claimedDamage, claimedCrit);
  }
}
