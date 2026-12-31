/* 【模块职责】验证自走棋单边锁卡断线判负与房主待领战报覆写保护。
 * 【上游入口与下游输出】创建临时 SQLite 与合成卡表，调用 AutoBattleRooms.apply 与 onDisconnect 并断言落库状态。
 * 【线程模型与不变量】单 JVM 串行执行，不触碰真实存档或外部资源目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】调整 AutoBattleRooms 断线、离房或回执领取逻辑后运行本类 main。
 */

package org.jfzr.pvp.arena.autobattle;

import static org.jfzr.feature.P12ProgressionMiscService.*;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12StockSaveBridge;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.social.community.SocialBody;

public final class AutoBattleForfeitAndReceiptRegression {
  private static final int KICK = 0x6162;
  private static final int POSITIONED = 0x2EC2;
  private static final int S2C_END_BATTLE = 0x29F0;
  private static final int S2C_GOLD_SYNC = 9317;
  private static final byte[] EMPTY = new byte[0];
  private static final String STAGE = "Stage_Alpha";
  private static final String CARD_A = "Card_Alpha";
  private static final String CARD_B = "Card_Beta";
  private static final String CARD_SEVEN = "Card_Seven";

  private AutoBattleForfeitAndReceiptRegression() {}

  public static void main(String[] args) throws Exception {
    Path work = Files.createTempDirectory("autobattle-forfeit-receipt-");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    try {
      Path resourceRoot = writeSyntheticCatalog(work.resolve("res"));
      System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
      verifyAsymmetricLockDisconnectForfeits(work.resolve("asymmetric.db"));
      verifyGuestDisconnectPreservesOwnerPendingReceipt(work.resolve("guest-disconnect.db"));
      verifyGuestLeavePreservesOwnerPendingReceipt(work.resolve("guest-leave.db"));
      verifyOwnerLeavePreservesGuestPendingReceipt(work.resolve("owner-leave.db"));
      verifyOwnerDisconnectPreservesGuestPendingReceipt(work.resolve("owner-disconnect.db"));
      verifyRouterPushesEndBattleToOnlineOpponent(work, work.resolve("router-push.db"));
      verifyKickAndReadyRejectedWhilePendingReceipt(work.resolve("kick-ready-guard.db"));
      verifySoftDeletedOwnerGhostRoomCleanup(work.resolve("deleted-owner-ghost.db"));
      verifyDeletedOwnerDoesNotSoftlockGuest(work.resolve("deleted-owner.db"));
      verifyPrematureEndBattleRejected(work.resolve("premature-end.db"));
      verifyFullRoundStateAndRoomListIsPlaying(work.resolve("is-playing.db"));
      verifyMultiRoundCostProgression(work.resolve("multi-round.db"), work.resolve("res-multi"));
      verifyTeleportToVillageCleanup(work.resolve("teleport.db"));
      verifyTeleportToVillageThenJoinNewRoomClearsStaleReceipt(work.resolve("cross-room-teleport-join.db"));
      verifyLeaveWithStaleReceiptThenCreateOwnRoomAllowsReady(work.resolve("cross-room-leave-create.db"));
      verifyDisconnectWithStaleReceiptAllowsClaimOrNewRoom(work.resolve("cross-room-disconnect.db"));
      verifyLegacyStaleReceiptRowDoesNotBlockOrHijackNewRoom(work.resolve("legacy-stale-receipt.db"));
      verifySingleStartNextRoundKeepsLockAndCards(work.resolve("single-next-leave.db"), false);
      verifySingleStartNextRoundKeepsLockAndCards(work.resolve("single-next-disconnect.db"), true);
      verifySingleStartNextRoundAllowsOpponentEndBattle(work.resolve("single-next-end.db"));
      verifyDuplicateStartNextRoundCannotAdvance(work.resolve("dup-next-round.db"));
      verifyRoundTwoCardSelectRemainsCombatLocked(work.resolve("round2-leave.db"), false);
      verifyRoundTwoCardSelectRemainsCombatLocked(work.resolve("round2-disconnect.db"), true);
      System.out.println("PASS: AutoBattleForfeitAndReceiptRegression (21/21 passed)");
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

  private static void verifyAsymmetricLockDisconnectForfeits(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      check("LOCKED".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner must be LOCKED");
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest must remain READY");

      AutoBattleRooms.onDisconnect(dao, 202);

      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='FORFEIT_DISCONNECT'")),
          "asymmetric lock disconnect must record forfeit battle log");
      int ownerRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201"));
      int guestRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202"));
      check(ownerRating > 1000, "owner ELO must increase on asymmetric disconnect forfeit");
      check(guestRating < 1000, "guest ELO must decrease on asymmetric disconnect forfeit");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guest seat must be removed");
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "owner seat must reset to WAITING after forfeit disconnect");
    }
  }

  private static void verifyGuestDisconnectPreservesOwnerPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsGuestLeavingOwnerPending(db, dao, owner, guest);

