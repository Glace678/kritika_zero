// 【模块职责】回归已选角但尚未入场的公会成员地图快照。
// 【上游入口与下游输出】用真实 Session 切换场景，将 memberStage 的结果交由原生字符串编解码器往返。
// 【线程模型与不变量】独立线程同步选择、入场与离场，每次只取一份快照，不允许改变会话。
// 【安全修改指南（供人类与轻量 AI 阅读）】配合两角色并发选角 TCP 验证，不能因本单测通过而省略原生公会整帧。
package org.jfzr.game;

import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.QuestCodec;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class ZenithGuildStageRegression {
  private ZenithGuildStageRegression() {}

  private static void check(Session connection, String expected) {
    String before = connection == null ? null : connection.currentStage();
    String value = GuildSync.memberStage(connection);
    if (!expected.equals(value)) {
      throw new AssertionError("invalid guild stage snapshot");
    }
    PacketReader reader = new PacketReader(RoleListBuilder.wstr(value));
    if (!expected.equals(QuestCodec.readString(reader)) || reader.remaining() != 0) {
      throw new AssertionError("native stage string did not round trip");
    }
    if (connection != null && !Objects.equals(before, connection.currentStage())) {
      throw new AssertionError("projection modified the live session");
    }
  }

  private static void paired(Session connection) throws Exception {
    CyclicBarrier gate = new CyclicBarrier(2);
    try (var loop = java.util.concurrent.Executors.newSingleThreadExecutor()) {
      var writer = loop.submit(() -> {
        for (int i = 0; i < 200; i++) {
          connection.currentStage(i % 2 == 0 ? "Ep01Stage01" : null);
          gate.await(5, TimeUnit.SECONDS);
          gate.await(5, TimeUnit.SECONDS);
        }
        return null;
      });
      try {
        for (int i = 0; i < 200; i++) {
          gate.await(5, TimeUnit.SECONDS);
          check(connection, i % 2 == 0 ? "Ep01Stage01" : "");
          gate.await(5, TimeUnit.SECONDS);
        }
        writer.get(5, TimeUnit.SECONDS);
      } finally {
        writer.cancel(true);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    check(null, "");
    Session client = new Session("synthetic-scene", null, Stage.GAME);
    client.characterId(1);
    check(client, "");
    paired(client);
    System.out.println("PASS ZenithGuildStageRegression: absent, selecting, 200 ordered transitions");
  }
}
