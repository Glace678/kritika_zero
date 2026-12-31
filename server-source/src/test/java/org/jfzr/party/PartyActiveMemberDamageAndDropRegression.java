// 【模块职责】验证组队副本活跃在场成员判定收口怪物伤害与全部掉落分配规则，杜绝回城或断线成员幽灵扣血与白嫖掉落。
// 【上游入口与下游输出】独立 main 入口直接驱动 PartyDungeonSync 及其回调监听；断言伤害结果、怪物血量、掉落归属与回调计数。
// 【线程模型与不变量】单线程确定性回归，覆盖回城、120s 断线宽限期、重连恢复及 dropId 幂等不变量。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 PartyDungeonSync 伤害或掉落资格校验后须全量回归本用例。

package org.jfzr.party;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.party.PartyModels.MemberSnapshot;
import org.jfzr.party.PartyModels.PartySnapshot;

public final class PartyActiveMemberDamageAndDropRegression {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAILED: " + msg);
    }
  }

  private static PartySnapshot makeTwoMemberParty(int partySerial, LootRule lootRule) {
    MemberSnapshot alice =
        new MemberSnapshot(
            1, 101, "Alice", 1, 60, 1000, 1000, 500, 500, "TownA", true, false, "", 0L, 0, 100);
    MemberSnapshot bob =
        new MemberSnapshot(
            2, 102, "Bob", 2, 60, 1000, 1000, 500, 500, "TownA", true, false, "", 0L, 0, 100);
    return new PartySnapshot(
        partySerial,
        "R-" + partySerial,
        "ActiveCheckParty",
        "TownA",
        101,
        "Dungeon_A",
        1,
        4,
        false,
        false,
        lootRule,
        1,
        "Alice",
        false,
        0,
        List.of(alice, bob));
  }

  private static PartyDungeonSync startRunWithMonster(
      int partySerial, LootRule lootRule, AtomicInteger hpEvents, AtomicInteger dropEvents) {
    AtomicLong clockNs = new AtomicLong(1_000_000_000L);
    PartyDungeonSync sync = new PartyDungeonSync(clockNs::get);
    sync.setListener(
        new PartyDungeonSync.DungeonEventListener() {
          @Override
          public void onMonsterHpChanged(
              PartyDungeonSync.RunSnapshot run,
              PartyDungeonSync.MonsterHpSnapshot monster,
              int attackerCharId) {
            hpEvents.incrementAndGet();
          }

          @Override
          public void onDropAssigned(
              PartyDungeonSync.RunSnapshot run, PartyDungeonSync.DropAssignment drop) {
            dropEvents.incrementAndGet();
          }
        });
    PartySnapshot party = makeTwoMemberParty(partySerial, lootRule);
    var started = sync.beginRun(party, "Dungeon_A", "S1", 1, 0);
    check(started != null && !started.completed(), "run started for " + lootRule);
    var wave = sync.advanceWave(partySerial, 1, Map.of(9001, 1000L));
    check(wave != null && wave.monsters().get(9001).hp() == 1000L, "monster spawned with 1000 HP");
    return sync;
  }

  private static void testReturnedToVillageBlocksDamageAndDrops() {
    AtomicInteger hpEvents = new AtomicInteger();
    AtomicInteger dropEvents = new AtomicInteger();
    int serial = 10;
    PartyDungeonSync sync =
        startRunWithMonster(serial, LootRule.ROUND_ROBIN, hpEvents, dropEvents);

    sync.markMemberReturnedToVillage(serial, 2);

    // Bob returned to village -> damage rejected, monster HP stays 1000, 0 callbacks.
    var ghostDmg = sync.applyMonsterDamage(serial, 9001, 100L, 2);
    check(ghostDmg == null, "returned Bob applyMonsterDamage must return null");
    check(
        sync.snapshot(serial).monsters().get(9001).hp() == 1000L,
        "monster HP must remain 1000 after returned Bob damage");
    check(hpEvents.get() == 0, "no onMonsterHpChanged callback for returned Bob");

    // Alice triggers multiple ROUND_ROBIN drops -> all assigned to Alice (1).
    for (int i = 0; i < 6; i++) {
      var drop = sync.assignDrop(serial, "ret-rr-" + i, "Gem", 1, 1);
      check(drop != null && drop.ownerCharId() == 1, "drop " + i + " must go to active Alice (1)");
    }
    check(dropEvents.get() == 6, "6 drop callbacks fired for Alice");

    // Returned Bob forging kill -> assignDrop returns null and fires no callback.
    var ghostDrop = sync.assignDrop(serial, "ret-ghost-drop", "Sword", 1, 2);
    check(ghostDrop == null, "returned Bob assignDrop must return null");
    check(dropEvents.get() == 6, "no callback fired for returned Bob assignDrop");
  }

  private static void testDisconnectGraceFiltersAndReconnectRestores() {
    AtomicInteger hpEvents = new AtomicInteger();
    AtomicInteger dropEvents = new AtomicInteger();
    int rrSerial = 20;
    PartyDungeonSync rrSync =
        startRunWithMonster(rrSerial, LootRule.ROUND_ROBIN, hpEvents, dropEvents);

    rrSync.markMemberDisconnected(rrSerial, 2, 120_000L);

    // Disconnected Bob cannot deal damage or trigger drops.
    check(
        rrSync.applyMonsterDamage(rrSerial, 9001, 100L, 2) == null,
        "disconnected Bob applyMonsterDamage must return null");
    check(
        rrSync.snapshot(rrSerial).monsters().get(9001).hp() == 1000L,
        "monster HP unchanged during Bob disconnect");
    check(hpEvents.get() == 0, "no HP callback for disconnected Bob");
    check(
        rrSync.assignDrop(rrSerial, "dc-ghost", "Ring", 1, 2) == null,
        "disconnected Bob assignDrop must return null");

    // Multiple ROUND_ROBIN drops never assign to disconnected Bob.
    for (int i = 0; i < 6; i++) {
      var d = rrSync.assignDrop(rrSerial, "dc-rr-" + i, "Crystal", 1, 1);
      check(d != null && d.ownerCharId() == 1, "ROUND_ROBIN skips disconnected Bob");
    }

    // RANDOM rule also excludes disconnected Bob across many drops.
    AtomicInteger rndHp = new AtomicInteger();
    AtomicInteger rndDrop = new AtomicInteger();
    int rndSerial = 21;
    PartyDungeonSync rndSync =
        startRunWithMonster(rndSerial, LootRule.RANDOM, rndHp, rndDrop);
    rndSync.markMemberDisconnected(rndSerial, 2, 120_000L);
    for (int i = 0; i < 40; i++) {
      var d = rndSync.assignDrop(rndSerial, "dc-rnd-" + i, "Orb", 1, 1);
      check(d != null && d.ownerCharId() == 1, "RANDOM skips disconnected Bob");
    }

    // Reconnect Bob -> immediately regains damage and ROUND_ROBIN drop eligibility.
    rrSync.markMemberReconnected(rrSerial, 2);
    var validDmg = rrSync.applyMonsterDamage(rrSerial, 9001, 150L, 2);
    check(validDmg != null && validDmg.hp() == 850L, "reconnected Bob deals valid damage");
    check(hpEvents.get() == 1, "onMonsterHpChanged fired once for reconnected Bob");

    Set<Integer> ownersAfterReconnect = new HashSet<>();
    for (int i = 0; i < 4; i++) {
      var d = rrSync.assignDrop(rrSerial, "reconn-rr-" + i, "Crystal", 1, 2);
      check(d != null, "reconnected Bob assignDrop succeeds");
      ownersAfterReconnect.add(d.ownerCharId());
    }
    check(
        ownersAfterReconnect.equals(Set.of(1, 2)),
        "reconnected Bob regains ROUND_ROBIN eligibility, got " + ownersAfterReconnect);
  }

  private static void testLeaderMasterFallbackWhenLeaderInactive() {
    // Subcase 1: Leader Alice returns to village -> falls back to active killer Bob (2).
    AtomicInteger hpEvents = new AtomicInteger();
    AtomicInteger dropEvents = new AtomicInteger();
    int serialRet = 30;
    PartyDungeonSync syncRet =
        startRunWithMonster(serialRet, LootRule.LEADER_MASTER, hpEvents, dropEvents);

    var normalDrop = syncRet.assignDrop(serialRet, "lm-normal", "Crown", 1, 2);
    check(
        normalDrop != null && normalDrop.ownerCharId() == 1,
        "LEADER_MASTER assigns to active leader Alice (1)");

    syncRet.markMemberReturnedToVillage(serialRet, 1);
    var fallbackRet = syncRet.assignDrop(serialRet, "lm-ret-fallback", "Crown", 1, 2);
    check(
        fallbackRet != null && fallbackRet.ownerCharId() == 2,
        "LEADER_MASTER falls back to active killer Bob (2) when leader returned to village");

    // Subcase 2: Leader Alice disconnects -> falls back to active killer Bob (2); reconnect restores.
    int serialDc = 31;
    PartyDungeonSync syncDc =
        startRunWithMonster(serialDc, LootRule.LEADER_MASTER, hpEvents, dropEvents);
    syncDc.markMemberDisconnected(serialDc, 1, 120_000L);
    var fallbackDc = syncDc.assignDrop(serialDc, "lm-dc-fallback", "Crown", 1, 2);
    check(
        fallbackDc != null && fallbackDc.ownerCharId() == 2,
        "LEADER_MASTER falls back to active killer Bob (2) when leader disconnected");

    syncDc.markMemberReconnected(serialDc, 1);
    var restoredLeader = syncDc.assignDrop(serialDc, "lm-reconn", "Crown", 1, 2);
    check(
        restoredLeader != null && restoredLeader.ownerCharId() == 1,
        "LEADER_MASTER restores to leader Alice (1) after reconnect");
  }

  private static void testDropIdIdempotencyAndFreeForAllContract() {
    AtomicInteger hpEvents = new AtomicInteger();
    AtomicInteger dropEvents = new AtomicInteger();
    int serial = 40;
    PartyDungeonSync sync =
        startRunWithMonster(serial, LootRule.FREE_FOR_ALL, hpEvents, dropEvents);

    // FREE_FOR_ALL preserves ownerCharId = 0, freeForAll = true for active killer.
    var first = sync.assignDrop(serial, "ffa-dup-1", "Potion", 2, 1);
    check(
        first != null && first.freeForAll() && first.ownerCharId() == 0,
        "FREE_FOR_ALL assigns ownerCharId=0 and freeForAll=true");
    check(dropEvents.get() == 1, "first drop fires onDropAssigned once");

    // Idempotent replay by active member returns same DropAssignment and does not fire callback.
    var replay = sync.assignDrop(serial, "ffa-dup-1", "Potion", 2, 2);
    check(first.equals(replay), "duplicate dropId by active member returns original assignment");
    check(dropEvents.get() == 1, "idempotent replay does not re-trigger onDropAssigned");

    // Returned-to-village member cannot replay or create drops.
    sync.markMemberReturnedToVillage(serial, 2);
    check(
        sync.assignDrop(serial, "ffa-dup-1", "Potion", 2, 2) == null,
        "returned member replay of existing dropId returns null");
    check(
        sync.assignDrop(serial, "ffa-ghost-new", "Potion", 1, 2) == null,
        "returned member new FREE_FOR_ALL drop returns null");
    check(dropEvents.get() == 1, "no extra callback fired for returned member");
  }

  public static void main(String[] args) {
    testReturnedToVillageBlocksDamageAndDrops();
    testDisconnectGraceFiltersAndReconnectRestores();
    testLeaderMasterFallbackWhenLeaderInactive();
    testDropIdIdempotencyAndFreeForAllContract();
    System.out.println("PASS: PartyActiveMemberDamageAndDropRegression (all 4 scenarios)");
  }
}
