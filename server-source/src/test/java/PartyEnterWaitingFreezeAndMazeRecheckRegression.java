// 【模块职责】定向对抗回归测试：验证等待进本期间配置冻结、重复等待与拉人拦截、超时恢复及开本前迷宫二次复验。
// 【上游入口与下游输出】直接驱动 PartyRuntimeService 公开方法与可控时钟/资格回调，校验状态码、成员就绪态与 S2C 推送帧。
// 【线程模型与不变量】单线程确定性回归，不依赖外部数据库、文件或网络状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】通过 javac 编译后以 java PartyEnterWaitingFreezeAndMazeRecheckRegression 运行。

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.party.PartyRuntimeService.MemberMazeEligibility;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;
import org.jfzr.world.stage.ParallelMazeRules;
import org.jfzr.world.stage.StageReferences;

public final class PartyEnterWaitingFreezeAndMazeRecheckRegression {
  private static final int HASH_NORMAL_STAGE = 20001;
  private static final int HASH_MAZE_STAGE = 30001;
  private static final String STAGE_NORMAL = "NormalStage";
  private static final String STAGE_MAZE = "MazeStage";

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

  private static StageReferences.Maze makeMazeConfig() {
    Map<Integer, ParallelMazeRules.Step> levels = new LinkedHashMap<>();
    levels.put(1, new ParallelMazeRules.Step(70, 1000, "Boss_1", 1000L, 0L, Map.of(), Map.of()));
    levels.put(2, new ParallelMazeRules.Step(70, 2000, "Boss_2", 5000L, 0L, Map.of(), Map.of()));
    levels.put(3, new ParallelMazeRules.Step(70, 3000, "Boss_3", 10000L, 0L, Map.of(), Map.of()));
    Map<Integer, ParallelMazeRules.Kind> kinds = new LinkedHashMap<>();
    kinds.put(1, new ParallelMazeRules.Kind(new ParallelMazeRules.Range(1, 3), 101));
    Map<String, ParallelMazeRules.Rank> ranks = new LinkedHashMap<>();
    ranks.put("NORMAL", new ParallelMazeRules.Rank(
        "NORMAL", 10, 100, new ParallelMazeRules.Range(1, 1), 1.0, "Bundle_N", null, Map.of()));
    ParallelMazeRules rules = new ParallelMazeRules(
        levels, kinds, ranks,
        new ParallelMazeRules.Range(20, 30),
        new ParallelMazeRules.Range(1, 3),
        5.0,
        List.of("BUFF_ATK_UP"),
        0.5, 1, 1, 50, 20, 500);
    StageReferences.Branch branch = new StageReferences.Branch(
        "MazeCandidate_A", "BossSector", List.of("Sector_A1"), Set.of());
    return new StageReferences.Maze(
        STAGE_MAZE, 600, 100, List.of(branch), Set.of(1, 2, 3), rules);
  }

  private static PartyRuntimeService makeService(
      SessionManager sm,
      Map<Integer, List<Packet>> rx,
      AtomicLong clockNs,
      Function<Session, MemberMazeEligibility> eligibility) {
    return new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
        null,
        Map.of(HASH_NORMAL_STAGE, STAGE_NORMAL, HASH_MAZE_STAGE, STAGE_MAZE),
        makeMazeConfig(),
        null,
        eligibility,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        System::currentTimeMillis);
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  private static List<Integer> decodeBlockCodes(List<Packet> packets, int opcode) {
    List<Integer> codes = new ArrayList<>();
    for (Packet pkt : packets) {
      if (pkt.opcode() == opcode) {
        codes.add((int) new PacketReader(pkt.body()).u32());
      }
    }
    return codes;
  }

  private static boolean isMemberReady(PartySnapshot snap, int charId) {
    for (MemberSnapshot m : snap.members()) {
      if (m.characterId() == charId) {
        return m.ready();
      }
    }
    return false;
  }

  // 场景 A：等待期切图改难度绕过拦截
  private static void testScenarioAChangePartyInfoFrozenDuringEnterWaiting() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    PartyRuntimeService parties = makeService(
        sm, rx, clockNs,
        s -> s.characterId() == 1
            ? new MemberMazeEligibility(50_000L, 5)
            : new MemberMazeEligibility(1_000L, 1));

    Session leader = makeSession(sm, 1, "LeaderA");
    Session lowMember = makeSession(sm, 2, "LowPowerB");
    int serial = parties.createParty(
        leader, "NormalRun", "TownA", HASH_NORMAL_STAGE, STAGE_NORMAL, 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(leader, "LowPowerB").status() == Status.OK, "邀请低战力队员应成功");
    check(parties.respondInvite(lowMember, 0).status() == Status.OK, "低战力队员入队应成功");

