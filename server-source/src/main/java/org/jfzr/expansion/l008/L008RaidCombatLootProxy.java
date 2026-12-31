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
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.party.PartyDungeonSync;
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
   * alive party member (or 0 for FREE_FOR_ALL), falling back to an alive candidate if the
   * underlying PartyDungeonSync selected a dead member.
   */
  public static PartyDungeonSync.DropAssignment assignAlivePartyDrop(
      PartyDungeonSync sync,
      int partySerial,
      String dropId,
      String itemId,
      int quantity,
      Session killerSession,
      Map<Integer, Session> memberSessions) {
    if (sync == null || partySerial <= 0 || killerSession == null) {
      return null;
    }
    int killerCharId = killerSession.characterId();
    if (!L008AliveStateGate.isPartyMemberAlive(sync, partySerial, killerCharId, killerSession)) {
      return null;
    }
    List<Integer> aliveCandidates =
        collectAliveCandidates(sync, partySerial, killerSession, memberSessions);
    if (aliveCandidates.isEmpty()) {
      return null;
    }
    PartyDungeonSync.DropAssignment raw =
        sync.assignDrop(partySerial, dropId, itemId, quantity, killerCharId);
    if (raw == null || raw.freeForAll() || aliveCandidates.contains(raw.ownerCharId())) {
      return raw;
    }
    int safeOwner = selectAliveFallbackOwner(aliveCandidates, killerCharId);
    log.info(
        "[l008] Reassigned party drop {} from dead member {} to alive member {}",
        dropId,
        raw.ownerCharId(),
        safeOwner);
    return new PartyDungeonSync.DropAssignment(
        raw.dropId(), raw.itemId(), raw.quantity(), safeOwner, raw.rule(), false);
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
      Session killerSession,
      Map<Integer, Session> memberSessions) {
    PartyDungeonSync.RunSnapshot snapshot = sync.snapshot(partySerial);
    if (snapshot == null || snapshot.completed() || snapshot.memberVitals() == null) {
      return List.of();
    }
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
