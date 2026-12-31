// 【模块职责】复现 PartyMiniGameService.processTimeouts 超时结算丢包缺陷并验证 L071_MiniGameTimeoutPublishGuard 原子发布契约。
// 【上游入口与下游输出】独立 Java 主入口运行；使用临时 SQLite 与 EmbeddedChannel 校验生产丢包现象及守卫编排后的完整下发。
// 【线程模型与不变量】每次运行使用独立临时库并固定时钟，finally 中恢复 PartyMiniGameBroadcaster 发包器与服务时钟。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 L071_MiniGameTimeoutPublishGuard 或超时结算逻辑后必须复跑本回归测试。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.pvp.PartyMiniGameBroadcaster;
import org.jfzr.pvp.PartyMiniGameService;
import org.jfzr.pvp.PartyMiniGameService.EndStageResult;
import org.jfzr.pvp.PartyMiniGameService.PlayerFinalRow;
import org.jfzr.pvp.PartyMiniGameService.TimeoutSweepResult;
import org.jfzr.redteam.guards.L071_MiniGameTimeoutPublishGuard;
import org.jfzr.redteam.guards.L071_MiniGameTimeoutPublishGuard.DeliverySummary;
import org.jfzr.redteam.guards.L071_MiniGameTimeoutPublishGuard.PublishResult;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L071_MiniGameTimeoutTest {
  private static int passed;

  private L071_MiniGameTimeoutTest() {}

  private record DeliveredFrame(int characterId, int playerSerial, int opcode) {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l071-mg-timeout-test-");
    Path dbPath = tempDir.resolve("l071_timeout.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      seedCharacters(db, new int[] {1001, 1002, 2001, 2002});
      P12WaveStateDao dao = new P12WaveStateDao(db);

      testReproduceProductionProcessTimeoutsPacketDrop(dao);
      testGuardDeliversStageAndEndFramesToHostAndMember(dao);
      testSettleAndClearInOrderContracts();

      System.out.println("PASS: L071_MiniGameTimeoutTest (" + passed + " checks)");
    } finally {
      PartyMiniGameBroadcaster.resetPacketSender();
      PartyMiniGameService.resetClock();
      deleteTree(tempDir);
    }
  }

  /**
   * 复现当前生产 PartyMiniGameService.processTimeouts（L1690-1694）丢包现象：
   * processTimeouts 先执行 unregisterPlayerSerial 与 clearRoom，再调用 publishTimeoutSettledMatch，
   * 导致 publishTimeoutSettledMatch 内二次 clearRoom 拿到空集合，房主与队员均收不到
   * S2C_END_EVENT_STAGE 与 S2C_END 帧。
   */
  private static void testReproduceProductionProcessTimeoutsPacketDrop(P12WaveStateDao dao) {
    long startAt = 1_000_000L;
    long matchId = startTwoPlayerMatch(dao, 1001, "Host1001", 1002, "Member1002", startAt);
    EmbeddedChannel hostCh = new EmbeddedChannel();
    EmbeddedChannel memberCh = new EmbeddedChannel();
    try {
      Session hostSession = createSession(hostCh, 1001, "Host1001", 91001);
      Session memberSession = createSession(memberCh, 1002, "Member1002", 91002);
      PartyMiniGameBroadcaster.register(matchId, 1001, hostSession);
      PartyMiniGameBroadcaster.register(matchId, 1002, memberSession);
      check(PartyMiniGameBroadcaster.roomSessionCount(matchId) == 2,
          "both host and member registered before timeout sweep");

      List<DeliveredFrame> delivered = new CopyOnWriteArrayList<>();
      PartyMiniGameBroadcaster.setPacketSender((session, pkt) ->
          delivered.add(new DeliveredFrame(
              session.characterId(), session.playerSerial(), pkt.opcode())));

      TimeoutSweepResult sweep = PartyMiniGameService.processTimeouts(
          dao, startAt + (PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 5L) * 1000L);
      check(sweep.matchesSettled() == 1,
          "production processTimeouts settled 1 timed-out match");
      check("ENDED".equals(queryMatchState(dao, matchId)),
          "match state transitioned to ENDED in SQLite");
      check(!PartyMiniGameBroadcaster.hasRoom(matchId),
          "broadcaster room was cleared during processTimeouts");

      List<Integer> hostOpcodes = opcodesFor(delivered, 1001);
      List<Integer> memberOpcodes = opcodesFor(delivered, 1002);
      check(hostOpcodes.isEmpty(),
          "reproduced bug: host received 0 settlement frames from production processTimeouts, got "
              + hostOpcodes);
      check(memberOpcodes.isEmpty(),
          "reproduced bug: member received 0 settlement frames from production processTimeouts, got "
              + memberOpcodes);
    } finally {
      PartyMiniGameBroadcaster.clearRoom(matchId);
      PartyMiniGameBroadcaster.resetPacketSender();
      hostCh.finishAndReleaseAll();
      memberCh.finishAndReleaseAll();
    }
  }

  /**
   * 验证经 L071_MiniGameTimeoutPublishGuard 编排后：
   * 1. 构造 S2C_END_EVENT_STAGE 期间 MATCH_PLAYER_SERIALS 与房间映射均未被提前清空；
   * 2. 房主与队员均按序稳定收到 S2C_END_EVENT_STAGE 与 S2C_END 帧；
   * 3. 广播完成后房间映射与 MATCH_PLAYER_SERIALS 均被彻底注销。
   */
  private static void testGuardDeliversStageAndEndFramesToHostAndMember(P12WaveStateDao dao) {
    long startAt = 2_000_000L;
    long matchId = startTwoPlayerMatch(dao, 2001, "Host2001", 2002, "Member2002", startAt);
    EndStageResult settled = PartyMiniGameService.endEventStage(
        dao, matchId, 0, startAt + (PartyMiniGameService.DEFAULT_TIME_LIMIT_SEC + 5L) * 1000L);
    check(settled.newlySettled(), "match settled for guarded publish verification");

    EmbeddedChannel hostCh = new EmbeddedChannel();
    EmbeddedChannel memberCh = new EmbeddedChannel();
    try {
      Session hostSession = createSession(hostCh, 2001, "Host2001", 92001);
      Session memberSession = createSession(memberCh, 2002, "Member2002", 92002);
      PartyMiniGameBroadcaster.register(matchId, 2001, hostSession);
      PartyMiniGameBroadcaster.register(matchId, 2002, memberSession);

      Map<Long, Map<Integer, Integer>> serialRegistry = new ConcurrentHashMap<>();
      serialRegistry.put(matchId, new ConcurrentHashMap<>(Map.of(2001, 92001, 2002, 92002)));

      List<DeliveredFrame> delivered = new CopyOnWriteArrayList<>();
      PartyMiniGameBroadcaster.setPacketSender((session, pkt) ->
          delivered.add(new DeliveredFrame(
              session.characterId(), session.playerSerial(), pkt.opcode())));

      List<String> phaseLog = new ArrayList<>();
      DeliverySummary summary = L071_MiniGameTimeoutPublishGuard.publishTimeoutFramesAndClear(
          matchId,
          id -> {
            phaseLog.add("BUILD_AND_BROADCAST");
            check(PartyMiniGameBroadcaster.hasRoom(id),
                "room mapping must remain intact while encoding settlement frames");
            Map<Integer, Integer> serials = serialRegistry.get(id);
            check(serials != null
                    && Integer.valueOf(92001).equals(serials.get(2001))
                    && Integer.valueOf(92002).equals(serials.get(2002)),
                "MATCH_PLAYER_SERIALS must remain intact while encoding rank payload");
            Packet stageReply = encodeEndStagePacket(settled.rankings(), serials);
            Packet endPush = PartyMiniGameBroadcaster.encodeEnd(
                PartyMiniGameBroadcaster.END_TYPE_NORMAL);
            return List.of(stageReply, endPush);
          },
          id -> {
            phaseLog.add("UNREGISTER_SERIALS");
            serialRegistry.remove(id);
          });

      List<Integer> expectedOrder = List.of(
          PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE,
          PartyMiniGameBroadcaster.S2C_END);
      check(expectedOrder.equals(opcodesFor(delivered, 2001)),
          "host received S2C_END_EVENT_STAGE then S2C_END, got " + opcodesFor(delivered, 2001));
      check(expectedOrder.equals(opcodesFor(delivered, 2002)),
          "member received S2C_END_EVENT_STAGE then S2C_END, got " + opcodesFor(delivered, 2002));
      check(summary.recipientCount() == 2
              && summary.frameCount() == 2
              && summary.deliveredPackets() == 4,
          "delivery summary matches 2 recipients x 2 frames = 4 packets: " + summary);
      check(summary.roomCleared() && summary.serialsCleared(),
          "summary confirms room and serials cleared: " + summary);
      check(!PartyMiniGameBroadcaster.hasRoom(matchId),
          "broadcaster room is cleared after guarded publish");
      check(!serialRegistry.containsKey(matchId),
          "MATCH_PLAYER_SERIALS is unregistered after guarded publish");
      check(List.of("BUILD_AND_BROADCAST", "UNREGISTER_SERIALS").equals(phaseLog),
          "serial cleanup executed strictly after frame build and broadcast: " + phaseLog);
    } finally {
      PartyMiniGameBroadcaster.clearRoom(matchId);
      PartyMiniGameBroadcaster.resetPacketSender();
      hostCh.finishAndReleaseAll();
      memberCh.finishAndReleaseAll();
    }
  }

  private static void testSettleAndClearInOrderContracts() {
    // 1. 无效 matchId 拒绝执行
    AtomicBoolean touched = new AtomicBoolean(false);
    PublishResult invalid = L071_MiniGameTimeoutPublishGuard.settleAndClearInOrder(
        0L, id -> touched.set(true), id -> touched.set(true));
    check(!invalid.executed() && !touched.get(), "matchId <= 0 is ignored fail-closed");

    // 2. 正常顺序：先 publisher 后 cleaner
    List<String> order = new ArrayList<>();
    PublishResult ok = L071_MiniGameTimeoutPublishGuard.settleAndClearInOrder(
        77L, () -> order.add("PUBLISH"), () -> order.add("CLEAN"));
    check(ok.executed() && ok.published() && ok.cleaned(), "normal execution reports full success");
    check(List.of("PUBLISH", "CLEAN").equals(order), "strict PUBLISH -> CLEAN order: " + order);

    // 3. publisher 抛异常时仍必须执行 cleaner，防止房间与序列号映射泄漏
    AtomicBoolean cleanedOnFailure = new AtomicBoolean(false);
    boolean caught = false;
    try {
      L071_MiniGameTimeoutPublishGuard.settleAndClearInOrder(
          88L,
          id -> {
            throw new IllegalStateException("simulated publish failure");
          },
          id -> cleanedOnFailure.set(true));
    } catch (IllegalStateException expected) {
      caught = true;
    }
    check(caught && cleanedOnFailure.get(),
        "cleaner still executes in finally when publisher throws");

    // 4. publisher 与 cleaner 同时抛异常时保留 suppressed 异常不吞错
    boolean suppressedPreserved = false;
    try {
      L071_MiniGameTimeoutPublishGuard.settleAndClearInOrder(
          89L,
          id -> {
            throw new IllegalStateException("publish boom");
          },
          id -> {
            throw new IllegalArgumentException("clean boom");
          });
    } catch (IllegalStateException ex) {
      suppressedPreserved = ex.getSuppressed().length == 1
          && ex.getSuppressed()[0] instanceof IllegalArgumentException;
    }
    check(suppressedPreserved, "cleaner failure is preserved as suppressed on publish failure");
  }

  private static long startTwoPlayerMatch(
      P12WaveStateDao dao,
      int hostId,
      String hostName,
      int memberId,
      String memberName,
      long startAt) {
    long matchId = PartyMiniGameService.autoMatch(dao, hostId, hostName, 1);
    long joinedId = PartyMiniGameService.autoMatch(dao, memberId, memberName, 1);
    check(matchId > 0L && joinedId == matchId, "two players joined same match " + matchId);
    check(PartyMiniGameService.setReady(dao, matchId, hostId, true), "host ready");
    check(PartyMiniGameService.setReady(dao, matchId, memberId, true), "member ready");
    check(PartyMiniGameService.startMatch(dao, matchId, hostId, startAt), "match started");
    return matchId;
  }

  private static Packet encodeEndStagePacket(
      List<PlayerFinalRow> rankings, Map<Integer, Integer> serials) {
    List<byte[]> items = new ArrayList<>();
    for (PlayerFinalRow row : rankings) {
      int serial = serials.getOrDefault(row.characterId(), row.characterId());
      byte[] encoded = new PacketWriter()
          .u32(row.rank())
          .u32(serial)
          .u32(row.score())
          .u64(row.lapTimeMs())
          .u64(row.rewardGold())
          .toByteArray();
      items.add(encoded);
    }
    Map<String, Object> stageFields = new LinkedHashMap<>();
    stageFields.put("Rank", ContainerPayload.arrayOf(items, PartyMiniGameService.RANK_ENTRY_TYPE16));
    stageFields.put("IsFinalSector", true);
    return P12BinaryWireCodec.encodeS2c(PartyMiniGameBroadcaster.S2C_END_EVENT_STAGE, stageFields);
  }

  private static Session createSession(
      EmbeddedChannel channel, int characterId, String account, int playerSerial) {
    Session session = new Session("l071-" + characterId, channel, Stage.GAME);
    session.account(account);
    session.characterId(characterId);
    session.playerSerial(playerSerial);
    return session;
  }

  private static List<Integer> opcodesFor(List<DeliveredFrame> frames, int characterId) {
    List<Integer> opcodes = new ArrayList<>();
    for (DeliveredFrame frame : frames) {
      if (frame.characterId() == characterId) {
        opcodes.add(frame.opcode());
      }
    }
    return opcodes;
  }

  private static void seedCharacters(Database db, int[] charIds) throws Exception {
    try (Connection conn = db.open()) {
      for (int id : charIds) {
        long accountId = 71_000L + id;
        try (PreparedStatement acc = conn.prepareStatement(
            "INSERT OR IGNORE INTO account(id, login) VALUES(?,?)")) {
          acc.setLong(1, accountId);
          acc.setString(2, "l071_acct_" + id);
          acc.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
            "INSERT OR IGNORE INTO game_character(id, account_id, slot_index, name, class_id, gold, dia) "
                + "VALUES(?,?,0,?,1,0,0)")) {
          ps.setInt(1, id);
          ps.setLong(2, accountId);
          ps.setString(3, "L071Hero_" + id);
          ps.executeUpdate();
        }
      }
    }
  }

  private static String queryMatchState(P12WaveStateDao dao, long matchId) {
    return dao.runAtomic(false, conn -> {
      try (Statement st = conn.createStatement();
          ResultSet rs = st.executeQuery(
              "SELECT state FROM minigame_match WHERE match_id=" + matchId)) {
        return rs.next() ? rs.getString(1) : "";
      }
    });
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    passed++;
  }

  private static void deleteTree(Path root) {
    try (var walk = Files.walk(root)) {
      walk.sorted(Comparator.reverseOrder()).forEach(path -> {
        try {
          Files.deleteIfExists(path);
        } catch (Exception ex) {
          System.err.println("cleanup warning: " + ex.getMessage());
        }
      });
    } catch (Exception ex) {
      System.err.println("cleanup warning: " + ex.getMessage());
    }
  }
}
