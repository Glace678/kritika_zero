/* 【模块职责】验证每日 PVP 真实发奖、4 条频道路由切换、试炼房单人启动与 2v2 团队全员结算回归闭环。
 * 【上游入口与下游输出】通过 P12WaveRouter、PvpMatchService 与 P12BinaryWireCodec 驱动隔离 SQLite 库校验协议与持久化状态。
 * 【线程模型与不变量】单线程临时库执行；每日领奖事务幂等且余额与返回一致，频道与团队战全员状态无遗漏、观战者不计分。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更每日发奖、频道路由、试炼房或团队战结算逻辑后必须运行本回归套件。
 */
package org.jfzr.pvp;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;

public final class PvpRewardChannelTrialTeamRegression {
  private PvpRewardChannelTrialTeamRegression() {}

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("pvp-reward-ch-trial-team-");
    try {
      verifyDailyRewardWalletCreditAndMinimalDb(dir);
      verifyChannelRoutesAndListSync(dir);
      verifyTrialRoomHashAndSoloStart(dir);
      verifyTeam2v2FullMemberSettlementAndOnlineHooks(dir);
      verifyTeam2v2ForfeitSurvivalGuardAndFullSettlement(dir);
      verifyForfeit1v1RankedTournamentAndTrialIsolation(dir);
      System.out.println("PASS: PvpRewardChannelTrialTeamRegression (daily-reward, channels, trial-solo, 2v2-team, forfeit-team)");
    } finally {
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyDailyRewardWalletCreditAndMinimalDb(Path dir) throws Exception {
    Path dbFile = dir.resolve("daily_wallet.sqlite");
    long now = Instant.parse("2026-12-30T10:00:00Z").toEpochMilli();
    long expectedWinTotal = PvpMatchService.DAILY_PARTICIPATION_GOLD + PvpMatchService.DAILY_FIRST_WIN_GOLD;
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES(9101, 91, 100, 0), (9102, 92, 200, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      var q1 = PvpMatchService.enqueue(dao, 9101, "DailyWin", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 9102, "DailyLose", "RANKED_1V1");
      check(!q1.matched() && q2.matched(), "排位匹配成功");
      PvpMatchService.settleMatch(dao, q2.roomSerial(), 9101, 9102, false, now);

      var before = PvpMatchService.dailyPvpProgress(dao, 9101, now);
      check(before.matchesPlayed() == 1 && before.wins() == 1
          && !before.participationClaimed() && !before.firstWinClaimed()
          && before.totalRewardGold() == 0L,
          "结算后未领奖前标志必须为 0: " + before);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=9101") == 100L,
          "未领奖前钱包余额不应变化");

      var first = PvpMatchService.claimDailyPvpReward(dao, 9101, now);
      check(first.claimed() && first.participationClaimed() && first.firstWinClaimed()
          && first.grantedGold() == expectedWinTotal,
          "首次领奖应返回 claimed=true 且金额完整: " + first);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=9101") == 100L + expectedWinTotal,
          "game_character.gold 必须真实增加与返回金额一致");

      var second = PvpMatchService.claimDailyPvpReward(dao, 9101, now);
      check(!second.claimed() && second.grantedGold() == 0L,
          "重复领奖必须幂等返回 claimed=false 且金币为 0: " + second);
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=9101") == 100L + expectedWinTotal,
          "重复领奖不得改变钱包余额");
    } finally {
      Files.deleteIfExists(dbFile);
    }

    // 极简库（无 game_character 表）安全跳过钱包入账且正常幂等
    Path minDbFile = dir.resolve("daily_minimal.sqlite");
    try (Database minDb = new Database(minDbFile.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(minDb);
      var q1 = PvpMatchService.enqueue(dao, 9111, "MinA", "RANKED_1V1");
      var q2 = PvpMatchService.enqueue(dao, 9112, "MinB", "RANKED_1V1");
      PvpMatchService.settleMatch(dao, q2.roomSerial(), 9111, 9112, false, now);
      var c1 = PvpMatchService.claimDailyPvpReward(dao, 9111, now);
      var c2 = PvpMatchService.claimDailyPvpReward(dao, 9111, now);
      check(c1.claimed() && c1.grantedGold() == expectedWinTotal && !c2.claimed(),
          "无 game_character 表时安全领奖且幂等: " + c1 + " / " + c2);
    } finally {
      Files.deleteIfExists(minDbFile);
    }
  }

  private static void verifyChannelRoutesAndListSync(Path dir) throws Exception {
    Path dbFile = dir.resolve("channels.sqlite");
    Database db = new Database(dbFile.toString());
    try {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session s = makeSession(9201, "ChHero");

      // 0x4040 JoinChannel -> 切换至 PVP_CH_2
      byte[] joinCh2Body = new PacketWriter().bytes(RoleListBuilder.wstr("PVP_CH_2")).toByteArray();
      Map<String, Object> joinCh2 = sendRouted(db, s, PvpMatchService.OP_JOIN_CHANNEL, joinCh2Body);
      check(((Number) joinCh2.get("Result")).intValue() == 0, "0x4040 Result=0: " + joinCh2);
      check("PVP_CH_2".equals(joinCh2.get("ChannelId")), "0x4040 ChannelId=PVP_CH_2: " + joinCh2);
      check(((Number) joinCh2.get("ChannelNumber")).longValue() == 2L, "0x4040 ChannelNumber=2: " + joinCh2);
      check("PVP Channel 2".equals(joinCh2.get("ChannelTitle")), "0x4040 ChannelTitle 填齐: " + joinCh2);
      check(Boolean.FALSE.equals(joinCh2.get("IsPcCafe")), "0x4040 IsPcCafe 填齐");
      check("ChHero".equals(joinCh2.get("SelectedPlayerId")), "0x4040 SelectedPlayerId 填齐");
      check("PVP_CH_2".equals(PvpMatchService.playerChannel(dao, 9201)), "角色当前频道持久化为 PVP_CH_2");

      // 0x8796 RequestJoinChannel -> 切换至 PVP_CH_3（支持 u32 编号），校验 wire 解码与 overrides 扩展字段
      byte[] reqJoinCh3Body = new PacketWriter().u32(3).toByteArray();
      Map<String, Object> reqJoinCh3 = sendRouted(db, s, PvpMatchService.OP_REQ_JOIN_CHANNEL, reqJoinCh3Body);
      check(((Number) reqJoinCh3.get("Result")).intValue() == 0
          && "PVP_CH_3".equals(reqJoinCh3.get("ChannelId"))
          && ((Number) reqJoinCh3.get("ChannelNumber")).longValue() == 3L
          && "PVP Channel 3".equals(reqJoinCh3.get("ChannelTitle")),
          "0x8796 切换至 PVP_CH_3 成功且字段完整: " + reqJoinCh3);
      Map<String, Object> reqJoinDirect = new LinkedHashMap<>();
      PvpMatchService.handlePacket(dao, 9201, s,
          new Packet(PvpMatchService.OP_REQ_JOIN_CHANNEL,
              new PacketWriter().bytes(RoleListBuilder.wstr("PVP_CH_4")).toByteArray()),
          reqJoinDirect);
      check("PVP_CH_3".equals(reqJoinDirect.get("PrevChannelId"))
          && "PVP_CH_4".equals(reqJoinDirect.get("ChannelId"))
          && "ChHero".equals(reqJoinDirect.get("AccountId"))
          && s.id().equals(reqJoinDirect.get("SessionKey"))
          && reqJoinDirect.containsKey("StageServerAddresses")
          && Long.valueOf(0L).equals(reqJoinDirect.get("BlockExpiration")),
          "0x8796 overrides 填齐前序频道与会话字段: " + reqJoinDirect);

      // 频道列表同步反映 PVP_CH_4 在线人数，且该玩家创建房间继承 PVP_CH_4
      List<PvpMatchViews.ChannelView> channels = PvpMatchViews.listChannels(dao);
      PvpMatchViews.ChannelView ch4 = channels.stream()
          .filter(c -> "PVP_CH_4".equals(c.channelId())).findFirst().orElse(null);
      check(ch4 != null && ch4.channelNumber() == 4 && ch4.activePlayers() == 1,
          "频道列表同步反映 PVP_CH_4 在线人数: " + channels);

      byte[] createBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr("Ch4Arena"))
          .bytes(RoleListBuilder.wstr(""))
          .u8(0)
          .bytes(RoleListBuilder.wstr("1V1"))
          .bytes(RoleListBuilder.wstr("Arena01"))
          .u32(3).u32(2).toByteArray();
      Map<String, Object> created = sendRouted(db, s, PvpMatchService.OP_CREATE_ROOM, createBody);
      int roomSerial = ((Number) created.get("RoomSerial")).intValue();
      check("PVP_CH_4".equals(queryStr(db, "SELECT channel_id FROM pvp_room WHERE room_serial=?", roomSerial)),
          "创建房间继承房主当前频道 PVP_CH_4");

      // 0xB539 RequestReturnChannel -> 返回默认大厅频道 PVP_CH_1，校验全部 p12_wire_schemas.tsv 字段
      Map<String, Object> reqReturn = sendRouted(db, s, PvpMatchService.OP_REQ_RETURN_CHANNEL, new byte[0]);
      check(((Number) reqReturn.get("Result")).intValue() == 0, "0xB539 Result=0: " + reqReturn);
      check("PVP_CH_4".equals(reqReturn.get("PrevChannelId")), "0xB539 PrevChannelId=PVP_CH_4: " + reqReturn);
      check("PVP_CH_1".equals(reqReturn.get("ChannelId")), "0xB539 ChannelId=PVP_CH_1: " + reqReturn);
      check("ChHero".equals(reqReturn.get("AccountId")), "0xB539 AccountId 填齐: " + reqReturn);
      check(s.id().equals(reqReturn.get("SessionKey")), "0xB539 SessionKey 填齐: " + reqReturn);
      check(((Number) reqReturn.get("StageServerAddresses")).longValue() == 0L,
          "0xB539 StageServerAddresses 编码正确: " + reqReturn);

      // 0x9616 ReturnChannel -> 确认返回大厅频道
      Map<String, Object> ret = sendRouted(db, s, PvpMatchService.OP_RETURN_CHANNEL, new byte[0]);
      check(((Number) ret.get("Result")).intValue() == 0
          && "PVP_CH_1".equals(ret.get("ChannelId"))
          && ((Number) ret.get("ChannelNumber")).longValue() == 1L
          && "PVP Channel 1".equals(ret.get("ChannelTitle")),
          "0x9616 返回大厅频道字段完整: " + ret);
      check("PVP_CH_1".equals(PvpMatchService.playerChannel(dao, 9201)), "返回大厅后持久化频道恢复为 PVP_CH_1");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void verifyTrialRoomHashAndSoloStart(Path dir) throws Exception {
    Path dbFile = dir.resolve("trial_solo.sqlite");
    Database db = new Database(dbFile.toString());
    try {
      Session trialUser = makeSession(9301, "SoloTrial");
      String mapName = "DojoPracticeMap";
      int expectedHash = ItemHash.of(mapName);
      check(expectedHash != mapName.hashCode(), "测试地图哈希与 String.hashCode 区分");

      byte[] trialBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr("SoloDojo"))
          .bytes(RoleListBuilder.wstr(""))
          .u8(0)
          .bytes(RoleListBuilder.wstr("TRIAL"))
          .bytes(RoleListBuilder.wstr(mapName))
          .u32(1)
          .u32(1)
          .toByteArray();
      Map<String, Object> trialRes = sendRouted(db, trialUser, PvpMatchService.OP_TRIAL, trialBody);
      check(((Number) trialRes.get("Result")).intValue() == 0, "OP_TRIAL 创建成功: " + trialRes);
      check(((Number) trialRes.get("StageHash")).intValue() == expectedHash,
          "OP_TRIAL StageHash 必须等于 ItemHash.of(finalMap): " + trialRes);

      Map<String, Object> startRes = sendRouted(db, trialUser, PvpMatchService.OP_START_PVP, new byte[0]);
      check(((Number) startRes.get("Result")).intValue() == 0, "试炼房必须允许单人启动: " + startRes);
      check(((Number) startRes.get("StageHash")).intValue() == expectedHash,
          "试炼房启动 StageHash 一致: " + startRes);

      // 对照：普通 1V1 房仍拒绝单人启动
      Session normalUser = makeSession(9302, "NormalSolo");
      byte[] normalBody = new PacketWriter()
          .bytes(RoleListBuilder.wstr("Normal1v1"))
          .bytes(RoleListBuilder.wstr(""))
          .u8(0)
          .bytes(RoleListBuilder.wstr("1V1"))
          .bytes(RoleListBuilder.wstr("Arena01"))
          .u32(3).u32(2).toByteArray();
      sendRouted(db, normalUser, PvpMatchService.OP_CREATE_ROOM, normalBody);
      Map<String, Object> normalStart = sendRouted(db, normalUser, PvpMatchService.OP_START_PVP, new byte[0]);
      check(((Number) normalStart.get("Result")).intValue() == 1,
          "普通 1V1 房单人启动必须保持拒绝: " + normalStart);
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void verifyTeam2v2FullMemberSettlementAndOnlineHooks(Path dir) throws Exception {
    Path dbFile = dir.resolve("team_2v2.sqlite");
    Database db = new Database(dbFile.toString());
    List<Packet> pushedPackets = new ArrayList<>();
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
            + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
        st.execute("INSERT INTO game_character VALUES"
            + "(9401, 401, 0, 0), (9402, 402, 0, 0), (9403, 403, 0, 0), "
            + "(9404, 404, 0, 0), (9405, 405, 0, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session r1 = makeSession(9401, "RedLead");
      Session r2 = makeSession(9402, "RedMate");
      Session b1 = makeSession(9403, "BlueA");
      Session b2 = makeSession(9404, "BlueB");
      PvpMatchService.setOnlineSessionSupplier(() -> List.of(r1, r2, b1, b2));
      PvpMatchService.setPushListenerForTest((sess, pkt) -> pushedPackets.add(pkt));

      int room = PvpMatchService.createRoom(dao, 9401, "RedLead", "Ranked2v2", "TEAM", "Arena02", 4, 2, true);
      check(room > 0, "2v2 排位房创建成功");
      check(PvpMatchService.joinRoom(dao, room, 9402, "RedMate", 1), "红队队友入房");
      check(PvpMatchService.joinRoom(dao, room, 9403, "BlueA", 2), "蓝队 A 入房");
      check(PvpMatchService.joinRoom(dao, room, 9404, "BlueB", 2), "蓝队 B 入房");
      // 加入 1 名观战者（list_type=1），结算时必须被排除
      check(PvpMatchService.joinWatchRoom(dao, room, 9405, "Spec"), "观战者加入");
      try (Connection conn = db.open()) {
        PvpMatchStore.upsertRoomMember(conn, room, 9405, "Spec", 0, -1, false, 1, System.currentTimeMillis());
      }
      sendDirect(dao, r2, PvpMatchService.OP_READY);
      sendDirect(dao, b1, PvpMatchService.OP_READY);
      sendDirect(dao, b2, PvpMatchService.OP_READY);
      check(PvpMatchService.startRoom(dao, 9401).started(), "2v2 房间开战成功");

      long now = Instant.parse("2026-12-30T12:00:00Z").toEpochMilli();
      var dmg = PvpMatchService.onOnlineCombatDamage(dao, 9402, 9403, 30000L, now - 2000L);
      check(dmg.accepted() && !dmg.settled(), "在线伤害入口生效");
      var kill = PvpMatchService.onOnlineCombatKill(dao, 9402, 9403, List.of(9401), now - 1000L);
      check(kill.accepted() && !kill.settled() && kill.redScore() == 1, "在线击杀入口生效");
      check(pushedPackets.size() >= 4, "在线击杀应向 4 名队员推送比分包: " + pushedPackets.size());

      var roundEnd = PvpMatchService.onOnlineRoundEnd(dao, 9401, now);
      check(roundEnd.accepted() && roundEnd.settled() && roundEnd.redScore() == 2,
          "在线回合结束入口触发 2v2 达标结算: " + roundEnd);

      // 校验红队 2 人全部加分加胜场、蓝队 2 人全部扣分加败场
      int season = PvpMatchService.activeSeasonId(dao);
      for (int winnerId : List.of(9401, 9402)) {
        var snap = PvpMatchService.playerSeasonRating(dao, winnerId, season);
        check(snap != null && snap.wins() == 1 && snap.losses() == 0 && snap.rating() > 1500,
            "胜方队员 " + winnerId + " 必须同步结算胜场与升分: " + snap);
        check(!PvpMatchService.history(dao, winnerId, 5).isEmpty(),
            "胜方队员 " + winnerId + " 必须写入对局历史");
        var daily = PvpMatchService.dailyPvpProgress(dao, winnerId, now);
        check(daily.matchesPlayed() == 1 && daily.wins() == 1
            && !daily.participationClaimed() && !daily.firstWinClaimed(),
            "胜方队员 " + winnerId + " 必须累计每日进度且未提前置已领: " + daily);
      }
      for (int loserId : List.of(9403, 9404)) {
        var snap = PvpMatchService.playerSeasonRating(dao, loserId, season);
        check(snap != null && snap.wins() == 0 && snap.losses() == 1 && snap.rating() < 1500,
            "败方队员 " + loserId + " 必须同步结算败场与降分: " + snap);
        check(!PvpMatchService.history(dao, loserId, 5).isEmpty(),
            "败方队员 " + loserId + " 必须写入对局历史");
        var daily = PvpMatchService.dailyPvpProgress(dao, loserId, now);
        check(daily.matchesPlayed() == 1 && daily.wins() == 0 && !daily.participationClaimed(),
            "败方队员 " + loserId + " 必须累计每日参战进度: " + daily);
      }
      // 观战者不得被结算
      check(PvpMatchService.playerSeasonRating(dao, 9405, season) == null,
          "观战者 9405 不得计入段位结算");
      check(PvpMatchService.history(dao, 9405, 5).isEmpty(),
          "观战者 9405 不得计入对局历史");
      check(PvpMatchService.dailyPvpProgress(dao, 9405, now).matchesPlayed() == 0,
          "观战者 9405 不得累计每日进度");
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(null);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void verifyTeam2v2ForfeitSurvivalGuardAndFullSettlement(Path dir) throws Exception {
    Path dbFile = dir.resolve("team_2v2_forfeit.sqlite");
    Database db = new Database(dbFile.toString());
    List<Packet> pushed = new ArrayList<>();
    try {
      seedAccounts(db, 5001, 5002, 5003, 5004, 5005);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session r1 = makeSession(5001, "Red5001");
      Session r2 = makeSession(5002, "Red5002");
      Session b1 = makeSession(5003, "Blue5003");
      Session b2 = makeSession(5004, "Blue5004");
      Session spec = makeSession(5005, "Spec5005");
      PvpMatchService.setOnlineSessionSupplier(() -> List.of(r1, r2, b1, b2, spec));
      PvpMatchService.setPushListenerForTest((sess, pkt) -> pushed.add(pkt));

      int room = PvpMatchService.createRoom(dao, 5001, "Red5001", "Team2v2Forfeit", "TEAM", "Arena02", 4, 2, false);
      check(PvpMatchService.joinRoom(dao, room, 5002, "Red5002", 1), "5002 加入红队");
      check(PvpMatchService.joinRoom(dao, room, 5003, "Blue5003", 2), "5003 加入蓝队");
      check(PvpMatchService.joinRoom(dao, room, 5004, "Blue5004", 2), "5004 加入蓝队");
      try (Connection conn = db.open()) {
        PvpMatchStore.upsertRoomMember(conn, room, 5005, "Spec5005", 0, -1, false, 1, System.currentTimeMillis());
      }
      sendDirect(dao, r2, PvpMatchService.OP_READY);
      sendDirect(dao, b1, PvpMatchService.OP_READY);
      sendDirect(dao, b2, PvpMatchService.OP_READY);
      check(PvpMatchService.startRoom(dao, 5001).started(), "2v2 房间开战");

      // 观战者发送 OP_GIVE_UP 必须被拒绝
      check(sendDirectResult(dao, spec, PvpMatchService.OP_GIVE_UP) == 1, "观战者 OP_GIVE_UP 返回 Result=1");
      check("PLAYING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
          "观战者拒投后房间保持 PLAYING");

      // 其余 3 人先完成倒计时，5001（房主）个人投降应移交房主、触发倒计时完成广播且不结算
      sendDirect(dao, r2, PvpMatchService.OP_COUNTDOWN_END);
      sendDirect(dao, b1, PvpMatchService.OP_COUNTDOWN_END);
      sendDirect(dao, b2, PvpMatchService.OP_COUNTDOWN_END);
      pushed.clear();
      check(sendDirectResult(dao, r1, PvpMatchService.OP_GIVE_UP) == 0, "5001 单人投降返回 Result=0");
      check("PLAYING".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
          "2v2 单人投降后房间保持 PLAYING");
      check(queryLong(db, "SELECT COUNT(*) FROM pvp_room_member WHERE room_serial=? AND character_id=5001", room) == 0L,
          "5001 已被移出房间");
      check(queryLong(db, "SELECT host_id FROM pvp_room WHERE room_serial=?", room) == 5002L,
          "房主已移交至存活参战者 5002");
      check(queryLong(db, "SELECT COUNT(*) FROM pvp_match_history WHERE room_serial=?", room) == 0L,
          "单人投降未终局时不写入 pvp_match_history");
      check(pushed.stream().anyMatch(p -> p.opcode() == PvpMatchService.OP_S2C_ALL_COUNTDOWN_END),
          "单人投降后剩余成员倒计时齐全应广播 AllCountdownEnd");

      // 红队最后一人 5002 投降 -> 触发团队全员结算
      long now = System.currentTimeMillis();
      check(sendDirectResult(dao, r2, PvpMatchService.OP_GIVE_UP) == 0, "5002 最后一人投降返回 Result=0");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", room)),
          "最后一人投降后房间变为 SETTLED");
      for (int winnerId : List.of(5003, 5004)) {
        check(!PvpMatchService.history(dao, winnerId, 5).isEmpty(), "胜方 " + winnerId + " 写入历史");
        var daily = PvpMatchService.dailyPvpProgress(dao, winnerId, now);
        check(daily.matchesPlayed() == 1 && daily.wins() == 1,
            "胜方 " + winnerId + " 每日进度 matches=1, wins=1: " + daily);
      }
      check(!PvpMatchService.history(dao, 5002, 5).isEmpty(), "败方 5002 写入历史");
      var loserDaily = PvpMatchService.dailyPvpProgress(dao, 5002, now);
      check(loserDaily.matchesPlayed() == 1 && loserDaily.wins() == 0,
          "败方 5002 每日进度 matches=1, wins=0: " + loserDaily);
      check(PvpMatchService.dailyPvpProgress(dao, 5001, now).matchesPlayed() == 0,
          "先行离场的 5001 不计入终局每日进度");
      check(PvpMatchService.dailyPvpProgress(dao, 5005, now).matchesPlayed() == 0,
          "观战者 5005 不计入每日进度");
      check(sendDirectResult(dao, b1, PvpMatchService.OP_GIVE_UP) == 1, "已 SETTLED 房间拒投");
    } finally {
      PvpMatchService.setPushListenerForTest(null);
      PvpMatchService.setOnlineSessionSupplier(null);
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void verifyForfeit1v1RankedTournamentAndTrialIsolation(Path dir) throws Exception {
    Path dbFile = dir.resolve("forfeit_1v1_tourn_trial.sqlite");
    Database db = new Database(dbFile.toString());
    try {
      seedAccounts(db, 6001, 6002, 6003, 6004, 6005, 6006, 6007, 6008, 6009, 6010);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      int season = PvpMatchService.activeSeasonId(dao);

      // 1v1 排位房单人投降立即结算并更新段位
      var rq1 = PvpMatchService.enqueue(dao, 6001, "R6001", "RANKED_1V1");
      var rq2 = PvpMatchService.enqueue(dao, 6002, "R6002", "RANKED_1V1");
      check(!rq1.matched() && rq2.matched(), "排位 1v1 匹配成功");
      check(sendDirectResult(dao, makeSession(6002, "R6002"), PvpMatchService.OP_GIVE_UP) == 0,
          "排位 1v1 投降成功");
      check("SETTLED".equals(queryStr(db, "SELECT state FROM pvp_room WHERE room_serial=?", rq2.roomSerial())),
          "排位 1v1 房间立即 SETTLED");
      var winSnap = PvpMatchService.playerSeasonRating(dao, 6001, season);
      check(winSnap != null && winSnap.wins() == 1 && winSnap.rating() > 1500, "排位 1v1 胜方升分");

      // 锦标赛预选房单人投降触发晋级记账
      check(PvpMatchService.applyTournament(dao, season, 6003, "T6003").resultCode() == 0, "6003 报名锦标赛");
      check(PvpMatchService.applyTournament(dao, season, 6004, "T6004").resultCode() == 0, "6004 报名锦标赛");
      var tm1 = PvpMatchService.joinTournamentPrelim(dao, season, 6003, "T6003");
      var tm2 = PvpMatchService.joinTournamentPrelim(dao, season, 6004, "T6004");
      check(tm1.success() && tm2.success() && tm2.roomSerial() > 0, "锦标赛预选匹配成功");
      check(sendDirectResult(dao, makeSession(6004, "T6004"), PvpMatchService.OP_GIVE_UP) == 0,
          "锦标赛预选投降成功");
      check(queryLong(db, "SELECT prelim_wins FROM pvp_tournament_entry WHERE character_id=6003") == 1L,
          "锦标赛预选投降必须触发胜方 prelim_wins 递增");

      // 2v2 排位房最后一人投降触发团队均分结算
      int rRoom = PvpMatchService.createRoom(dao, 6005, "TR1", "Ranked2v2F", "TEAM", "Arena02", 4, 2, true);
      PvpMatchService.joinRoom(dao, rRoom, 6006, "TR2", 1);
      PvpMatchService.joinRoom(dao, rRoom, 6007, "TB1", 2);
      PvpMatchService.joinRoom(dao, rRoom, 6008, "TB2", 2);
      sendDirect(dao, makeSession(6006, "TR2"), PvpMatchService.OP_READY);
      sendDirect(dao, makeSession(6007, "TB1"), PvpMatchService.OP_READY);
      sendDirect(dao, makeSession(6008, "TB2"), PvpMatchService.OP_READY);
      check(PvpMatchService.startRoom(dao, 6005).started(), "2v2 排位房开战");
      check(sendDirectResult(dao, makeSession(6005, "TR1"), PvpMatchService.OP_GIVE_UP) == 0, "6005 退场");
      check(sendDirectResult(dao, makeSession(6006, "TR2"), PvpMatchService.OP_GIVE_UP) == 0, "6006 投降终局");
      check(PvpMatchService.playerSeasonRating(dao, 6007, season).rating() > 1500
          && PvpMatchService.playerSeasonRating(dao, 6008, season).rating() > 1500
          && PvpMatchService.playerSeasonRating(dao, 6006, season).rating() < 1500,
          "2v2 排位团战投降同步按团队均分结算评分");

      // 2v2 试炼房团战投降遵守 trial 隔离（不写每日进度）
      int trialRoom = PvpMatchService.createRoom(dao, 6009, "TrialR1", "Trial2v2", "TEAM", "Arena01", 4, 2, false);
      PvpMatchService.joinRoom(dao, trialRoom, 6010, "TrialB1", 2);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.executeUpdate("UPDATE pvp_room SET is_trial=1, mode='TRIAL' WHERE room_serial=" + trialRoom);
        PvpMatchStore.upsertRoomMember(conn, trialRoom, 6011, "TrialB2", 2, 2, true, 0, System.currentTimeMillis());
      }
      sendDirect(dao, makeSession(6010, "TrialB1"), PvpMatchService.OP_READY);
      check(PvpMatchService.startRoom(dao, 6009).started(), "2v2 试炼房开战");
      long now = System.currentTimeMillis();
      check(sendDirectResult(dao, makeSession(6009, "TrialR1"), PvpMatchService.OP_GIVE_UP) == 0,
          "试炼房投降结算成功");
      check(PvpMatchService.dailyPvpProgress(dao, 6010, now).matchesPlayed() == 0
          && PvpMatchService.dailyPvpProgress(dao, 6011, now).matchesPlayed() == 0,
          "2v2 试炼房团队结算不得写入每日进度");
    } finally {
      P12WaveRouter.shutdownBatchEngine(db);
      db.close();
      Files.deleteIfExists(dbFile);
    }
  }

  private static void seedAccounts(Database db, int... charIds) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, "
          + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0)");
      for (int id : charIds) {
        st.execute("INSERT OR IGNORE INTO game_character VALUES(" + id + ", " + (id + 10000) + ", 0, 0)");
      }
    }
  }

  private static int sendDirectResult(P12WaveStateDao dao, Session session, int opcode) {
    Map<String, Object> overrides = new LinkedHashMap<>();
    PvpMatchService.handlePacket(
        dao, session.characterId(), session, new Packet(opcode, new byte[0]), overrides);
    Object res = overrides.get("Result");
    return res instanceof Number n ? n.intValue() : -1;
  }

  private static Session makeSession(int charId, String account) {
    Session s = new Session("pvp-fix-" + charId, null, null);
    s.characterId(charId);
    s.account(account);
    return s;
  }

  private static void sendDirect(P12WaveStateDao dao, Session session, int opcode) {
    PvpMatchService.handlePacket(
        dao, session.characterId(), session, new Packet(opcode, new byte[0]), new LinkedHashMap<>());
  }

  private static Map<String, Object> sendRouted(
      Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "路由未命中 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    check(route != null && replies.size() == 1, "应返回单条回包: 0x" + Integer.toHexString(opcode));
    if (opcode == PvpMatchService.OP_TRIAL || opcode == PvpMatchService.OP_CREATE_ROOM) {
      return PvpMatchService.decodeRoomReply(route, replies.getFirst().body());
    }
    return P12BinaryWireCodec.decodeReply(route, replies.getFirst().body());
  }

  private static long queryLong(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static String queryStr(Database db, String sql, Object... args) throws Exception {
    try (Connection conn = db.open(); PreparedStatement ps = conn.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
