// 【模块职责】接收染色及购买染色点请求，协调颜色和钱包回执。
// 【上游入口与下游输出】游戏路由调用，通过 AvatarDyes 与相应点数操作更新背包。
// 【线程模型与不变量】会话角色与购买规则确定范围，包中颜色不直接写任意实例。
// 【安全修改指南（供人类与轻量 AI 阅读）】复核原渠道字段、当前点数和重复应用。

package org.jfzr.feature;

import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DyePointCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class DyePointService {
  private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(DyePointService.class);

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
      reply(ctx, clientSession, 1);
      return;
    } catch (IllegalStateException failure) {
      LOG.error("Could not commit dye change for role {}", clientSession.characterId(), failure);
      reply(ctx, clientSession, 1);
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
      LOG.warn("Dye committed; selection will restore the saved appearance", unavailable);
    }
    reply(ctx, clientSession, 0);
  }

  private static void reply(GameContext context, Session session, int result) {
    context.sendRaw(session, new Packet(0xE237, new org.jfzr.protocol.PacketWriter().u32(result).toByteArray()));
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
