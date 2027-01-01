/* 【模块职责】验证自走棋阶段超时自动判负、反刷分降级、双边超时流局与选卡阶段门禁同步。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 断言落库状态与 RoomWire.isPlaying。
 * 【线程模型与不变量】单 JVM 串行执行，不触碰真实存档或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 AutoBattleRooms、CardSelection 或 RoomSql 阶段超时逻辑后运行本类 main。
 */

package org.jfzr.hardening;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;
import org.jfzr.session.Session;
import org.jfzr.social.community.SocialBody;

public final class L140StallTimeoutAndPhaseGateTest {
  private static final int KICK = 0x6162;
  private static final int POSITIONED = 0x2EC2;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";
  private static final Pattern HEX32 = Pattern.compile("^[0-9a-f]{32}$");

  private L140StallTimeoutAndPhaseGateTest() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("l140-stall-timeout-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyStallTimeoutOnLeaveRewardsHonestPlayer(work.resolve("stall-leave.db"));
      verifyStallTimeoutOnKickReadyEndAndPosition(work.resolve("stall-ops.db"));
      verifyRepeatTimeoutForfeitRateLimited(work.resolve("repeat-timeout.db"));
      verifyMutualTimeoutResetsWithoutPenalty(work.resolve("mutual-timeout.db"));
      verifyPhaseAutoSyncIsPlayingAndGates(work.resolve("phase-gates.db"));
      verifyLegacyRoomTableMigration(work.resolve("legacy-room.db"));
      verifyDualPositionedTimeoutLeavePenalizesLeaver(work.resolve("dual-positioned-leave.db"));
      verifyRound2DualReadyTimeoutDisconnectPenalizesDisconnector(
          work.resolve("round2-ready-disconnect.db"));
      verifyTimeoutResolutionRotatesBattleNonce(work.resolve("timeout-nonce-rotation.db"));
      System.out.println("PASS: L140StallTimeoutAndPhaseGateTest (9/9 passed)");
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      try (var paths = Files.walk(work)) {
        for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) {
          Files.deleteIfExists(path);
        }
      }
    }
  }

  private static void verifyStallTimeoutOnLeaveRewardsHonestPlayer(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);

      check(scalarLong(db, "SELECT phase_deadline_at FROM p14_auto_room WHERE id=" + roomId) > 0L,
          "phase_deadline_at must be set after entering card select and locking");

      // 截止时间之前，先锁方 201 取消准备、踢人与结算均仍被拒
      assertRejected(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0},
          "unready before deadline must remain rejected");
      assertRejected(dao, owner, KICK, kickBody("HeroGuest"),
          "kick before deadline must remain rejected");
      assertRejected(dao, owner, OP_AUTOBATTLE_END, EMPTY,
          "endBattle before deadline must remain rejected");

      // 推进 phase_deadline_at 过期后，201 离房不再被判负，而是判挂机方 202 超时弃权负并释放房间
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);

      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_TIMEOUT' AND rated=1") == 1,
          "expired staller must be penalized with FORFEIT_TIMEOUT");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") > 1000,
          "honest player 201 ELO must increase");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202") < 1000,
          "staller 202 ELO must decrease");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_room") == 0,
          "owner leave after timeout must release room");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_seat") == 0,
          "owner leave after timeout must release seats");
    }
  }

  private static void verifyStallTimeoutOnKickReadyEndAndPosition(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);

      // 场景 A：201 LOCKED, 202 READY -> 超时后 201 调用 ready(false) 判 202 负并回退大厅
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0});
      check("LOBBY".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "ready(false) after timeout must reset room to LOBBY");
      check(scalarLong(db, "SELECT phase_deadline_at FROM p14_auto_room WHERE id=" + roomId) == 0L,
          "ready(false) after timeout must clear phase_deadline_at");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner seat must reset to WAITING");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest seat must reset to WAITING");
      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE winner_id=201 AND loser_id=202"
              + " AND seed_hex='FORFEIT_TIMEOUT'") == 1,
          "ready(false) after timeout must persist FORFEIT_TIMEOUT");

      // 场景 B：双方均 LOCKED，201 进入 POSITIONED、202 停留在 LOCKED -> 超时后 201 调用 endBattle 判 202 负
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      expireDeadline(db, roomId);
      Map<String, Object> endReply = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check(Integer.valueOf(0).equals(endReply.get("WonTeamType")),
          "endBattle after positioning timeout must report owner team win: " + endReply);
      check("HeroOwner".equals(endReply.get("WonTeamPlayerId")),
          "endBattle after positioning timeout must report HeroOwner: " + endReply);
      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE winner_id=201 AND loser_id=202"
              + " AND seed_hex='FORFEIT_TIMEOUT'") == 2,
          "positioning stall timeout must write FORFEIT_TIMEOUT log");

      // 场景 C：201 LOCKED, 202 READY -> 超时后 201 调用 kick 判 202 负并踢出挂机者
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      expireDeadline(db, roomId);
      applyOk(dao, owner, KICK, kickBody("HeroGuest"));
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202") == 0,
          "kick after timeout must remove staller guest");
      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE winner_id=201 AND loser_id=202"
              + " AND seed_hex='FORFEIT_TIMEOUT'") == 3,
          "kick after timeout must record FORFEIT_TIMEOUT");
    }
  }

  private static void verifyRepeatTimeoutForfeitRateLimited(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);

      // 第 1 次超时弃权：应计分（rated=1）
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0});

      int ownerRatingAfter1 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201");
      int guestRatingAfter1 = scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202");
      check(ownerRatingAfter1 > 1000 && guestRatingAfter1 < 1000,
          "1st FORFEIT_TIMEOUT must update ELO");
      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_TIMEOUT' AND rated=1") == 1,
          "1st FORFEIT_TIMEOUT must be rated=1");

      // 第 2 次超时弃权（同账号对同日）：必须受 canScorePair 限制降级为 rated=0
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0});

      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_TIMEOUT' AND rated=1") == 1,
          "only 1st FORFEIT_TIMEOUT per day may be rated=1");
      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_TIMEOUT' AND rated=0"
              + " AND owner_rating_delta=0 AND guest_rating_delta=0") == 1,
          "2nd FORFEIT_TIMEOUT must degrade to rated=0 with 0 delta");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") == ownerRatingAfter1,
          "2nd FORFEIT_TIMEOUT must not change owner ELO");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202") == guestRatingAfter1,
          "2nd FORFEIT_TIMEOUT must not change guest ELO");
    }
  }

  private static void verifyMutualTimeoutResetsWithoutPenalty(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);

      // 双方均停留在 READY 超时 -> 无惩罚回退至 PHASE_LOBBY 与 WAITING，不写入胜负日志
      expireDeadline(db, roomId);
      assertRejected(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true),
          "stale card select after mutual timeout must be rejected");

      check("LOBBY".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "mutual READY timeout must reset room phase to LOBBY");
      check(scalarLong(db, "SELECT phase_deadline_at FROM p14_auto_room WHERE id=" + roomId) == 0L,
          "mutual READY timeout must zero phase_deadline_at");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "mutual READY timeout must reset owner to WAITING");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "mutual READY timeout must reset guest to WAITING");
      check(scalarInt(db,
          "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_auto_battle_log'") == 0,
          "mutual READY timeout must not create or write battle log");

      // 双方均停留在 LOCKED 超时 -> 同样无惩罚流局
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0});
      check("LOBBY".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "mutual LOCKED timeout must reset room phase to LOBBY");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "mutual LOCKED timeout must reset owner to WAITING");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "mutual LOCKED timeout must reset guest to WAITING");
      check(scalarInt(db,
          "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_auto_battle_log'") == 0,
          "mutual LOCKED timeout must not write battle log");
    }
  }

  private static void verifyPhaseAutoSyncIsPlayingAndGates(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      check(!roomListIsPlaying(dao, owner), "both READY in LOBBY must report IsPlaying=0");

      // 未进入选卡阶段直接调用 battleCountDownEnded 必须被拒
      assertRejected(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY,
          "battleCountDownEnded in LOBBY must be rejected");

      // 跳过 0xEB5B 直接调用 0x034B -> 自动同步 PHASE_CARD_SELECT 且 IsPlaying=1
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      check("CARD_SELECT".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "direct 0x034B from dual-READY LOBBY must auto-sync phase to CARD_SELECT");
      check(scalarLong(db, "SELECT phase_deadline_at FROM p14_auto_room WHERE id=" + roomId) > 0L,
          "auto-sync to CARD_SELECT must initialize phase_deadline_at");
      check(roomListIsPlaying(dao, owner),
          "room after direct 0x034B must immediately report IsPlaying=1");

      // 完成选卡布阵进入 PHASE_BATTLE_ACTIVE 后，phase_deadline_at 归零，且再次调用 0x034B 必须被拒
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      check("BATTLE_ACTIVE".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "battleCountDownEnded must transition to BATTLE_ACTIVE");
      check(scalarLong(db, "SELECT phase_deadline_at FROM p14_auto_room WHERE id=" + roomId) == 0L,
          "entering BATTLE_ACTIVE must zero phase_deadline_at");
      assertRejected(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true),
          "0x034B in PHASE_BATTLE_ACTIVE must be rejected");
    }
  }

  private static void verifyLegacyRoomTableMigration(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("""
            CREATE TABLE p14_auto_room(
              id INTEGER PRIMARY KEY AUTOINCREMENT CHECK(id BETWEEN 1 AND 2147483647),
              title TEXT NOT NULL,stage_id TEXT NOT NULL,owner_id INTEGER NOT NULL UNIQUE,
              cost INTEGER NOT NULL CHECK(cost=0),
              phase TEXT NOT NULL DEFAULT 'LOBBY',
              round_no INTEGER NOT NULL DEFAULT 1)
            """);
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      byte[] createReq = new PacketWriter()
          .bytes(RoleListBuilder.wstr("LegacyRoom")).u32(0)
          .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
      Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq);
      int roomId = ((Number) created.get("RoomNumber")).intValue();
      check(scalarLong(db, "SELECT phase_deadline_at FROM p14_auto_room WHERE id=" + roomId) == 0L,
          "legacy p14_auto_room must be migrated with phase_deadline_at=0");
    }
  }

  private static void verifyDualPositionedTimeoutLeavePenalizesLeaver(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);

      // 双端 POSITIONED 且超时后，主动离房不得以 MUTUAL_RESET 逃逸，必须判离房方弃权负
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);

      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=202 AND loser_id=201 AND seed_hex='forfeit' AND rated=1") == 1,
          "dual POSITIONED timeout leave must record seed_hex='forfeit' against leaver");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") < 1000,
          "leaver 201 ELO must decrease");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202") > 1000,
          "opponent 202 ELO must increase");
      check(scalarInt(db, "SELECT count(*) FROM p14_auto_room") == 0,
          "owner leave must release room");
    }
  }

  private static void verifyRound2DualReadyTimeoutDisconnectPenalizesDisconnector(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      check(scalarInt(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId) == 2,
          "room must enter round 2 after dual 0xD121 consensus");

      // 第 2 回合双 READY 超时后，断线必须落入 FORFEIT_DISCONNECT
      expireDeadline(db, roomId);
      AutoBattleRooms.onDisconnect(dao, 202);

      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_DISCONNECT'"
              + " AND rated=1") == 1,
          "round 2 dual READY timeout disconnect must record FORFEIT_DISCONNECT");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201") > 1000,
          "remaining owner 201 ELO must increase");
      check(scalarInt(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202") < 1000,
          "disconnected guest 202 ELO must decrease");
    }
  }

  private static void verifyTimeoutResolutionRotatesBattleNonce(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);

      // 场景 1：第 1 回合未承诺态双 READY 超时 -> 无责 MUTUAL_RESET 且轮换 battle_nonce
      String nonceBeforeMutual = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceBeforeMutual, "initial battle_nonce must be 32-char lowercase hex");
      expireDeadline(db, roomId);
      assertRejected(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true),
          "stale select after mutual timeout must trigger MUTUAL_RESET");
      String nonceAfterMutual = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceAfterMutual, "MUTUAL_RESET must persist valid 32-char lowercase hex battle_nonce");
      check(!nonceBeforeMutual.equals(nonceAfterMutual),
          "MUTUAL_RESET must rotate battle_nonce");
      check(scalarInt(db,
          "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_auto_battle_log'") == 0,
          "round 1 uncommitted MUTUAL_RESET must not write battle log");

      // 场景 2：单方落后超时 -> FORFEIT_TIMEOUT 且轮换 battle_nonce
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      String nonceBeforeForfeit = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceBeforeForfeit, "pre-forfeit battle_nonce must be 32-char lowercase hex");
      expireDeadline(db, roomId);
      applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {0});
      String nonceAfterForfeit = scalar(db, "SELECT battle_nonce FROM p14_auto_room WHERE id=" + roomId);
      checkHex32(nonceAfterForfeit, "FORFEIT_TIMEOUT must persist valid 32-char lowercase hex battle_nonce");
      check(!nonceBeforeForfeit.equals(nonceAfterForfeit),
          "FORFEIT_TIMEOUT must rotate battle_nonce");
      check(scalarInt(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_TIMEOUT'") == 1,
          "single-side stall timeout must record FORFEIT_TIMEOUT");
    }
  }

  private static boolean roomListIsPlaying(P12WaveStateDao dao, Session session) {
    byte[] req = new PacketWriter().u32(1).u32(10).u32(0).u8(1).toByteArray();
    Map<String, Object> reply = applyOk(dao, session, OP_AUTOBATTLE_ROOM_LIST, req);
    ContainerPayload payload = (ContainerPayload) reply.get("RoomInfos");
    check(payload != null && payload.arrayItems().size() == 1, "expected 1 room in GetRoomList");
    SocialBody body = new SocialBody(new Packet(0, payload.arrayItems().getFirst()));
    body.bit();
    return body.bit();
  }

  private static void expireDeadline(Database db, int roomId) throws Exception {
    long expired = System.currentTimeMillis() - 1_000L;
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE p14_auto_room SET phase_deadline_at=" + expired + " WHERE id=" + roomId);
    }
  }

  private static int createAndJoinReady(P12WaveStateDao dao, Session owner, Session guest) {
    byte[] createReq = new PacketWriter()
        .bytes(RoleListBuilder.wstr("Room")).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createReq);
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    byte[] joinReq = new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray();
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinReq);
    applyOk(dao, owner, OP_AUTOBATTLE_READY, new byte[] {1});
    applyOk(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
    return roomId;
  }

  private static byte[] cardBody(String cardId, boolean select) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(cardId)).u8(select ? 1 : 0).toByteArray();
  }

  private static byte[] kickBody(String targetName) {
    return new PacketWriter().bytes(RoleListBuilder.wstr(targetName)).toByteArray();
  }

  private static Map<String, Object> applyRaw(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    return reply;
  }

  private static void assertRejected(
      P12WaveStateDao dao, Session session, int opcode, byte[] body, String message) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result)
        || Boolean.TRUE.equals(reply.get("zenith.suppressUnresolvedReply"));
    check(rejected, message + ": " + reply);
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result)
        || Boolean.TRUE.equals(reply.get("zenith.suppressUnresolvedReply"));
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Database openDatabase(Path dbPath) throws Exception {
    Database db = new Database(dbPath.toString());
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(2001,'OwnerA'),(2002,'GuestA')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES"
          + "(201,2001,0,'HeroOwner',50),(202,2002,0,'HeroGuest',50)");
    }
    return db;
  }

  private static Path writeSyntheticCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcA'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcB'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item><item><key value='2'/><value value='9'/></item></MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, STAGE);
    Files.writeString(dir.resolve("AutoBattleInfo.xml"), xml);
    return root;
  }

  private static String scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery(sql)) {
      check(rs.next(), "query returned no row: " + sql);
      return rs.getString(1);
    }
  }

  private static int scalarInt(Database db, String sql) throws Exception {
    return Integer.parseInt(scalar(db, sql));
  }

  private static long scalarLong(Database db, String sql) throws Exception {
    return Long.parseLong(scalar(db, sql));
  }

  private static void checkHex32(String value, String message) {
    check(value != null && HEX32.matcher(value).matches(), message + ", got: " + value);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
