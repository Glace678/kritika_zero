package org.jfzr.game;

import org.jfzr.data.dao.ConsumableUseDao$Resources;
import org.jfzr.data.dao.ReviveDao;
import org.jfzr.feature.GoldSender;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

public final class ReviveSync {
  public static void handle(GameContext ctx, Session clientSession, byte[] bytes) {
    var request = ReviveCodec.read(bytes);
    if (request == null
        || clientSession.characterId() <= 0
        || clientSession.villageEntry()
        || clientSession.dungeonRunId() == null
        || clientSession.playerSerial() == 0
        || clientSession.combatPlayerHp() != 0) {
      return;
    }

    var role = ctx.characters().findById(clientSession.characterId());
    if (role == null || !role.name().equals(request.target()) || request.worldBoss()) {
      return;
    }

    var resources = ConsumableResourceSync.current(ctx, clientSession);
    if (resources == null
        || !Double.isFinite(resources.maxHp())
        || resources.maxHp() <= 0
        || !Double.isFinite(resources.maxMp())
        || resources.maxMp() < 0) {
      return;
    }

    var receipt =
        new ReviveDao(ctx.database())
            .claim(
                clientSession.characterId(),
                clientSession.dungeonRunId(),
                clientSession.stageRoom().metrics().deathCount());
    if (!receipt.allowed()) {
      ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr("当前没有可用的复活次数或复活石。")));
      return;
    }
    long remaining = (long) receipt.freeLeft() + receipt.daily() + receipt.owned();
    ctx.sendRaw(
        clientSession,
        new Packet(
            ReviveCodec.RESULT,
            ReviveCodec.success(
                role.name(), role.name(), (int) Math.min(Integer.MAX_VALUE, remaining))));
    ConsumableResourceSync.publish(
        ctx,
        clientSession,
        new ConsumableUseDao$Resources(
            resources.maxHp(), resources.maxMp(), resources.maxHp(), resources.maxMp()));
    GoldSender.sendField(ctx, clientSession, 6, receipt.daily());
    GoldSender.sendField(ctx, clientSession, 7, receipt.owned());
  }

  private ReviveSync() {}
}
