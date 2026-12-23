// 【模块职责】登记原有组队、小游戏、竞技场、团队和交易的自有诊断标签。
// 【上游入口与下游输出】ClientUplinkTable 在固定原位置写入私有表；这是展示名，不是玩法分派或许可。
// 【线程模型与不变量】只在类初始化中按原次序写入调用方传入的表，辅助类不持有表引用。
// 【安全修改指南（供人类与轻量 AI 阅读）】改某一普通玩法标签需对照既有记录；不能把处理标志当作真机业务通过。

package org.jfzr.protocol;

import java.util.Map;

final class ClientGameplayDiagnostics {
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
    put(table, 671, 1, "ToServer::PartyMiniGameSystem::Start", "PartyMiniGameService SQLite mini-game");
    put(table, 25534, 1, "ToServer::PartyMiniGameSystem::Action", "PartyMiniGameService SQLite mini-game");
    put(table, 29585, 1, "ToServer::PartyMiniGameSystem::GoalEventStage", "PartyMiniGameService SQLite mini-game");
    put(table, 32907, 1, "ToServer::PartyMiniGameSystem::AutoMatching", "PartyMiniGameService SQLite mini-game");
    put(table, 33384, 1, "ToServer::PartyMiniGameSystem::Ready", "PartyMiniGameService SQLite mini-game");
    put(table, 34343, 1, "ToServer::PartyMiniGameSystem::SelectMode", "PartyMiniGameService SQLite mini-game");
    put(table, 47213, 1, "ToServer::PartyMiniGameSystem::EndEventStage", "PartyMiniGameService SQLite mini-game");
  }

  private static void parties(Map<Integer, Object[]> table) {
    put(table, 2095, 1, "ToServer::PartySystem::RequestCreateParty", "PartyRuntimeService live party handler");
    put(table, 8931, 1, "ToServer::PartySystem::ChangePartyEnterWaitingState", "PartyRuntimeService live party handler");
    put(table, 12927, 1, "ToServer::PartySystem::Invite", "PartyRuntimeService live party handler");
    put(table, 16483, 1, "ToServer::PartySystem::RequestMyPartyInfo", "PartyRuntimeService live party handler");
    put(table, 16967, 1, "ToServer::PartySystem::StartPartyEnterWaiting", "PartyRuntimeService live party handler");
    put(table, 17232, 1, "ToServer::PartySystem::Accept", "PartyRuntimeService live party handler");
    put(table, 28376, 1, "ToServer::PartySystem::RequestChangePartyInfo", "PartyRuntimeService live party handler");
    put(table, 28619, 1, "ToServer::PartySystem::RequestJoinParty", "PartyRuntimeService live party handler");
    put(table, 30674, 1, "ToServer::PartySystem::AcceptJoinParty", "PartyRuntimeService live party handler");
    put(table, 33170, 1, "ToServer::PartySystem::RequestPlayerListForInvite", "PartyRuntimeService live party handler");
    put(table, 34420, 1, "ToServer::PartySystem::Kick", "PartyRuntimeService live party handler");
    put(table, 34578, 1, "ToServer::PartySystem::ChangeLeader", "PartyRuntimeService live party handler");
    put(table, 41259, 1, "ToServer::PartySystem::CancelPartyEnterWaiting", "PartyRuntimeService live party handler");
    put(table, 49178, 1, "ToServer::PartySystem::RequestPartyInfoList", "PartyRuntimeService live party handler");
    put(table, 50081, 1, "ToServer::PartySystem::RequestPartyInfo", "PartyRuntimeService live party handler");
    put(table, 59905, 1, "ToServer::PartySystem::StepInWarpGate", "PartyRuntimeService live party handler");
    put(table, 61622, 1, "ToServer::PartySystem::Leave", "PartyRuntimeService live party handler");
  }

  private static void arena(Map<Integer, Object[]> table) {
    put(table, 859, 1, "ToServer::PvpSystem::CancelPvpTournamentPreliminaryMatching", "PvpMatchService SQLite pvp");
    put(table, 1438, 1, "ToServer::PvpSystem::RequestEntrySelect", "PvpMatchService SQLite pvp");
    put(table, 2076, 1, "ToServer::PvpSystem::RequestEntrySelectTimeOut", "PvpMatchService SQLite pvp");
    put(table, 2176, 1, "ToServer::PvpSystem::RequestLeaveRoom", "PvpMatchService SQLite pvp");
    put(table, 2863, 1, "ToServer::PvpSystem::RequestPvpTournamentParticipationInfo", "PvpMatchService SQLite pvp");
    put(table, 2907, 1, "ToServer::PvpSystem::RequestCreatePvpItem", "PvpMatchService SQLite pvp");
    put(table, 4211, 1, "ToServer::PvpSystem::RequestKick", "PvpMatchService SQLite pvp");
    put(table, 4318, 1, "ToServer::PvpSystem::RequestPvpTournamentRankingInfo", "PvpMatchService SQLite pvp");
    put(table, 4838, 1, "ToServer::PvpSystem::JoinGuildSiegeEntry", "PvpMatchService SQLite pvp");
    put(table, 5245, 1, "ToServer::PvpSystem::GetGuildSiegeBattleResult", "PvpMatchService SQLite pvp");
    put(table, 6421, 1, "ToServer::PvpSystem::RequestChangingLeader", "PvpMatchService SQLite pvp");
    put(table, 8429, 1, "ToServer::PvpSystem::GiveUpPvp", "PvpMatchService SQLite pvp");
    put(table, 9794, 1, "ToServer::PvpSystem::RefreshCurrentGuildSiegeState", "PvpMatchService SQLite pvp");
    put(table, 9969, 1, "ToServer::PvpSystem::RequestTeamBattleRoundStart", "PvpMatchService SQLite pvp");
    put(table, 12788, 1, "ToServer::PvpSystem::KickGuildSiegeEntry", "PvpMatchService SQLite pvp");
    put(table, 14294, 1, "ToServer::PvpSystem::RequestJoinRoom", "PvpMatchService SQLite pvp");
    put(table, 14546, 1, "ToServer::PvpSystem::RequestRoomList", "PvpMatchService SQLite pvp");
    put(table, 16448, 1, "ToServer::PvpSystem::JoinChannel", "PvpMatchService SQLite pvp");
    put(table, 17069, 1, "ToServer::PvpSystem::RequestJoinedRoomInfoForWatch", "PvpMatchService SQLite pvp");
    put(table, 17367, 1, "ToServer::PvpSystem::RequestPlayerListForInvite", "PvpMatchService SQLite pvp");
    put(table, 20844, 1, "ToServer::PvpSystem::RequestEntryShow", "PvpMatchService SQLite pvp");
    put(table, 23311, 1, "ToServer::PvpSystem::RequestAddScore", "PvpMatchService SQLite pvp");
    put(table, 23727, 1, "ToServer::PvpSystem::RequestPvpTournamentFinalsInfo", "PvpMatchService SQLite pvp");
    put(table, 24768, 1, "ToServer::PvpSystem::RequestPvpTournamentMatchList", "PvpMatchService SQLite pvp");
    put(table, 26678, 1, "ToServer::PvpSystem::RequestPvpTournamentRankingList", "PvpMatchService SQLite pvp");
    put(table, 26775, 1, "ToServer::PvpSystem::RequestPvpRankList", "PvpMatchService SQLite pvp");
    put(table, 27587, 1, "ToServer::PvpSystem::StartPvp", "PvpMatchService SQLite pvp");
    put(table, 28515, 1, "ToServer::PvpSystem::CancelApplyPvpTournament", "PvpMatchService SQLite pvp");
    put(table, 29689, 1, "ToServer::PvpSystem::RequestRevive", "PvpMatchService SQLite pvp");
    put(table, 31865, 1, "ToServer::PvpSystem::RequestReady", "PvpMatchService SQLite pvp");
  }

  private static void arena2(Map<Integer, Object[]> table) {
    put(table, 33935, 1, "ToServer::PvpSystem::RequestMvp", "PvpMatchService SQLite pvp");
    put(table, 34710, 1, "ToServer::PvpSystem::RequestJoinChannel", "PvpMatchService SQLite pvp");
    put(table, 34971, 1, "ToServer::PvpSystem::JoinPvpTournamentFinalsRoom", "PvpMatchService SQLite pvp");
    put(table, 35799, 1, "ToServer::PvpSystem::RequestChangeRoomInfo", "PvpMatchService SQLite pvp");
    put(table, 36066, 1, "ToServer::PvpSystem::RequestChannelList", "PvpMatchService SQLite pvp");
    put(table, 37369, 1, "ToServer::PvpSystem::RequestChangeListType", "PvpMatchService SQLite pvp");
    put(table, 38105, 1, "ToServer::PvpSystem::JoinPvpTournamentPreliminaryMatching", "PvpMatchService SQLite pvp");
    put(table, 38422, 1, "ToServer::PvpSystem::ReturnChannel", "PvpMatchService SQLite pvp");
    put(table, 41150, 1, "ToServer::PvpSystem::RequestReturnRoom", "PvpMatchService SQLite pvp");
    put(table, 42803, 1, "ToServer::PvpSystem::LeaveGuildSiegeEntry", "PvpMatchService SQLite pvp");
    put(table, 42917, 1, "ToServer::PvpSystem::RequestScoreBoard", "PvpMatchService SQLite pvp");
    put(table, 43304, 1, "ToServer::PvpSystem::ChangeSlowDestroyRatio", "PvpMatchService SQLite pvp");
    put(table, 44213, 1, "ToServer::PvpSystem::RequestInvitePlayer", "PvpMatchService SQLite pvp");
    put(table, 46393, 1, "ToServer::PvpSystem::RequestReturnChannel", "PvpMatchService SQLite pvp");
    put(table, 50283, 1, "ToServer::PvpSystem::ApplyPvpTournament", "PvpMatchService SQLite pvp");
    put(table, 51073, 1, "ToServer::PvpSystem::JoinGuildSiege", "PvpMatchService SQLite pvp");
    put(table, 53624, 1, "ToServer::PvpSystem::RequestCreateRoom", "PvpMatchService SQLite pvp");
    put(table, 57082, 1, "ToServer::PvpSystem::RequestPvpTournamentParticipationReward", "PvpMatchService SQLite pvp");
    put(table, 57358, 1, "ToServer::PvpSystem::RequestPvpTournamentFinalsRoomInfo", "PvpMatchService SQLite pvp");
    put(table, 59605, 1, "ToServer::PvpSystem::RequestSlotClose", "PvpMatchService SQLite pvp");
    put(table, 60404, 1, "ToServer::PvpSystem::CountdownEnd", "PvpMatchService SQLite pvp");
    put(table, 61961, 1, "ToServer::PvpSystem::WinSubstage", "PvpMatchService SQLite pvp");
    put(table, 62466, 1, "ToServer::PvpSystem::RequestTrial", "PvpMatchService SQLite pvp");
  }

  private static void raids(Map<Integer, Object[]> table) {
    put(table, 6847, 1, "ToServer::RaidSystem::RefreshWorldBoss", "RaidInstanceService SQLite raid");
    put(table, 13914, 1, "ToServer::RaidSystem::RaidFail", "RaidInstanceService SQLite raid");
    put(table, 17278, 1, "ToServer::RaidSystem::UpdateAllRaidStageState", "RaidInstanceService SQLite raid");
    put(table, 17460, 1, "ToServer::RaidSystem::UnregisterJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(table, 18177, 1, "ToServer::RaidSystem::KickMemberFromRaid", "RaidInstanceService SQLite raid");
    put(table, 18702, 1, "ToServer::RaidSystem::InviteJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(table, 21343, 1, "ToServer::RaidSystem::LeaveWaitingVillage", "RaidInstanceService SQLite raid");
    put(table, 21853, 1, "ToServer::RaidSystem::AutoJoinDelayMember", "RaidInstanceService SQLite raid");
    put(table, 22405, 1, "ToServer::RaidSystem::RequestJoinRaidList", "RaidInstanceService SQLite raid");
    put(table, 22512, 1, "ToServer::RaidSystem::UpdateRaidMemberInfo", "RaidInstanceService SQLite raid");
    put(table, 22947, 1, "ToServer::RaidSystem::EditRaid", "RaidInstanceService SQLite raid");
    put(table, 26714, 1, "ToServer::RaidSystem::CreateRaid", "RaidInstanceService SQLite raid");
    put(table, 27466, 1, "ToServer::RaidSystem::AnswerJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(table, 29246, 1, "ToServer::RaidSystem::CancelKickMemberFromRaid", "RaidInstanceService SQLite raid");
    put(table, 34139, 1, "ToServer::RaidSystem::SetRaidParty", "RaidInstanceService SQLite raid");
    put(table, 37624, 1, "ToServer::RaidSystem::RequestJoinRaid", "RaidInstanceService SQLite raid");
    put(table, 38896, 1, "ToServer::RaidSystem::AnswerKickMemberFromRaid", "RaidInstanceService SQLite raid");
    put(table, 41248, 1, "ToServer::RaidSystem::JoinWaitingVillage", "RaidInstanceService SQLite raid");
    put(table, 41335, 1, "ToServer::RaidSystem::RequestRaidList", "RaidInstanceService SQLite raid");
    put(table, 47891, 1, "ToServer::RaidSystem::RegisterJoinRaidList", "RaidInstanceService SQLite raid");
    put(table, 50425, 1, "ToServer::RaidSystem::RequestStartRaid", "RaidInstanceService SQLite raid");
    put(table, 51811, 1, "ToServer::RaidSystem::LeaveRaid", "RaidInstanceService SQLite raid");
    put(table, 54748, 1, "ToServer::RaidSystem::ChangeLeader", "RaidInstanceService SQLite raid");
    put(table, 55759, 1, "ToServer::RaidSystem::RemoveTimeoutMembers", "RaidInstanceService SQLite raid");
    put(table, 58656, 1, "ToServer::RaidSystem::RegisterJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(table, 61963, 1, "ToServer::RaidSystem::RequestRaidSimpleInfo", "RaidInstanceService SQLite raid");
    put(table, 64728, 1, "ToServer::RaidSystem::ChangeRaidReadyState", "RaidInstanceService SQLite raid");
    put(table, 64838, 1, "ToServer::RaidSystem::AnswerJoinRaid", "RaidInstanceService SQLite raid");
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
