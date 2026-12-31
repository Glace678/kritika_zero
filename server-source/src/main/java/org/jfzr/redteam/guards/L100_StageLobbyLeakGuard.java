// 【模块职责】提供 StageLobbyStateStore 断线幂等清理胶囊与静态映射残余巡检入口。
// 【上游入口与下游输出】供 SessionGatewayRouter.detachCharacterRuntime 挂载与浸泡套件采集，下游调用 StageLobbyStateStore。
// 【线程模型与不变量】所有静态映射均为线程安全并发容器，onSessionDetach 对空会话、无效角色 ID 与重复调用完全幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 python3 server-source/build.py 与 org.jfzr.loadlab.LongRunHeapThreadFdLeakSoakTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.util.Map;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.session.Session;

/**
 * 零冲突断线清理胶囊：解除 {@link StageLobbyStateStore} 静态表对已断线 {@link Session} 的强引用，
 * 并提供无侵入的残余条目快照采集能力供 100k 浸泡回归与线上巡检使用。
 */
public final class L100_StageLobbyLeakGuard {
  private static final Field FIELD_TRACKED_HOST_SESSIONS =
      resolveStaticMapField("TRACKED_HOST_SESSIONS");
  private static final Field FIELD_SPECTATOR_SESSIONS =
      resolveStaticMapField("SPECTATOR_SESSIONS");
  private static final Field FIELD_SPECTATOR_ROOM =
      resolveStaticMapField("SPECTATOR_ROOM");
  private static final Field FIELD_ROOM_SPECTATORS =
      resolveStaticMapField("ROOM_SPECTATORS");

  public record ResidualBreakdown(
      int trackedHostSessions,
      int spectatorSessions,
      int spectatorRoom,
      int roomSpectators) {
    public int total() {
      return trackedHostSessions + spectatorSessions + spectatorRoom + roomSpectators;
    }
  }

  private L100_StageLobbyLeakGuard() {}

  /**
   * 会话解绑/断线幂等清理入口。
   * 当且仅当 {@code session != null && session.characterId() > 0} 时，
   * 同步清理主机跟踪映射与观战会话映射，释放 {@link Session} 强引用。
   */
  public static void onSessionDetach(Session session) {
    if (session == null) {
      return;
    }
    int characterId = session.characterId();
    if (characterId <= 0) {
      return;
    }
    StageLobbyStateStore.forgetSession(characterId);
    StageLobbyStateStore.unregisterSpectator(characterId);
  }

  /**
   * 采集 {@link StageLobbyStateStore} 全部会话与观战静态映射表的当前残余条目总数。
   */
  public static int snapshotResidualCount() {
    return snapshotResidualBreakdown().total();
  }

  /**
   * 返回四个静态映射表的细分残余计数，供浸泡压测报表与线上诊断巡检使用。
   */
  public static ResidualBreakdown snapshotResidualBreakdown() {
    return new ResidualBreakdown(
        readMapSize(FIELD_TRACKED_HOST_SESSIONS),
        readMapSize(FIELD_SPECTATOR_SESSIONS),
        readMapSize(FIELD_SPECTATOR_ROOM),
        readMapSize(FIELD_ROOM_SPECTATORS));
  }

  private static Field resolveStaticMapField(String fieldName) {
    try {
      Field field = StageLobbyStateStore.class.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "无法定位 StageLobbyStateStore 静态映射字段: " + fieldName, failure);
    }
  }

  private static int readMapSize(Field field) {
    try {
      Object value = field.get(null);
      if (value instanceof Map<?, ?> map) {
        return map.size();
      }
      throw new IllegalStateException("字段不是 Map 类型: " + field.getName());
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("读取静态映射大小失败: " + field.getName(), failure);
    }
  }
}
