package org.jfzr.handler;

import org.jfzr.admin.LiveGmOperator;
import org.jfzr.data.Database;

public final class L109_ac002_pos_grant_gm_call {
  static void promotePlayerFromRoute(Database db, String account) throws Exception {
    LiveGmOperator.grantGmRole(db, account, "SUPER_ADMIN", "in_game_route");
  }
}
