// 【模块职责】管理组队、小游戏与排名的普通查询及已报名活动。
// 【上游入口与下游输出】自有社交分发器调用；玩法服务和 SQLite 保持原入口。
// 【线程模型与不变量】队伍状态按实际角色索引，查询和活动回执仍互相独立。
// 【安全修改指南（供人类与轻量 AI 阅读）】检查创建队伍和重查状态；不得增加权限、奖励或跨队信息。

package org.jfzr.feature;

import static org.jfzr.feature.P12SocialService.PartyRosterState;

import java.util.concurrent.ConcurrentHashMap;

import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import static org.jfzr.feature.P12SocialService.OP_PARTY_CREATE;
import static org.jfzr.feature.P12SocialService.OP_PARTY_MINIGAME_START;

final class PartyAndRankActivity {
  private static final ConcurrentHashMap<Integer, PartyRosterState> PARTY_ROSTERS =
      new ConcurrentHashMap<>();

  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(P12SocialService.class);

  private PartyAndRankActivity() {}

  static PartyRosterState currentPartyRoster(int characterId) {
    return PARTY_ROSTERS.get(characterId);
  }

  static void handlePartyAndRaid(P12WaveStateDao stateDao, int characterId,
      Session clientSession, String systemName, Packet packet, Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("RaidSystem".equals(systemName) && org.jfzr.pvp.RaidInstanceService.supports(opcode)) {
      org.jfzr.pvp.RaidInstanceService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("PartyMiniGameSystem".equals(systemName)
        && org.jfzr.pvp.PartyMiniGameService.supports(opcode)) {
      try {
        org.jfzr.pvp.PartyMiniGameService.handlePacket(
            stateDao, characterId, clientSession, packet, overrides);
      } catch (P12WaveStateDao.BusinessRejectionException rejected) {
        log.debug("[minigame] op=0x{} char={} rejected: {}", Integer.toHexString(opcode), characterId,
            rejected.getMessage());
        overrides.put("Result", 1);
      }
      return;
    }
    String account = clientSession.account() == null ? "Player" : clientSession.account();
    PartyRosterState prev = PARTY_ROSTERS.get(characterId);
    int prevScore = prev == null ? 0 : prev.minigameScore();
    String partyId = prev == null ? "party-" + characterId : prev.partyId();
    String state = systemName + ":" + Integer.toHexString(opcode).toUpperCase();
    PartyRosterState roster =
        new PartyRosterState(partyId, characterId, systemName, prevScore, state);
    PARTY_ROSTERS.put(characterId, roster);
    stateDao.upsertPartyRoster(partyId, characterId, account, systemName, prevScore, state);
    if (opcode == OP_PARTY_CREATE || opcode == OP_PARTY_MINIGAME_START) {
      stateDao.putPreference(characterId, "party_state", state);
    }
  }

  static void handleRank(P12WaveStateDao stateDao, int characterId, Session clientSession,
      Packet packet, Map<String, Object> overrides) {
    if (org.jfzr.pvp.RankingPersistenceService.supports(packet.opcode())) {
      org.jfzr.pvp.RankingPersistenceService.handlePacket(
          stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    overrides.put("TotalCount", 0L);
    overrides.put("TotalRankCount", 0L);
    overrides.put("ListCount", 0L);
  }
}
