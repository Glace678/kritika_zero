// 【模块职责】发送本次入场完成、时钟及任务的既有业务字段。
// 【上游入口与下游输出】StageBusinessFrames 交入本房间的会话与业务输入，沿用原有返回顺序。
// 【线程模型与不变量】不跨房间取状态，不向其他会话发布未提交的数据。
// 【安全修改指南】调整字段后复跑原有普通地图、固定角色与目录回归。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.protocol.NativeScalarCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.QuestStateNativeCodec;
import org.jfzr.protocol.StageLifecycleNativeCodec;
import org.jfzr.session.Session;

final class StageArrivalNotices {
  private final GameContext context;

  StageArrivalNotices(GameContext context) { this.context = context; }

  private static final LocalDateTime EPOCH = LocalDateTime.of(1400, 1, 1, 0, 0);

  Packet clock() {
    long between = ChronoUnit.MICROS.between(EPOCH, LocalDateTime.now(ZoneOffset.UTC));
    return NativeScalarCodec.encode(60229, Map.of("ServerTime", between));
  }

  Packet miscs(Session clientSession) {
    return new Packet(7263, QuestStateNativeCodec.encode(7263, Map.of("Miscs", List.of())));
  }

  private String dailyLimit(String stage) {
    StageEntryIndex index = context.stageEntryIndex();
    if (index != null) {
      return index.lookup(stage).dailyLimit();
    }
    String sql = "SELECT MaxDailyPlayCount FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = context.database().open(); var select = connection.prepareStatement(sql)) {
      select.setString(1, stage);
      try (var rows = select.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown load-end stage");
        }
        return rows.getString(1);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read load-end counters failed", failure);
    }
  }

  Packet loadEnd(Session clientSession) {
    return loadEnd(clientSession, null);
  }

  Packet loadEnd(Session clientSession, DungeonEntry.FrameInput accepted) {
    String stage = StageBusinessFrames.stage(clientSession);
    int configuredLimit = parseDailyLimit(dailyLimit(stage));
    long usedFatigueTicket = 0L;
    long usedPlayCountTicket = 0L;
    int stagePlayCount = configuredLimit;
    String ticketId = "";

    DungeonEntry.Consumption consumption = accepted != null
        ? accepted.consumption()
        : DungeonEntry.latestConsumption(clientSession, stage);
    if (consumption != null) {
      usedFatigueTicket = consumption.usedFatigueTicket() ? 1L : 0L;
      usedPlayCountTicket = consumption.usedPlayCountTicket() ? 1L : 0L;
      stagePlayCount = consumption.dailyLimited() ? consumption.remainingDailyCount() : configuredLimit;
      ticketId = consumption.ticketId();
    } else if (clientSession != null && clientSession.characterId() > 0 && configuredLimit > 0) {
      int usedToday = todayPlayCount(clientSession.characterId(), stage);
      stagePlayCount = Math.max(0, configuredLimit - usedToday);
    }

    var packet = new Packet(
        40805,
        StageLifecycleNativeCodec.encode(
            40805,
            Map.of(
                "LoadEndInfos",
                GameFields.ordered(
                    "UsedFatigutTicket",
                    usedFatigueTicket,
                    "UsedStagePlayCountTicket",
                    usedPlayCountTicket,
                    "StagePlayCount",
                    (long) stagePlayCount,
                    "UsedStagePlayCountTicketId",
                    ticketId))));
    if (clientSession != null) {
      clientSession.stageRoom().prepareInitialRoster(packet.body());
    }
    return packet;
  }

  private static int parseDailyLimit(String text) {
    if (text == null || text.isBlank()) {
      return 0;
    }
    try {
      return Integer.parseInt(text.trim());
    } catch (NumberFormatException invalid) {
      return 0;
    }
  }

  private int todayPlayCount(long characterId, String stage) {
    String sql =
        "SELECT COUNT(*) FROM character_dungeon_entry "
            + "WHERE character_id=? AND stage_id=? AND substr(entered_at,1,10)=?";
    try (Connection connection = this.context.database().open();
        PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setString(2, stage);
      ps.setString(3, org.jfzr.feature.DailyGrants.businessDay().toString());
      try (ResultSet rows = ps.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read daily dungeon play count failed", failure);
    }
  }

  List<Packet> questTail(Session clientSession) {
    if (clientSession.characterId() <= 0) {
      return List.of();
    } else {
      QuestDao.Snapshot snapshot =
          this.context.quests().snapshot((long) clientSession.characterId());
      String text =
          snapshot.completed().stream()
                  .anyMatch(completed -> completed.questId().equals(snapshot.mainQuestId()))
              ? snapshot.mainQuestId()
              : "";
      return List.of(
          NativeScalarCodec.encode(38903, Map.of("LastMainQuestId", text)),
          NativeScalarCodec.encode(
              56143, Map.of("IsAcceptable", this.suddenAvailable(clientSession))),
          org.jfzr.protocol.CompletedQuestFrames.packet(5389, snapshot.completed()));
    }
  }

  private boolean suddenAvailable(Session clientSession) {
    try {
      boolean enabled;
      try (Connection connection = this.context.database().open();
          PreparedStatement findCharacterQuest =
              connection.prepareStatement(
                  "SELECT 1 FROM character_quest q JOIN Quest d ON d.Id=q.quest_id WHERE"
                      + " q.character_id=? AND q.state='AVAILABLE' AND d.Category='SUDDEN' AND"
                      + " (COALESCE(d.StageIds,'')='' OR instr('|'||d.StageIds||'|','|'||?||'|')>0)"
                      + " LIMIT 1"); ) {
        findCharacterQuest.setInt(1, clientSession.characterId());
        findCharacterQuest.setString(2, StageBusinessFrames.stage(clientSession));

        try (ResultSet rows = findCharacterQuest.executeQuery()) {
          enabled = rows.next();
        }
      }

      return enabled;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read persisted sudden-quest offers failed", sqlFailure);
    }
  }

}
