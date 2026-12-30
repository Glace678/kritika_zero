// 【模块职责】登记原有组队、小游戏、竞技场、团队和交易的自有诊断标签。
// 【上游入口与下游输出】ClientUplinkTable 在固定原位置写入私有表；这是展示名，不是玩法分派或许可。
// 【线程模型与不变量】只在类初始化中按原次序写入调用方传入的表，辅助类不持有表引用。
// 【安全修改指南（供人类与轻量 AI 阅读）】改某一普通玩法标签需对照既有记录；不能把处理标志当作真机业务通过。

package org.jfzr.protocol;

import java.util.Map;

final class ClientGameplayDiagnostics {
  private static final String PARTY = "PartyRuntimeService live party handler";
  private static final String MINI_GAME = "PartyMiniGameService SQLite mini-game";
  private static final String PVP = "PvpMatchService SQLite pvp";
  private static final String RAID = "RaidInstanceService SQLite raid";

  private ClientGameplayDiagnostics() {}

  static void put(Map<Integer, Object[]> table, int opcode, int disposition, String name, String note) {
    table.put(opcode, new Object[] {disposition, name, note});
  }

  static void register(Map<Integer, Object[]> table) {
    miniGames(table);
    parties(table);
    arena(table);
    arena2(table);
    raids(table);
    trades(table);
  }

  private static void miniGames(Map<Integer, Object[]> table) {
    put(table, 671, 1, "ToServer::PartyMiniGameSystem::Start", MINI_GAME);
    put(table, 25534, 1, "ToServer::PartyMiniGameSystem::Action", MINI_GAME);
    put(table, 29585, 1, "ToServer::PartyMiniGameSystem::GoalEventStage", MINI_GAME);
    put(table, 32907, 1, "ToServer::PartyMiniGameSystem::AutoMatching", MINI_GAME);
    put(table, 33384, 1, "ToServer::PartyMiniGameSystem::Ready", MINI_GAME);
    put(table, 34343, 1, "ToServer::PartyMiniGameSystem::SelectMode", MINI_GAME);
    put(table, 47213, 1, "ToServer::PartyMiniGameSystem::EndEventStage", MINI_GAME);
  }

  private static void parties(Map<Integer, Object[]> table) {
    put(table, 2095, 1, "ToServer::PartySystem::RequestCreateParty", PARTY);
    put(table, 8931, 1, "ToServer::PartySystem::ChangePartyEnterWaitingState", PARTY);
    put(table, 12927, 1, "ToServer::PartySystem::Invite", PARTY);
    put(table, 16483, 1, "ToServer::PartySystem::RequestMyPartyInfo", PARTY);
    put(table, 16967, 1, "ToServer::PartySystem::StartPartyEnterWaiting", PARTY);
    put(table, 17232, 1, "ToServer::PartySystem::Accept", PARTY);
    put(table, 28376, 1, "ToServer::PartySystem::RequestChangePartyInfo", PARTY);
    put(table, 28619, 1, "ToServer::PartySystem::RequestJoinParty", PARTY);
    put(table, 30674, 1, "ToServer::PartySystem::AcceptJoinParty", PARTY);
    put(table, 33170, 1, "ToServer::PartySystem::RequestPlayerListForInvite", PARTY);
    put(table, 34420, 1, "ToServer::PartySystem::Kick", PARTY);
    put(table, 34578, 1, "ToServer::PartySystem::ChangeLeader", PARTY);
    put(table, 41259, 1, "ToServer::PartySystem::CancelPartyEnterWaiting", PARTY);
    put(table, 49178, 1, "ToServer::PartySystem::RequestPartyInfoList", PARTY);
    put(table, 50081, 1, "ToServer::PartySystem::RequestPartyInfo", PARTY);
    put(table, 59905, 1, "ToServer::PartySystem::StepInWarpGate", PARTY);
    put(table, 61622, 1, "ToServer::PartySystem::Leave", PARTY);
  }

