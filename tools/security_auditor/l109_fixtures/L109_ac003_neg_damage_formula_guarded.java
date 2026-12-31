package org.jfzr.combat;

import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;

public final class L109_ac003_neg_damage_formula_guarded {
  static void applyAuthoritativeHit(
      Session session,
      byte[] body,
      HitFeedbackValidator validator,
      DamageFormulaEngine damageEngine,
      StageTargetDamage targetDamage) {
    PacketReader reader = new PacketReader(body);
    int targetSerial = (int) reader.u32();
    int attackerSerial = (int) reader.u32();
    if (!HitFeedbackValidator.claimPair(session, attackerSerial, targetSerial)) {
      return;
    }
    int authoritativeDamage = damageEngine.roll(session, targetSerial);
    targetDamage.damageTarget(session, targetSerial, authoritativeDamage, false);
  }
}
