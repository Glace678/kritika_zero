// 【模块职责】离线回归验证公会攻城 6 条协议的状态机、领奖幂等账本、权限校验、空库只读不变量与快照同步。
// 【上游入口与下游输出】经 P12WaveRouter/P12SocialService 与 GuildSync 驱动隔离 SQLite 验证闭环。
// 【线程模型与不变量】每次运行使用全新临时数据库；断言空库只读不建表、领奖严格幂等、普通成员越权拒绝。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整 GuildExpeditionService 或 GuildSync 攻城逻辑后运行本测试。
package org.jfzr.game;

import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.local.LocalChannel;
import io.netty.channel.local.LocalIoHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class GuildSiegeStateMachineRegression {
  private GuildSiegeStateMachineRegression() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("guild-siege-regression-");
    check(GuildExpeditionService.SUPPORTED_OPCODES.size() == 6,
        "SUPPORTED_OPCODES must remain 6 expedition opcodes");
    var siegeOps = java.util.Set.of(
        GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
        GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE,
        GuildExpeditionService.OP_GUILD_BID_SIEGE,
        GuildExpeditionService.OP_GUILD_GET_SIEGE_ENTRY,
        GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
        GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS);
    check(GuildExpeditionService.ADVANCED_GUILD_OPCODES.containsAll(siegeOps),
        "ADVANCED_GUILD_OPCODES must contain all 6 siege opcodes");
    for (int op : GuildExpeditionService.ADVANCED_GUILD_OPCODES) {
      check(GuildExpeditionService.supports(op), "supports() must accept 0x" + Integer.toHexString(op));
    }

    testReadOnlyEmptyDatabase(tempDir.resolve("empty.db"));
    testFullSiegeLifecycleAndSync(tempDir.resolve("siege.db"));
    testSiegeRewardCycleAndOccupationGuards(tempDir.resolve("siege_guards.db"));
    System.out.println("PASS: GuildSiegeStateMachineRegression");
  }

  private static void testReadOnlyEmptyDatabase(Path dbPath) throws Exception {
    try (Database db = new Database(dbPath.toString())) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Object> ov = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(
          dao, 999, null, new Packet(GuildExpeditionService.OP_GUILD_GET_SIEGE_ENTRY, new byte[0]), ov);
      check(Long.valueOf(0L).equals(ov.get("OidGuild")), "empty DB OidGuild must be 0, not characterId");
      check(ov.get("RedTeamList") instanceof ContainerPayload red && red.mapEntries().isEmpty(),
          "empty DB RedTeamList empty");
      check(ov.get("BlueTeamList") instanceof ContainerPayload blue && blue.mapEntries().isEmpty(),
          "empty DB BlueTeamList empty");
      check(ov.get("History") instanceof ContainerPayload hist && hist.mapEntries().isEmpty(),
          "empty DB History empty");
      check(Float.valueOf(0.0F).equals(ov.get("ElapsedCurrentStepSeconds")),
          "empty DB ElapsedCurrentStepSeconds == 0.0f");
      try (Connection conn = db.open();
          Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(
              "SELECT COUNT(*) FROM sqlite_master WHERE type='table' AND name LIKE 'guild_siege_%'")) {
        check(rs.next() && rs.getInt(1) == 0,
            "GetSiegeEntry on empty DB must not create any guild_siege_* tables");
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void testFullSiegeLifecycleAndSync(Path dbPath) throws Exception {
    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ch = new LocalChannel();
    loop.register(ch).syncUninterruptibly();
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedGuildTables(db);
      AccountDao accounts = new AccountDao(db);
      CharacterDao characters = new CharacterDao(db);
      var acc = accounts.findOrCreate("siege_acc", "");
      var master = characters.create(acc.id(), 0, "SiegeMaster", 11);
      var manager = characters.create(acc.id(), 1, "SiegeManager", 11);
      var member = characters.create(acc.id(), 2, "SiegeMember", 11);
      var lowMaster = characters.create(acc.id(), 3, "LowMaster", 11);
      var noviceMember = characters.create(acc.id(), 4, "NoviceMember", 11);
      var rivalMaster = characters.create(acc.id(), 5, "RivalMaster", 11);

      int masterId = Math.toIntExact(master.id());
      int managerId = Math.toIntExact(manager.id());
      int memberId = Math.toIntExact(member.id());
      int lowMasterId = Math.toIntExact(lowMaster.id());
      int noviceMemberId = Math.toIntExact(noviceMember.id());
      int rivalMasterId = Math.toIntExact(rivalMaster.id());

      int guildId = insertGuild(db, "IronCitadel", masterId, 5, false);
      int lowGuildId = insertGuild(db, "YoungGuild", lowMasterId, 1, false);
      int noviceGuildId = insertGuild(db, "NoviceGuild", 0, 5, true);
      int rivalGuildId = insertGuild(db, "RivalKeep", rivalMasterId, 5, false);
      insertMember(db, masterId, guildId, "MASTER");
      insertMember(db, managerId, guildId, "MANAGER");
      insertMember(db, memberId, guildId, "NORMAL");
      insertMember(db, lowMasterId, lowGuildId, "MASTER");
      insertMember(db, noviceMemberId, noviceGuildId, "MASTER");
      insertMember(db, rivalMasterId, rivalGuildId, "MASTER");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = new Session("siege-test", ch, Stage.GAME);
      session.account("siege_acc");

      // 1. Unauthorized regular member, under-level guild, and novice guild rejected on officer ops
      session.selectCharacter(member);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) != 0, "regular member rejected on BidSiege");
      check(dispatchWstrResult(db, session, GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE,
          encodeU32(101)).equals("UNAUTHORIZED"), "regular member rejected on WithdrawSiegeZone");
      check(countRowsOrZero(db, "guild_siege_bid") == 0L,
          "rejected BidSiege writes 0 rows");

      session.selectCharacter(lowMaster);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) != 0, "under-level guild rejected on BidSiege");
      session.selectCharacter(noviceMember);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) != 0, "novice guild rejected on BidSiege");

      // 2. Zero-balance donation & zero-point bid (including Integer.MAX_VALUE) rejected
      exec(db, "UPDATE game_character SET gold=0 WHERE id IN (" + memberId + "," + masterId + "," + rivalMasterId + ")");
      session.selectCharacter(member);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
          encodeU32(250)) == 3, "zero-gold member rejected on DonateSiegePoint_");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + memberId) == 0L,
          "zero-gold member gold remains 0");
      check(countRowsOrZero(db, "guild_siege_stats") == 0L,
          "failed donate rolls back and writes 0 guild_siege_stats rows");

      session.selectCharacter(master);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) == 4, "zero-point guild rejected on BidSiege");
      check(countRowsOrZero(db, "guild_siege_bid") == 0L,
          "insufficient-point BidSiege writes 0 rows");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, Integer.MAX_VALUE)) == 1, "Integer.MAX_VALUE BidSiege rejected");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(GuildExpeditionService.DEFAULT_MAX_SIEGE_ZONE_ID + 1, 500)) == 1,
          "out-of-range zoneId BidSiege rejected");

      setGuildSiegePoint(db, guildId, 1000L);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) == 0, "MASTER BidSiege succeeds");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 500L,
          "first bid debits 500 point (remaining 500)");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 400)) == 3, "lower re-bid rejected");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 500L,
          "rejected lower re-bid does not debit point");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 800)) == 0, "higher re-bid succeeds");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 200L,
          "higher re-bid debits only delta 300 (remaining 200)");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 1200)) == 4, "re-bid exceeding remaining point rejected");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) == 4, "zero-point guild rejected on BidSiege(500)");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, Integer.MAX_VALUE)) == 4, "zero-point guild rejected on BidSiege(MAX_VALUE)");
      check(countRowsOrZero(db, "guild_siege_bid") == 0L,
          "zero-point rejected BidSiege writes 0 rows");

      // Fund member and test DonateSiegePoint_ atomic gold debit & weekly cap
      long memberInitialGold = 2_000_000L;
      exec(db, "UPDATE game_character SET gold=" + memberInitialGold + " WHERE id=" + memberId);
      session.selectCharacter(member);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
          encodeU32(250)) == 0, "funded member DonateSiegePoint_(250) succeeds");
      long expectedMemberGold = memberInitialGold - 250L * GuildExpeditionService.SIEGE_DONATE_GOLD_PER_POINT;
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + memberId) == expectedMemberGold,
          "member gold atomically debited for 250 siege points");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 250L,
          "guild siege point == 250");
      check(queryLong(db, "SELECT weekly_donate_war_point FROM guild_siege_stats WHERE guild_id=" + guildId) == 250L,
          "guild weekly_donate_war_point == 250");
      check(queryLong(db, "SELECT weekly_donate_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 250L,
          "member weekly_donate_coin == 250");

      // Weekly cap enforcement: donating MAX_WEEKLY_DONATE_POINT after 250 must fail
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
          encodeU32(GuildExpeditionService.MAX_WEEKLY_DONATE_POINT)) == 4,
          "over weekly cap donation rejected");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + memberId) == expectedMemberGold,
          "rejected over-cap donation leaves gold unchanged");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 250L,
          "rejected over-cap donation leaves guild point unchanged");

      // Seed extra siege points for bidding tests (leaving weekly_donate_war_point == 250 for GuildSync check)
      exec(db, "UPDATE guild_siege_stats SET point=1000 WHERE guild_id=" + guildId);
      exec(db, "INSERT INTO guild_siege_stats(guild_id,point) VALUES(" + rivalGuildId + ",1000)");

      // 3. Officer BidSiege (0x5069 -> 0x7413): atomic deduction, delta deduction, outbid refund, BanSiegeSkills
      session.selectCharacter(master);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 500)) == 0, "MASTER BidSiege(500) succeeds");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 500L,
          "guild siege point debited by 500 (1000 -> 500)");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 400)) == 3, "lower re-bid rejected");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 500L,
          "lower re-bid leaves point unchanged");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 800)) == 0, "higher re-bid(800) succeeds");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 200L,
          "re-bid debits only delta 300 (500 -> 200)");
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 1500)) == 4, "re-bid exceeding remaining siege points rejected");
      check(queryLong(db, "SELECT bid_point FROM guild_siege_bid WHERE zone_id=101 AND guild_id=" + guildId) == 800L,
          "persisted bid_point remains 800");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 200L,
          "failed re-bid keeps remaining point 200");

      // Rival guild outbids 900 -> IronCitadel's 800 refunded atomically; unsold refund restores rival's 900
      session.selectCharacter(rivalMaster);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 900)) == 0, "rival outbid(900) succeeds");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + rivalGuildId) == 100L,
          "rival siege point debited by 900 (1000 -> 100)");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 1000L,
          "outbid guild receives full 800 point refund (200 -> 1000)");
      String currentCycle = GuildExpeditionService.siegeCycleKey(System.currentTimeMillis());
      check(GuildExpeditionService.refundSiegeBids(dao, currentCycle, 101, 0) == 900L,
          "refundSiegeBids refunds unsold rival bid");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + rivalGuildId) == 1000L,
          "rival guild point restored to 1000 after unsold refund");

      // Place IronCitadel bid 800 again for GetSiegeEntry RedTeamList check
      session.selectCharacter(master);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_BID_SIEGE,
          encodePair(101, 800)) == 0, "MASTER re-places bid(800) after refund");

      session.selectCharacter(manager);
      List<Packet> banReplies = new ArrayList<>();
      check(P12WaveRouter.dispatch(db, session,
          new Packet(GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS, encodePair(3002, 1005)),
          banReplies::add), "BanSiegeSkills routed");
      P12WaveRouter.flushBatchEngine(db);
      check(banReplies.isEmpty(), "BanSiegeSkills is stateful_ack (no S2C reply)");
      check("1005,3002".equals(queryString(db,
          "SELECT skill_list FROM guild_siege_ban_skill WHERE guild_id=" + guildId)),
          "banned skills persisted sorted");

      // Regular member cannot overwrite banned skills
      session.selectCharacter(member);
      P12WaveRouter.dispatch(db, session,
          new Packet(GuildExpeditionService.OP_GUILD_BAN_SIEGE_SKILLS, encodeU32(9999)),
          banReplies::add);
      P12WaveRouter.flushBatchEngine(db);
      check("1005,3002".equals(queryString(db,
          "SELECT skill_list FROM guild_siege_ban_skill WHERE guild_id=" + guildId)),
          "member cannot mutate banned skills");

      // 4. Occupy zone 101 & 102 (IronCitadel) and zone 103 (RivalKeep), verify GetSiegeEntry (0x5414 -> 0xB92C)
      GuildExpeditionService.occupySiegeZone(dao, guildId, 101, true);
      GuildExpeditionService.occupySiegeZone(dao, guildId, 102, false);
      GuildExpeditionService.occupySiegeZone(dao, rivalGuildId, 103, true);
      Map<String, Object> entryOv = new LinkedHashMap<>();
      GuildExpeditionService.handlePacket(dao, masterId, session,
          new Packet(GuildExpeditionService.OP_GUILD_GET_SIEGE_ENTRY, new byte[0]), entryOv);
      check(Long.valueOf(guildId).equals(entryOv.get("OidGuild")),
          "GetSiegeEntry uses real guildId, not characterId");
      check(((ContainerPayload) entryOv.get("RedTeamList")).mapEntries().size() == 1,
          "RedTeamList has 1 challenger bid");
      check(((ContainerPayload) entryOv.get("BlueTeamList")).mapEntries().size() == 3,
          "BlueTeamList has 3 occupied zones");
      check(((ContainerPayload) entryOv.get("History")).mapEntries().size() == 3,
          "History has 3 zone records");
      check(((Float) entryOv.get("ElapsedCurrentStepSeconds")) >= 0.0F,
          "ElapsedCurrentStepSeconds >= 0");

      // 4. DonateSiegePoint_ (0xC7BD -> 0x4BEA): gold debit & weekly cap
      session.selectCharacter(member);
      setCharacterGold(db, memberId, 100L);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
          encodeU32(250)) == 4, "insufficient-gold member rejected on DonateSiegePoint_");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + memberId) == 100L,
          "rejected donate does not debit gold");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 200L,
          "rejected donate does not credit guild point");
      check(queryLong(db, "SELECT weekly_donate_war_point FROM guild_siege_stats WHERE guild_id=" + guildId) == 0L,
          "rejected donate keeps weekly_donate_war_point == 0");
      check(countRowsOrZero(db, "guild_siege_member_progress") == 0L,
          "rejected donate writes 0 member progress rows");

      long initialGold = 20_000_000L;
      long expectedCost = 250L * GuildExpeditionService.DEFAULT_DONATE_GOLD_PER_POINT;
      setCharacterGold(db, memberId, initialGold);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
          encodeU32(250)) == 0, "funded member DonateSiegePoint_ succeeds");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + memberId)
          == initialGold - expectedCost, "donate debits exact gold amount");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 450L,
          "guild siege point increased by 250 to 450");
      check(queryLong(db, "SELECT weekly_donate_war_point FROM guild_siege_stats WHERE guild_id=" + guildId) == 250L,
          "guild weekly_donate_war_point == 250");
      check(queryLong(db, "SELECT weekly_donate_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 250L,
          "member weekly_donate_coin == 250");

      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
          encodeU32(GuildExpeditionService.DEFAULT_MAX_WEEKLY_DONATE_POINT)) == 5,
          "over-cap DonateSiegePoint_ rejected with Result=5");
      check(queryLong(db, "SELECT gold FROM game_character WHERE id=" + memberId)
          == initialGold - expectedCost, "over-cap donate does not debit gold");
      check(queryLong(db, "SELECT point FROM guild_siege_stats WHERE guild_id=" + guildId) == 450L,
          "over-cap donate does not credit guild point");
      check(queryLong(db, "SELECT weekly_donate_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 250L,
          "over-cap donate keeps member weekly_donate_coin == 250");

      // 5. ReceiveSiegeReward (0x021F -> 0xFE2F): attendance check + idempotency lock
      // 5. ReceiveSiegeReward (0x021F -> 0xFE2F): occupation check + current-week attendance + idempotency lock
      session.selectCharacter(member);
      // Unoccupied zone 999 rejected
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
          encodeU32(999)) == 5, "unoccupied zone rejected on ReceiveSiegeReward");
      // Zone 103 occupied by rival guild rejected even if member attended
      GuildExpeditionService.recordSiegeAttendance(dao, guildId, memberId, 103);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
          encodeU32(103)) == 5, "rival-occupied zone rejected on ReceiveSiegeReward");
      // Reset member attended_zones to empty before testing non-attendee and stale last-week attendance on zone 101
      exec(db, "UPDATE guild_siege_member_progress SET attended_zones='' WHERE guild_id=" + guildId
          + " AND character_id=" + memberId);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
          encodeU32(101)) == 3, "non-attendee rejected on ReceiveSiegeReward");
      // Stale last-week attendance timestamp rejected
      long lastWeekSec = (System.currentTimeMillis() / 1000L) - (8L * 86400L);
      exec(db, "UPDATE guild_siege_member_progress SET attended_zones='101:" + lastWeekSec
          + "' WHERE guild_id=" + guildId + " AND character_id=" + memberId);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
          encodeU32(101)) == 3, "stale previous-week attendance rejected on ReceiveSiegeReward");
      check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim") == 0L,
          "rejected claims insert 0 reward claims");

      // Record current-week attendance for member and manager on zone 101
      GuildExpeditionService.recordSiegeAttendance(dao, guildId, memberId, 101);
      GuildExpeditionService.recordSiegeAttendance(dao, guildId, managerId, 101);
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
          encodeU32(101)) == 0, "attendee first ReceiveSiegeReward succeeds");
      check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + memberId)
          == GuildExpeditionService.SIEGE_REWARD_COINS, "first claim credits native siege_coin");
      check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim WHERE character_id=" + memberId) == 1L,
          "1 idempotency lock row written");

      // Duplicate claim rejected idempotently
      check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
          encodeU32(101)) == 4, "duplicate ReceiveSiegeReward rejected");
      check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + memberId)
          == GuildExpeditionService.SIEGE_REWARD_COINS, "duplicate claim does not double-credit");
      check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim WHERE character_id=" + memberId) == 1L,
          "duplicate claim does not add ledger rows");

      // 6. Verify GuildSync.guild(...) & GuildSync.member(...) + GuildCodec 21060 wire round-trip
      Path dir = dbPath.getParent();
      Path formula = dir.resolve("Common/Script/Formula");
      Files.createDirectories(formula);
      Files.writeString(formula.resolve("PlayerStatus.lua"),
          "PlayerStatus[\"WARRIOR\"][\"MaxHp\"].Basis = 100;\nPlayerStatus[\"WARRIOR\"][\"MaxHp\"].Increment = 10;\n");
      Files.writeString(formula.resolve("UpdateStatus.lua"),
          "local hasFloatStatusList = { \"AttackPower\" }\nfunction CommonStatusInit(actor)\n"
              + "actor:SetFloat(\"AttackPower\", 100);\nend\nfunction CalculatePlayerStatus(actor)\n"
              + "actor:SetFloat(\"AttackPower\", 100);\nend\n");
      ServerConfig cfg = new ServerConfig(
          "127.0.0.1", 39138, 39136, 39135, dbPath.toString(), dir.toString(),
          ServerConfig.FrameMode.FRAMED, 4096, "TestWorld", "OK", "127.0.0.1", "INFO",
          false, 0, false, false, "", false, 6, 8, 30, 15, false, "", SoloBalance.VANILLA);
      try (GameContext ctx = new GameContext(
          cfg, db, org.jfzr.protocol.WaveSpawner.prepareResourceRoot(dir.toString()))) {
        GuildDao guildDao = new GuildDao(db);
        GuildDao.Guild g = guildDao.current(memberId);
        Map<String, Object> guildSnap = GuildSync.guild(ctx, g);
        Map<String, Object> siegeMap = (Map<String, Object>) guildSnap.get("Siege");
        check(Long.valueOf(250L).equals(siegeMap.get("WeeklyDonateWarPoint")),
            "GuildSync Siege.WeeklyDonateWarPoint == 250");
        check(Long.valueOf(1L).equals(siegeMap.get("AttackWinCount")),
            "GuildSync Siege.AttackWinCount == 1");
        check(Long.valueOf(1L).equals(siegeMap.get("DefenceWinCount")),
            "GuildSync Siege.DefenceWinCount == 1");
        List<Map<String, Object>> zones = (List<Map<String, Object>>) guildSnap.get("HasSiegeZones");
        check(zones.size() == 2 && "101".equals(zones.get(0).get("Value")) && "102".equals(zones.get(1).get("Value")),
            "GuildSync HasSiegeZones reflects 101 and 102");

        GuildDao.Member memberRow = guildDao.members(guildId).stream()
            .filter(m -> m.character() == memberId).findFirst().orElseThrow();
        Map<String, Object> memberSnap = GuildSync.member(ctx, memberRow);
        check(Long.valueOf(GuildExpeditionService.SIEGE_REWARD_COINS).equals(memberSnap.get("SiegeCoin")),
            "GuildSync member SiegeCoin == 100");
        check(Long.valueOf(250L).equals(memberSnap.get("TotalSiegePoint")),
            "GuildSync member TotalSiegePoint == 250");
        check(Long.valueOf(250L).equals(memberSnap.get("WeeklyDonateCoinForSiege")),
            "GuildSync member WeeklyDonateCoinForSiege == 250");
        List<Map<String, Object>> attended = (List<Map<String, Object>>) memberSnap.get("AttendedSiege");
        List<Map<String, Object>> rewarded = (List<Map<String, Object>>) memberSnap.get("ReceivedSiegeReward");
        check(attended.size() == 1 && Long.valueOf(101L).equals(attended.get(0).get("Key")),
            "GuildSync member AttendedSiege contains zone 101");
        check(rewarded.size() == 1 && Long.valueOf(101L).equals(rewarded.get(0).get("Key")),
            "GuildSync member ReceivedSiegeReward contains zone 101");

        // Full wire encode + decode of 21060 RequestMyGuildInfo
        byte[] encoded = GuildCodec.encode(21060, GuildSync.m("Result", 0L, "MyGuild", guildSnap));
        var decoded = GuildCodec.decode(21060, encoded);
        check(decoded.values().containsKey("MyGuild"), "21060 GuildCodec round-trip succeeded");

        // 7. WithdrawSiegeZone (0x47C9 -> 0x9D6C): empty rejected, valid returns OK & updates HasSiegeZones
        session.selectCharacter(master);
        String emptyRes = dispatchWstrResult(db, session, GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, new byte[0]);
        check(!"OK".equals(emptyRes) && !"SUCCESS".equals(emptyRes),
            "empty WithdrawSiegeZone payload rejected");
        String okRes = dispatchWstrResult(db, session, GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, encodeU32(101));
        check("OK".equals(okRes), "valid MASTER WithdrawSiegeZone returns OK");
        String dupRes = dispatchWstrResult(db, session, GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE, encodeU32(101));
        check("NOT_OCCUPIED".equals(dupRes), "second withdraw returns NOT_OCCUPIED");

        Map<String, Object> afterWithdraw = GuildSync.guild(ctx, g);
        List<Map<String, Object>> zonesAfter = (List<Map<String, Object>>) afterWithdraw.get("HasSiegeZones");
        check(zonesAfter.size() == 1 && "102".equals(zonesAfter.get(0).get("Value")),
            "HasSiegeZones immediately drops withdrawn zone 101");

        // Withdrawn zone 101 can no longer be claimed even by an attendee from this week
        session.selectCharacter(manager);
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(101)) == 5, "withdrawn zone rejected on ReceiveSiegeReward");
        check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + managerId) == 0L,
            "withdrawn zone claim credits 0 siege_coin");

        // Weekly reset check: simulating previous week_key resets weekly donate counters on next donate
        exec(db, "UPDATE guild_siege_member_progress SET weekly_week_key='2020-W01' WHERE character_id=" + memberId);
        exec(db, "UPDATE guild_siege_stats SET weekly_donate_week_key='2020-W01' WHERE guild_id=" + guildId);
        session.selectCharacter(member);
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_DONATE_SIEGE_POINT,
            encodeU32(100)) == 0, "new week donation succeeds after weekly_week_key rollover");
        check(queryLong(db, "SELECT weekly_donate_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 100L,
            "member weekly_donate_coin reset to 100 on new week");
        check(queryLong(db, "SELECT weekly_donate_war_point FROM guild_siege_stats WHERE guild_id=" + guildId) == 100L,
            "guild weekly_donate_war_point reset to 100 on new week");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      ch.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void testSiegeRewardCycleAndOccupationGuards(Path dbPath) throws Exception {
    var loop = new MultiThreadIoEventLoopGroup(1, LocalIoHandler.newFactory());
    var ch = new LocalChannel();
    loop.register(ch).syncUninterruptibly();
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedGuildTables(db);
      AccountDao accounts = new AccountDao(db);
      CharacterDao characters = new CharacterDao(db);
      var acc = accounts.findOrCreate("siege_guard_acc", "");
      var master = characters.create(acc.id(), 0, "GuardMaster", 11);
      var member = characters.create(acc.id(), 1, "GuardMember", 11);
      var rivalMaster = characters.create(acc.id(), 2, "RivalMaster", 11);

      int masterId = Math.toIntExact(master.id());
      int memberId = Math.toIntExact(member.id());
      int rivalMasterId = Math.toIntExact(rivalMaster.id());

      int guildId = insertGuild(db, "GuardCitadel", masterId, 5, false);
      int rivalGuildId = insertGuild(db, "RivalCitadel", rivalMasterId, 5, false);
      insertMember(db, masterId, guildId, "MASTER");
      insertMember(db, memberId, guildId, "NORMAL");
      insertMember(db, rivalMasterId, rivalGuildId, "MASTER");

      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = new Session("siege-guard-test", ch, Stage.GAME);
      session.account("siege_guard_acc");

      try {
        GuildExpeditionService.occupySiegeZone(dao, guildId, 101, true);
        GuildExpeditionService.occupySiegeZone(dao, guildId, 102, false);
        GuildExpeditionService.occupySiegeZone(dao, rivalGuildId, 104, true);

        long nowSec = System.currentTimeMillis() / 1000L;
        long oldEpochSec = nowSec - 14L * 86400L;
        upsertAttendedZones(db, guildId, memberId, "101:" + oldEpochSec);

        // Case A: Expired previous-cycle attendance rejected with Result=3
        session.selectCharacter(member);
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(101)) == 3, "expired previous-cycle attendance must be rejected with Result=3");
        check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 0L,
            "expired attendance must not credit siege_coin");
        check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim") == 0L,
            "expired attendance must not insert reward claim row");

        // Case B: Missing timestamp / malformed attendance entries rejected with Result=3
        for (String malformed : new String[] {"101", "101:0", "101:-10", "101:abc"}) {
          upsertAttendedZones(db, guildId, memberId, malformed);
          check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
              encodeU32(101)) == 3, "malformed attendance '" + malformed + "' must be rejected with Result=3");
          check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 0L,
              "malformed attendance must not credit siege_coin");
          check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim") == 0L,
              "malformed attendance must not insert reward claim row");
        }

        // Case C: Unoccupied (103), rival-occupied (104), and withdrawn (101) zones rejected with Result=2
        GuildExpeditionService.recordSiegeAttendance(dao, guildId, memberId, 101);
        GuildExpeditionService.recordSiegeAttendance(dao, guildId, memberId, 102);
        GuildExpeditionService.recordSiegeAttendance(dao, guildId, memberId, 103);
        GuildExpeditionService.recordSiegeAttendance(dao, guildId, memberId, 104);

        session.selectCharacter(master);
        check("OK".equals(dispatchWstrResult(db, session, GuildExpeditionService.OP_GUILD_WITHDRAW_SIEGE,
            encodeU32(101))), "withdraw zone 101 succeeds");

        session.selectCharacter(member);
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(103)) == 2, "unoccupied zone 103 must be rejected with Result=2");
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(104)) == 2, "rival-occupied zone 104 must be rejected with Result=2");
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(101)) == 2, "withdrawn zone 101 must be rejected with Result=2");
        check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + memberId) == 0L,
            "unoccupied/withdrawn/rival claims must not credit siege_coin");
        check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim") == 0L,
            "unoccupied/withdrawn/rival claims must not insert reward claim rows");

        // Control: Current-cycle attendance + guild OCCUPIED zone 102 still succeeds once, then Result=4
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(102)) == 0, "current-cycle occupied zone 102 must succeed with Result=0");
        check(queryLong(db, "SELECT siege_coin FROM guild_siege_member_progress WHERE character_id=" + memberId)
            == GuildExpeditionService.SIEGE_REWARD_COINS, "valid claim credits 100 siege_coin");
        check(queryLong(db, "SELECT COUNT(*) FROM guild_siege_reward_claim WHERE character_id=" + memberId) == 1L,
            "valid claim inserts 1 reward claim row");
        check(dispatchI32Result(db, session, GuildExpeditionService.OP_GUILD_RECEIVE_SIEGE_REWARD,
            encodeU32(102)) == 4, "duplicate valid claim must return Result=4");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
      }
    } finally {
      ch.close().syncUninterruptibly();
      loop.shutdownGracefully(0, 2, TimeUnit.SECONDS).syncUninterruptibly();
    }
  }

  private static void upsertAttendedZones(Database db, int guildId, int characterId, String attendedZones)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_siege_member_progress(guild_id,character_id,attended_zones) "
                + "VALUES(?,?,?) ON CONFLICT(guild_id,character_id) "
                + "DO UPDATE SET attended_zones=excluded.attended_zones")) {
      ps.setInt(1, guildId);
      ps.setInt(2, characterId);
      ps.setString(3, attendedZones);
      ps.executeUpdate();
    }
  }

  private static int dispatchI32Result(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch failed for 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    check(replies.size() == 1 && replies.get(0).opcode() == route.s2cOpcode(),
        "expected S2C 0x" + Integer.toHexString(route.s2cOpcode()));
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, replies.get(0).body());
    return ((Number) decoded.get("Result")).intValue();
  }

  private static String dispatchWstrResult(Database db, Session session, int opcode, byte[] body) {
    List<Packet> replies = new ArrayList<>();
    check(P12WaveRouter.dispatch(db, session, new Packet(opcode, body), replies::add),
        "dispatch failed for 0x" + Integer.toHexString(opcode));
    P12WaveRouter.flushBatchEngine(db);
    var route = P12BinaryWireCodec.route(opcode);
    check(replies.size() == 1 && replies.get(0).opcode() == route.s2cOpcode(),
        "expected S2C 0x" + Integer.toHexString(route.s2cOpcode()));
    Map<String, Object> decoded = P12BinaryWireCodec.decodeReply(route, replies.get(0).body());
    return (String) decoded.get("Result");
  }

  private static byte[] encodeU32(int value) {
    return new PacketWriter().u32(Integer.toUnsignedLong(value)).toByteArray();
  }

  private static byte[] encodePair(int a, int b) {
    return new PacketWriter()
        .u32(Integer.toUnsignedLong(a))
        .u32(Integer.toUnsignedLong(b))
        .toByteArray();
  }

  private static void seedGuildTables(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY,value TEXT NOT NULL,source TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO guild_rule(key,value,source) VALUES('novice_master','NoviceMaster','test')");
      st.execute("CREATE TABLE IF NOT EXISTS game_guild("
          + "id INTEGER PRIMARY KEY AUTOINCREMENT,guild_id TEXT NOT NULL UNIQUE,"
          + "promotion TEXT NOT NULL DEFAULT '',master_character_id INTEGER,"
          + "level INTEGER NOT NULL DEFAULT 1,capacity INTEGER NOT NULL,"
          + "novice INTEGER NOT NULL DEFAULT 0,hidden INTEGER NOT NULL DEFAULT 0,"
          + "notice_title TEXT NOT NULL DEFAULT '',notice_content TEXT NOT NULL DEFAULT '',"
          + "notice_writer TEXT NOT NULL DEFAULT '',notice_time INTEGER NOT NULL DEFAULT 0,"
          + "created_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
      st.execute("CREATE TABLE IF NOT EXISTS guild_member("
          + "character_id INTEGER PRIMARY KEY,guild_id INTEGER NOT NULL,grade TEXT NOT NULL,"
          + "memo TEXT NOT NULL DEFAULT '',title TEXT NOT NULL DEFAULT '',"
          + "contribution INTEGER NOT NULL DEFAULT 0,coin INTEGER NOT NULL DEFAULT 0,joined_at INTEGER NOT NULL)");
      st.execute("CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)");
      st.execute("INSERT OR IGNORE INTO ClassInfo VALUES(1,11,'WARRIOR','')");
      st.execute("CREATE TABLE IF NOT EXISTS character_protocol_identity(character_id INTEGER,player_serial INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_equipment(character_id INTEGER,slot TEXT,equip_id INTEGER,instance_id INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_inventory(id INTEGER PRIMARY KEY,character_id INTEGER,equipped INTEGER,"
          + "item_row_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER,grade INTEGER,durability INTEGER,stack_count INTEGER,enhance_level INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER,item_def_id TEXT,item_level INTEGER,grade INTEGER,attack_power INTEGER,src_file TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER,panel_attack_power INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY,Id TEXT,src_file TEXT,EquipInfo_Status_key TEXT,"
          + "EquipInfo_Status_value TEXT,EquipInfo_BaseStatusId TEXT,EquipInfo_MaxDurability TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT,value TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INTEGER,required_rating REAL)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS account_vip(account_id INTEGER,membership_expire INTEGER,vip_point INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS p3_guild_rule(id INTEGER PRIMARY KEY,fatigue INTEGER,sp INTEGER,skill TEXT)");
      st.execute("CREATE TABLE IF NOT EXISTS p3_guild_level(level INTEGER PRIMARY KEY,threshold INTEGER)");
      st.execute("CREATE TABLE IF NOT EXISTS p3_guild_xp(gid INTEGER PRIMARY KEY,xp INTEGER)");
      st.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(1,100.0)");
      st.execute("INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),"
          + "('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),"
          + "('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),('critical_Min','0'),('critical_Max','1')");
    }
  }

  private static int insertGuild(Database db, String name, int masterId, int level, boolean novice)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO game_guild(guild_id,master_character_id,level,capacity,novice) VALUES(?,?,?,50,?)",
            Statement.RETURN_GENERATED_KEYS)) {
      ps.setString(1, name);
      ps.setInt(2, masterId);
      ps.setInt(3, level);
      ps.setInt(4, novice ? 1 : 0);
      ps.executeUpdate();
      try (ResultSet keys = ps.getGeneratedKeys()) {
        check(keys.next(), "guild id generated");
        return keys.getInt(1);
      }
    }
  }

  private static void insertMember(Database db, int characterId, int guildId, String grade)
      throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO guild_member(character_id,guild_id,grade,joined_at) VALUES(?,?,?,?)")) {
      ps.setInt(1, characterId);
      ps.setInt(2, guildId);
      ps.setString(3, grade);
      ps.setLong(4, System.currentTimeMillis() / 1000L);
      ps.executeUpdate();
    }
  }

  private static void setCharacterGold(Database db, int characterId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "UPDATE game_character SET gold=? WHERE id=?")) {
      ps.setLong(1, gold);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static void setGuildSiegePoint(Database db, int guildId, long point) throws Exception {
    try (Connection conn = db.open()) {
      GuildExpeditionService.ensureSchema(conn);
      try (PreparedStatement ps = conn.prepareStatement(
          "INSERT INTO guild_siege_stats(guild_id,point) VALUES(?,?) "
              + "ON CONFLICT(guild_id) DO UPDATE SET point=excluded.point")) {
        ps.setInt(1, guildId);
        ps.setLong(2, point);
        ps.executeUpdate();
      }
    }
  }

  private static long countRowsOrZero(Database db, String table) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, table);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return 0L;
        }
      }
    }
    return queryLong(db, "SELECT COUNT(*) FROM " + table);
  }

  private static void exec(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : 0L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : "";
    }
  }

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }
}