  private static void arena(Map<Integer, Object[]> table) {
    put(table, 859, 1, "ToServer::PvpSystem::CancelPvpTournamentPreliminaryMatching", PVP);
    put(table, 1438, 1, "ToServer::PvpSystem::RequestEntrySelect", PVP);
    put(table, 2076, 1, "ToServer::PvpSystem::RequestEntrySelectTimeOut", PVP);
    put(table, 2176, 1, "ToServer::PvpSystem::RequestLeaveRoom", PVP);
    put(table, 2863, 1, "ToServer::PvpSystem::RequestPvpTournamentParticipationInfo", PVP);
    put(table, 2907, 1, "ToServer::PvpSystem::RequestCreatePvpItem", PVP);
    put(table, 4211, 1, "ToServer::PvpSystem::RequestKick", PVP);
    put(table, 4318, 1, "ToServer::PvpSystem::RequestPvpTournamentRankingInfo", PVP);
    put(table, 4838, 1, "ToServer::PvpSystem::JoinGuildSiegeEntry", PVP);
    put(table, 5245, 1, "ToServer::PvpSystem::GetGuildSiegeBattleResult", PVP);
    put(table, 6421, 1, "ToServer::PvpSystem::RequestChangingLeader", PVP);
    put(table, 8429, 1, "ToServer::PvpSystem::GiveUpPvp", PVP);
    put(table, 9794, 1, "ToServer::PvpSystem::RefreshCurrentGuildSiegeState", PVP);
    put(table, 9969, 1, "ToServer::PvpSystem::RequestTeamBattleRoundStart", PVP);
    put(table, 12788, 1, "ToServer::PvpSystem::KickGuildSiegeEntry", PVP);
    put(table, 14294, 1, "ToServer::PvpSystem::RequestJoinRoom", PVP);
    put(table, 14546, 1, "ToServer::PvpSystem::RequestRoomList", PVP);
    put(table, 16448, 1, "ToServer::PvpSystem::JoinChannel", PVP);
    put(table, 17069, 1, "ToServer::PvpSystem::RequestJoinedRoomInfoForWatch", PVP);
    put(table, 17367, 1, "ToServer::PvpSystem::RequestPlayerListForInvite", PVP);
    put(table, 20844, 1, "ToServer::PvpSystem::RequestEntryShow", PVP);
    put(table, 23311, 1, "ToServer::PvpSystem::RequestAddScore", PVP);
    put(table, 23727, 1, "ToServer::PvpSystem::RequestPvpTournamentFinalsInfo", PVP);
    put(table, 24768, 1, "ToServer::PvpSystem::RequestPvpTournamentMatchList", PVP);
    put(table, 26678, 1, "ToServer::PvpSystem::RequestPvpTournamentRankingList", PVP);
    put(table, 26775, 1, "ToServer::PvpSystem::RequestPvpRankList", PVP);
    put(table, 27587, 1, "ToServer::PvpSystem::StartPvp", PVP);
    put(table, 28515, 1, "ToServer::PvpSystem::CancelApplyPvpTournament", PVP);
    put(table, 29689, 1, "ToServer::PvpSystem::RequestRevive", PVP);
    put(table, 31865, 1, "ToServer::PvpSystem::RequestReady", PVP);
  }

  private static void arena2(Map<Integer, Object[]> table) {
    put(table, 33935, 1, "ToServer::PvpSystem::RequestMvp", PVP);
    put(table, 34710, 1, "ToServer::PvpSystem::RequestJoinChannel", PVP);
    put(table, 34971, 1, "ToServer::PvpSystem::JoinPvpTournamentFinalsRoom", PVP);
    put(table, 35799, 1, "ToServer::PvpSystem::RequestChangeRoomInfo", PVP);
    put(table, 36066, 1, "ToServer::PvpSystem::RequestChannelList", PVP);
    put(table, 37369, 1, "ToServer::PvpSystem::RequestChangeListType", PVP);
    put(table, 38105, 1, "ToServer::PvpSystem::JoinPvpTournamentPreliminaryMatching", PVP);
    put(table, 38422, 1, "ToServer::PvpSystem::ReturnChannel", PVP);
    put(table, 41150, 1, "ToServer::PvpSystem::RequestReturnRoom", PVP);
    put(table, 42803, 1, "ToServer::PvpSystem::LeaveGuildSiegeEntry", PVP);
    put(table, 42917, 1, "ToServer::PvpSystem::RequestScoreBoard", PVP);
    put(table, 43304, 1, "ToServer::PvpSystem::ChangeSlowDestroyRatio", PVP);
    put(table, 44213, 1, "ToServer::PvpSystem::RequestInvitePlayer", PVP);
    put(table, 46393, 1, "ToServer::PvpSystem::RequestReturnChannel", PVP);
    put(table, 50283, 1, "ToServer::PvpSystem::ApplyPvpTournament", PVP);
    put(table, 51073, 1, "ToServer::PvpSystem::JoinGuildSiege", PVP);
    put(table, 53624, 1, "ToServer::PvpSystem::RequestCreateRoom", PVP);
    put(table, 57082, 1, "ToServer::PvpSystem::RequestPvpTournamentParticipationReward", PVP);
    put(table, 57358, 1, "ToServer::PvpSystem::RequestPvpTournamentFinalsRoomInfo", PVP);
    put(table, 59605, 1, "ToServer::PvpSystem::RequestSlotClose", PVP);
    put(table, 60404, 1, "ToServer::PvpSystem::CountdownEnd", PVP);
    put(table, 61961, 1, "ToServer::PvpSystem::WinSubstage", PVP);
    put(table, 62466, 1, "ToServer::PvpSystem::RequestTrial", PVP);
  }