      AutoBattleRooms.onDisconnect(dao, 202);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guest seat must be removed");
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "guest disconnect must preserve owner SETTLED_PENDING state");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'")),
          "guest disconnect after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      assertOwnerReceiptClaimed(db, receipt);
    }
  }

  private static void verifyGuestLeavePreservesOwnerPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsGuestLeavingOwnerPending(db, dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "leaving guest seat must be removed");
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
          "guest leave must preserve owner SETTLED_PENDING state");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='forfeit'")),
          "guest leave after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      assertOwnerReceiptClaimed(db, receipt);
    }
  }

  private static void verifyOwnerLeavePreservesGuestPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      settleAsOwnerLeavingGuestPending(db, dao, owner, guest);

      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "owner leave must remove room");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "owner leave must cascade delete seats");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "owner leave must preserve guest pending receipt");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='forfeit'")),
          "owner leave after settlement must not write forfeit log");

      Map<String, Object> receipt = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, receipt, false);
      assertRejected(dao, guest, OP_AUTOBATTLE_END, EMPTY, "duplicate EndBattle after claim must fail");
    }
  }

  private static void verifyOwnerDisconnectPreservesGuestPendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      settleAsOwnerLeavingGuestPending(db, dao, owner, guest);

      AutoBattleRooms.onDisconnect(dao, 201);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "owner disconnect must remove room");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "owner disconnect must clear seats");
      check("0".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE seed_hex='FORFEIT_DISCONNECT'")),
          "owner disconnect after settlement must not write FORFEIT_DISCONNECT log");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "owner disconnect must preserve guest pending receipt");

      Map<String, Object> receipt = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, receipt, false);
      assertRejected(dao, guest, OP_AUTOBATTLE_END, EMPTY, "duplicate EndBattle after disconnect claim must fail");
    }
  }

  private static void verifyRouterPushesEndBattleToOnlineOpponent(Path work, Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      EmbeddedChannel ownerCh = new EmbeddedChannel();
      EmbeddedChannel guestCh = new EmbeddedChannel();
      Session owner = onlineActor(201, 2001L, "OwnerA", ownerCh);
      Session guest = onlineActor(202, 2002L, "GuestA", guestCh);
      try (GameContext ctx = openGameContext(work, db)) {
        ctx.sessions().add(owner);
        ctx.sessions().add(guest);
        preparePositionedBattle(dao, owner, guest);

        boolean handled = P12WaveRouter.tryHandle(ctx, owner, signed(OP_AUTOBATTLE_END, EMPTY));
        check(handled, "P12WaveRouter.tryHandle must handle owner OP_AUTOBATTLE_END");

        List<Packet> ownerFrames = drainPackets(ownerCh);
        List<Packet> guestFrames = drainPackets(guestCh);
        var route = P12BinaryWireCodec.route(OP_AUTOBATTLE_END);

        Packet ownerEnd = findPacket(ownerFrames, S2C_END_BATTLE);
        check(ownerEnd != null, "owner must receive 0x29F0 EndBattle reply");
        check(findPacket(ownerFrames, S2C_GOLD_SYNC) != null,
            "owner must receive gold sync packet (9317)");

        Packet guestEnd = findPacket(guestFrames, S2C_END_BATTLE);
        check(guestEnd != null, "online guest must immediately receive pushed 0x29F0 EndBattle");
        Map<String, Object> guestDecoded = P12BinaryWireCodec.decodeReply(route, guestEnd.body());
        check(((Number) guestDecoded.get("CurrentRound")).intValue() > 0,
            "pushed guest 0x29F0 must include CurrentRound > 0");
        check(Boolean.FALSE.equals(guestDecoded.get("IsRoomOwner")),
            "pushed guest 0x29F0 must set IsRoomOwner=false");
        check(findPacket(guestFrames, S2C_GOLD_SYNC) != null,
            "online guest must immediately receive gold sync packet (9317)");

        check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
            "pushing to online opponent must record only 1 battle log");
        check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
            "pushing to online opponent must consume guest p14_auto_pending_receipt");
        check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
            "guest seat must reset to WAITING after online push");
      } finally {
        P12WaveRouter.shutdownBatchEngine(db);
        ownerCh.finishAndReleaseAll();
        guestCh.finishAndReleaseAll();
      }
    }
  }

  private static void preparePositionedBattle(P12WaveStateDao dao, Session owner, Session guest) {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
  }

  private static void verifyKickAndReadyRejectedWhilePendingReceipt(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      String pendingState = settleAsOwnerLeavingGuestPending(db, dao, owner, guest);

      byte[] kickBody = new PacketWriter().bytes(RoleListBuilder.wstr("HeroGuest")).toByteArray();
      Map<String, Object> kickReply = applyRaw(dao, owner, KICK, kickBody);
      check(Integer.valueOf(1).equals(kickReply.get("Result")),
          "kick must be rejected with Result=1 while guest has pending receipt: " + kickReply);
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "rejected kick must keep guest pending state");

      Map<String, Object> readyReply = applyRaw(dao, guest, OP_AUTOBATTLE_READY, new byte[] {1});
      check(Integer.valueOf(1).equals(readyReply.get("Result")),
          "ChangeReadyState(true) must be rejected with Result=1 while pending receipt: " + readyReply);
      check(pendingState.equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "rejected ready(true) must not overwrite pending receipt");

      Map<String, Object> receipt = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, receipt, true);
    }
  }

  private static void verifySoftDeletedOwnerGhostRoomCleanup(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedExtraCharacter(db, 203, 2003L, "OwnerB", "HeroOwnerB");
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      Session ownerB = actor(203, 2003L, "OwnerB");

      // 场景 1：房主软删除后，访客调用 LeaveRoom 返回 Result=0 且幽灵席位清零
      createAndJoinReady(dao, owner, guest);
      softDeleteCharacter(db, 201);
      Map<String, Object> leaveReply = applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      check(Integer.valueOf(0).equals(leaveReply.get("Result")),
          "guest LeaveRoom on soft-deleted owner ghost room must return Result=0: " + leaveReply);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "ghost seats must be zero after LeaveRoom");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "ghost room must be deleted after LeaveRoom");

      // 场景 2：房主软删除后，访客直接调用 CreateRoom 自动清理幽灵房并建房成功
      restoreCharacter(db, 201);
      createAndJoinReady(dao, owner, guest);
      softDeleteCharacter(db, 201);
      Map<String, Object> created = applyOk(dao, guest, OP_AUTOBATTLE_CREATE, createRoomBody("GuestRoom"));
      check(((Number) created.get("RoomNumber")).intValue() > 0, "guest CreateRoom must succeed");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "guest must hold only the new room seat");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=201")),
          "deleted owner ghost seat must be cleared");
      applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);

      // 场景 3：房主软删除后，访客直接调用 JoinRoom 加入其他正常房间成功且无残余幽灵席位
      restoreCharacter(db, 201);
      createAndJoinReady(dao, owner, guest);
      int roomB = ((Number) applyOk(dao, ownerB, OP_AUTOBATTLE_CREATE, createRoomBody("RoomB"))
          .get("RoomNumber")).intValue();
      softDeleteCharacter(db, 201);
      byte[] joinB = new PacketWriter().u32(roomB).bytes(RoleListBuilder.wstr("")).toByteArray();
      applyOk(dao, guest, OP_AUTOBATTLE_JOIN, joinB);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=201")),
          "deleted owner ghost seat must be cleared on JoinRoom");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202 AND room_id=" + roomB)),
          "guest must join roomB cleanly");
    }
  }

  private static void verifyDeletedOwnerDoesNotSoftlockGuest(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = createAndJoin(dao, owner, guest);

      // (a) Soft-delete owner; guest KICK still rejects, guest LEAVE purges zombie room and projects LEFT.
      softDeleteCharacter(db, 201);
      assertRejected(dao, guest, KICK,
          new PacketWriter().bytes(RoleListBuilder.wstr("HeroOwner")).toByteArray(),
          "guest kick on deleted-owner room must still reject");

      Map<Integer, String> leaveChanges = applyOkChanges(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      check("LEFT".equals(leaveChanges.get(202)), "leave changes must project guest LEFT");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + roomId)),
          "zombie room must be deleted on guest leave");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "zombie seats must be cascaded on guest leave");
      check("LEFT".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=202")),
          "guest session must project LEFT after zombie room leave");

      // (b) Second scenario: soft-delete owner; guest OP_AUTOBATTLE_CREATE auto-unbinds and creates.
      restoreCharacter(db, 201);
      int zombieRoomId = createAndJoin(dao, owner, guest);
      softDeleteCharacter(db, 201);
      Map<String, Object> created = applyOk(dao, guest, OP_AUTOBATTLE_CREATE, createRoomBody("GuestRoom"));
      int newRoomId = ((Number) created.get("RoomNumber")).intValue();
      check(newRoomId > 0 && newRoomId != zombieRoomId, "guest must create a fresh room");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + zombieRoomId)),
          "zombie room must be deleted on guest create");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + newRoomId + " AND owner_id=202")),
          "guest new room must exist");
      check("ROOM_OPEN".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=202")),
          "guest session must project ROOM_OPEN after creating new room");

      // (c) Normal live-owner room remains protected by requireFree and normal leave.
      restoreCharacter(db, 201);
      applyOk(dao, owner, OP_AUTOBATTLE_JOIN,
          new PacketWriter().u32(newRoomId).bytes(RoleListBuilder.wstr("")).toByteArray());
      assertRejected(dao, owner, OP_AUTOBATTLE_CREATE, createRoomBody("Blocked"),
          "seated guest in live-owner room must still be rejected by requireFree");
      applyOk(dao, owner, OP_AUTOBATTLE_LEAVE, EMPTY);
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_room WHERE id=" + newRoomId)),
          "live-owner room must remain open after guest leaves");
    }
  }

  private static int createAndJoin(P12WaveStateDao dao, Session owner, Session guest) {
    Map<String, Object> created = applyOk(dao, owner, OP_AUTOBATTLE_CREATE, createRoomBody("Room"));
    int roomId = ((Number) created.get("RoomNumber")).intValue();
    check(roomId > 0, "room id must be positive");
    applyOk(dao, guest, OP_AUTOBATTLE_JOIN,
        new PacketWriter().u32(roomId).bytes(RoleListBuilder.wstr("")).toByteArray());
    return roomId;
  }

  private static String settleAsOwnerLeavingGuestPending(
      Database db, P12WaveStateDao dao, Session owner, Session guest) throws Exception {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
    Map<String, Object> ownerEnd = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
    check(Boolean.TRUE.equals(ownerEnd.get("IsRoomOwner")), "owner settlement reply IsRoomOwner");
    String pendingState = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202");
    check(pendingState.startsWith("SETTLED_PENDING:"),
        "guest must enter SETTLED_PENDING after owner settles, got: " + pendingState);
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
        "guest pending receipt row must exist");
    return pendingState;
  }

  private static void assertGuestReceiptClaimed(
      Database db, Map<String, Object> receipt, boolean expectSeatWaiting) throws Exception {
    check(!Boolean.TRUE.equals(receipt.get("zenith.suppressUnresolvedReply")),
        "claimed guest receipt must not trigger suppressUnresolvedReply: " + receipt);
    check(((Number) receipt.get("CurrentRound")).intValue() > 0, "guest receipt must include CurrentRound");
    check(receipt.get("WonTeamType") instanceof Number, "guest receipt must include WonTeamType");
    check(receipt.get("WonTeamPlayerId") instanceof String s && !s.isEmpty(),
        "guest receipt must include WonTeamPlayerId");
    check(Boolean.FALSE.equals(receipt.get("IsRoomOwner")), "guest receipt must set IsRoomOwner=false");
    check(Boolean.TRUE.equals(receipt.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
        "guest receipt must set STOCK_GOLD_SYNC_KEY=true");
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
        "claiming guest receipt must not duplicate battle log");
    check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
        "claimed guest pending receipt must be deleted");
    if (expectSeatWaiting) {
      check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guest seat must reset to WAITING when room still exists");
    }
  }

  private static String settleAsGuestLeavingOwnerPending(
      Database db, P12WaveStateDao dao, Session owner, Session guest) throws Exception {
    createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
    Map<String, Object> guestEnd = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
    check(Boolean.FALSE.equals(guestEnd.get("IsRoomOwner")), "guest settlement reply IsRoomOwner");
    String pendingState = scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201");
    check(pendingState.startsWith("SETTLED_PENDING:"),
        "owner must enter SETTLED_PENDING after guest settles, got: " + pendingState);
    return pendingState;
  }

  private static void verifyPrematureEndBattleRejected(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoinReady(dao, owner, guest);
      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyRejected(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check("0".equals(scalar(db,
          "SELECT count(*) FROM sqlite_master WHERE type='table' AND name='p14_auto_battle_log'")),
          "premature EndBattle before 0xD72B must not create or write p14_auto_battle_log");
    }
  }

  private static void verifyFullRoundStateAndRoomListIsPlaying(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      createAndJoinReady(dao, owner, guest);
      check(!roomListIsPlaying(dao, owner), "lobby room must report IsPlaying=0");

      applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      check(roomListIsPlaying(dao, owner), "room after 0xEB5B must report IsPlaying=1");

      applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, owner, POSITIONED, EMPTY);
      applyOk(dao, guest, POSITIONED, EMPTY);
      applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
      check(roomListIsPlaying(dao, owner), "room in BATTLE_ACTIVE must report IsPlaying=1");

      applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check(!roomListIsPlaying(dao, owner), "room reset to LOBBY after settlement must report IsPlaying=0");
      applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
          "settled match must record 1 battle log");
    }
  }

  private static void verifyMultiRoundCostProgression(Path dbPath, Path multiRoot) throws Exception {
    String prev = System.getProperty("jfzr.resourceRoot");
    try {
      writeMultiRoundCatalog(multiRoot);
      System.setProperty("jfzr.resourceRoot", multiRoot.toString());
      try (Database db = openDatabase(dbPath)) {
        P12WaveStateDao dao = new P12WaveStateDao(db);
        Session owner = actor(201, 2001L, "OwnerA");
        Session guest = actor(202, 2002L, "GuestA");
        createAndJoinReady(dao, owner, guest);
        applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
        applyRejected(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_SEVEN, true));

        applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
        applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
        applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
        applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
        applyOk(dao, owner, POSITIONED, EMPTY);
        applyOk(dao, guest, POSITIONED, EMPTY);
        applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
        applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
        check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
            "single-side StartNextRound must keep round_no at 1");
        applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
        check("2".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
            "both-side StartNextRound must increment round_no to 2");

        Map<String, Object> round2Select = applyOk(
            dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_SEVEN, true));
        check(Boolean.TRUE.equals(round2Select.get("Result")),
            "round 2 must allow selecting 7-cost card");
        applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
        applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
        applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
        applyOk(dao, owner, POSITIONED, EMPTY);
        applyOk(dao, guest, POSITIONED, EMPTY);
        applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
        applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
        check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room LIMIT 1")),
            "EndBattle must reset round_no to 1");
      }
    } finally {
      System.setProperty("jfzr.resourceRoot", prev);
    }
  }

  private static void verifyTeleportToVillageCleanup(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      applyRejected(dao, owner, OP_AUTOBATTLE_TELEPORT_VILLAGE, EMPTY);
      createAndJoinReady(dao, owner, guest);
      Map<String, Object> teleported = applyOk(dao, owner, OP_AUTOBATTLE_TELEPORT_VILLAGE, EMPTY);
      check(Integer.valueOf(0).equals(teleported.get("Result")),
          "TeleportToVillage must return Result=0");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_room")),
          "TeleportToVillage by owner must leave 0 rooms");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat")),
          "TeleportToVillage by owner must leave 0 seats");
    }
  }

  private static void verifyTeleportToVillageThenJoinNewRoomClearsStaleReceipt(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedExtraCharacter(db, 203, 2003L, "OwnerC", "HeroOwnerC");
      Session ownerA = actor(201, 2001L, "OwnerA");
      Session guestB = actor(202, 2002L, "GuestA");
      Session ownerC = actor(203, 2003L, "OwnerC");

      settleAsOwnerLeavingGuestPending(db, dao, ownerA, guestB);

      Map<String, Object> teleported = applyOk(dao, guestB, OP_AUTOBATTLE_TELEPORT_VILLAGE, EMPTY);
      check(Integer.valueOf(0).equals(teleported.get("Result")),
          "guest TeleportToVillage must return Result=0: " + teleported);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "guest seat must be removed after TeleportToVillage");

      int room2 = ((Number) applyOk(dao, ownerC, OP_AUTOBATTLE_CREATE, createRoomBody("RoomC"))
          .get("RoomNumber")).intValue();
      byte[] joinRoom2 = new PacketWriter().u32(room2).bytes(RoleListBuilder.wstr("")).toByteArray();
      applyOk(dao, guestB, OP_AUTOBATTLE_JOIN, joinRoom2);

      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "joining new room must clear stale pending receipt for guestB");

      applyOk(dao, guestB, OP_AUTOBATTLE_READY, new byte[] {1});
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guestB ChangeReadyState(true) in new room must succeed");

      byte[] kickGuestB = new PacketWriter().bytes(RoleListBuilder.wstr("HeroGuest")).toByteArray();
      applyOk(dao, ownerC, KICK, kickGuestB);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "ownerC KickPlayer on guestB in new room must succeed");
    }
  }

  private static void verifyLeaveWithStaleReceiptThenCreateOwnRoomAllowsReady(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedExtraCharacter(db, 203, 2003L, "GuestC", "HeroGuestC");
      Session ownerA = actor(201, 2001L, "OwnerA");
      Session guestB = actor(202, 2002L, "GuestA");
      Session guestC = actor(203, 2003L, "GuestC");

      settleAsOwnerLeavingGuestPending(db, dao, ownerA, guestB);
      applyOk(dao, guestB, OP_AUTOBATTLE_LEAVE, EMPTY);

      int room3 = ((Number) applyOk(dao, guestB, OP_AUTOBATTLE_CREATE, createRoomBody("GuestOwnRoom"))
          .get("RoomNumber")).intValue();
      check(room3 > 0, "guestB creating own room3 must succeed");
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "creating new room must clear stale pending receipt for guestB");

      byte[] joinRoom3 = new PacketWriter().u32(room3).bytes(RoleListBuilder.wstr("")).toByteArray();
      applyOk(dao, guestC, OP_AUTOBATTLE_JOIN, joinRoom3);

      applyOk(dao, guestB, OP_AUTOBATTLE_READY, new byte[] {1});
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guestB ChangeReadyState(true) in own room3 must succeed");
    }
  }

  private static void verifyDisconnectWithStaleReceiptAllowsClaimOrNewRoom(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedExtraCharacter(db, 203, 2003L, "OwnerC", "HeroOwnerC");
      Session ownerA = actor(201, 2001L, "OwnerA");
      Session guestB = actor(202, 2002L, "GuestA");
      Session ownerC = actor(203, 2003L, "OwnerC");

      // 子场景 1：断线后未进新房直接调用 EndBattle 仍可补领回执
      settleAsOwnerLeavingGuestPending(db, dao, ownerA, guestB);
      AutoBattleRooms.onDisconnect(dao, 202);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "disconnected guestB seat must be removed");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "disconnect must keep guestB pending receipt until claimed or entering a new room");
      Map<String, Object> claimed = applyOk(dao, guestB, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, claimed, false);

      // 清理旧房主房间以便进行子场景 2
      applyOk(dao, ownerA, OP_AUTOBATTLE_LEAVE, EMPTY);

      // 子场景 2：断线后不领回执直接加入新房，旧回执被清理且准备与踢人均成功
      settleAsOwnerLeavingGuestPending(db, dao, ownerA, guestB);
      AutoBattleRooms.onDisconnect(dao, 202);
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "guestB must hold pending receipt right after disconnect");

      int roomC = ((Number) applyOk(dao, ownerC, OP_AUTOBATTLE_CREATE, createRoomBody("RoomAfterDC"))
          .get("RoomNumber")).intValue();
      byte[] joinRoomC = new PacketWriter().u32(roomC).bytes(RoleListBuilder.wstr("")).toByteArray();
      applyOk(dao, guestB, OP_AUTOBATTLE_JOIN, joinRoomC);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "joining new room after disconnect must clear stale pending receipt");

      applyOk(dao, guestB, OP_AUTOBATTLE_READY, new byte[] {1});
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "guestB ready in new room after disconnect must succeed");

      byte[] kickGuestB = new PacketWriter().bytes(RoleListBuilder.wstr("HeroGuest")).toByteArray();
      applyOk(dao, ownerC, KICK, kickGuestB);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "ownerC kick on guestB in new room after disconnect must succeed");
    }
  }

  private static void verifyLegacyStaleReceiptRowDoesNotBlockOrHijackNewRoom(Path dbPath)
      throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      seedExtraCharacter(db, 203, 2003L, "OwnerC", "HeroOwnerC");
      Session guestB = actor(202, 2002L, "GuestA");
      Session ownerC = actor(203, 2003L, "OwnerC");

      int room2 = ((Number) applyOk(dao, ownerC, OP_AUTOBATTLE_CREATE, createRoomBody("LegacyRoom2"))
          .get("RoomNumber")).intValue();
      byte[] joinRoom2 = new PacketWriter().u32(room2).bytes(RoleListBuilder.wstr("")).toByteArray();
      applyOk(dao, guestB, OP_AUTOBATTLE_JOIN, joinRoom2);

      // 手工注入历史遗留旧房（room_id=999）待领回执脏行
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        AutoBattleRooms.ensureBattleSchema(conn);
        st.execute("INSERT INTO p14_auto_pending_receipt(character_id,battle_id,room_id,is_owner,created_at)"
            + " VALUES(202,999,999,0,1700000000000)");
      }

      // 脏行不应拦截当前房间准备与踢人
      applyOk(dao, guestB, OP_AUTOBATTLE_READY, new byte[] {1});
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "legacy stale room_id=999 receipt must not block ChangeReadyState(true) in room2");

      byte[] kickGuestB = new PacketWriter().bytes(RoleListBuilder.wstr("HeroGuest")).toByteArray();
      applyOk(dao, ownerC, KICK, kickGuestB);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_seat WHERE character_id=202")),
          "legacy stale room_id=999 receipt must not block KickPlayer in room2");

      // 重新进房并再次注入 room_id=999 脏行，验证选牌、对局与 EndBattle 不会被旧行阻断或误领
      applyOk(dao, guestB, OP_AUTOBATTLE_JOIN, joinRoom2);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("INSERT OR REPLACE INTO p14_auto_pending_receipt(character_id,battle_id,room_id,is_owner,created_at)"
            + " VALUES(202,999,999,0,1700000000000)");
      }
      applyOk(dao, ownerC, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, guestB, OP_AUTOBATTLE_READY, new byte[] {1});
      applyOk(dao, ownerC, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
      applyOk(dao, ownerC, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
      applyOk(dao, guestB, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
      applyOk(dao, ownerC, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, guestB, OP_AUTOBATTLE_FINISH, EMPTY);
      applyOk(dao, ownerC, POSITIONED, EMPTY);
      applyOk(dao, guestB, POSITIONED, EMPTY);
      applyOk(dao, ownerC, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);

      Map<String, Object> endReply = applyOk(dao, guestB, OP_AUTOBATTLE_END, EMPTY);
      check(Boolean.FALSE.equals(endReply.get("IsRoomOwner")),
          "guestB EndBattle in room2 must settle current room, got: " + endReply);
      check(((Number) endReply.get("CurrentRound")).intValue() > 0,
          "guestB EndBattle in room2 must return valid CurrentRound: " + endReply);
      check("0".equals(scalar(db, "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=202")),
          "stale room_id=999 receipt for guestB must be deleted during EndBattle");
      check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + room2)),
          "room2 must be settled normally into p14_auto_battle_log");
      check("1".equals(scalar(db,
              "SELECT count(*) FROM p14_auto_pending_receipt WHERE character_id=203 AND room_id=" + room2)),
          "ownerC must receive pending receipt for room2");
    }
  }

  private static void verifySingleStartNextRoundKeepsLockAndCards(
      Path dbPath, boolean disconnect) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterBattleActive(dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId)),
          "单方 0xD121 不得推进 round_no");
      check("BATTLE_ACTIVE".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "单方 0xD121 必须维持 BATTLE_ACTIVE");
      check("NEXT_ROUND_READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "单方 0xD121 后调用方应进入 NEXT_ROUND_READY");
      check(Integer.parseInt(scalar(db, "SELECT count(*) FROM p14_auto_card WHERE character_id=201")) > 0
          && Integer.parseInt(scalar(db, "SELECT count(*) FROM p14_auto_card WHERE character_id=202")) > 0,
          "单方 0xD121 不得清空双方卡牌");

      if (disconnect) {
        AutoBattleRooms.onDisconnect(dao, 202);
      } else {
        applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      }
      String expectedSeed = disconnect ? "FORFEIT_DISCONNECT" : "forfeit";
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='" + expectedSeed + "'")),
          "单方 0xD121 后逃跑/断线必须写入判负战报");
      int ownerRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201"));
      int guestRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202"));
      check(ownerRating > 1000 && guestRating < 1000,
          "单方 0xD121 后逃跑/断线必须触发 Elo 奖惩");
    }
  }

  private static void verifySingleStartNextRoundAllowsOpponentEndBattle(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterBattleActive(dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      Map<String, Object> ownerEnd = applyOk(dao, owner, OP_AUTOBATTLE_END, EMPTY);
      check(Boolean.TRUE.equals(ownerEnd.get("IsRoomOwner")),
          "对手在对方单方 0xD121 后仍应正常结算 EndBattle");
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND seed_hex NOT IN ('forfeit','FORFEIT_DISCONNECT')")),
          "应正常落库 1 条权威结算战报");
      check("LOBBY".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "结算后房间应回到 LOBBY");
      Map<String, Object> guestReceipt = applyOk(dao, guest, OP_AUTOBATTLE_END, EMPTY);
      assertGuestReceiptClaimed(db, guestReceipt, true);
    }
  }

  private static void verifyDuplicateStartNextRoundCannotAdvance(Path dbPath) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterBattleActive(dao, owner, guest);

      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyRejected(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      check("1".equals(scalar(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId)),
          "单方连发两次 0xD121 不得推进 round_no");
      check("BATTLE_ACTIVE".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "单方连发两次 0xD121 必须维持 BATTLE_ACTIVE");
      check("2".equals(scalar(db, "SELECT count(*) FROM p14_auto_card")),
          "单方连发两次 0xD121 不得清空卡牌");
    }
  }

  private static void verifyRoundTwoCardSelectRemainsCombatLocked(
      Path dbPath, boolean disconnect) throws Exception {
    try (Database db = openDatabase(dbPath)) {
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session owner = actor(201, 2001L, "OwnerA");
      Session guest = actor(202, 2002L, "GuestA");
      int roomId = enterBattleActive(dao, owner, guest);

      applyOk(dao, owner, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      applyOk(dao, guest, OP_AUTOBATTLE_START_NEXT_ROUND, EMPTY);
      check("2".equals(scalar(db, "SELECT round_no FROM p14_auto_room WHERE id=" + roomId)),
          "双方确认 0xD121 后 round_no 应为 2");
      check("CARD_SELECT".equals(scalar(db, "SELECT phase FROM p14_auto_room WHERE id=" + roomId)),
          "双方确认 0xD121 后 phase 应为 CARD_SELECT");
      check("READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201"))
          && "READY".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=202")),
          "进入第 2 回合后双方座位应重置为 READY");

      byte[] kickBody = new PacketWriter().bytes(RoleListBuilder.wstr("HeroGuest")).toByteArray();
      assertRejected(dao, owner, KICK, kickBody, "第 2 回合选卡期应拒绝房主踢人");
      assertRejected(dao, guest, OP_AUTOBATTLE_READY, new byte[] {0}, "第 2 回合选卡期应拒绝取消准备");

      if (disconnect) {
        AutoBattleRooms.onDisconnect(dao, 202);
      } else {
        applyOk(dao, guest, OP_AUTOBATTLE_LEAVE, EMPTY);
      }
      String expectedSeed = disconnect ? "FORFEIT_DISCONNECT" : "forfeit";
      check("1".equals(scalar(db,
          "SELECT count(*) FROM p14_auto_battle_log WHERE room_id=" + roomId
              + " AND winner_id=201 AND loser_id=202 AND seed_hex='" + expectedSeed + "'")),
          "第 2 回合选卡期离房/断线必须触发判负");
      int ownerRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=201"));
      int guestRating = Integer.parseInt(scalar(db, "SELECT rating FROM p14_auto_rating WHERE character_id=202"));
      check(ownerRating > 1000 && guestRating < 1000,
          "第 2 回合选卡期离房/断线必须触发 Elo 奖惩");
    }
  }

  private static int enterBattleActive(P12WaveStateDao dao, Session owner, Session guest) {
    int roomId = createAndJoinReady(dao, owner, guest);
    applyOk(dao, owner, OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_A, true));
    applyOk(dao, guest, OP_AUTOBATTLE_SELECT_CARD, cardBody(CARD_B, true));
    applyOk(dao, owner, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, guest, OP_AUTOBATTLE_FINISH, EMPTY);
    applyOk(dao, owner, POSITIONED, EMPTY);
    applyOk(dao, guest, POSITIONED, EMPTY);
    applyOk(dao, owner, OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED, EMPTY);
    return roomId;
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

  private static void applyRejected(P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0 || Boolean.FALSE.equals(result);
    check(rejected, "expected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
  }

  private static void writeMultiRoundCatalog(Path root) throws Exception {
    Path dir = root.resolve("Common/Database");
    Files.createDirectories(dir);
    String xml = """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value='%s'/><value><NpcId value='NpcA'/><AttackType value='MELEE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcB'/><AttackType value='RANGE'/><BattleCost value='3'/></value></item>
            <item><key value='%s'/><value><NpcId value='NpcC'/><AttackType value='MELEE'/><BattleCost value='7'/></value></item>
          </Cards>
          <Stages>
            <item><key value='%s'/><value><RedTeam/><BlueTeam/></value></item>
          </Stages>
          <MaxCardCostInRounds>
            <item><key value='1'/><value value='5'/></item>
            <item><key value='2'/><value value='9'/></item>
          </MaxCardCostInRounds>
          <PositionTableWidth value='8'/><PositionTableHeight value='3'/><MaxSelectableCardsCount value='5'/>
          <StartingBattleCost value='15'/><RandomStageId value='Random'/>
        </AutoBattleInfo></allm>
        """.formatted(CARD_A, CARD_B, CARD_SEVEN, STAGE);
    Files.writeString(dir.resolve("AutoBattleInfo.xml"), xml);
  }

  private static void assertOwnerReceiptClaimed(Database db, Map<String, Object> receipt) throws Exception {
    check(((Number) receipt.get("CurrentRound")).intValue() > 0, "claimed receipt must include CurrentRound");
    check(Boolean.TRUE.equals(receipt.get("IsRoomOwner")), "claimed receipt must set IsRoomOwner=true");
    check("1".equals(scalar(db, "SELECT count(*) FROM p14_auto_battle_log")),
        "claiming pending receipt must not duplicate battle log");
    check("WAITING".equals(scalar(db, "SELECT state FROM p14_auto_seat WHERE character_id=201")),
        "owner seat must reset to WAITING after claiming receipt");
    check("ROOM_OPEN".equals(scalar(db, "SELECT status FROM p12_autobattle_session WHERE character_id=201")),
        "owner session must project ROOM_OPEN after claiming receipt");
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

  private static byte[] createRoomBody(String title) {
    return new PacketWriter()
        .bytes(RoleListBuilder.wstr(title)).u32(0)
        .bytes(RoleListBuilder.wstr("")).bytes(RoleListBuilder.wstr(STAGE)).toByteArray();
  }

  private static Map<String, Object> applyRaw(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    return reply;
  }

  private static Map<Integer, String> applyOkChanges(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = new HashMap<>();
    Map<Integer, String> changes =
        AutoBattleRooms.apply(dao, session.characterId(), session, new Packet(opcode, body), reply);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result);
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return changes;
  }

  private static void assertRejected(
      P12WaveStateDao dao, Session session, int opcode, byte[] body, String message) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result);
    check(rejected, message + ": " + reply);
  }

  private static Map<String, Object> applyOk(
      P12WaveStateDao dao, Session session, int opcode, byte[] body) {
    Map<String, Object> reply = applyRaw(dao, session, opcode, body);
    Object result = reply.get("Result");
    boolean rejected = result instanceof Number n && n.intValue() != 0
        || Boolean.FALSE.equals(result);
    check(!rejected, "unexpected rejection for opcode 0x" + Integer.toHexString(opcode) + ": " + reply);
    return reply;
  }

  private static void seedExtraCharacter(
      Database db, int charId, long accountId, String login, String name) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("INSERT INTO account(id,login) VALUES(" + accountId + ",'" + login + "')");
      st.execute("INSERT INTO game_character(id,account_id,slot_index,name,level) VALUES("
          + charId + "," + accountId + ",0,'" + name + "',50)");
    }
  }

  private static void softDeleteCharacter(Database db, int charId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at=1700000000000 WHERE id=" + charId);
    }
  }

  private static void restoreCharacter(Database db, int charId) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE game_character SET delete_at=NULL WHERE id=" + charId);
    }
  }

  private static Session actor(int characterId, long accountId, String login) {
    Session session = new Session("test-" + characterId, null, null);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static Session onlineActor(
      int characterId, long accountId, String login, EmbeddedChannel channel) {
    Session session = new Session("online-" + characterId, channel, Stage.GAME);
    session.characterId(characterId);
    session.accountId(accountId);
    session.account(login);
    session.playerSerial(characterId + 1000);
    return session;
  }

  private static GameContext openGameContext(Path dir, Database db) throws Exception {
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dir.resolve("ctx.db").toString());
    try {
      ServerConfig config = ServerConfig.load();
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            byte[] body = Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len);
            out.add(new Packet(op, body));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  private static Packet findPacket(List<Packet> packets, int opcode) {
    for (Packet packet : packets) {
      if (packet.opcode() == opcode) {
        return packet;
      }
    }
    return null;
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
          <MaxCardCostInRounds><item><key value='1'/><value value='9'/></item></MaxCardCostInRounds>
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

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }
}
