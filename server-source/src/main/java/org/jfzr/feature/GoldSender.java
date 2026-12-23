// 【模块职责】按会话发送金币余额投影。
// 【上游入口与下游输出】经济与游戏同步提供已知金额；兼容现有原始字段或结构化发送。
// 【线程模型与不变量】只输出，不加减数据库钱包；回执使用对应角色当前状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改格式先核对金币单位与原字段键，保留空状态处理。

package org.jfzr.feature;

import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.session.Session;

public final class GoldSender {
  private GoldSender() {}

  public static boolean sendVerbatim(GameContext gameContext, Session clientSession) {
    int owner = clientSession.characterId();
    return owner > 0 && send(gameContext, clientSession, gameContext.features().db().gold(owner));
  }

  public static boolean sendField(
      GameContext gameContext, Session clientSession, int sendFieldIndex, long sendFieldId) {
    return sendValue(gameContext, clientSession, sendFieldIndex, sendFieldId, 0);
  }

  public static boolean send(GameContext gameContext, Session clientSession, long sendId) {
    return sendValue(
        gameContext, clientSession, FeatureConfig.GOLD_TYPE, sendId, FeatureConfig.GOLD_MODE);
  }

  private static boolean sendValue(
      GameContext gameContext,
      Session clientSession,
      int sendValueIndex,
      long sendValueId,
      int inputSendValueIndex) {
    CharacterDao.Character character =
        gameContext.characters().findById((long) clientSession.characterId());
    if (character == null) {
      return false;
    }
    String text = Long.toString(Math.max(0L, sendValueId));
    Map<String, Object> lookup =
        Map.of(
            "PlayerId",
            character.name(),
            "Type",
            sendValueIndex,
            "Value",
            text,
            "OldValue",
            inputSendValueIndex == 3 ? text : "",
            "CauseEnum",
            12);
    gameContext.sendPacket(clientSession, NativeScalarCodec.encode(9317, lookup));
    return true;
  }

}
