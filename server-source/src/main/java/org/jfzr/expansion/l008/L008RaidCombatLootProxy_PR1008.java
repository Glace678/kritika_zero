// 【模块职责】为团本记伤、组队怪物记伤与组队掉落分配提供存活态及 member_state=1 前置代理校验。
// 【上游入口与下游输出】战斗结算与组队掉落调用方经本代理进入 RaidInstanceService 与 PartyDungeonSync；死亡成员一律拦截且不获得掉落归属。
// 【线程模型与不变量】团本状态通过 P12WaveStateDao.runAtomic(false, ...) 只读查验；组队掉落覆盖账本按 (runId, dropId) 幂等缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.expansion.L008DeadStateGateTest_PR1008 与 PhaseEPvpRaidRegression 验证。

package org.jfzr.expansion.l008;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels.LootRule;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;

/** Alive-state proxy for raid damage recording, party monster damage, and party drop assignment. */
public final class L008RaidCombatLootProxy_PR1008 {
  private static final String SQL_MEMBER_STATE =
      "SELECT member_state FROM raid_member WHERE raid_serial=? AND character_id=?";
  private static final ConcurrentHashMap<String, PartyDungeonSync.DropAssignment> DROP_LEDGER =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<String, AtomicInteger> ALIVE_RR_CURSORS =
      new ConcurrentHashMap<>();

  private L008RaidCombatLootProxy_PR1008() {}

  /**
   * Records raid combat damage only when the attacker session is alive and the raid member row has
   * {@code member_state == 1}.
   */
  public static boolean recordAliveRaidDamage(
      P12WaveStateDao dao, int raidSerial, Session attackerSession, long damage) {
    if (dao == null
        || raidSerial <= 0
        || damage <= 0L
        || !L008AliveStateGate_PR1008.isSessionAlive(attackerSession)) {
      return false;
    }
    int characterId = attackerSession.characterId();
    boolean activeMember =
        Boolean.TRUE.equals(
            dao.runAtomic(
                false,
                conn -> {
                  try (PreparedStatement ps = conn.prepareStatement(SQL_MEMBER_STATE)) {
                    ps.setInt(1, raidSerial);
                    ps.setInt(2, characterId);
                    try (ResultSet rs = ps.executeQuery()) {
                      return rs.next() && rs.getInt(1) == 1;
                    }
                  }
                }));
    if (!activeMember) {
      return false;
    }
    return RaidInstanceService.recordCombatDamage(dao, raidSerial, characterId, damage);
  }

  /** Applies party dungeon monster damage only when the attacker is alive in both session and vitals. */
  public static PartyDungeonSync.MonsterHpSnapshot applyAlivePartyMonsterDamage(
      PartyDungeonSync sync,
      int partySerial,
      int monsterSerial,
      long rawDamage,
      Session attackerSession) {
    if (sync == null || partySerial <= 0 || rawDamage <= 0L || attackerSession == null) {
      return null;
    }
    int attackerCharId = attackerSession.characterId();
    if (!L008AliveStateGate_PR1008.isPartyMemberAlive(sync, partySerial, attackerCharId, attackerSession)) {
      return null;
    }
    return sync.applyMonsterDamage(partySerial, monsterSerial, rawDamage, attackerCharId);
  }

  /**
   * Assigns a party drop only when the killer is alive and guarantees the returned owner is never a
   * dead member ({@code hp <= 0} or dead session).
   */
  public static PartyDungeonSync.DropAssignment assignAlivePartyDrop(
      PartyDungeonSync sync,
      int partySerial,
      String dropId,
      String itemId,
      int quantity,
      Session killerSession,
      Map<Integer, Session> memberSessions) {
    if (sync == null
        || partySerial <= 0
        || dropId == null
        || dropId.isBlank()
        || itemId == null
        || itemId.isBlank()
        || quantity <= 0
        || killerSession == null) {
      return null;
    }
    int killerCharId = killerSession.characterId();
    if (!L008AliveStateGate_PR1008.isPartyMemberAlive(sync, partySerial, killerCharId, killerSession)) {
      return null;
    }
    PartyDungeonSync.RunSnapshot snap = sync.snapshot(partySerial);
    if (snap == null || snap.completed()) {
      return null;
    }
    String ledgerKey = snap.runId() + ":" + dropId;
    PartyDungeonSync.DropAssignment cached = DROP_LEDGER.get(ledgerKey);
    if (cached != null) {
      return cached;
    }
    List<Integer> aliveCandidates = collectAliveCandidates(sync, partySerial, snap, memberSessions);
    if (aliveCandidates.isEmpty()) {
      return null;
    }
    PartyDungeonSync.DropAssignment raw =
        sync.assignDrop(partySerial, dropId, itemId, quantity, killerCharId);
    if (raw == null) {
      return null;
    }
    PartyDungeonSync.DropAssignment resolved =
        resolveAliveAssignment(snap.runId(), raw, killerCharId, aliveCandidates);
    PartyDungeonSync.DropAssignment prior = DROP_LEDGER.putIfAbsent(ledgerKey, resolved);
    return prior != null ? prior : resolved;
  }

  /** Clears cached drop assignments and proxy round-robin cursors (for test or run cleanup). */
  public static void clearDropLedger() {
    DROP_LEDGER.clear();
    ALIVE_RR_CURSORS.clear();
  }

  private static List<Integer> collectAliveCandidates(
      PartyDungeonSync sync,
      int partySerial,
      PartyDungeonSync.RunSnapshot snap,
      Map<Integer, Session> memberSessions) {
    List<Integer> alive = new ArrayList<>();
    for (Integer charId : snap.memberVitals().keySet()) {
      Session memberSession = memberSessions == null ? null : memberSessions.get(charId);
      if (L008AliveStateGate_PR1008.isPartyMemberAlive(sync, partySerial, charId, memberSession)) {
        alive.add(charId);
      }
    }
    return alive;
  }

  private static PartyDungeonSync.DropAssignment resolveAliveAssignment(
      String runId,
      PartyDungeonSync.DropAssignment raw,
      int killerCharId,
      List<Integer> aliveCandidates) {
    if (raw.freeForAll() || aliveCandidates.contains(raw.ownerCharId())) {
      return raw;
    }
    int safeOwner = selectAliveOwner(runId, raw.rule(), killerCharId, aliveCandidates);
    return new PartyDungeonSync.DropAssignment(
        raw.dropId(), raw.itemId(), raw.quantity(), safeOwner, raw.rule(), false);
  }

  private static int selectAliveOwner(
      String runId, LootRule rule, int killerCharId, List<Integer> aliveCandidates) {
    if (rule == LootRule.LEADER_MASTER && aliveCandidates.contains(killerCharId)) {
      return killerCharId;
    }
    AtomicInteger cursor = ALIVE_RR_CURSORS.computeIfAbsent(runId, ignored -> new AtomicInteger(0));
    int index = Math.floorMod(cursor.getAndIncrement(), aliveCandidates.size());
    return aliveCandidates.get(index);
  }
}
