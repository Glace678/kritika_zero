// 【模块职责】声明式维护角色改名跨业务表冗余名同步与挚友/举报唯一约束安全过滤。
// 【上游入口与下游输出】由 P12TownRenameGivenNameService.executeRenameTx 在单写事务内调用，同步社交、榜单、PVP、世界Boss、团本、小游戏与公会公告表。
// 【线程模型与不变量】所有表列均经 TradeModels.tableExists/columnExists 守卫；严禁修改 BEST_FRIEND 账号登录名、track2_mail 与审计日志表。
// 【安全修改指南（供人类与轻量 AI 阅读）】增删冗余名表项后必须运行 TownRenameAndEquipGivenNameRegression 与 P12AllWavesRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.economy.TradeModels;

/**
 * Declarative cross-table redundant character-name synchronization executed inside the atomic
 * character rename transaction.
 */
final class P12CharacterRenameTableSync {
  private record IdBoundNameSync(String table, String nameColumn, String idColumn) {}

  private record NameBoundSync(String table, String nameColumn) {}

  private static final List<IdBoundNameSync> ID_BOUND_SYNCS =
      List.of(
          new IdBoundNameSync("guild_expedition_contrib", "player_name", "character_id"),
          new IdBoundNameSync("rank_dps_record", "player_name", "character_id"),
          new IdBoundNameSync("rank_combat_power", "player_name", "character_id"),
          new IdBoundNameSync("g12_stage_wave_rank", "player_name", "character_id"),
          new IdBoundNameSync("p12_activity_rank", "actor_name", "character_id"),
          new IdBoundNameSync("pvp_player_rating", "player_name", "character_id"),
          new IdBoundNameSync("pvp_match_queue", "player_name", "character_id"),
          new IdBoundNameSync("pvp_room_member", "player_name", "character_id"),
          new IdBoundNameSync("pvp_room_invite", "inviter_name", "inviter_id"),
          new IdBoundNameSync("pvp_room_watcher", "player_name", "character_id"),
          new IdBoundNameSync("pvp_tournament_entry", "player_name", "character_id"),
          new IdBoundNameSync("pvp_tournament_schedule", "winner_player_name", "winner_character_id"),
          new IdBoundNameSync("pvp_tournament_match", "red_player_name", "red_character_id"),
          new IdBoundNameSync("pvp_tournament_match", "blue_player_name", "blue_character_id"),
          new IdBoundNameSync("pvp_tournament_match", "winner_player_name", "winner_character_id"),
          new IdBoundNameSync("pvp_guild_siege_entry", "player_name", "character_id"),
          new IdBoundNameSync("wb_instances", "finish_player_name", "finish_character_id"),
          new IdBoundNameSync("wb_damage_log", "player_name", "character_id"),
          new IdBoundNameSync("raid_member", "player_name", "character_id"),
          new IdBoundNameSync("raid_join_requester", "player_name", "character_id"),
          new IdBoundNameSync("raid_join_invite", "inviter_name", "inviter_id"),
          new IdBoundNameSync("rank_vip_cash_record", "player_name", "character_id"),
          new IdBoundNameSync("minigame_player", "player_name", "character_id"),
          new IdBoundNameSync("p12_recommend_friend", "target_name", "target_character_id"),
          new IdBoundNameSync("pvp_player_channel", "player_name", "character_id"),
          new IdBoundNameSync("trade_sessions", "target_name", "partner_id"),
          new IdBoundNameSync("mail_currency_meta", "sender_name", "sender_id"));

  private static final List<NameBoundSync> NAME_BOUND_SYNCS =
      List.of(
          new NameBoundSync("pvp_room_invite", "target_name"),
          new NameBoundSync("game_guild", "notice_writer"),
          new NameBoundSync("p12_betting_round", "win_player_name"));

  private P12CharacterRenameTableSync() {}

