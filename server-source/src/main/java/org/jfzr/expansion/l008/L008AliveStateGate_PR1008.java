// 【模块职责】提供跨 P12 上报、通关翻牌、组队分装与团本记伤的统一服务端存活态断言门禁。
// 【上游入口与下游输出】L008P12ReportGuard_PR1008、L008RaidCombatLootProxy_PR1008、L008SettlementClaimGuard_PR1008 调用本门禁；只读查询 Session、P12CombatReports 与 PartyDungeonSync。
// 【线程模型与不变量】无状态纯静态工具类，线程安全；任何空会话、非有限血量、hp <= 0 或 state.dead 均 fail-closed 判定为非存活。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 org.jfzr.expansion.L008DeadStateGateTest_PR1008 与 server-source/build.py 验证。

package org.jfzr.expansion.l008;

import org.jfzr.feature.P12CombatReports;
import org.jfzr.party.PartyDungeonSync;
import org.jfzr.session.Session;

/** Unified server-side alive-state assertion gate across combat, loot, party, and raid paths. */
public final class L008AliveStateGate_PR1008 {
  private L008AliveStateGate_PR1008() {}

  /**
   * Returns true only when the session is bound to a valid character, has finite positive
   * authoritative combat HP, and is not marked dead in {@link P12CombatReports}.
   */
  public static boolean isSessionAlive(Session session) {
    if (session == null || session.characterId() <= 0) {
      return false;
    }
    double hp = session.combatPlayerHp();
    if (!Double.isFinite(hp) || hp <= 0.0) {
      return false;
    }
    return !P12CombatReports.stateOf(session).dead;
  }

  /**
   * Returns true only when the party member is alive according to both the optional {@link Session}
   * (when supplied) and the active {@link PartyDungeonSync.RunSnapshot} vitals.
   */
  public static boolean isPartyMemberAlive(
      PartyDungeonSync sync, int partySerial, int characterId, Session optSession) {
    if (sync == null || partySerial <= 0 || characterId <= 0) {
      return false;
    }
    if (optSession != null) {
      if (optSession.characterId() != characterId || !isSessionAlive(optSession)) {
        return false;
      }
    }
    PartyDungeonSync.RunSnapshot snap = sync.snapshot(partySerial);
    if (snap == null || snap.completed()) {
      return false;
    }
    PartyDungeonSync.MemberVitals vitals = snap.memberVitals().get(characterId);
    return vitals != null && vitals.hp() > 0L;
  }
}
