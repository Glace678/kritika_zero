// 【模块职责】按开关向会话发布背包现存物品定义。
// 【上游入口与下游输出】FeatureHandler 读取 FeatureDb.inventory，经 BackpackSender 发送 0xED8C。
// 【线程模型与不变量】只投影未装备且有合法格位的行；不创建库存。
// 【安全修改指南（供人类与轻量 AI 阅读）】改过滤逻辑对照已装备项、空背包和关闭开关。

package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class InventoryTemplateSender {
  private InventoryTemplateSender() {}

  static int sdbm(String sdbmKey) {
    return BackpackSender.sdbm(sdbmKey);
  }

  public static void sendAll(
      GameContext gameContext, FeatureDb featureDb, Session clientSession, long sendAllId) {
    if (FeatureConfig.INV_TEMPLATE && clientSession != null && sendAllId > 0L) {
      for (FeatureDb.InvRow invRow : featureDb.inventory(sendAllId)) {
        if (!invRow.equipped() && invRow.slot() >= 0) {
          gameContext.sendPacket(
              clientSession,
              new Packet(60812, BackpackSender.buildDefinition(invRow, invRow.count())));
        }
      }
    }
  }

  @Deprecated
  public static void sendOne(
      GameContext gameContext, FeatureDb featureDb, Session clientSession, long sendOneId) {
    if (FeatureConfig.INV_TEMPLATE && clientSession != null && sendOneId > 0L) {
      featureDb.inventory(sendOneId).stream()
          .filter(invRow -> !invRow.equipped() && invRow.slot() >= 0)
          .findFirst()
          .ifPresent(
              inputInvRow ->
                  gameContext.sendPacket(
                      clientSession,
                      new Packet(
                          60812,
                          BackpackSender.buildDefinition(inputInvRow, inputInvRow.count()))));
    }
  }
}
