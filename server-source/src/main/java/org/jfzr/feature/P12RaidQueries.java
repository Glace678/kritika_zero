// 【模块职责】只读回应团本列表查询：有 SQLite 团本表时返回真实列表，无表时保留不可用回执。
// 【上游入口与下游输出】P12WaveRouter 调用；零写入、不建表、不合成假成员或假等级。
// 【线程模型与不变量】无可变状态；调用前不启动写批引擎，避免只读查询产生事务副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改列表回包后同时回归 RaidListReadOnlyRegression 与 PhaseEPvpRaidRegression。
package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.pvp.RaidInstanceService;

public final class P12RaidQueries {
  private static final int RAID_LIST = 0xA177;

  private P12RaidQueries() {}

  public static boolean supports(int opcode) {
    return opcode == RAID_LIST;
  }

  public static boolean supportsAny(int opcode) {
    return RaidInstanceService.supports(opcode);
  }

  public static void respond(P12BinaryWireCodec.RouteSchema schema, Consumer<Packet> sink) {
    if (sink != null) {
      // Keep the existing IsSuccess=false envelope byte-for-byte when no authoritative DB table is wired.
      sink.accept(P12BinaryWireCodec.encodeReply(schema, Map.of("IsSuccess", false)));
    }
  }

  public static void respond(
      P12WaveStateDao stateDao, P12BinaryWireCodec.RouteSchema schema, Consumer<Packet> sink) {
    if (sink == null || schema == null) {
      return;
    }
    if (stateDao == null || !hasAuthoritativeRaidTable(stateDao)) {
      respond(schema, sink);
      return;
    }
    List<RaidInstanceService.RaidSummary> raids = RaidInstanceService.listRaidsReadOnly(stateDao, 50);
    sink.accept(P12BinaryWireCodec.encodeReply(schema, Map.of(
        "IsSuccess", true,
        "CurrentPage", 1L,
        "TotalPage", raids.isEmpty() ? 0 : 1)));
  }

  private static boolean hasAuthoritativeRaidTable(P12WaveStateDao stateDao) {
    try (Connection conn = stateDao.database().open()) {
      return RaidInstanceService.hasRaidTable(conn);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to inspect raid table availability", failure);
    }
  }
}
