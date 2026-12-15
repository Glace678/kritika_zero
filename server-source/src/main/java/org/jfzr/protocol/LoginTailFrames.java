/*
 * 【模块职责】按已知帧引用生成角色登录末段批次。
 * 【上游入口与下游输出】GameHandler 调用 build；ServerFrameCatalog.readOnlyBurst 提供所需回包。
 * 【线程模型与不变量】复用当前角色上下文，按声明顺序发前置和结束帧，不从其他请求借会话。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改参考帧列表需跑 zenith_native_journey.py 的角色选择和登录尾。
 */
package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;

public final class LoginTailFrames {
  private static final int[] REFERENCES =
      new int[] {
        32, 33, 34, 35, 36, 37, 40, 41, 42, 43, 44, 45, 46, 47, 48, 49, 51, 53, 55, 57, 58
      };

  private LoginTailFrames() {}

  public static List<LoginTailFrames.Item> build(String buildKey) {
    return build(GameBatch.context(), GameBatch.session());
  }

  public static List<LoginTailFrames.Item> build(GameContext gameContext, Session clientSession) {
    ServerFrameCatalog serverFrameCatalog =
        new ServerFrameCatalog(gameContext).readOnlyBurst(clientSession);
    ArrayList entries = new ArrayList();

    for (int number : REFERENCES) {
      GameBatch.Frame frame = serverFrameCatalog.frame(clientSession, number);
      if (frame != null) {
        entries.add(new LoginTailFrames.Item(number, frame.opcode(), frame.body(), frame.name()));
      }
    }

    return List.copyOf(entries);
  }

  public static byte[] adapt(int adaptIndex, byte[] payload, String adaptKey) {
    if (adaptIndex == 59898) {
      return QuestCodec.playerOwned(payload, adaptKey);
    } else if (adaptIndex == 39455) {
      LinkedHashMap orderedLookup =
          new LinkedHashMap<>(NativeScalarCodec.decode(new Packet(adaptIndex, payload)));
      if (orderedLookup.containsKey("PlayerId")) {
        orderedLookup.put("PlayerId", adaptKey);
      }

      return NativeScalarCodec.encode(adaptIndex, orderedLookup).body();
    } else {
      return payload == null ? new byte[0] : (byte[]) payload.clone();
    }
  }

  public static byte[] timeTail() {
    return new byte[] {95, 68, 70, 0};
  }

  public static record Item(int idx, int opcode, byte[] body, String name) {}
}
