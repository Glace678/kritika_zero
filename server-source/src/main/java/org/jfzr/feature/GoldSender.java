// 【模块职责】按会话发送金币余额投影。
// 【上游入口与下游输出】经济与游戏同步提供已知金额；兼容现有原始字段或结构化发送。
// 【线程模型与不变量】只输出，不加减数据库钱包；回执使用对应角色当前状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改格式先核对金币单位与原字段键，保留空状态处理。

package org.jfzr.feature;

import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;

public final class GoldSender {
  private GoldSender() {}

  public static boolean sendVerbatim(GameContext context, Session session) {
    return publish(context, session, currentBalancePacket(context, session));
  }

  static Packet currentBalancePacket(GameContext context, Session session) {
    if (session.characterId() <= 0) {
      return null;
    }
    CharacterDao.Character role = context.characters().findById(session.characterId());
    return role == null ? null : valuePacket(role.name(), FeatureConfig.GOLD_TYPE, role.gold(), FeatureConfig.GOLD_MODE);
  }

  public static boolean sendField(GameContext context, Session session, int type, long amount) {
    return sendValue(context, session, type, amount, 0);
  }

  public static boolean send(GameContext context, Session session, long amount) {
    return sendValue(context, session, FeatureConfig.GOLD_TYPE, amount, FeatureConfig.GOLD_MODE);
  }

  private static boolean sendValue(GameContext context, Session session, int type, long amount, int mode) {
    CharacterDao.Character role = context.characters().findById(session.characterId());
    return role != null && publish(context, session, valuePacket(role.name(), type, amount, mode));
  }

  private static Packet valuePacket(String player, int type, long amount, int mode) {
    String text = Long.toString(Math.max(0L, amount));
    return NativeScalarCodec.encode(9317, Map.of(
        "PlayerId", player, "Type", type, "Value", text,
        "OldValue", mode == 3 ? text : "", "CauseEnum", 12));
  }

  private static boolean publish(GameContext context, Session session, Packet frame) {
    if (frame == null) {
      return false;
    }
    context.sendPacket(session, frame);
    return true;
  }
}
