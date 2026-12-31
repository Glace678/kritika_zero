// 【模块职责】验证组队进本等待期入队拦截、重复申请/同队邀请去重、TTL 惰性清理与待审容量上限。
// 【上游入口与下游输出】直接调用 PartyRuntimeService 与模拟时钟/收包缓冲，验证状态码与 S2C 推送帧契约。
// 【线程模型与不变量】单线程确定性回归，不修改外部数据库或文件系统状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】通过 javac 编译后以 java PartyEnterWaitingAndDedupRegression 运行。

import io.netty.channel.embedded.EmbeddedChannel;
import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class PartyEnterWaitingAndDedupRegression {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    sm.add(s);
    return s;
  }

  private static PartyRuntimeService makePartyServiceWithClock(
      SessionManager sessions, BiConsumer<Session, Packet> sink, LongSupplier clockNs) {
    try {
      Constructor<PartyRuntimeService> ctor = PartyRuntimeService.class.getDeclaredConstructor(
          SessionManager.class, RoomInviteLobbyService.class, Predicate.class,
          BiConsumer.class, LongSupplier.class);
      ctor.setAccessible(true);
      return ctor.newInstance(
          sessions, new RoomInviteLobbyService(), (Predicate<String>) st -> true, sink, clockNs);
    } catch (Exception ex) {
      throw new AssertionError("构造带测试时钟的 PartyRuntimeService 失败", ex);
    }
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static List<Integer> decodeIntResults(List<Packet> packets, int opcode) {
    List<Integer> codes = new ArrayList<>();
    for (Packet pkt : packets) {
      if (pkt.opcode() == opcode) {
        codes.add((int) new PacketReader(pkt.body()).u32());
      }
    }
    return codes;
  }

  private static void testAutoAcceptEnterWaitingBlocksOutsiderAndAllowsLaunch() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(
        sessions, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get);

    Session alice = makeSession(sessions, 1, "Alice");
    Session bob = makeSession(sessions, 2, "Bob");
    Session carol = makeSession(sessions, 3, "Carol");

    var created = parties.createParty(alice, "AutoParty", "TownA", 101, "Stage1", 1, 4, "", true);
    check(created.status() == PartyModels.Status.OK, "创建自动审批队伍应成功");
    int serial = created.party().partySerial();
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK,
        "等待前 Bob 自动入队应成功");

    var waiting = parties.startEnterWaiting(alice, 1);
    check(waiting.status() == PartyModels.Status.NOT_READY && waiting.party().enterWaiting(),
        "队伍应进入 enterWaiting 等待态");
    rx.values().forEach(List::clear);

    var carolJoin = parties.requestJoinParty(carol, "Alice", "");
    check(carolJoin.status() == PartyModels.Status.INVALID_STATE
        && carolJoin.code() == 9
        && "ENTER_WAITING".equals(carolJoin.message()),
        "自动审批等待期外部玩家入队必须被 ENTER_WAITING(9) 拒绝，实际: " + carolJoin);
    check(parties.getMyPartyInfo(3) == null, "Carol 不应加入队伍");
    check(parties.memberIdsOf(1).equals(Set.of(1, 2)), "队伍成员集合应保持不变");
    check(countOpcode(rx.getOrDefault(1, List.of()), PartyModels.OP_S2C_ON_JOIN_PARTY) == 0,
        "被拒绝的等待期入队不应向队长推送 OP_S2C_ON_JOIN_PARTY");
    check(decodeIntResults(rx.getOrDefault(3, List.of()), PartyModels.OP_S2C_JOIN_PARTY_RESULT)
        .equals(List.of(9)), "Carol 应收到 OP_S2C_JOIN_PARTY_RESULT(9)");

    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "Alice 就绪");
    check(parties.setReady(bob, true).status() == PartyModels.Status.OK, "Bob 就绪");
    check(parties.dungeonSync().hasActiveRun(serial), "原成员全员就绪后应正常开本不被外部玩家阻断");
  }

  private static void testManualEnterWaitingBlocksAllPathsAllowsDeclineAndCancelRecovery() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(2_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(
        sessions, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get);

    Session alice = makeSession(sessions, 11, "Alice");
    Session bob = makeSession(sessions, 12, "Bob");
    Session carol = makeSession(sessions, 13, "Carol");
    Session dave = makeSession(sessions, 14, "Dave");
    Session erin = makeSession(sessions, 15, "Erin");
    Session frank = makeSession(sessions, 16, "Frank");

    check(parties.createParty(alice, "ManualParty", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "创建手动审批队伍");
    check(parties.invite(alice, "Bob").status() == PartyModels.Status.OK, "邀请 Bob");
    check(parties.respondInvite(bob, 0).status() == PartyModels.Status.OK, "Bob 接受邀请");
    check(parties.requestJoinParty(carol, "Alice", "").status() == PartyModels.Status.OK, "Carol 提交申请");
    check(parties.requestJoinParty(dave, "Alice", "").status() == PartyModels.Status.OK, "Dave 提交申请");
    check(parties.invite(alice, "Erin").status() == PartyModels.Status.OK, "邀请 Erin");

    var waiting = parties.startEnterWaiting(alice, 2);
    check(waiting.status() == PartyModels.Status.NOT_READY && waiting.party().enterWaiting(),
        "手动队伍进入 enterWaiting");
    rx.values().forEach(List::clear);

    var frankJoin = parties.requestJoinParty(frank, "Alice", "");
    check(frankJoin.status() == PartyModels.Status.INVALID_STATE
        && frankJoin.code() == 9 && "ENTER_WAITING".equals(frankJoin.message()),
        "等待期 requestJoinParty 应返回 ENTER_WAITING(9)，实际: " + frankJoin);

    var acceptCarol = parties.acceptJoinParty(alice, "Carol", true);
    check(acceptCarol.status() == PartyModels.Status.INVALID_STATE
        && acceptCarol.code() == 9 && "ENTER_WAITING".equals(acceptCarol.message()),
        "等待期 acceptJoinParty(true) 应返回 ENTER_WAITING(9)，实际: " + acceptCarol);
    check(parties.getMyPartyInfo(13) == null, "Carol 不应被审批入队");

    var declineDave = parties.acceptJoinParty(alice, "Dave", false);
    check(declineDave.status() == PartyModels.Status.OK && declineDave.code() == 1
        && "DECLINED".equals(declineDave.message()),
        "等待期队长拒绝申请(accepted=false)应允许清理，实际: " + declineDave);

    var erinAccept = parties.respondInvite(erin, 0);
    check(erinAccept.status() == PartyModels.Status.INVALID_STATE
        && erinAccept.code() == 9 && "ENTER_WAITING".equals(erinAccept.message()),
        "等待期 respondInvite(0) 应返回 ENTER_WAITING(9)，实际: " + erinAccept);
    check(parties.getMyPartyInfo(15) == null, "Erin 不应通过邀请入队");
    check(decodeIntResults(rx.getOrDefault(15, List.of()), PartyModels.OP_S2C_ACCEPT)
        .equals(List.of(9)), "Erin 必须收到非零 OP_S2C_ACCEPT(9)");

    check(parties.cancelEnterWaiting(alice).status() == PartyModels.Status.OK, "队长取消等待态");
    check(parties.requestJoinParty(frank, "Alice", "").status() == PartyModels.Status.OK,
        "取消等待后 Frank 可正常提交入队申请");
    check(parties.acceptJoinParty(alice, "Frank", true).status() == PartyModels.Status.OK,
        "取消等待后队长可正常审批通过 Frank");
    check(parties.invite(alice, "Erin").status() == PartyModels.Status.OK, "取消等待后可重新邀请 Erin");
    check(parties.respondInvite(erin, 0).status() == PartyModels.Status.OK,
        "取消等待后 Erin 可正常接受邀请");
    check(parties.memberIdsOf(11).equals(Set.of(11, 12, 16, 15)), "取消等待后成员应正常加入");
  }

  private static void testDuplicateJoinAndSamePartyInviteDedupAndTtlExpiry() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(5_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(
        sessions, (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        clock::get);

    Session alice = makeSession(sessions, 21, "Alice");
    Session bob = makeSession(sessions, 22, "Bob");
    Session carol = makeSession(sessions, 23, "Carol");

    check(parties.createParty(alice, "DedupParty", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "创建去重测试队伍");
    rx.values().forEach(List::clear);

    for (int i = 0; i < 5; i++) {
      var res = parties.requestJoinParty(bob, "Alice", "");
      if (i == 0) {
        check(res.status() == PartyModels.Status.OK, "首次申请应成功");
      } else {
        check(res.status() == PartyModels.Status.INVALID_STATE
            && res.code() == 9 && "JOIN_ALREADY_PENDING".equals(res.message()),
            "第 " + (i + 1) + " 次重复申请应被 JOIN_ALREADY_PENDING(9) 拦截，实际: " + res);
      }
    }
    check(countOpcode(rx.getOrDefault(21, List.of()), PartyModels.OP_S2C_ON_JOIN_PARTY) == 1,
        "连续 5 次重复申请仅应向队长推送 1 个 OP_S2C_ON_JOIN_PARTY");

    for (int i = 0; i < 5; i++) {
      var res = parties.invite(alice, "Carol");
      if (i == 0) {
        check(res.status() == PartyModels.Status.OK, "首次邀请应成功");
      } else {
        check(res.status() == PartyModels.Status.INVALID_STATE
            && res.code() == 9 && "INVITE_PENDING".equals(res.message()),
            "第 " + (i + 1) + " 次同队重复邀请应被 INVITE_PENDING(9) 拦截，实际: " + res);
      }
    }
    check(countOpcode(rx.getOrDefault(23, List.of()), PartyModels.OP_S2C_INVITE) == 1,
        "连续 5 次同队重复邀请仅应向受邀者推送 1 个 OP_S2C_INVITE");

    clock.addAndGet(Math.max(PartyModels.JOIN_REQUEST_TTL_NS, PartyModels.INVITE_TTL_NS) + 1L);
    rx.values().forEach(List::clear);

    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK,
        "申请 TTL 过期后应允许重新提交");
    check(countOpcode(rx.getOrDefault(21, List.of()), PartyModels.OP_S2C_ON_JOIN_PARTY) == 1,
        "TTL 过期重申应推送 1 个新 OP_S2C_ON_JOIN_PARTY");

    check(parties.invite(alice, "Carol").status() == PartyModels.Status.OK,
        "邀请 TTL 过期后应允许同队重新邀请");
    check(countOpcode(rx.getOrDefault(23, List.of()), PartyModels.OP_S2C_INVITE) == 1,
        "TTL 过期重邀应推送 1 个新 OP_S2C_INVITE");
  }

  private static void testPendingJoinCapacityLimitsAndLazyPrune() {
    testPerCharPendingJoinCap();
    testPerPartyPendingJoinCap();
  }

  private static void testPerCharPendingJoinCap() {
    SessionManager sessions = new SessionManager();
    AtomicLong clock = new AtomicLong(10_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(sessions, (peer, pkt) -> {}, clock::get);

    Session requester = makeSession(sessions, 300, "Requester");
    List<Session> leaders = new ArrayList<>();
    for (int i = 0; i <= PartyModels.MAX_PENDING_JOINS_PER_CHAR; i++) {
      Session leader = makeSession(sessions, 310 + i, "CharCapLeader" + i);
      leaders.add(leader);
      check(parties.createParty(leader, "P" + i, "TownA", 101, "Stage1", 1, 4, "", false).status()
          == PartyModels.Status.OK, "创建单角色上限测试队伍 " + i);
    }

    for (int i = 0; i < PartyModels.MAX_PENDING_JOINS_PER_CHAR; i++) {
      var res = parties.requestJoinParty(requester, "CharCapLeader" + i, "");
      check(res.status() == PartyModels.Status.OK, "第 " + (i + 1) + " 次跨队申请应成功");
    }

    var overflow = parties.requestJoinParty(
        requester, "CharCapLeader" + PartyModels.MAX_PENDING_JOINS_PER_CHAR, "");
    check(overflow.status() == PartyModels.Status.INVALID_STATE
        && overflow.code() == 9 && "JOIN_QUEUE_FULL".equals(overflow.message()),
        "超出单角色待审上限应返回 JOIN_QUEUE_FULL(9)，实际: " + overflow);

    clock.addAndGet(PartyModels.JOIN_REQUEST_TTL_NS + 1L);
    var afterPrune = parties.requestJoinParty(
        requester, "CharCapLeader" + PartyModels.MAX_PENDING_JOINS_PER_CHAR, "");
    check(afterPrune.status() == PartyModels.Status.OK,
        "TTL 过期惰性清理后单角色应恢复可申请状态，实际: " + afterPrune);
    check(leaders.size() == PartyModels.MAX_PENDING_JOINS_PER_CHAR + 1, "队长列表大小核对");
  }

  private static void testPerPartyPendingJoinCap() {
    SessionManager sessions = new SessionManager();
    AtomicLong clock = new AtomicLong(20_000_000_000L);
    PartyRuntimeService parties = makePartyServiceWithClock(sessions, (peer, pkt) -> {}, clock::get);

    Session leader = makeSession(sessions, 400, "PartyCapLeader");
    check(parties.createParty(leader, "CapParty", "TownA", 101, "Stage1", 1, 4, "", false).status()
        == PartyModels.Status.OK, "创建单队上限测试队伍");

    for (int i = 0; i < PartyModels.MAX_PENDING_JOINS_PER_PARTY; i++) {
      Session applicant = makeSession(sessions, 410 + i, "Applicant" + i);
      var res = parties.requestJoinParty(applicant, "PartyCapLeader", "");
      check(res.status() == PartyModels.Status.OK, "第 " + (i + 1) + " 位申请者应成功入队列");
    }

    Session extra = makeSession(sessions, 500, "ExtraApplicant");
    var overflow = parties.requestJoinParty(extra, "PartyCapLeader", "");
    check(overflow.status() == PartyModels.Status.INVALID_STATE
        && overflow.code() == 9 && "JOIN_QUEUE_FULL".equals(overflow.message()),
        "超出单队待审上限应返回 JOIN_QUEUE_FULL(9)，实际: " + overflow);

    clock.addAndGet(PartyModels.JOIN_REQUEST_TTL_NS + 1L);
    var afterPrune = parties.requestJoinParty(extra, "PartyCapLeader", "");
    check(afterPrune.status() == PartyModels.Status.OK,
        "TTL 过期惰性清理后单队队列应释放并允许新申请，实际: " + afterPrune);
  }

  private static StageReferences.Maze makeMazeConfig() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 5_000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss_2", 10_000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = Map.of(
        1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 2), 101));
    Map<String, ParallelMazeRules.Rank> ranks = Map.of(
        "NORMAL", new ParallelMazeRules.Rank(
            "NORMAL", 10, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_N", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        levels, kinds, ranks,
        new ParallelMazeRules.Range(20, 30), new ParallelMazeRules.Range(1, 2),
        5.0, List.of("BUFF_ATK_UP"), 0.5, 1, 1, 50, 20, 500);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeCandidate_A", "BossSector", List.of("Sector_A1"), Set.of());
    return new StageReferences.Maze("MazeStage01", 600, 100, List.of(branch), Set.of(1, 2), rules);
  }

  private static PartyRuntimeService makeMazePartyService(
      SessionManager sessions,
      Map<Integer, List<Packet>> rx,
      AtomicLong clockNs,
      Function<Session, PartyRuntimeService.MemberMazeEligibility> eligibility) {
    Map<Integer, String> stageMap = Map.of(10001, "NormalStage01", 20001, "MazeStage01");
    return new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null, stageMap, makeMazeConfig(), null, eligibility,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS, clockNs::get, System::currentTimeMillis);
  }

  private static void testChangePartyInfoMidWaitBypassBlockedAndCancelFlow() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(30_000_000_000L);
    PartyRuntimeService parties = makeMazePartyService(sessions, rx, clock,
        s -> s.characterId() == 601
            ? new PartyRuntimeService.MemberMazeEligibility(20_000L, 2)
            : new PartyRuntimeService.MemberMazeEligibility(1_000L, 1));
    Session alice = makeSession(sessions, 601, "Alice");
    Session bob = makeSession(sessions, 602, "Bob");
    int serial = parties.createParty(alice, "NormalRun", "TownA", 10001, "NormalStage01", 1, 4, "", true)
        .party().partySerial();
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK, "Bob 加入普通队伍");
    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "Alice 就绪");
    check(parties.startEnterWaiting(alice, 0).status() == PartyModels.Status.NOT_READY, "进入普通关卡等待态");
    rx.values().forEach(List::clear);

    var bypass = parties.changePartyInfo(alice, serial, "MazeSwap", "TownA", 20001, 4, 4, "", true);
    check(bypass.status() == PartyModels.Status.INVALID_STATE
        && bypass.code() == 9 && "ENTER_WAITING".equals(bypass.message()),
        "等待期中途改图必须返回 ENTER_WAITING(9)，实际: " + bypass);
    var snap = parties.getPartyInfo(serial);
    check("NormalStage01".equals(snap.stageId()) && snap.stageHash() == 10001 && snap.difficulty() == 1,
        "中途改图被拒后 stageId/stageHash/difficulty 应保持不变");
    check(decodeIntResults(rx.getOrDefault(601, List.of()), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT)
        .equals(List.of(9)), "队长应收到 OP_S2C_CHANGE_PARTY_INFO_RESULT(9) 阻断帧");

    check(parties.setReady(bob, true).status() == PartyModels.Status.OK, "Bob 准备完成启动原关卡");
    var run = parties.dungeonSync().snapshot(serial);
    check(run != null && "NormalStage01".equals(run.stageId()) && run.difficulty() == 1
        && run.parallelMazeStep() == 0, "只能启动原合法普通关卡，实际: " + run);
    parties.completePartyRun(serial);

    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "Alice 再次就绪");
    check(parties.startEnterWaiting(alice, 0).status() == PartyModels.Status.NOT_READY, "再次进入等待态");
    check(parties.cancelEnterWaiting(alice).status() == PartyModels.Status.OK, "队长先取消等待态");
    var changed = parties.changePartyInfo(alice, serial, "MazeValid", "TownA", 20001, 4, 4, "", true);
    check(changed.status() == PartyModels.Status.OK && "MazeStage01".equals(changed.party().stageId()),
        "取消等待后改图应成功，实际: " + changed);
    var denied = parties.startEnterWaiting(alice, 1);
    check(denied.status() == PartyModels.Status.INVALID_STATE
        && denied.message() != null && denied.message().startsWith("MAZE_ENTRY_DENIED"),
        "低战力 Bob 发起迷宫等待必须被 MAZE_ENTRY_DENIED 拒绝，实际: " + denied);
  }

  private static void testMidWaitPowerDropReCheckAndTimeoutRecovery() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clock = new AtomicLong(40_000_000_000L);
    AtomicLong bobPower = new AtomicLong(10_000L);
    PartyRuntimeService parties = makeMazePartyService(sessions, rx, clock,
        s -> new PartyRuntimeService.MemberMazeEligibility(
            s.characterId() == 702 ? bobPower.get() : 20_000L, 2));
    Session alice = makeSession(sessions, 701, "Alice");
    Session bob = makeSession(sessions, 702, "Bob");
    int serial = parties.createParty(alice, "MazeRun", "TownA", 20001, "MazeStage01", 1, 4, "", true)
        .party().partySerial();
    check(parties.requestJoinParty(bob, "Alice", "").status() == PartyModels.Status.OK, "Bob 加入迷宫队伍");
    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "Alice 就绪");
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.NOT_READY, "迷宫进入等待态");

    bobPower.set(1_000L);
    rx.values().forEach(List::clear);
    check(parties.setReady(bob, true).status() == PartyModels.Status.OK, "Bob 战力下降后触发准备");
    check(!parties.dungeonSync().hasActiveRun(serial), "等待期内战力下降必须阻断 registerRunIfAbsent");
    var afterDrop = parties.getPartyInfo(serial);
    check(!afterDrop.enterWaiting() && afterDrop.members().stream().noneMatch(m -> m.ready()),
        "复检不通过必须自动退出 enterWaiting 并重置全员 ready");
    check(countOpcode(rx.getOrDefault(701, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1
        && countOpcode(rx.getOrDefault(702, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1,
        "全员应收到 OP_S2C_CANCEL_ENTER_WAITING 广播");

    bobPower.set(10_000L);
    check(parties.setReady(alice, true).status() == PartyModels.Status.OK, "恢复战力后 Alice 就绪");
    check(parties.startEnterWaiting(alice, 1).status() == PartyModels.Status.NOT_READY, "重新进入等待态");
    rx.values().forEach(List::clear);
    clock.addAndGet(PartyModels.ENTER_WAITING_TTL_NS + 1L);
    var afterTimeout = parties.changePartyInfo(alice, serial, "TimeoutSwap", "TownA", 10001, 2, 4, "", true);
    check(afterTimeout.status() == PartyModels.Status.OK
        && "NormalStage01".equals(afterTimeout.party().stageId())
        && !afterTimeout.party().enterWaiting(), "超时后无需手动取消即可改图成功");
    check(countOpcode(rx.getOrDefault(701, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1
        && countOpcode(rx.getOrDefault(702, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1,
        "超时改图应触发 OP_S2C_CANCEL_ENTER_WAITING 广播");
  }

  public static void main(String[] args) {
    testAutoAcceptEnterWaitingBlocksOutsiderAndAllowsLaunch();
    testManualEnterWaitingBlocksAllPathsAllowsDeclineAndCancelRecovery();
    testDuplicateJoinAndSamePartyInviteDedupAndTtlExpiry();
    testPendingJoinCapacityLimitsAndLazyPrune();
    testChangePartyInfoMidWaitBypassBlockedAndCancelFlow();
    testMidWaitPowerDropReCheckAndTimeoutRecovery();
    System.out.println("PASS: PartyEnterWaitingAndDedupRegression");
  }
}
