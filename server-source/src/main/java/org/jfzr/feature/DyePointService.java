package org.jfzr.feature;

import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class DyePointService {
  private DyePointService() {}

  public static void apply(GameContext ctx, Session clientSession, Packet packet) {
    AvatarDyes.Wallet wallet;
    try {
      if (!WearSync.selected(ctx, clientSession)) {
        throw new IllegalArgumentException("No selected role");
      }

      wallet =
          AvatarDyes.dye(
              ctx.database(),
              clientSession.characterId(),
              org.jfzr.protocol.PlayerEquipInfoBuilder.dyes(packet.body()));
    } catch (IllegalArgumentException rejected) {
      ctx.sendRaw(
          clientSession,
          new Packet(0xE237, new org.jfzr.protocol.PacketWriter().u32(1).toByteArray()));
      return;
    }
    try {
      if (wallet.newPoints() != wallet.oldPoints()) {
        ctx.sendRaw(
            clientSession,
            DyePointCodec.changed(clientSession.account(), wallet.newPoints(), wallet.oldPoints()));
      }

      WearSync.publish(ctx, clientSession);
    } catch (RuntimeException unavailable) {
      org.slf4j.LoggerFactory.getLogger(DyePointService.class)
          .warn("Dye committed; selection will restore the saved appearance", unavailable);
    }
    ctx.sendRaw(
        clientSession,
        new Packet(0xE237, new org.jfzr.protocol.PacketWriter().u32(0).toByteArray()));
  }

  public static void purchase(GameContext gameContext, Session clientSession, Packet packet) {
    long product = DyePointCodec.product(packet.body());
    long accountId = gameContext.features().resolveAccountId(clientSession);
    SessionValuesDao.DyePurchase dyePurchase =
        new SessionValuesDao(gameContext.database()).buyDye(accountId, product);
    if (dyePurchase.success()) {
      gameContext.sendRaw(
          clientSession,
          DyePointCodec.changed(
              clientSession.account(), dyePurchase.after(), dyePurchase.before()));
      gameContext.sendRaw(
          clientSession,
          new Packet(
              61256,
              FeaturePackets.cashInfo(
                  dyePurchase.cash(), gameContext.features().db().boundCashPoint(accountId))));
    }

    gameContext.sendRaw(clientSession, DyePointCodec.result(dyePurchase.success()));
  }
}
