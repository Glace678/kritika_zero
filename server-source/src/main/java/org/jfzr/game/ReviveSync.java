// 【模块职责】把原生复活请求与当前角色的可用资源、复活回执相连。
// 【上游入口与下游输出】GameHandler 调用，ReviveCodec 解包，ReviveDao 返回允许结果后同步。
// 【线程模型与不变量】检查角色、当前目标及场景等前置；不替未确认请求发放复活资源。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改方式前验证无资源、错误目标及正常扣除后的同步。

package org.jfzr.game;

import org.jfzr.data.dao.ConsumableUseDao$Resources;
import org.jfzr.data.dao.ReviveDao;
import org.jfzr.feature.GoldSender;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StageWaveEngine;

public final class ReviveSync {
  public static void handle(GameContext ctx, Session clientSession, byte[] bytes) {
    var request = ReviveCodec.read(bytes);
    if (request == null
        || clientSession.characterId() <= 0
        || clientSession.villageEntry()
        || clientSession.dungeonRunId() == null
        || clientSession.playerSerial() == 0
        || clientSession.combatPlayerHp() != 0
        || clientSession.stageRoom().combat().settlementDone()
        || P12CombatReports.stateOf(clientSession).stageFailed) {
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

    if (isStageHardFailed(ctx, clientSession)) {
      ctx.sendPacket(clientSession, new Packet(3695, RoleListBuilder.wstr("当前副本已失败，无法复活。")));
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
    publishReviveSuccess(ctx, clientSession, role.name(), resources, receipt);
  }

  private static boolean isStageHardFailed(GameContext ctx, Session clientSession) {
    if (clientSession.stageRoom().waves().hardFailure(clientSession)
        != StageWaveEngine.Reason.READY) {
      return true;
    }
    if (clientSession.stageRoom().combat().hasTower()
        || ctx.stageInfos() == null
        || ctx.stageInfos().catalog() == null) {
      return false;
    }
    String stageId = clientSession.currentStage();
    if (stageId == null || stageId.isBlank()) {
      return false;
    }
    StageGraph graph = ctx.stageInfos().catalog().stage(stageId);
    return graph != null
        && graph.fatalPlayerDeaths() > 0
        && clientSession.stageRoom().metrics().deathCount() >= graph.fatalPlayerDeaths();
  }

  private static void publishReviveSuccess(
      GameContext ctx,
      Session clientSession,
      String roleName,
      ConsumableUseDao$Resources resources,
      ReviveDao.Receipt receipt) {
    P12CombatReports.authorizeRebirth(clientSession);
    long remaining = (long) receipt.freeLeft() + receipt.daily() + receipt.owned();
    ctx.sendRaw(
        clientSession,
        new Packet(
            ReviveCodec.RESULT,
            ReviveCodec.success(
                roleName, roleName, (int) Math.min(Integer.MAX_VALUE, remaining))));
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
