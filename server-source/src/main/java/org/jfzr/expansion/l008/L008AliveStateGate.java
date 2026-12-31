// 【模块职责】提供跨 P12 战斗上报、团本记伤、组队分装与通关翻牌的统一服务端存活态断言门禁。
// 【上游入口与下游输出】由 L008P12ReportGuard、L008RaidCombatLootProxy、L008SettlementClaimGuard 调用；只读查询 Session、P12CombatReports 与 PartyDungeonSync 快照。
// 【线程模型与不变量】无状态纯只读判定，线程安全；要求 characterId>0、combatPlayerHp 为有限正数且 !state.dead，组队判定额外要求 MemberVitals.hp()>0。
// 【安全修改指南（供人类与轻量 AI 阅读）】严禁放宽 NaN/Infinity/<=0 血量校验；修改后运行 L008DeadStateGateTest 回归。

package org.jfzr.expansion.l008;

import org.jfzr.feature.P12CombatReports;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.session.Session;

/** Unified server-side alive-state assertion gate for L008 expansion guards and proxies. */
public final class L008AliveStateGate {
  private L008AliveStateGate() {}

  /**
   * Returns true iff the session belongs to an active character whose authoritative combat HP is
   * finite and strictly positive, and whose P12 actor report state is not marked dead.
   */
  public static boolean isSessionAlive(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    double hp = session.combatPlayerHp();
    if (!Double.isFinite(hp) || hp <= 0.0) {
      return false;
    }
    P12CombatReports.ActorReportState state = P12CombatReports.stateOf(session);
    return !state.dead;
  }

  /**
   * Returns true iff the specified party member is alive according to both the optional live
   * Session (when provided) and the PartyDungeonSync run snapshot's MemberVitals.
   */
  public static boolean isPartyMemberAlive(
      PartyDungeonSync sync, int partySerial, int characterId, Session optSession) {
    if (sync == null || partySerial <= 0 || characterId <= 0) {
      return false;
    }
    if (optSession != null && (optSession.characterId() != characterId || !isSessionAlive(optSession))) {
      return false;
    }
    PartyDungeonSync.RunSnapshot snapshot = sync.snapshot(partySerial);
    if (snapshot == null || snapshot.completed() || snapshot.memberVitals() == null) {
      return false;
    }
    PartyDungeonSync.MemberVitals vitals = snapshot.memberVitals().get(characterId);
    return vitals != null && vitals.hp() > 0L;
  }
}
