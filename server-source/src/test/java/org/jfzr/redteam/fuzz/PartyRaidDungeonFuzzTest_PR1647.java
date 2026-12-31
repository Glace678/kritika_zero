// 【模块职责】对 L071 队伍详情可见性与只读隔离防线执行 B-02 外部枚举压测与同队放行回归验证。
// 【上游入口与下游输出】直接调用 L071_PartyInfoVisibilityGuard 与 PartyRuntimeService，断言所有可见性与零写副作用契约。
// 【线程模型与不变量】单线程确定性回归与固定种子模糊测试，不修改外部数据库或文件系统状态。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后运行 java org.jfzr.redteam.fuzz.PartyRaidDungeonFuzzTest。

package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;
import java.util.function.Function;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.MemberProfile;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.Packet;
import org.jfzr.redteam.guards.L071_PartyInfoVisibilityGuard;
import org.jfzr.redteam.guards.L071_PartyInfoVisibilityGuard.DenyReason;
import org.jfzr.redteam.guards.L071_PartyInfoVisibilityGuard.InspectDecision;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class PartyRaidDungeonFuzzTest_PR1647 {
  private static final int ENUMERATION_SERIAL_COUNT = 512;
  private static final int RANDOM_FUZZ_ITERATIONS = 10_000;
  private static final long FUZZ_SEED = 0x071B02L;

  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("l071-s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(2000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    sm.add(s);
    return s;
  }

  private static PartyRuntimeService makeServiceWithProfileSpy(
      SessionManager sessions,
      BiConsumer<Session, Packet> sink,
      AtomicInteger profileResolveCalls) {
    Function<Session, MemberProfile> spyResolver =
        session -> {
          profileResolveCalls.incrementAndGet();
          return new MemberProfile(
              session.account(), 1, 70, 1000L, 1000L, 500, 500, 5000L, 100, 200, 50, 0, false);
        };
    return new PartyRuntimeService(
        sessions, new RoomInviteLobbyService(), st -> true, sink, spyResolver);
  }

  private static PartySnapshot syntheticParty(
      int serial, boolean hasPassword, List<Integer> memberCharIds) {
    List<MemberSnapshot> members = new ArrayList<>(memberCharIds.size());
    for (int charId : memberCharIds) {
      members.add(
          new MemberSnapshot(
              charId, 3000 + charId, "Hero" + charId, 1, 70, 1000L, 1000L, 500, 500,
              "TownA", false, false, "", 10000L, 500, 100));
    }
    int leaderId = memberCharIds.isEmpty() ? 0 : memberCharIds.get(0);
    String leaderName = memberCharIds.isEmpty() ? "" : "Hero" + leaderId;
    return new PartySnapshot(
        serial, "ROOM-" + serial, "Party-" + serial, "TownA", 101, "Stage1", 2, 4,
        hasPassword, false, PartyModels.LootRule.FREE_FOR_ALL, leaderId, leaderName,
        false, 0, List.copyOf(members));
  }

  private static void testB02PasswordPartyOutsiderEnumerationBlocked() {
    int outsiderCharId = 9001;
    for (int serial = 1; serial <= ENUMERATION_SERIAL_COUNT; serial++) {
      Set<Integer> members = Set.of(100 + serial, 2000 + serial);
      boolean allowed =
          L071_PartyInfoVisibilityGuard.canInspectParty(outsiderCharId, members, true, false);
      check(!allowed, "B-02 密码队必须拦截外部枚举，serial=" + serial);

      InspectDecision decision =
          L071_PartyInfoVisibilityGuard.evaluateInspect(outsiderCharId, members, true, false);
      check(!decision.allowed() && !decision.isMember() && !decision.allowWriteSideEffects(),
          "密码队决策必须拒绝且禁止写副作用，serial=" + serial);
      check(decision.denyReason() == DenyReason.PASSWORD_PROTECTED,
          "密码队拒绝原因应为 PASSWORD_PROTECTED，实际=" + decision.denyReason());

      PartySnapshot snap = syntheticParty(serial, true, List.of(100 + serial, 2000 + serial));
      check(L071_PartyInfoVisibilityGuard.guardPartyInfo(outsiderCharId, snap, false) == null,
          "guardPartyInfo 必须拦截外部查询密码队，serial=" + serial);
    }
  }

  private static void testB02ActiveRunPartyOutsiderEnumerationBlocked() {
    int outsiderCharId = 9002;
    for (int serial = 1; serial <= ENUMERATION_SERIAL_COUNT; serial++) {
      Set<Integer> members = Set.of(300 + serial, 4000 + serial);
      boolean allowed =
          L071_PartyInfoVisibilityGuard.canInspectParty(outsiderCharId, members, false, true);
      check(!allowed, "B-02 副本中队伍必须拦截外部枚举，serial=" + serial);

      InspectDecision decision =
          L071_PartyInfoVisibilityGuard.evaluateInspect(outsiderCharId, members, false, true);
      check(!decision.allowed() && !decision.allowWriteSideEffects(),
          "副本中队伍决策必须拒绝且禁止写副作用，serial=" + serial);
      check(decision.denyReason() == DenyReason.ACTIVE_RUN,
          "副本中队伍拒绝原因应为 ACTIVE_RUN，实际=" + decision.denyReason());

      InspectDecision both =
          L071_PartyInfoVisibilityGuard.evaluateInspect(outsiderCharId, members, true, true);
      check(!both.allowed() && both.denyReason() == DenyReason.PASSWORD_AND_ACTIVE_RUN,
          "密码+副本中队伍拒绝原因应为 PASSWORD_AND_ACTIVE_RUN");

      PartySnapshot snap = syntheticParty(serial, false, List.of(300 + serial, 4000 + serial));
      check(L071_PartyInfoVisibilityGuard.guardPartyInfo(outsiderCharId, snap, true) == null,
          "guardPartyInfo 必须拦截外部查询活跃副本队，serial=" + serial);
    }
  }

  private static void testSamePartyMemberNormalInspectionAllowed() {
    List<Integer> roster = List.of(101, 102, 103);
    Set<Integer> memberSet = Set.copyOf(roster);
    boolean[][] modes = {{false, false}, {true, false}, {false, true}, {true, true}};

    for (boolean[] mode : modes) {
      boolean hasPassword = mode[0];
      boolean hasActiveRun = mode[1];
      PartySnapshot snap = syntheticParty(77, hasPassword, roster);
      for (int memberId : roster) {
        check(
            L071_PartyInfoVisibilityGuard.canInspectParty(
                memberId, memberSet, hasPassword, hasActiveRun),
            "本队成员查询必须放行: memberId=" + memberId + ", pwd=" + hasPassword
                + ", activeRun=" + hasActiveRun);
        InspectDecision decision =
            L071_PartyInfoVisibilityGuard.evaluateInspect(
                memberId, memberSet, hasPassword, hasActiveRun);
        check(decision.allowed() && decision.isMember() && decision.denyReason() == DenyReason.NONE,
            "本队成员决策应为 allowed & isMember");
        check(!decision.allowWriteSideEffects(), "本队成员只读查询也不允许写副作用");

        PartySnapshot guarded =
            L071_PartyInfoVisibilityGuard.guardPartyInfo(memberId, snap, hasActiveRun);
        check(guarded == snap && guarded.members().size() == 3,
            "guardPartyInfo 应对本队成员原样返回完整队伍快照");
      }
    }
  }

  private static void testPublicRecruitingPartyClickThroughAndRedaction() {
    int outsiderCharId = 9003;
    PartySnapshot openParty = syntheticParty(88, false, List.of(201, 202));
    check(
        L071_PartyInfoVisibilityGuard.canInspectParty(outsiderCharId, Set.of(201, 202), false, false),
        "0xC01A 公开招募中（无密码且未进本）队伍应对外部玩家放行详情查询");
    check(
        L071_PartyInfoVisibilityGuard.guardPartyInfo(outsiderCharId, openParty, false) == openParty,
        "guardPartyInfo 应对公开招募队放行");

    PartySnapshot pwdParty = syntheticParty(89, true, List.of(301, 302));
    PartySnapshot summary = L071_PartyInfoVisibilityGuard.redactToPublicSummary(pwdParty);
    check(summary != null && summary.partySerial() == 89 && summary.hasPassword(),
        "脱敏公开摘要应保留队伍编号与密码标记");
    check(summary.members().isEmpty() && summary.roomCode().isEmpty(),
        "密码队公开摘要不得泄露成员名单与房码");
    check(L071_PartyInfoVisibilityGuard.redactToPublicSummary(null) == null,
        "null 快照脱敏应返回 null");
  }

  private static void testFailClosedBoundariesAndReadOnlyIsolation() {
    check(!L071_PartyInfoVisibilityGuard.canInspectParty(0, Set.of(1), false, false),
        "charId=0 必须 fail-closed 拒绝");
    check(!L071_PartyInfoVisibilityGuard.canInspectParty(-7, Set.of(1), false, false),
        "负 charId 必须 fail-closed 拒绝");
    check(!L071_PartyInfoVisibilityGuard.canInspectParty(1, Set.of(), false, false),
        "空成员集合必须 fail-closed 拒绝");
    check(!L071_PartyInfoVisibilityGuard.canInspectParty(1, null, false, false),
        "null 成员集合必须 fail-closed 拒绝");
    check(L071_PartyInfoVisibilityGuard.guardPartyInfo(1, null, false) == null,
        "null 快照必须返回 null");

    check(
        !L071_PartyInfoVisibilityGuard.shouldAllowMutationInReadQuery(1, Set.of(1), false, false),
        "只读查询 mutation 门禁对本队成员也必须返回 false");
    check(
        !L071_PartyInfoVisibilityGuard.shouldAllowMutationInReadQuery(2, Set.of(1), false, false),
        "只读查询 mutation 门禁对外部玩家必须返回 false");

    check(L071_PartyInfoVisibilityGuard.isReadOnlyQuerySideEffectFree(false, false, false),
        "无刷新/无清理/无广播时只读隔离判定应为 true");
    check(!L071_PartyInfoVisibilityGuard.isReadOnlyQuerySideEffectFree(true, false, false),
        "触发 profileRefresh 时只读隔离判定必须为 false");
    check(!L071_PartyInfoVisibilityGuard.isReadOnlyQuerySideEffectFree(false, true, false),
        "触发 disconnectPurge 时只读隔离判定必须为 false");
    check(!L071_PartyInfoVisibilityGuard.isReadOnlyQuerySideEffectFree(false, false, true),
        "触发 broadcast 时只读隔离判定必须为 false");
  }

  private static void testPartyRuntimeServiceIntegrationAndSideEffectGuard() {
    SessionManager sessions = new SessionManager();
    Map<Integer, List<Packet>> rx = new HashMap<>();
    AtomicInteger profileResolveCalls = new AtomicInteger(0);
    PartyRuntimeService parties =
        makeServiceWithProfileSpy(
            sessions,
            (peer, pkt) -> rx.computeIfAbsent(peer.characterId(), k -> new ArrayList<>()).add(pkt),
            profileResolveCalls);

    Session alice = makeSession(sessions, 11, "Alice");
    Session bob = makeSession(sessions, 12, "Bob");
    Session carol = makeSession(sessions, 13, "Carol");
    Session dave = makeSession(sessions, 14, "Dave");
    Session mallory = makeSession(sessions, 99, "Mallory");

    var openRes = parties.createParty(alice, "OpenRecruit", "TownA", 101, "Stage1", 1, 4, "", true);
    var pwdRes = parties.createParty(bob, "SecretRoom", "TownA", 101, "Stage1", 2, 4, "pw999", false);
    var runRes = parties.createParty(carol, "RaidRun", "TownA", 101, "Stage1", 3, 4, "", true);
    check(openRes.status() == PartyModels.Status.OK
        && pwdRes.status() == PartyModels.Status.OK
        && runRes.status() == PartyModels.Status.OK, "创建三类测试队伍必须成功");

    check(parties.requestJoinParty(dave, "Carol", "").status() == PartyModels.Status.OK,
        "Dave 加入副本队必须成功");
    parties.startEnterWaiting(carol, 1);
    parties.setReady(carol, true);
    PartySnapshot runActiveSnap = parties.setReady(dave, true).party();
    check(runActiveSnap != null && runActiveSnap.members().size() == 2,
        "活跃副本队快照应包含 Carol 与 Dave 两名成员");

    int openSerial = openRes.party().partySerial();
    int pwdSerial = pwdRes.party().partySerial();
    int runSerial = runRes.party().partySerial();
    check(parties.dungeonSync().hasActiveRun(runSerial), "Carol+Dave 队伍应已进入活跃副本态");

    profileResolveCalls.set(0);
    // Guarded path for Mallory enumerating pwdSerial & runSerial: blocked BEFORE any profile resolve.
    boolean malloryCanSeePwd =
        L071_PartyInfoVisibilityGuard.canInspectParty(
            mallory.characterId(),
            parties.memberIdsOf(bob.characterId()),
            pwdRes.party().hasPassword(),
            parties.dungeonSync().hasActiveRun(pwdSerial));
    boolean malloryCanSeeRun =
        L071_PartyInfoVisibilityGuard.canInspectParty(
            mallory.characterId(),
            parties.memberIdsOf(carol.characterId()),
            runActiveSnap.hasPassword(),
            parties.dungeonSync().hasActiveRun(runSerial));
    boolean malloryCanSeeOpen =
        L071_PartyInfoVisibilityGuard.canInspectParty(
            mallory.characterId(),
            parties.memberIdsOf(alice.characterId()),
            openRes.party().hasPassword(),
            parties.dungeonSync().hasActiveRun(openSerial));

    check(!malloryCanSeePwd, "真实 PartyRuntimeService 场景：Mallory 不得查看密码队");
    check(!malloryCanSeeRun, "真实 PartyRuntimeService 场景：Mallory 不得查看活跃副本队");
    check(malloryCanSeeOpen, "真实 PartyRuntimeService 场景：Mallory 应可查看公开招募队");
    check(profileResolveCalls.get() == 0, "守卫前置拦截不得触发任何 profileResolver 写副作用");

    // Same-party members (Bob in password party, Carol & Dave in active run) remain allowed.
    check(
        L071_PartyInfoVisibilityGuard.guardPartyInfo(
                bob.characterId(), pwdRes.party(), parties.dungeonSync().hasActiveRun(pwdSerial))
            != null,
        "真实场景：密码队队长 Bob 查询本队必须放行");
    check(
        L071_PartyInfoVisibilityGuard.guardPartyInfo(
                dave.characterId(), runActiveSnap, parties.dungeonSync().hasActiveRun(runSerial))
            != null,
        "真实场景：活跃副本队成员 Dave 查询本队必须放行");
  }

  private static void testRandomizedVisibilityFuzz() {
    Random rng = new Random(FUZZ_SEED);
    for (int i = 0; i < RANDOM_FUZZ_ITERATIONS; i++) {
      int memberCount = rng.nextInt(5);
      Set<Integer> members = new HashSet<>();
      for (int m = 0; m < memberCount; m++) {
        members.add(1 + rng.nextInt(20));
      }
      int requester = rng.nextInt(25) - 2; // includes -2, -1, 0, 1..22
      boolean hasPassword = rng.nextBoolean();
      boolean hasActiveRun = rng.nextBoolean();

      boolean expected =
          requester > 0
              && !members.isEmpty()
              && (members.contains(requester) || (!hasPassword && !hasActiveRun));
      InspectDecision decision =
          L071_PartyInfoVisibilityGuard.evaluateInspect(
              requester, members, hasPassword, hasActiveRun);
      check(decision.allowed() == expected,
          "随机模糊测试不变量违背: req=" + requester + ", members=" + members
              + ", pwd=" + hasPassword + ", run=" + hasActiveRun);
      check(!decision.allowWriteSideEffects(), "模糊测试中只读查询永不允许写副作用");
    }
  }

  public static void main(String[] args) {
    testB02PasswordPartyOutsiderEnumerationBlocked();
    testB02ActiveRunPartyOutsiderEnumerationBlocked();
    testSamePartyMemberNormalInspectionAllowed();
    testPublicRecruitingPartyClickThroughAndRedaction();
    testFailClosedBoundariesAndReadOnlyIsolation();
    testPartyRuntimeServiceIntegrationAndSideEffectGuard();
    testRandomizedVisibilityFuzz();
    System.out.println("PASS: PartyRaidDungeonFuzzTest (L071 B-02 visibility & read-only guard)");
  }
}
