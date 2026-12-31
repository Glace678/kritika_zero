// 【模块职责】为团本记伤、组队怪物记伤与组队掉落分配提供服务端存活态与活跃成员状态代理拦截。
// 【上游入口与下游输出】由战斗结算与组队掉落调用方切入；通过 L008AliveStateGate 与 raid_member.member_state=1 校验后委派 RaidInstanceService 与 PartyDungeonSync。
// 【线程模型与不变量】无共享可变状态，线程安全；团本记伤前先只读核验 member_state==1，组队分装绝不向 hp<=0 或死亡会话成员归属掉落。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿在只读查询中执行 DDL 建表；修改后运行 L008DeadStateGateTest 与 PhaseEPvpRaidRegression。

package org.jfzr.expansion.l008;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.party.PartyModels;
import org.jfzr.pvp.RaidInstanceService;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Alive-state proxy guarding raid damage, party monster damage, and party drop assignment. */
public final class L008RaidCombatLootProxy {
  private static final Logger log = LoggerFactory.getLogger(L008RaidCombatLootProxy.class);
  private static final int RAID_MEMBER_STATE_ACTIVE = 1;
  private static final String SQL_QUERY_MEMBER_STATE =
      "SELECT member_state FROM raid_member WHERE raid_serial=? AND character_id=?";

  private record DropKey(int partySerial, String dropId) {}

  private static final ConcurrentHashMap<DropKey, PartyDungeonSync.DropAssignment>
      AUTHORITATIVE_DROPS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Integer, AtomicInteger> ALIVE_RR_CURSORS =
      new ConcurrentHashMap<>();

  private L008RaidCombatLootProxy() {}

  /**
   * Records raid combat damage only when the attacker session is alive and the character is an
   * active raid member (member_state == 1).
   */
  public static boolean recordAliveRaidDamage(
      P12WaveStateDao dao, int raidSerial, Session attackerSession, long damage) {
    if (dao == null || raidSerial <= 0 || damage <= 0L) {
      return false;
    }
    if (!L008AliveStateGate.isSessionAlive(attackerSession)) {
      return false;
    }
    int characterId = attackerSession.characterId();
    if (!isActiveRaidMember(dao, raidSerial, characterId)) {
      return false;
    }
    return RaidInstanceService.recordCombatDamage(dao, raidSerial, characterId, damage);
  }