  static void syncAll(
      Connection conn, int characterId, String oldName, String newName, long nowMillis)
      throws SQLException {
    syncFriendRelation(conn, oldName, newName, nowMillis);
    syncMentorRegistration(conn, characterId, newName, nowMillis);
    syncIdBoundTables(conn, characterId, newName);
    syncNameBoundTables(conn, oldName, newName);
    syncUserReports(conn, oldName, newName);
  }

  private static void syncFriendRelation(
      Connection conn, String oldName, String newName, long nowMillis) throws SQLException {
    if (oldName == null
        || oldName.isEmpty()
        || !hasTableAndColumns(
            conn, "p12_friend_relation", "character_id", "target_name", "relation_type", "updated_at")) {
      return;
    }
    execUpdate(
        conn,
        "DELETE FROM p12_friend_relation WHERE target_name = ? AND relation_type <> 'BEST_FRIEND' "
            + "AND EXISTS (SELECT 1 FROM p12_friend_relation dup "
            + "WHERE dup.character_id = p12_friend_relation.character_id "
            + "AND dup.target_name = ? "
            + "AND dup.relation_type = p12_friend_relation.relation_type "
            + "AND dup.relation_type <> 'BEST_FRIEND')",
        oldName,
        newName);
    execUpdate(
        conn,
        "UPDATE p12_friend_relation SET target_name = ?, updated_at = ? "
            + "WHERE target_name = ? AND relation_type <> 'BEST_FRIEND'",
        newName,
        nowMillis,
        oldName);
  }

  private static void syncMentorRegistration(
      Connection conn, int characterId, String newName, long nowMillis) throws SQLException {
    if (!hasTableAndColumns(
        conn, "p12_mentor_registration", "character_id", "actor_name", "updated_at")) {
      return;
    }
    execUpdate(
        conn,
        "UPDATE p12_mentor_registration SET actor_name = ?, updated_at = ? WHERE character_id = ?",
        newName,
        nowMillis,
        characterId);
  }

  private static void syncIdBoundTables(Connection conn, int characterId, String newName)
      throws SQLException {
    for (IdBoundNameSync spec : ID_BOUND_SYNCS) {
      if (hasTableAndColumns(conn, spec.table(), spec.nameColumn(), spec.idColumn())) {
        execUpdate(
            conn,
            "UPDATE " + spec.table() + " SET " + spec.nameColumn() + " = ? WHERE " + spec.idColumn() + " = ?",
            newName,
            characterId);
      }
    }
  }

  private static void syncNameBoundTables(Connection conn, String oldName, String newName)
      throws SQLException {
    if (oldName == null || oldName.isEmpty()) {
      return;
    }
    for (NameBoundSync spec : NAME_BOUND_SYNCS) {
      if (hasTableAndColumns(conn, spec.table(), spec.nameColumn())) {
        execUpdate(
            conn,
            "UPDATE " + spec.table() + " SET " + spec.nameColumn() + " = ? WHERE " + spec.nameColumn() + " = ?",
            newName,
            oldName);
      }
    }
  }

  private static void syncUserReports(Connection conn, String oldName, String newName)
      throws SQLException {
    if (oldName == null
        || oldName.isEmpty()
        || !hasTableAndColumns(conn, "e2_user_reports", "reporter_id", "target_name", "category")) {
      return;
    }
    execUpdate(
        conn,
        "DELETE FROM e2_user_reports WHERE target_name = ? AND EXISTS ("
            + "SELECT 1 FROM e2_user_reports dup "
            + "WHERE dup.reporter_id = e2_user_reports.reporter_id "
            + "AND dup.target_name = ? "
            + "AND dup.category = e2_user_reports.category)",
        oldName,
        newName);
    execUpdate(
        conn,
        "UPDATE e2_user_reports SET target_name = ? WHERE target_name = ?",
        newName,
        oldName);
  }

  private static boolean hasTableAndColumns(Connection conn, String table, String... columns)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return false;
    }
    for (String column : columns) {
      if (!TradeModels.columnExists(conn, table, column)) {
        return false;
      }
    }
    return true;
  }

  private static int execUpdate(Connection conn, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }
}