    var waiting = parties.startEnterWaiting(leader, 0);
    check(waiting.status() == Status.NOT_READY && waiting.party().enterWaiting(),
        "普通关卡应进入 enterWaiting");
    check(parties.setReady(lowMember, true).status() == Status.OK, "低战力队员点击就绪应成功");
    rx.values().forEach(List::clear);

    var res = parties.changePartyInfo(
        leader, serial, "MazeSwap", "TownA", HASH_MAZE_STAGE, 999, 4, "", false);
    check(res.status() == Status.INVALID_STATE
        && res.code() == 9
        && "ENTER_WAITING".equals(res.message()),
        "等待期改图改难度必须返回 ENTER_WAITING(9)，实际: " + res);

    PartySnapshot snap = parties.getPartyInfo(serial);
    check(STAGE_NORMAL.equals(snap.stageId())
        && snap.stageHash() == HASH_NORMAL_STAGE
        && snap.difficulty() == 1
        && snap.enterWaiting(),
        "等待期被拒后关卡、难度与等待态均不可变更");
    check(isMemberReady(snap, 2), "低战力队员已就绪状态不应被篡改");
    check(decodeBlockCodes(rx.getOrDefault(1, List.of()), PartyModels.OP_S2C_CHANGE_PARTY_INFO_RESULT)
        .equals(List.of(9)),
        "队长应收到 OP_S2C_CHANGE_PARTY_INFO_RESULT(9)");
  }

  // 场景 B：重复等待与等待期拉人拦截
  private static void testScenarioBDuplicateStartWaitingAndInviteBlocked() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(2_000_000_000L);
    PartyRuntimeService parties = makeService(
        sm, rx, clockNs, s -> new MemberMazeEligibility(50_000L, 5));

    Session leader = makeSession(sm, 11, "LeaderB");
    Session member = makeSession(sm, 12, "MemberB");
    Session outsider = makeSession(sm, 13, "OutsiderB");

    int serial = parties.createParty(
        leader, "FreezeParty", "TownA", HASH_NORMAL_STAGE, STAGE_NORMAL, 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(leader, "MemberB").status() == Status.OK, "邀请 MemberB 应成功");
    check(parties.respondInvite(member, 0).status() == Status.OK, "MemberB 入队应成功");

    var waiting = parties.startEnterWaiting(leader, 0);
    check(waiting.status() == Status.NOT_READY && waiting.party().enterWaiting(),
        "首次 startEnterWaiting 应进入等待态");
    rx.values().forEach(List::clear);

    var dupWait = parties.startEnterWaiting(leader, 0);
    check(dupWait.status() == Status.INVALID_STATE
        && dupWait.code() == 9
        && "ENTER_WAITING".equals(dupWait.message()),
        "等待期重复 startEnterWaiting 必须返回 ENTER_WAITING(9)，实际: " + dupWait);
    check(parties.getPartyInfo(serial).enterWaiting(), "重复等待被拒后应保持等待态");
    check(countOpcode(rx.getOrDefault(11, List.of()), PartyModels.OP_S2C_START_ENTER_WAITING) == 0,
        "重复等待被拒不应再次发送 OP_S2C_START_ENTER_WAITING");
    check(countOpcode(rx.getOrDefault(11, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 0,
        "重复等待被拒不应误发 OP_S2C_CANCEL_ENTER_WAITING");

    var inviteDuringWait = parties.invite(leader, "OutsiderB");
    check(inviteDuringWait.status() == Status.INVALID_STATE
        && inviteDuringWait.code() == 9
        && "ENTER_WAITING".equals(inviteDuringWait.message()),
        "等待期 invite 必须返回 ENTER_WAITING(9)，实际: " + inviteDuringWait);
    check(countOpcode(rx.getOrDefault(13, List.of()), PartyModels.OP_S2C_INVITE) == 0,
        "等待期被拒的邀请不应向受邀者推送 OP_S2C_INVITE");

    // 取消等待后不应残留待审邀请，应可正常重新邀请
    check(parties.cancelEnterWaiting(leader).status() == Status.OK, "取消等待态应成功");
    var acceptWithoutInvite = parties.respondInvite(outsider, 0);
    check(acceptWithoutInvite.status() != Status.OK, "被拒的等待期邀请不应产生待审邀请记录");
    check(parties.invite(leader, "OutsiderB").status() == Status.OK, "取消等待后应可正常邀请 OutsiderB");
    check(parties.respondInvite(outsider, 0).status() == Status.OK, "OutsiderB 接受邀请应成功");
  }

  // 场景 C：等待超时自动清理后恢复改图与拉人
  private static void testScenarioCTimeoutReconcileRestoresChangeInfoAndInvite() {
    // C1: 超时后 changePartyInfo 自动清理并成功
    SessionManager sm1 = new SessionManager();
    Map<Integer, List<Packet>> rx1 = new HashMap<>();
    AtomicLong clock1 = new AtomicLong(3_000_000_000L);
    PartyRuntimeService parties1 = makeService(
        sm1, rx1, clock1, s -> new MemberMazeEligibility(50_000L, 5));

    Session leader1 = makeSession(sm1, 21, "LeaderC1");
    Session member1 = makeSession(sm1, 22, "MemberC1");
    int serial1 = parties1.createParty(
        leader1, "TimeoutChange", "TownA", HASH_NORMAL_STAGE, STAGE_NORMAL, 1, 4, "", false)
        .party().partySerial();
    parties1.invite(leader1, "MemberC1");
    parties1.respondInvite(member1, 0);
    check(parties1.startEnterWaiting(leader1, 0).status() == Status.NOT_READY, "C1 进入等待态");
    rx1.values().forEach(List::clear);

    clock1.addAndGet(PartyModels.ENTER_WAITING_TTL_NS + 1L);
    var changed = parties1.changePartyInfo(
        leader1, serial1, "AfterTimeout", "TownA", HASH_MAZE_STAGE, 2, 4, "", false);
    check(changed.status() == Status.OK, "超时后 changePartyInfo 应自动清理等待态并成功，实际: " + changed);
    check(STAGE_MAZE.equals(parties1.getPartyInfo(serial1).stageId())
        && !parties1.getPartyInfo(serial1).enterWaiting(),
        "超时后关卡应更新且 enterWaiting 已清理");
    check(countOpcode(rx1.getOrDefault(21, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1,
        "超时清理应广播 OP_S2C_CANCEL_ENTER_WAITING");

    // C2: 超时后 invite 自动清理并成功
    SessionManager sm2 = new SessionManager();
    Map<Integer, List<Packet>> rx2 = new HashMap<>();
    AtomicLong clock2 = new AtomicLong(4_000_000_000L);
    PartyRuntimeService parties2 = makeService(
        sm2, rx2, clock2, s -> new MemberMazeEligibility(50_000L, 5));

    Session leader2 = makeSession(sm2, 31, "LeaderC2");
    Session member2 = makeSession(sm2, 32, "MemberC2");
    Session outsider2 = makeSession(sm2, 33, "OutsiderC2");
    int serial2 = parties2.createParty(
        leader2, "TimeoutInvite", "TownA", HASH_NORMAL_STAGE, STAGE_NORMAL, 1, 4, "", false)
        .party().partySerial();
    parties2.invite(leader2, "MemberC2");
    parties2.respondInvite(member2, 0);
    check(parties2.startEnterWaiting(leader2, 0).status() == Status.NOT_READY, "C2 进入等待态");
    rx2.values().forEach(List::clear);

    clock2.addAndGet(PartyModels.ENTER_WAITING_TTL_NS + 1L);
    var invited = parties2.invite(leader2, "OutsiderC2");
    check(invited.status() == Status.OK, "超时后 invite 应自动清理等待态并成功，实际: " + invited);
    check(!parties2.getPartyInfo(serial2).enterWaiting(), "超时后 enterWaiting 应为 false");
    check(countOpcode(rx2.getOrDefault(31, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1,
        "invite 超时清理应广播 OP_S2C_CANCEL_ENTER_WAITING");
    check(countOpcode(rx2.getOrDefault(33, List.of()), PartyModels.OP_S2C_INVITE) == 1,
        "超时恢复后受邀者应收到 OP_S2C_INVITE");
  }

  // 场景 D：开本前二次迷宫复验（战力跌破门槛 / 解锁层数不足 / 恢复达标后正常开本）
  private static void testScenarioDMazeRecheckBeforeLaunchCancelsOnDrift() {
    SessionManager sm = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicLong clockNs = new AtomicLong(5_000_000_000L);
    AtomicLong memberPower = new AtomicLong(20_000L);
    AtomicInteger memberMaxStep = new AtomicInteger(5);

    PartyRuntimeService parties = makeService(
        sm, rx, clockNs,
        s -> s.characterId() == 41
            ? new MemberMazeEligibility(20_000L, 5)
            : new MemberMazeEligibility(memberPower.get(), memberMaxStep.get()));

    Session leader = makeSession(sm, 41, "LeaderD");
    Session member = makeSession(sm, 42, "MemberD");
    int serial = parties.createParty(
        leader, "MazeParty", "TownA", HASH_MAZE_STAGE, STAGE_MAZE, 1, 4, "", false)
        .party().partySerial();
    check(parties.invite(leader, "MemberD").status() == Status.OK, "邀请 MemberD 应成功");
    check(parties.respondInvite(member, 0).status() == Status.OK, "MemberD 入队应成功");

    // D1: 等待期间队员战力跌破第 3 层门槛（需要 5000 + 2*2000 = 9000）
    check(parties.setReady(leader, true).status() == Status.OK, "队长就绪");
    var wait1 = parties.startEnterWaiting(leader, 3);
    check(wait1.status() == Status.NOT_READY && wait1.party().enterWaiting(),
        "合法战力进入迷宫等待态应成功");
    memberPower.set(1_000L);
    rx.values().forEach(List::clear);

    check(parties.setReady(member, true).status() == Status.OK, "最后一人就绪触发开本复验");
    PartySnapshot afterPowerDrift = parties.getPartyInfo(serial);
    check(!parties.dungeonSync().hasActiveRun(serial), "战力不足时严禁注册活跃副本");
    check(!afterPowerDrift.enterWaiting(), "战力复验失败后 enterWaiting 必须重置为 false");
    check(afterPowerDrift.members().stream().noneMatch(MemberSnapshot::ready),
        "战力复验失败后全员 ready 必须重置为 false");
    check(countOpcode(rx.getOrDefault(41, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1
        && countOpcode(rx.getOrDefault(42, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1,
        "战力复验失败必须向全队广播 OP_S2C_CANCEL_ENTER_WAITING");
    check(countOpcode(rx.getOrDefault(41, List.of()), PartyModels.OP_S2C_COMPLETE_ENTER_WAITING) == 0,
        "战力复验失败不得广播 OP_S2C_COMPLETE_ENTER_WAITING");

    // D2: 等待期间队员已解锁层数跌破目标层数
    memberPower.set(20_000L);
    memberMaxStep.set(5);
    check(parties.setReady(leader, true).status() == Status.OK, "队长再次就绪");
    check(parties.startEnterWaiting(leader, 3).status() == Status.NOT_READY, "再次进入迷宫等待态");
    memberMaxStep.set(2);
    rx.values().forEach(List::clear);

    check(parties.setReady(member, true).status() == Status.OK, "队员就绪触发层数复验");
    PartySnapshot afterStepDrift = parties.getPartyInfo(serial);
    check(!parties.dungeonSync().hasActiveRun(serial), "层数未解锁时严禁注册活跃副本");
    check(!afterStepDrift.enterWaiting(), "层数复验失败后 enterWaiting 必须重置为 false");
    check(afterStepDrift.members().stream().noneMatch(MemberSnapshot::ready),
        "层数复验失败后全员 ready 必须重置为 false");
    check(countOpcode(rx.getOrDefault(41, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1
        && countOpcode(rx.getOrDefault(42, List.of()), PartyModels.OP_S2C_CANCEL_ENTER_WAITING) == 1,
        "层数复验失败必须向全队广播 OP_S2C_CANCEL_ENTER_WAITING");

    // D3: 恢复合法战力与层数后正常开本
    memberPower.set(20_000L);
    memberMaxStep.set(5);
    check(parties.setReady(leader, true).status() == Status.OK, "队长第三次就绪");
    check(parties.startEnterWaiting(leader, 3).status() == Status.NOT_READY, "第三次进入迷宫等待态");
    rx.values().forEach(List::clear);

    check(parties.setReady(member, true).status() == Status.OK, "全员达标就绪应正常开本");
    check(parties.dungeonSync().hasActiveRun(serial), "全员达标后应成功注册活跃副本");
    check(!parties.getPartyInfo(serial).enterWaiting(), "开本后 enterWaiting 应清理");
    check(countOpcode(rx.getOrDefault(41, List.of()), PartyModels.OP_S2C_COMPLETE_ENTER_WAITING) == 1
        && countOpcode(rx.getOrDefault(42, List.of()), PartyModels.OP_S2C_COMPLETE_ENTER_WAITING) == 1,
        "开本成功应向全队广播 OP_S2C_COMPLETE_ENTER_WAITING");
  }

  public static void main(String[] args) {
    testScenarioAChangePartyInfoFrozenDuringEnterWaiting();
    testScenarioBDuplicateStartWaitingAndInviteBlocked();
    testScenarioCTimeoutReconcileRestoresChangeInfoAndInvite();
    testScenarioDMazeRecheckBeforeLaunchCancelsOnDrift();
    System.out.println("PASS: PartyEnterWaitingFreezeAndMazeRecheckRegression");
  }
}