  private static void raids(Map<Integer, Object[]> table) {
    put(table, 6847, 1, "ToServer::RaidSystem::RefreshWorldBoss", RAID);
    put(table, 13914, 1, "ToServer::RaidSystem::RaidFail", RAID);
    put(table, 17278, 1, "ToServer::RaidSystem::UpdateAllRaidStageState", RAID);
    put(table, 17460, 1, "ToServer::RaidSystem::UnregisterJoinRaidRequester", RAID);
    put(table, 18177, 1, "ToServer::RaidSystem::KickMemberFromRaid", RAID);
    put(table, 18702, 1, "ToServer::RaidSystem::InviteJoinRaidRequester", RAID);
    put(table, 21343, 1, "ToServer::RaidSystem::LeaveWaitingVillage", RAID);
    put(table, 21853, 1, "ToServer::RaidSystem::AutoJoinDelayMember", RAID);
    put(table, 22405, 1, "ToServer::RaidSystem::RequestJoinRaidList", RAID);
    put(table, 22512, 1, "ToServer::RaidSystem::UpdateRaidMemberInfo", RAID);
    put(table, 22947, 1, "ToServer::RaidSystem::EditRaid", RAID);
    put(table, 26714, 1, "ToServer::RaidSystem::CreateRaid", RAID);
    put(table, 27466, 1, "ToServer::RaidSystem::AnswerJoinRaidRequester", RAID);
    put(table, 29246, 1, "ToServer::RaidSystem::CancelKickMemberFromRaid", RAID);
    put(table, 34139, 1, "ToServer::RaidSystem::SetRaidParty", RAID);
    put(table, 37624, 1, "ToServer::RaidSystem::RequestJoinRaid", RAID);
    put(table, 38896, 1, "ToServer::RaidSystem::AnswerKickMemberFromRaid", RAID);
    put(table, 41248, 1, "ToServer::RaidSystem::JoinWaitingVillage", RAID);
    put(table, 41335, 1, "ToServer::RaidSystem::RequestRaidList", RAID);
    put(table, 47891, 1, "ToServer::RaidSystem::RegisterJoinRaidList", RAID);
    put(table, 50425, 1, "ToServer::RaidSystem::RequestStartRaid", RAID);
    put(table, 51811, 1, "ToServer::RaidSystem::LeaveRaid", RAID);
    put(table, 54748, 1, "ToServer::RaidSystem::ChangeLeader", RAID);
    put(table, 55759, 1, "ToServer::RaidSystem::RemoveTimeoutMembers", RAID);
    put(table, 58656, 1, "ToServer::RaidSystem::RegisterJoinRaidRequester", RAID);
    put(table, 61963, 1, "ToServer::RaidSystem::RequestRaidSimpleInfo", RAID);
    put(table, 64728, 1, "ToServer::RaidSystem::ChangeRaidReadyState", RAID);
    put(table, 64838, 1, "ToServer::RaidSystem::AnswerJoinRaid", RAID);
  }

  private static void trades(Map<Integer, Object[]> table) {
    put(table, 16654, 1, "ToServer::TradeSystem::PutGold", "TradeTransactionService SQLite escrow");
    put(table, 20485, 1, "ToServer::TradeSystem::SecondConfirm", "TradeTransactionService atomic settlement");
    put(table, 32683, 1, "ToServer::TradeSystem::PutItem", "TradeTransactionService UID-verified escrow");
    put(table, 37344, 1, "ToServer::TradeSystem::Cancel", "TradeTransactionService escrow rollback");
    put(table, 42545, 1, "ToServer::TradeSystem::Answer", "TradeTransactionService bilateral accept");
    put(table, 54652, 1, "ToServer::TradeSystem::FirstConfirm", "TradeTransactionService first lock");
    put(table, 64968, 1, "ToServer::TradeSystem::Begin", "TradeTransactionService begin session");
  }
}
