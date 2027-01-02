// 【模块职责】验证副本运行期与进本等待期锁定拾取规则变更，以及掉落仅从在线队员池分配。
// 【上游入口与下游输出】独立 main 入口驱动 PartyRuntimeService 与 PartyDungeonSync；断言返回状态与掉落归属。
// 【线程模型与不变量】注入确定性时钟控制等待/僵尸副本超时；验证锁边界与在线候选列表有序性。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 setLootRule 守卫或 resolveDropOwner 候选过滤后须回归本测试。

package org.jfzr.hardening;

import io.netty.channel.embedded.EmbeddedChannel;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.feature.room.RoomInviteLobbyService;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.Status;
import org.jfzr.party.PartyRuntimeService;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class L139LootRuleAndDropGuardTest {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    var ch = new EmbeddedChannel();
    var s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(100 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(
        100 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f, 1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private record PartyFixture(
      SessionManager sessions,
      PartyRuntimeService parties,
      AtomicLong clockNs,
      AtomicLong clockMs,
      List<Session> members,
      int partySerial) {}

  private static PartyFixture makeParty(int memberCount, LootRule initialRule) {
    SessionManager sm = new SessionManager();
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    AtomicLong clockMs = new AtomicLong(1_000_000L);
    PartyRuntimeService parties = new PartyRuntimeService(
        sm,
        new RoomInviteLobbyService(),
        st -> true,
        (peer, pkt) -> {},
        null,
        Map.of(),
        null,
        null,
        null,
        PartyRuntimeService.DEFAULT_DISCONNECT_GRACE_MS,
        clockNs::get,
        clockMs::get);
    List<Session> members = new ArrayList<>();
    String[] names = {"Alice", "Bob", "Carol", "Dave"};
    for (int i = 0; i < memberCount; i++) {
      members.add(makeSession(sm, i + 1, names[i]));
    }
    Session leader = members.get(0);
    var created = parties.createParty(leader, "L139", "TownA", 101, "TownA", 1, 4, "", false);
    check(created.status() == Status.OK, "createParty ok");
    for (int i = 1; i < memberCount; i++) {
      Session m = members.get(i);
      check(parties.invite(leader, m.account()).status() == Status.OK, "invite " + m.account());
      check(parties.respondInvite(m, 0).status() == Status.OK, "accept " + m.account());
    }
    if (initialRule != null) {
      var set = parties.setLootRule(leader, initialRule);
      check(set.status() == Status.OK && set.party().lootRule() == initialRule,
          "town setLootRule " + initialRule);
    }
    return new PartyFixture(sm, parties, clockNs, clockMs, members, created.party().partySerial());
  }

  private static void launchRun(PartyFixture f) {
    for (Session m : f.members) {
      check(f.parties.setReady(m, true).status() == Status.OK, "ready " + m.account());
    }
    check(f.parties.startEnterWaiting(f.members.get(0), 1).status() == Status.OK, "start run");
    check(f.parties.dungeonSync().hasActiveRun(f.partySerial), "active run started");
  }

  private static void disconnectInRun(PartyFixture f, Session member) {
    member.channel().close().syncUninterruptibly();
    f.sessions.remove(member);
    f.parties.onDisconnect(member);
    check(f.parties.dungeonSync().disconnectedMembers(f.partySerial).containsKey(member.characterId()),
        "dungeonSync recorded disconnected member " + member.characterId());
  }

  private static void testSetLootRuleLockedDuringActiveRun() {
    PartyFixture f = makeParty(2, LootRule.ROUND_ROBIN);
    Session alice = f.members.get(0);
    Session bob = f.members.get(1);
    launchRun(f);
    alice.dungeonRunId("run-1");
    alice.villageEntry(false);
    bob.dungeonRunId("run-1");
    bob.villageEntry(false);

    var blocked = f.parties.setLootRule(alice, LootRule.LEADER_MASTER);
    check(blocked.status() == Status.INVALID_STATE, "active run blocks setLootRule");
    check(blocked.code() == 9 && "RUN_IN_PROGRESS".equals(blocked.message()),
        "active run error is RUN_IN_PROGRESS, got " + blocked);
    check(f.parties.getPartyInfo(f.partySerial).lootRule() == LootRule.ROUND_ROBIN,
        "party lootRule unchanged during active run");
    check(f.parties.dungeonSync().snapshot(f.partySerial).lootRule() == LootRule.ROUND_ROBIN,
        "dungeon run lootRule unchanged during active run");

    var d1 = f.parties.dungeonSync().assignDrop(f.partySerial, "boss-1", "EpicSword", 1, 1);
    var d2 = f.parties.dungeonSync().assignDrop(f.partySerial, "boss-2", "EpicRing", 1, 1);
    check(d1 != null && d1.rule() == LootRule.ROUND_ROBIN && d1.ownerCharId() == 1,
        "drop 1 follows pre-run ROUND_ROBIN -> Alice");
    check(d2 != null && d2.rule() == LootRule.ROUND_ROBIN && d2.ownerCharId() == 2,
        "drop 2 follows pre-run ROUND_ROBIN -> Bob");

    // Once all members return to town, setLootRule auto-reconciles the zombie run and succeeds.
    alice.dungeonRunId(null);
    alice.villageEntry(true);
    bob.dungeonRunId(null);
    bob.villageEntry(true);
    var afterReturn = f.parties.setLootRule(alice, LootRule.LEADER_MASTER);
    check(afterReturn.status() == Status.OK
        && afterReturn.party().lootRule() == LootRule.LEADER_MASTER,
        "setLootRule auto-reconciles after return to town");
  }

  private static void testSetLootRuleLockedDuringEnterWaitingAndReconcilesTimeout() {
    PartyFixture f = makeParty(2, LootRule.ROUND_ROBIN);
    Session alice = f.members.get(0);
    check(f.parties.setReady(alice, true).status() == Status.OK, "Alice ready");
    var waiting = f.parties.startEnterWaiting(alice, 1);
    check(waiting.status() == Status.NOT_READY, "party entered enterWaiting");

    var blocked = f.parties.setLootRule(alice, LootRule.LEADER_MASTER);
    check(blocked.status() == Status.INVALID_STATE, "enterWaiting blocks setLootRule");
    check(blocked.code() == 9 && "ENTER_WAITING".equals(blocked.message()),
        "enterWaiting error is ENTER_WAITING, got " + blocked);
    check(f.parties.getPartyInfo(f.partySerial).lootRule() == LootRule.ROUND_ROBIN,
        "lootRule unchanged during enterWaiting");

    // After enter-waiting TTL expires, setLootRule auto-reconciles and succeeds.
    f.clockNs.addAndGet(PartyModels.ENTER_WAITING_TTL_NS);
    var afterTimeout = f.parties.setLootRule(alice, LootRule.RANDOM);
    check(afterTimeout.status() == Status.OK && afterTimeout.party().lootRule() == LootRule.RANDOM,
        "setLootRule reconciles expired enterWaiting and succeeds");

    // Normal town switching remains unaffected across all four rules.
    for (LootRule rule : LootRule.values()) {
      var res = f.parties.setLootRule(alice, rule);
      check(res.status() == Status.OK && res.party().lootRule() == rule,
          "town switch to " + rule + " succeeds");
    }
  }

  private static void testRoundRobinAndRandomExcludeDisconnectedMembers() {
    // 4-member party, Bob (charId=2) disconnects -> ROUND_ROBIN cycles strictly over {1, 3, 4}.
    PartyFixture rr = makeParty(4, LootRule.ROUND_ROBIN);
    launchRun(rr);
    disconnectInRun(rr, rr.members.get(1));
    PartyDungeonSync dsRr = rr.parties.dungeonSync();
    List<Integer> rrOwners = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      var d = dsRr.assignDrop(rr.partySerial, "rr-" + i, "Gem", 1, 1);
      check(d != null, "rr drop " + i + " assigned");
      check(d.ownerCharId() != 2, "rr drop must not go to disconnected Bob");
      rrOwners.add(d.ownerCharId());
    }
    check(rrOwners.equals(List.of(1, 3, 4, 1, 3, 4, 1, 3, 4)),
        "ROUND_ROBIN cycles over online members [1,3,4], got " + rrOwners);

    // Reconnect Bob -> Bob re-enters online drop pool.
    Session bobRejoin = makeSession(rr.sessions, 2, "Bob");
    var rejoinRes = rr.parties.tryRejoinActiveRun(bobRejoin);
    check(rejoinRes.status() == Status.OK, "Bob rejoined active run");
    Set<Integer> afterRejoinOwners = new HashSet<>();
    for (int i = 0; i < 4; i++) {
      var d = dsRr.assignDrop(rr.partySerial, "rr-rejoin-" + i, "Gem", 1, 1);
      check(d != null, "post-rejoin drop assigned");
      afterRejoinOwners.add(d.ownerCharId());
    }
    check(afterRejoinOwners.contains(2), "reconnected Bob receives drops again");

    // 4-member party, Carol (charId=3) disconnects -> RANDOM never picks 3 across 64 drops.
    PartyFixture rnd = makeParty(4, LootRule.RANDOM);
    launchRun(rnd);
    disconnectInRun(rnd, rnd.members.get(2));
    PartyDungeonSync dsRnd = rnd.parties.dungeonSync();
    Set<Integer> onlinePool = Set.of(1, 2, 4);
    Map<Integer, Integer> counts = new HashMap<>();
    for (int i = 0; i < 64; i++) {
      var d = dsRnd.assignDrop(rnd.partySerial, "rnd-" + i, "Crystal", 1, 1);
      check(d != null && onlinePool.contains(d.ownerCharId()),
          "RANDOM drop must belong to online pool {1,2,4}, got " + d);
      counts.merge(d.ownerCharId(), 1, Integer::sum);
    }
    check(!counts.containsKey(3), "disconnected Carol received 0 RANDOM drops");
  }

  private static void testLeaderMasterAndFreeForAllOnlineFallback() {
    // LEADER_MASTER: leader Alice (charId=1) online -> goes to Alice; Alice disconnects -> falls back to Bob (2).
    PartyFixture lm = makeParty(4, LootRule.LEADER_MASTER);
    launchRun(lm);
    PartyDungeonSync dsLm = lm.parties.dungeonSync();
    var beforeDc = dsLm.assignDrop(lm.partySerial, "lm-1", "Crown", 1, 3);
    check(beforeDc != null && beforeDc.ownerCharId() == 1,
        "LEADER_MASTER assigns to online leader Alice");
    disconnectInRun(lm, lm.members.get(0));
    for (int i = 0; i < 5; i++) {
      var afterDc = dsLm.assignDrop(lm.partySerial, "lm-dc-" + i, "Crown", 1, 3);
      check(afterDc != null && afterDc.ownerCharId() == 2,
          "LEADER_MASTER falls back to first online member Bob (2) when leader disconnected, got "
              + afterDc);
    }

    // FREE_FOR_ALL: online killer gets drop; disconnected killer falls back to first online member.
    PartyFixture ffa = makeParty(4, LootRule.FREE_FOR_ALL);
    launchRun(ffa);
    PartyDungeonSync dsFfa = ffa.parties.dungeonSync();
    var onlineKill = dsFfa.assignDrop(ffa.partySerial, "ffa-online", "Potion", 1, 3);
    check(onlineKill != null && onlineKill.freeForAll() && onlineKill.ownerCharId() == 3,
        "FREE_FOR_ALL assigns to online killer Carol (3), got " + onlineKill);

    disconnectInRun(ffa, ffa.members.get(0)); // Alice (1) disconnected
    disconnectInRun(ffa, ffa.members.get(2)); // Carol (3) disconnected
    // Killer is disconnected Carol (3) -> fallback to first online member Bob (2).
    var offlineKill = dsFfa.assignDrop(ffa.partySerial, "ffa-offline-killer", "Potion", 1, 3);
    check(offlineKill != null && offlineKill.freeForAll() && offlineKill.ownerCharId() == 2,
        "FREE_FOR_ALL falls back to first online member Bob (2) when killer disconnected, got "
            + offlineKill);
  }

  private static void testReturnedToVillageExcludedInRoundRobinAndRandom() {
    // 4 人队伍下 Bob (charId=2) 主动回城 -> ROUND_ROBIN 仅在场在线顺序 [1, 3, 4] 间轮转。
    PartyFixture rr = makeParty(4, LootRule.ROUND_ROBIN);
    launchRun(rr);
    PartyDungeonSync dsRr = rr.parties.dungeonSync();
    dsRr.markMemberReturnedToVillage(rr.partySerial, 2);
    List<Integer> rrOwners = new ArrayList<>();
    for (int i = 0; i < 9; i++) {
      var d = dsRr.assignDrop(rr.partySerial, "rr-ret-" + i, "Gem", 1, 1);
      check(d != null, "rr-ret drop " + i + " assigned");
      check(d.ownerCharId() != 2, "ROUND_ROBIN 绝不分配给已主动回城的 Bob (2)");
      rrOwners.add(d.ownerCharId());
    }
    check(rrOwners.equals(List.of(1, 3, 4, 1, 3, 4, 1, 3, 4)),
        "ROUND_ROBIN 仅在在场在线成员 [1,3,4] 间轮转，实际为 " + rrOwners);
    check(dsRr.assignDrop(rr.partySerial, "rr-ret-0", "Gem", 1, 2) == null,
        "已回城成员传入既有 dropId 调用 assignDrop 须在幂等查表前被拦截");

    // 4 人队伍下 Carol (charId=3) 主动回城 -> RANDOM 多次分配绝不选中 3。
    PartyFixture rnd = makeParty(4, LootRule.RANDOM);
    launchRun(rnd);
    PartyDungeonSync dsRnd = rnd.parties.dungeonSync();
    dsRnd.markMemberReturnedToVillage(rnd.partySerial, 3);
    Set<Integer> activePool = Set.of(1, 2, 4);
    Map<Integer, Integer> counts = new HashMap<>();
    for (int i = 0; i < 64; i++) {
      var d = dsRnd.assignDrop(rnd.partySerial, "rnd-ret-" + i, "Crystal", 1, 1);
      check(d != null && activePool.contains(d.ownerCharId()),
          "RANDOM 掉落必须落在在场在线池 {1,2,4} 内，实际为 " + d);
      counts.merge(d.ownerCharId(), 1, Integer::sum);
    }
    check(!counts.containsKey(3), "已主动回城的 Carol (3) 在 RANDOM 模式下应获得 0 件掉落");
  }

  private static void testReturnedToVillageLeaderMasterFreeForAllAndOfflineFallback() {
    // LEADER_MASTER：队长 Alice (1) 主动回城 -> 回退至首位在场在线队员 Bob (2)。
    PartyFixture lm = makeParty(4, LootRule.LEADER_MASTER);
    launchRun(lm);
    PartyDungeonSync dsLm = lm.parties.dungeonSync();
    dsLm.markMemberReturnedToVillage(lm.partySerial, 1);
    for (int i = 0; i < 5; i++) {
      var d = dsLm.assignDrop(lm.partySerial, "lm-ret-" + i, "Crown", 1, 3);
      check(d != null && d.ownerCharId() == 2,
          "队长回城后 LEADER_MASTER 须回退至首位在场在线队员 Bob (2)，实际为 " + d);
    }

    // FREE_FOR_ALL：已主动回城的 Carol (3) 作为击杀者调用 assignDrop 须返回 null。
    PartyFixture ffa = makeParty(4, LootRule.FREE_FOR_ALL);
    launchRun(ffa);
    PartyDungeonSync dsFfa = ffa.parties.dungeonSync();
    dsFfa.markMemberReturnedToVillage(ffa.partySerial, 3);
    check(dsFfa.assignDrop(ffa.partySerial, "ffa-ret-killer", "Potion", 1, 3) == null,
        "FREE_FOR_ALL 须拒绝已回城队员 Carol (3) 作为击杀者调用 assignDrop");
    var inDungeonKill = dsFfa.assignDrop(ffa.partySerial, "ffa-active-killer", "Potion", 1, 4);
    check(inDungeonKill != null && inDungeonKill.ownerCharId() == 4,
        "仍在场队员 Dave (4) 在 FREE_FOR_ALL 下正常获得掉落，实际为 " + inDungeonKill);

    // 组合边界：队长 Alice (1) 主动回城 + 其余在场队员 (2, 3, 4) 全部短暂断线 -> 回退仅选在场成员而非回城队长。
    PartyFixture mixed = makeParty(4, LootRule.LEADER_MASTER);
    launchRun(mixed);
    PartyDungeonSync dsMixed = mixed.parties.dungeonSync();
    dsMixed.markMemberReturnedToVillage(mixed.partySerial, 1);
    disconnectInRun(mixed, mixed.members.get(1));
    disconnectInRun(mixed, mixed.members.get(2));
    disconnectInRun(mixed, mixed.members.get(3));
    var fallbackDrop = dsMixed.assignDrop(mixed.partySerial, "mixed-fallback-1", "Relic", 1, 3);
    check(fallbackDrop != null && fallbackDrop.ownerCharId() == 2,
        "其余在场队员短暂断线时须回退至在场池首位 Bob (2) 而非已回城队长 Alice (1)，实际为 "
            + fallbackDrop);
    check(dsMixed.assignDrop(mixed.partySerial, "mixed-ret-killer", "Relic", 1, 1) == null,
        "组合边界下已回城队长 Alice (1) 仍被 assignDrop 拒绝");
  }

  public static void main(String[] args) {
    testSetLootRuleLockedDuringActiveRun();
    testSetLootRuleLockedDuringEnterWaitingAndReconcilesTimeout();
    testRoundRobinAndRandomExcludeDisconnectedMembers();
    testLeaderMasterAndFreeForAllOnlineFallback();
    testReturnedToVillageExcludedInRoundRobinAndRandom();
    testReturnedToVillageLeaderMasterFreeForAllAndOfflineFallback();
    System.out.println("PASS: L139LootRuleAndDropGuardTest (all 6 cases)");
  }
}
