package org.jfzr.feature;

import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class DyePointService {
  private DyePointService() {
  }

  public static void purchase(GameContext var0, Session var1, Packet var2) {
    long var3 = DyePointCodec.product(var2.body());
    long var5 = var0.features().resolveAccountId(var1);
    SessionValuesDao.DyePurchase var7 = new SessionValuesDao(var0.database()).buyDye(var5, var3);
    if (var7.success()) {
      var0.sendRaw(var1, DyePointCodec.changed(var1.account(), var7.after(), var7.before()));
      var0.sendRaw(var1, new Packet(61256, FeaturePackets.cashInfo(var7.cash(), var0.features().db().boundCashPoint(var5))));
    }

    var0.sendRaw(var1, DyePointCodec.result(var7.success()));
  }
}