  /**
   * Applies party monster damage only when the attacker is alive in both the live Session and the
   * PartyDungeonSync member vitals snapshot.
   */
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
    if (!L008AliveStateGate.isPartyMemberAlive(sync, partySerial, attackerCharId, attackerSession)) {
      return null;
    }
    return sync.applyMonsterDamage(partySerial, monsterSerial, rawDamage, attackerCharId);
  }

  /**
   * Assigns a party drop only when the killer is alive and guarantees the resolved owner is an
   * alive party member (or FREE_FOR_ALL). When any party member is dead under a non-FFA rule,
   * pre-filters alive candidates and stores ownership in {@code AUTHORITATIVE_DROPS} without
   * writing a dead owner into {@code PartyDungeonSync.run.drops}.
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
        || killerSession == null
        || dropId == null
        || dropId.isBlank()
        || itemId == null
        || itemId.isBlank()
        || quantity <= 0) {
      return null;
    }
    DropKey key = new DropKey(partySerial, dropId);
    PartyDungeonSync.DropAssignment existing = AUTHORITATIVE_DROPS.get(key);
    if (existing != null) {
      return existing;
    }
    int killerCharId = killerSession.characterId();
    if (!L008AliveStateGate.isPartyMemberAlive(sync, partySerial, killerCharId, killerSession)) {
      return null;
    }
    PartyDungeonSync.RunSnapshot snapshot = sync.snapshot(partySerial);
    if (snapshot == null || snapshot.completed() || snapshot.memberVitals() == null) {
      return null;
    }
    List<Integer> aliveCandidates =
        collectAliveCandidates(sync, partySerial, snapshot, killerSession, memberSessions);
    if (aliveCandidates.isEmpty()) {
      return null;
    }
    if (snapshot.lootRule() == PartyModels.LootRule.FREE_FOR_ALL
        || aliveCandidates.size() == snapshot.memberVitals().size()) {
      return delegateAndRecordDrop(sync, key, itemId, quantity, killerCharId);
    }
    return assignAuthoritativeAliveDrop(key, snapshot, itemId, quantity, aliveCandidates, killerCharId);
  }

  /**
   * Resolves the authoritative drop assignment for {@code (partySerial, dropId)}, preferring the
   * L008 authoritative ledger and falling back read-only to {@code PartyDungeonSync.snapshot}.
   */
  public static PartyDungeonSync.DropAssignment resolveEffectiveDrop(
      PartyDungeonSync sync, int partySerial, String dropId) {
    if (partySerial <= 0 || dropId == null || dropId.isBlank()) {
      return null;
    }
    PartyDungeonSync.DropAssignment authoritative =
        AUTHORITATIVE_DROPS.get(new DropKey(partySerial, dropId));
    if (authoritative != null || sync == null) {
      return authoritative;
    }
    PartyDungeonSync.RunSnapshot snapshot = sync.snapshot(partySerial);
    if (snapshot == null || snapshot.drops() == null) {
      return null;
    }
    for (PartyDungeonSync.DropAssignment drop : snapshot.drops()) {
      if (dropId.equals(drop.dropId())) {
        return drop;
      }
    }
    return null;
  }

  /**
   * Verifies that {@code pickerSession} is currently alive in the party run and owns the drop
   * (or the drop is FREE_FOR_ALL) according to {@link #resolveEffectiveDrop}.
   */
  public static boolean canClaimDrop(
      PartyDungeonSync sync, int partySerial, String dropId, Session pickerSession) {
    if (sync == null || partySerial <= 0 || pickerSession == null) {
      return false;
    }
    int pickerCharId = pickerSession.characterId();
    if (!L008AliveStateGate.isPartyMemberAlive(sync, partySerial, pickerCharId, pickerSession)) {
      return false;
    }
    PartyDungeonSync.DropAssignment drop = resolveEffectiveDrop(sync, partySerial, dropId);
    return drop != null && (drop.freeForAll() || drop.ownerCharId() == pickerCharId);
  }

  /** Clears all authoritative drop entries and round-robin cursor state for a party run. */
  public static void clearPartyDrops(int partySerial) {
    if (partySerial <= 0) {
      return;
    }
    AUTHORITATIVE_DROPS.keySet().removeIf(k -> k.partySerial() == partySerial);
    ALIVE_RR_CURSORS.remove(partySerial);
  }

  /**
   * Creates a {@link PartyDungeonSync.DungeonEventListener} that automatically cleans up L008
   * authoritative drop entries and cursors when a party dungeon run completes or aborts.
   */
  public static PartyDungeonSync.DungeonEventListener createRunCleanupListener() {
    return new PartyDungeonSync.DungeonEventListener() {
      @Override
      public void onRunCompleted(PartyDungeonSync.RunSnapshot run) {
        if (run != null) {
          clearPartyDrops(run.partySerial());
        }
      }

      @Override
      public void onRunAborted(PartyDungeonSync.RunSnapshot run, String reason) {
        if (run != null) {
          clearPartyDrops(run.partySerial());
        }
      }
    };
  }

  private static PartyDungeonSync.DropAssignment delegateAndRecordDrop(
      PartyDungeonSync sync, DropKey key, String itemId, int quantity, int killerCharId) {
    PartyDungeonSync.DropAssignment raw =
        sync.assignDrop(key.partySerial(), key.dropId(), itemId, quantity, killerCharId);
    if (raw == null) {
      return null;
    }
    PartyDungeonSync.DropAssignment prev = AUTHORITATIVE_DROPS.putIfAbsent(key, raw);
    return prev != null ? prev : raw;
  }

  private static PartyDungeonSync.DropAssignment assignAuthoritativeAliveDrop(
      DropKey key,
      PartyDungeonSync.RunSnapshot snapshot,
      String itemId,
      int quantity,
      List<Integer> aliveCandidates,
      int killerCharId) {
    int safeOwner = selectAliveOwner(key.partySerial(), snapshot, aliveCandidates, killerCharId);
    PartyDungeonSync.DropAssignment assigned =
        new PartyDungeonSync.DropAssignment(
            key.dropId(), itemId, quantity, safeOwner, snapshot.lootRule(), false);
    PartyDungeonSync.DropAssignment prev = AUTHORITATIVE_DROPS.putIfAbsent(key, assigned);
    if (prev != null) {
      return prev;
    }
    log.info(
        "[l008] Assigned party drop {} to alive member {} (party={}, rule={}, aliveCount={})",
        key.dropId(),
        safeOwner,
        key.partySerial(),
        snapshot.lootRule(),
        aliveCandidates.size());
    return assigned;
  }

  private static int selectAliveOwner(
      int partySerial,
      PartyDungeonSync.RunSnapshot snapshot,
      List<Integer> aliveCandidates,
      int killerCharId) {
    PartyModels.LootRule rule =
        snapshot.lootRule() == null ? PartyModels.LootRule.ROUND_ROBIN : snapshot.lootRule();
    return switch (rule) {
      case LEADER_MASTER -> selectAliveLeaderOrFallback(snapshot, aliveCandidates, killerCharId);
      case ROUND_ROBIN -> {
        AtomicInteger cursor =
            ALIVE_RR_CURSORS.computeIfAbsent(partySerial, ignored -> new AtomicInteger(0));
        int idx = Math.floorMod(cursor.getAndIncrement(), aliveCandidates.size());
        yield aliveCandidates.get(idx);
      }
      case RANDOM -> aliveCandidates.get(ThreadLocalRandom.current().nextInt(aliveCandidates.size()));
      case FREE_FOR_ALL -> selectAliveFallbackOwner(aliveCandidates, killerCharId);
    };
  }

  private static int selectAliveLeaderOrFallback(
      PartyDungeonSync.RunSnapshot snapshot, List<Integer> aliveCandidates, int killerCharId) {
    Integer firstMember = snapshot.memberVitals().keySet().iterator().next();
    if (firstMember != null && aliveCandidates.contains(firstMember)) {
      return firstMember;
    }
    return selectAliveFallbackOwner(aliveCandidates, killerCharId);
  }

  private static boolean isActiveRaidMember(
      P12WaveStateDao dao, int raidSerial, int characterId) {
    try {
      return dao.runAtomic(
          false,
          conn -> {
            try (PreparedStatement ps = conn.prepareStatement(SQL_QUERY_MEMBER_STATE)) {
              ps.setInt(1, raidSerial);
              ps.setInt(2, characterId);
              try (ResultSet rs = ps.executeQuery()) {
                return rs.next() && rs.getInt(1) == RAID_MEMBER_STATE_ACTIVE;
              }
            } catch (SQLException ex) {
              if (isMissingTableError(ex)) {
                log.debug("[l008] raid_member table absent; rejecting raid damage for char={}", characterId);
                return false;
              }
              throw ex;
            }
          });
    } catch (IllegalStateException ex) {
      log.warn("[l008] Raid member_state check failed raid={} char={}: {}", raidSerial, characterId, ex.getMessage());
      return false;
    }
  }

  private static boolean isMissingTableError(SQLException ex) {
    String msg = ex.getMessage();
    return msg != null && msg.contains("no such table");
  }

  private static List<Integer> collectAliveCandidates(
      PartyDungeonSync sync,
      int partySerial,
      PartyDungeonSync.RunSnapshot snapshot,
      Session killerSession,
      Map<Integer, Session> memberSessions) {
    List<Integer> alive = new ArrayList<>();
    for (Integer memberId : snapshot.memberVitals().keySet()) {
      Session memberSession = resolveMemberSession(memberId, killerSession, memberSessions);
      if (L008AliveStateGate.isPartyMemberAlive(sync, partySerial, memberId, memberSession)) {
        alive.add(memberId);
      }
    }
    return alive;
  }

  private static Session resolveMemberSession(
      int memberId, Session killerSession, Map<Integer, Session> memberSessions) {
    if (killerSession != null && killerSession.characterId() == memberId) {
      return killerSession;
    }
    return memberSessions == null ? null : memberSessions.get(memberId);
  }

  private static int selectAliveFallbackOwner(List<Integer> aliveCandidates, int killerCharId) {
    if (aliveCandidates.contains(killerCharId)) {
      return killerCharId;
    }
    return aliveCandidates.get(0);
  }
}
