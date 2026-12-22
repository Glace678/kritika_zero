/* 【模块职责】提供已知上行的诊断名称与去向说明。
 * 【上游入口与下游输出】GameHandler 未路由记录用 known、disposition、name；0xC356 与 0x4BB9 名称列于表中。
 * 【线程模型与不变量】表在静态初始化填充；诊断标志不是正式分派或成功授权。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增 opcode 先对照真实路由，再跑 ZenithDispatchRegression。
 */

package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;

public final class ClientUplinkTable {
  public static final int OP_SKILL_BAR_CHANGE = 65242;
  public static final int RECORD = 0;
  public static final int REPLY = 1;
  private static final Map<Integer, Object[]> T = new LinkedHashMap<>();

  private static void put(int putIndex, int inputPutIndex, String putKey, String inputPutKey) {
    T.put(putIndex, new Object[] {inputPutIndex, putKey, inputPutKey});
  }

  private ClientUplinkTable() {}

  public static boolean known(int knownIndex) {
    return T.containsKey(knownIndex);
  }

  public static String name(int nameIndex) {
    Object[] arguments = T.get(nameIndex);
    return arguments == null ? null : (String) arguments[1];
  }

  public static int disposition(int dispositionIndex) {
    Object[] arguments = T.get(dispositionIndex);
    return arguments == null ? -1 : (Integer) arguments[0];
  }

  public static String note(int noteIndex) {
    Object[] arguments = T.get(noteIndex);
    return arguments == null ? null : (String) arguments[2];
  }

  public static Map<Integer, Object[]> all() {
    var snapshot = new LinkedHashMap<Integer, Object[]>();
    T.forEach((code, definition) -> snapshot.put(code, definition.clone()));
    return java.util.Collections.unmodifiableMap(snapshot);
  }

  static {
    put(1601, 1, "ToServer::TitleSystem::RequestList", "Own earned titles");
    put(
        29803,
        1,
        "ToServer::TitleSystem::RequestSelect",
        "Select owned title and update its passive status");
    put(
        65356,
        1,
        "ToServer::DailyTodoSystem::AcceptOnceDailyTodo",
        "Verified native once-mission vector");
    put(
        54234,
        1,
        "ToServer::DailyTodoSystem::RequestDailyTodoComplete",
        "Verified once-mission completion");
    put(
        41269,
        1,
        "ToServer::RankSystem::GetWeeklyDpsTopRankersName",
        "No offline global ranking entrants");
    put(
        19385,
        0,
        "ToServer::RankSystem::GetWorldBossReward",
        "Native identity verified; reward state contract pending");
    put(
        50006,
        0,
        "ToServer::RankSystem::GetWorldBossInfo",
        "Native identity verified; arena behavior pending");
    put(
        19958,
        0,
        "Both::DeadlySkillSystem::DeadlySkillModeChangePacket",
        "Not a standalone offline query");
    put(63650, 0, "Both::ActionSystem::VillageActionSyncPacket", "Not a standalone offline query");
    put(
        12058,
        1,
        "ToServer::PvpSystem::GetPvpTournamentFinalPlayerIds",
        "No local tournament finalists");
    put(
        30880,
        1,
        "ToServer::SessionSystem::ShowHideEquipments",
        "Validated local equipment preference");
    put(61776, 1, "ToServer::MailSystem::MailList", "Owned local mailbox list");
    put(40140, 1, "ToServer::MailSystem::MailContents", "Owned local message");
    put(12438, 1, "ToServer::MailSystem::GetAttachments", "Idempotent atomic local claim");
    put(10486, 1, "ToServer::MailSystem::MailRemove", "Owned, read and empty or claimed");
    put(
        55371,
        1,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionTopRankList",
        "Verified empty offline ranking");
    put(
        65242,
        1,
        "ToServer::ActorSystem::SetQuickSlot",
        "u32 槽位号 + wstr 技能名；技能栏拖拽换位，落库到 character_skill.slot_order");
    put(
        26332,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "53B: u32 serial + u32 idx + u32 hash + f32x4 + ...；移动/朝向同步，官方广播给他人");
    put(
        45832,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "16B: u32 serial + u32 2 + u32 hash + u32\uff1b\u52a8\u4f5c/\u72b6\u6001\u540c\u6b65");
    put(
        2522,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "17B: u32 serial + u32 hash + wstr(\u5982 3\"-1\") + ...\uff1b\u72b6\u6001\u53d8\u66f4(ChangeStatus)");
    put(
        4985,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "27B: u32 serial + f32 x + f32 y + f32 z + f32x2\uff1b\u4f4d\u7f6e\u4e0a\u62a5");
    put(
        16108,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "60B: u32 serial + u32 0x79 + u32 hash + f32xN；技能动作同步(SkillActionSync)");
    put(
        7810,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "263B: u32 magic 0xCE8E35FB + u32 count + count x \u8bb0\u5f55\uff1b\u6218\u6597\u540c\u6b65");
    put(
        5785,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "7B: u32 serial + u24\uff1bactor \u901a\u77e5");
    put(
        29041,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "23B: u32 serial + u32 2 + u32 hash + f32 x2\uff1b\u72b6\u6001\u589e\u91cf(StartStatusDelta)");
    put(
        241,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "11B: u32 serial + u32 4 + u24\uff1bserial \u7ea7\u901a\u77e5");
    put(
        11466,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "85B: u32 magic 0x393C9441 + u32 count + u32 hash + serial x3 + ...\uff1b\u6279\u91cf(3 actor)");
    put(
        36188,
        0,
        "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
        "Stage-load telemetry; GameHandler also routes this opcode to the stage-loaded acknowledgement.");
    put(28971, 1, "ToServer::SessionSystem::LogOn", "\u767b\u5f55");
    put(58300, 1, "ToServer::SessionSystem::ListPlayers", "\u89d2\u8272\u5217\u8868");
    put(36015, 1, "ToServer::SessionSystem::SelectPlayer", "\u9009\u89d2");
    put(63239, 1, "ToServer::SessionSystem::RequestChannelList", "\u9891\u9053\u5217\u8868");
    put(4761, 1, "ToServer::SessionSystem::RequestSwitchChannel", "\u8bf7\u6c42\u5207\u9891\u9053");
    put(46725, 1, "ToServer::SessionSystem::SwitchChannel", "\u5207\u9891\u9053(\u4e0a\u884c)");
    put(
        48859,
        1,
        "ToServer::SessionSystem::RequestSecondPasswordState",
        "\u4e8c\u7ea7\u5bc6\u7801\u72b6\u6001");
    put(
        43611,
        1,
        "ToServer::SessionSystem::RequestServerTime",
        "\u8bf7\u6c42\u670d\u52a1\u5668\u65f6\u95f4");
    put(
        58185,
        0,
        "ToServer::SessionSystem::ShutDown",
        "\u5ba2\u6237\u7aef\u8bf7\u6c42\u5173\u95ed");
    put(33002, 1, "ToServer::SessionSystem::GetAccountOption", "Owned persisted account options");
    put(
        63849,
        0,
        "ToServer::SessionSystem::UpdateAccountOption",
        "账号选项上报（body 含明文 Base64）；官方不回包");
    put(26606, 1, "ToServer::StageSystem::JoinVillage", "\u8fdb\u5165\u6751\u5e84/\u5173\u5361");
    put(
        53775,
        1,
        "ToServer::StageSystem::StartStage",
        "\u5f00\u59cb\u5173\u5361(\u5730\u56fe\u6570\u636e)");
    put(
        65175,
        1,
        "ToServer::StageSystem::LoadEnd",
        "\u5ba2\u6237\u7aef\u52a0\u8f7d\u5b8c\u6210(\u2192 0x7B86)");
    put(36915, 1, "ToServer::StageSystem::ActorsLoaded", "actor \u52a0\u8f7d\u5b8c\u6210");
    put(
        2828,
        1,
        "ToServer::StageSystem::SyncProgressBarValue",
        "\u8fdb\u5ea6\u4e0a\u62a5(\u2192 0x1168)");
    put(55123, 1, "ToServer::StageSystem::ChangeSector", "\u6362\u533a\u8bf7\u6c42");
    put(
        6941,
        1,
        "ToServer::StageSystem::StageReward",
        "\u7ed3\u7b97\u7ffb\u724c\u786e\u8ba4(\u2192 \u5956\u52b1\u5e27 334-340)");
    put(35926, 1, "ToServer::StageSystem::DestroyActors", "\u9500\u6bc1 actor(\u2192 0xF7C0)");
    put(
        26069,
        1,
        "ToServer::StageSystem::_EnterPopStageWarpGate",
        "踏入副本选择传送门(→ 0x9D7F 可进入关卡列表)");
    put(
        30122,
        1,
        "ToServer::ActorSystem::StepInWarpGate",
        "\u8e0f\u5165\u4f20\u9001\u95e8\u4e0a\u62a5");
    put(
        42680,
        1,
        "ToServer::ActionSystem::RequestProjectileHit",
        "\u547d\u4e2d\u4e0a\u62a5(\u2192 0xE776)");
    put(43422, 0, "ToServer::ActionSystem::UseSkill", "\u6280\u80fd\u4f7f\u7528\u4e0a\u62a5");
    put(49002, 0, "ToServer::ActorSystem::Activity", "\u6d3b\u52a8/\u884c\u4e3a\u4e0a\u62a5");
    put(
        13090,
        1,
        "ToServer::QuestSystem::RequestCompletedQuestList",
        "\u5df2\u5b8c\u6210\u4efb\u52a1\u5217\u8868");
    put(
        54906,
        1,
        "ToServer::SectorSpecificEventSystem::LocationConditionAchieve",
        "\u4f4d\u7f6e\u6761\u4ef6\u8fbe\u6210\u4e0a\u62a5(\u2192 0x7BCD)");
    put(
        61406,
        1,
        "ToServer::QuestSystem::UpdateNotice",
        "\u8ffd\u8e2a\u5217\u8868\u53d8\u66f4\u4e0a\u62a5(\u2192 0x3D7E)");
    put(
        1202,
        1,
        "ToServer::QuestSystem::Accept",
        "\u4efb\u52a1\u63a5\u53d6\u4e0e\u521d\u59cb\u6761\u4ef6\u540c\u6b65");
    put(312, 1, "ToServer::QuestSystem::Complete", "\u4efb\u52a1 NPC \u4ea4\u4ed8");
    put(
        141,
        1,
        "ToServer::QuestSystem::GiveUp",
        "\u653e\u5f03\u4efb\u52a1\u5e76\u79fb\u9664\u8ffd\u8e2a");
    put(53327, 1, "ToServer::TutorialSystem::SetTutorial", "\u6559\u5b66\u72b6\u6001");
    put(
        65316,
        1,
        "ToServer::QuestSystem::RequestCompletedPvpMissions",
        "\u5df2\u5b8c\u6210 PvP \u4efb\u52a1");
    put(
        10444,
        0,
        "ToServer::EventSystem::RequestConnectionTimeSave",
        "\u5b98\u65b9\u4e0d\u56de\u5305\uff08\u65e7\u7aef\u5df2\u6838\u5b9e\uff09");
    put(
        10952,
        0,
        "ToServer::GuildSystem::RequestFloatingUIGuildInfo",
        "\u5355\u673a\u65e0\u516c\u4f1a");
    put(
        44505,
        1,
        "ToServer::CashShopSystem::RequestDiscountCouponList",
        "\u5355\u673a\u65e0\u5546\u57ce");
    put(32119, 0, "ToServer::CashShopSystem::_RequestCashInfo", "\u5355\u673a\u65e0\u5546\u57ce");
    put(
        30099,
        0,
        "ToServer::CashShopSystem::RequestDirectPurchaseProductInfoList",
        "\u5355\u673a\u65e0\u5546\u57ce");
    put(
        52904,
        1,
        "ToServer::CashShopSystem::RequestPeriodPackageInfoList",
        "\u5355\u673a\u65e0\u5546\u57ce");
    put(
        16273,
        1,
        "ToServer::InventorySystem::ChangeVisibleAvatar",
        "\u5916\u89c2\u53ef\u89c1\u6027");
    put(19214, 0, "ToServer::ActorSystem::ExpireMembership", "\u4f1a\u5458\u5230\u671f");
    put(
        6147,
        1,
        "ToServer::FriendSystem::RequestFriendApplyInfos",
        "\u5355\u673a\u65e0\u597d\u53cb");
    put(9255, 1, "ToServer::FriendSystem::RequestBlockingList", "\u5355\u673a\u65e0\u597d\u53cb");
    put(42678, 1, "ToServer::FriendSystem::RequestFriendInfos", "\u5355\u673a\u65e0\u597d\u53cb");
    put(25998, 0, "ToServer::PvpSystem::GetPvpTournamentWinner", "\u5355\u673a\u65e0 PvP");
    put(26100, 0, "ToServer::PvpSystem::UpdatePvpTournamentCancel", "\u5355\u673a\u65e0 PvP");
    put(28089, 0, "ToServer::PvpSystem::RequestSetPvpAwaiting", "\u5355\u673a\u65e0 PvP");
    put(
        31786,
        1,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionClearInfo",
        "\u5355\u673a\u65e0\u516c\u4f1a\u8fdc\u5f81");
    put(42501, 0, "ToServer::GuildSystem::RequestMyGuildInfo", "\u5355\u673a\u65e0\u516c\u4f1a");
    put(47732, 0, "ToServer::GuildSystem::GetSiegeOwners", "\u5355\u673a\u65e0\u653b\u57ce");
    put(55613, 0, "ToServer::GuildSystem::GetSiegeBidList", "\u5355\u673a\u65e0\u653b\u57ce");
    put(
        50651,
        0,
        "ToServer::BettingSystem::RequestActivatedBettingList",
        "\u5355\u673a\u65e0\u7ade\u731c");
    put(
        63939,
        0,
        "ToServer::AutoBattleSystem::GetAutoBattleChannelList",
        "\u5355\u673a\u65e0\u81ea\u52a8\u6218\u6597\u9891\u9053");
    put(2408, 0, "ToServer::ActionSystem::RebirthPositionSyncPacket", "Active P12CombatReports rebirth position sync");
    put(26505, 0, "ToServer::ActionSystem::StartAirSyncPacket", "Active P12CombatReports air sync");
    put(55910, 0, "ToServer::ActionSystem::ReserveAirSyncPacket", "Active P12CombatReports reserved air sync");
    put(46357, 0, "ToServer::ActionSystem::CancelAirSyncPacket", "Active P12CombatReports cancel air sync");
    put(43186, 0, "ToServer::ActionSystem::PositionSyncPacket", "Active P12CombatReports position report");
    put(
      55286,
      0,
      "ToServer::ActionSystem::InternalVillageActionSyncPacket",
      "Active P12CombatReports village action sync");
    put(13521, 0, "ToServer::ActionSystem::_HitEventOptionSyncPacket", "Active P12CombatReports hit event option sync");
    put(23207, 0, "ToServer::ActionSystem::EventOptionSyncPacket", "Active P12CombatReports event option sync");
    put(47072, 0, "ToServer::ActionSystem::FallingActors", "Active P12CombatReports falling actors report");
    put(63800, 0, "ToServer::ActionSystem::ProjectileSerialBound", "Active P12CombatReports projectile serial bound");
    put(56416, 0, "ToServer::ActionSystem::DestroyProjectile", "Active P12CombatReports destroy projectile");
    put(
      3165,
      0,
      "ToServer::StageSystem::LocalPlayerDead",
      "Active P12CombatReports death state update");
    put(27871, 0, "ToServer::StageSystem::RenewSector", "Active P12CombatReports sector renewal");
    put(60248, 0, "ToServer::StageSystem::StageFail", "Active P12CombatReports stage failure state");
    put(42293, 0, "ToServer::StageSystem::RequestUpdateDps", "Active P12CombatReports dps update");
    put(27432, 0, "ToServer::StageSystem::StopScoreCountingForPopupItem", "Active P12CombatReports popup score stop");
    put(59922, 0, "ToServer::StageSystem::RequestSwitchOnForPopupItem", "Active P12CombatReports popup switch update");
    put(1345, 0, "ToServer::BuffSystem::DetachAll", "Active BuffTickScheduler detach all buffs");
    put(5544, 0, "ToServer::BuffSystem::DetachById", "Active BuffTickScheduler detach buff by id");
    put(30711, 0, "ToServer::BuffSystem::Detach", "Active BuffTickScheduler detach buff");
    put(61218, 0, "ToServer::BuffSystem::DetachByCategory", "Active BuffTickScheduler detach buffs by category");
    put(64824, 0, "ToServer::BuffSystem::RemoveBuffFloor", "Active BuffTickScheduler remove buff floor");
    put(48911, 0, "ToServer::BuffSystem::_AddBuffFloor", "Active BuffTickScheduler add buff floor");
    put(4372, 0, "ToServer::BuffSystem::ChangeBuffFloorEffect", "Active BuffTickScheduler change buff floor effect");
    put(32596, 0, "ToServer::DeadlySkillSystem::DeadlySkillFullGaugeChanged", "Active P12CombatReports deadly gauge check");
    put(18750, 0, "ToServer::StatusSystem::Damage", "Active P12CombatReports authoritative damage state");
    put(36796, 0, "ToServer::StatusSystem::Heal", "Active P12CombatReports heal state");
    put(12148, 0, "ToServer::StatusSystem::ChangeHpResults", "Active P12CombatReports hp delta state");
    put(1201, 0, "ToServer::StatusSystem::ChangeMpResults", "Active P12CombatReports mp delta state");
    put(843, 1, "ToServer::AutoBattleSystem::SelectCard", "AutoBattleRooms authoritative settlement");
    put(11970, 1, "ToServer::AutoBattleSystem::CardPositioningEnded", "AutoBattleRooms authoritative settlement");
    put(12808, 1, "ToServer::AutoBattleSystem::SelectCardFinished", "AutoBattleRooms authoritative settlement");
    put(18721, 1, "ToServer::AutoBattleSystem::GetRoomList", "AutoBattleRooms authoritative settlement");
    put(24930, 1, "ToServer::AutoBattleSystem::KickPlayer", "AutoBattleRooms authoritative settlement");
    put(28663, 1, "ToServer::AutoBattleSystem::TeleportToVillage", "AutoBattleRooms authoritative settlement");
    put(36605, 1, "ToServer::AutoBattleSystem::LeaveRoom", "AutoBattleRooms authoritative settlement");
    put(37576, 1, "ToServer::AutoBattleSystem::ChangeCardPosition", "AutoBattleRooms authoritative settlement");
    put(41942, 1, "ToServer::AutoBattleSystem::ChangeReadyState", "AutoBattleRooms authoritative settlement");
    put(52768, 1, "ToServer::AutoBattleSystem::CreateRoom", "AutoBattleRooms authoritative settlement");
    put(53537, 1, "ToServer::AutoBattleSystem::StartNextRound", "AutoBattleRooms authoritative settlement");
    put(55083, 1, "ToServer::AutoBattleSystem::BattleCountDownEnded", "AutoBattleRooms authoritative settlement");
    put(56781, 1, "ToServer::AutoBattleSystem::EndBattle", "AutoBattleRooms authoritative settlement");
    put(60202, 1, "ToServer::AutoBattleSystem::JoinRoom", "AutoBattleRooms authoritative settlement");
    put(60251, 1, "ToServer::AutoBattleSystem::StartingCountDownEnded", "AutoBattleRooms authoritative settlement");
    put(
        12450,
        0,
        "ToServer::BettingSystem::RequestBetting",
        "P12 exempt_absent_feature: no offline bookmaker events; u...");
    put(
        43863,
        0,
        "ToServer::BettingSystem::RequestBettingReward",
        "P12 exempt_absent_feature: no offline bookmaker events; u...");
    put(
        48361,
        0,
        "ToServer::BettingSystem::GetBettingInfo",
        "P12 exempt_absent_feature: no offline bookmaker events; u...");
    put(
        53555,
        0,
        "ToServer::BettingSystem::RequestGuildCompetitionBettingInfo",
        "P12 exempt_absent_feature: no offline bookmaker events; u...");
    put(
        7705,
        1,
        "ToServer::GuildExpeditionSystem::RequestMyGuildExpeditionStageRecordList",
        "GuildExpeditionService SQLite expedition stage records");
    put(
        10099,
        1,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionMyRankList",
        "GuildExpeditionService SQLite expedition rank list");
    put(
        28261,
        1,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionMyRankInfo",
        "GuildExpeditionService SQLite expedition rank info");
    put(
        54874,
        1,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionStageTopRecordList",
        "GuildExpeditionService SQLite expedition top records");
    put(7511, 1, "ToServer::LuckyNumbersSystem::ChangeMyLuckyNumber", "P12EconomyService fail-closed lucky numbers");
    put(9292, 1, "ToServer::LuckyNumbersSystem::Draw", "P12EconomyService fail-closed lucky numbers");
    put(17099, 1, "ToServer::LuckyNumbersSystem::DrawLuckyLantern", "P12EconomyService fail-closed lucky numbers");
    put(22515, 1, "ToServer::LuckyNumbersSystem::LuckyNumbersEventExpired", "P12EconomyService fail-closed lucky numbers");
    put(23004, 1, "ToServer::LuckyNumbersSystem::GetLuckyNumbersRankInfo", "P12EconomyService fail-closed lucky numbers");
    put(49502, 1, "ToServer::LuckyNumbersSystem::FixAffixBoard", "P12EconomyService fail-closed lucky numbers");
    put(51751, 1, "ToServer::LuckyNumbersSystem::GetLuckyLanternRankInfo", "P12EconomyService fail-closed lucky numbers");
    put(52546, 1, "ToServer::LuckyNumbersSystem::RerollAffixBoard", "P12EconomyService fail-closed lucky numbers");
    put(671, 1, "ToServer::PartyMiniGameSystem::Start", "PartyMiniGameService SQLite mini-game");
    put(25534, 1, "ToServer::PartyMiniGameSystem::Action", "PartyMiniGameService SQLite mini-game");
    put(29585, 1, "ToServer::PartyMiniGameSystem::GoalEventStage", "PartyMiniGameService SQLite mini-game");
    put(32907, 1, "ToServer::PartyMiniGameSystem::AutoMatching", "PartyMiniGameService SQLite mini-game");
    put(33384, 1, "ToServer::PartyMiniGameSystem::Ready", "PartyMiniGameService SQLite mini-game");
    put(34343, 1, "ToServer::PartyMiniGameSystem::SelectMode", "PartyMiniGameService SQLite mini-game");
    put(47213, 1, "ToServer::PartyMiniGameSystem::EndEventStage", "PartyMiniGameService SQLite mini-game");
    put(2095, 1, "ToServer::PartySystem::RequestCreateParty", "PartyRuntimeService live party handler");
    put(8931, 1, "ToServer::PartySystem::ChangePartyEnterWaitingState", "PartyRuntimeService live party handler");
    put(12927, 1, "ToServer::PartySystem::Invite", "PartyRuntimeService live party handler");
    put(16483, 1, "ToServer::PartySystem::RequestMyPartyInfo", "PartyRuntimeService live party handler");
    put(16967, 1, "ToServer::PartySystem::StartPartyEnterWaiting", "PartyRuntimeService live party handler");
    put(17232, 1, "ToServer::PartySystem::Accept", "PartyRuntimeService live party handler");
    put(28376, 1, "ToServer::PartySystem::RequestChangePartyInfo", "PartyRuntimeService live party handler");
    put(28619, 1, "ToServer::PartySystem::RequestJoinParty", "PartyRuntimeService live party handler");
    put(30674, 1, "ToServer::PartySystem::AcceptJoinParty", "PartyRuntimeService live party handler");
    put(33170, 1, "ToServer::PartySystem::RequestPlayerListForInvite", "PartyRuntimeService live party handler");
    put(34420, 1, "ToServer::PartySystem::Kick", "PartyRuntimeService live party handler");
    put(34578, 1, "ToServer::PartySystem::ChangeLeader", "PartyRuntimeService live party handler");
    put(41259, 1, "ToServer::PartySystem::CancelPartyEnterWaiting", "PartyRuntimeService live party handler");
    put(49178, 1, "ToServer::PartySystem::RequestPartyInfoList", "PartyRuntimeService live party handler");
    put(50081, 1, "ToServer::PartySystem::RequestPartyInfo", "PartyRuntimeService live party handler");
    put(59905, 1, "ToServer::PartySystem::StepInWarpGate", "PartyRuntimeService live party handler");
    put(61622, 1, "ToServer::PartySystem::Leave", "PartyRuntimeService live party handler");
    put(859, 1, "ToServer::PvpSystem::CancelPvpTournamentPreliminaryMatching", "PvpMatchService SQLite pvp");
    put(1438, 1, "ToServer::PvpSystem::RequestEntrySelect", "PvpMatchService SQLite pvp");
    put(2076, 1, "ToServer::PvpSystem::RequestEntrySelectTimeOut", "PvpMatchService SQLite pvp");
    put(2176, 1, "ToServer::PvpSystem::RequestLeaveRoom", "PvpMatchService SQLite pvp");
    put(2863, 1, "ToServer::PvpSystem::RequestPvpTournamentParticipationInfo", "PvpMatchService SQLite pvp");
    put(2907, 1, "ToServer::PvpSystem::RequestCreatePvpItem", "PvpMatchService SQLite pvp");
    put(4211, 1, "ToServer::PvpSystem::RequestKick", "PvpMatchService SQLite pvp");
    put(4318, 1, "ToServer::PvpSystem::RequestPvpTournamentRankingInfo", "PvpMatchService SQLite pvp");
    put(4838, 1, "ToServer::PvpSystem::JoinGuildSiegeEntry", "PvpMatchService SQLite pvp");
    put(5245, 1, "ToServer::PvpSystem::GetGuildSiegeBattleResult", "PvpMatchService SQLite pvp");
    put(6421, 1, "ToServer::PvpSystem::RequestChangingLeader", "PvpMatchService SQLite pvp");
    put(8429, 1, "ToServer::PvpSystem::GiveUpPvp", "PvpMatchService SQLite pvp");
    put(9794, 1, "ToServer::PvpSystem::RefreshCurrentGuildSiegeState", "PvpMatchService SQLite pvp");
    put(9969, 1, "ToServer::PvpSystem::RequestTeamBattleRoundStart", "PvpMatchService SQLite pvp");
    put(12788, 1, "ToServer::PvpSystem::KickGuildSiegeEntry", "PvpMatchService SQLite pvp");
    put(14294, 1, "ToServer::PvpSystem::RequestJoinRoom", "PvpMatchService SQLite pvp");
    put(14546, 1, "ToServer::PvpSystem::RequestRoomList", "PvpMatchService SQLite pvp");
    put(16448, 1, "ToServer::PvpSystem::JoinChannel", "PvpMatchService SQLite pvp");
    put(17069, 1, "ToServer::PvpSystem::RequestJoinedRoomInfoForWatch", "PvpMatchService SQLite pvp");
    put(17367, 1, "ToServer::PvpSystem::RequestPlayerListForInvite", "PvpMatchService SQLite pvp");
    put(20844, 1, "ToServer::PvpSystem::RequestEntryShow", "PvpMatchService SQLite pvp");
    put(23311, 1, "ToServer::PvpSystem::RequestAddScore", "PvpMatchService SQLite pvp");
    put(23727, 1, "ToServer::PvpSystem::RequestPvpTournamentFinalsInfo", "PvpMatchService SQLite pvp");
    put(24768, 1, "ToServer::PvpSystem::RequestPvpTournamentMatchList", "PvpMatchService SQLite pvp");
    put(26678, 1, "ToServer::PvpSystem::RequestPvpTournamentRankingList", "PvpMatchService SQLite pvp");
    put(26775, 1, "ToServer::PvpSystem::RequestPvpRankList", "PvpMatchService SQLite pvp");
    put(27587, 1, "ToServer::PvpSystem::StartPvp", "PvpMatchService SQLite pvp");
    put(28515, 1, "ToServer::PvpSystem::CancelApplyPvpTournament", "PvpMatchService SQLite pvp");
    put(29689, 1, "ToServer::PvpSystem::RequestRevive", "PvpMatchService SQLite pvp");
    put(31865, 1, "ToServer::PvpSystem::RequestReady", "PvpMatchService SQLite pvp");
    put(33935, 1, "ToServer::PvpSystem::RequestMvp", "PvpMatchService SQLite pvp");
    put(34710, 1, "ToServer::PvpSystem::RequestJoinChannel", "PvpMatchService SQLite pvp");
    put(34971, 1, "ToServer::PvpSystem::JoinPvpTournamentFinalsRoom", "PvpMatchService SQLite pvp");
    put(35799, 1, "ToServer::PvpSystem::RequestChangeRoomInfo", "PvpMatchService SQLite pvp");
    put(36066, 1, "ToServer::PvpSystem::RequestChannelList", "PvpMatchService SQLite pvp");
    put(37369, 1, "ToServer::PvpSystem::RequestChangeListType", "PvpMatchService SQLite pvp");
    put(38105, 1, "ToServer::PvpSystem::JoinPvpTournamentPreliminaryMatching", "PvpMatchService SQLite pvp");
    put(38422, 1, "ToServer::PvpSystem::ReturnChannel", "PvpMatchService SQLite pvp");
    put(41150, 1, "ToServer::PvpSystem::RequestReturnRoom", "PvpMatchService SQLite pvp");
    put(42803, 1, "ToServer::PvpSystem::LeaveGuildSiegeEntry", "PvpMatchService SQLite pvp");
    put(42917, 1, "ToServer::PvpSystem::RequestScoreBoard", "PvpMatchService SQLite pvp");
    put(43304, 1, "ToServer::PvpSystem::ChangeSlowDestroyRatio", "PvpMatchService SQLite pvp");
    put(44213, 1, "ToServer::PvpSystem::RequestInvitePlayer", "PvpMatchService SQLite pvp");
    put(46393, 1, "ToServer::PvpSystem::RequestReturnChannel", "PvpMatchService SQLite pvp");
    put(50283, 1, "ToServer::PvpSystem::ApplyPvpTournament", "PvpMatchService SQLite pvp");
    put(51073, 1, "ToServer::PvpSystem::JoinGuildSiege", "PvpMatchService SQLite pvp");
    put(53624, 1, "ToServer::PvpSystem::RequestCreateRoom", "PvpMatchService SQLite pvp");
    put(57082, 1, "ToServer::PvpSystem::RequestPvpTournamentParticipationReward", "PvpMatchService SQLite pvp");
    put(57358, 1, "ToServer::PvpSystem::RequestPvpTournamentFinalsRoomInfo", "PvpMatchService SQLite pvp");
    put(59605, 1, "ToServer::PvpSystem::RequestSlotClose", "PvpMatchService SQLite pvp");
    put(60404, 1, "ToServer::PvpSystem::CountdownEnd", "PvpMatchService SQLite pvp");
    put(61961, 1, "ToServer::PvpSystem::WinSubstage", "PvpMatchService SQLite pvp");
    put(62466, 1, "ToServer::PvpSystem::RequestTrial", "PvpMatchService SQLite pvp");
    put(6847, 1, "ToServer::RaidSystem::RefreshWorldBoss", "RaidInstanceService SQLite raid");
    put(13914, 1, "ToServer::RaidSystem::RaidFail", "RaidInstanceService SQLite raid");
    put(17278, 1, "ToServer::RaidSystem::UpdateAllRaidStageState", "RaidInstanceService SQLite raid");
    put(17460, 1, "ToServer::RaidSystem::UnregisterJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(18177, 1, "ToServer::RaidSystem::KickMemberFromRaid", "RaidInstanceService SQLite raid");
    put(18702, 1, "ToServer::RaidSystem::InviteJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(21343, 1, "ToServer::RaidSystem::LeaveWaitingVillage", "RaidInstanceService SQLite raid");
    put(21853, 1, "ToServer::RaidSystem::AutoJoinDelayMember", "RaidInstanceService SQLite raid");
    put(22405, 1, "ToServer::RaidSystem::RequestJoinRaidList", "RaidInstanceService SQLite raid");
    put(22512, 1, "ToServer::RaidSystem::UpdateRaidMemberInfo", "RaidInstanceService SQLite raid");
    put(22947, 1, "ToServer::RaidSystem::EditRaid", "RaidInstanceService SQLite raid");
    put(26714, 1, "ToServer::RaidSystem::CreateRaid", "RaidInstanceService SQLite raid");
    put(27466, 1, "ToServer::RaidSystem::AnswerJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(29246, 1, "ToServer::RaidSystem::CancelKickMemberFromRaid", "RaidInstanceService SQLite raid");
    put(34139, 1, "ToServer::RaidSystem::SetRaidParty", "RaidInstanceService SQLite raid");
    put(37624, 1, "ToServer::RaidSystem::RequestJoinRaid", "RaidInstanceService SQLite raid");
    put(38896, 1, "ToServer::RaidSystem::AnswerKickMemberFromRaid", "RaidInstanceService SQLite raid");
    put(41248, 1, "ToServer::RaidSystem::JoinWaitingVillage", "RaidInstanceService SQLite raid");
    put(41335, 1, "ToServer::RaidSystem::RequestRaidList", "RaidInstanceService SQLite raid");
    put(47891, 1, "ToServer::RaidSystem::RegisterJoinRaidList", "RaidInstanceService SQLite raid");
    put(50425, 1, "ToServer::RaidSystem::RequestStartRaid", "RaidInstanceService SQLite raid");
    put(51811, 1, "ToServer::RaidSystem::LeaveRaid", "RaidInstanceService SQLite raid");
    put(54748, 1, "ToServer::RaidSystem::ChangeLeader", "RaidInstanceService SQLite raid");
    put(55759, 1, "ToServer::RaidSystem::RemoveTimeoutMembers", "RaidInstanceService SQLite raid");
    put(58656, 1, "ToServer::RaidSystem::RegisterJoinRaidRequester", "RaidInstanceService SQLite raid");
    put(61963, 1, "ToServer::RaidSystem::RequestRaidSimpleInfo", "RaidInstanceService SQLite raid");
    put(64728, 1, "ToServer::RaidSystem::ChangeRaidReadyState", "RaidInstanceService SQLite raid");
    put(64838, 1, "ToServer::RaidSystem::AnswerJoinRaid", "RaidInstanceService SQLite raid");
    put(16654, 1, "ToServer::TradeSystem::PutGold", "TradeTransactionService SQLite escrow");
    put(20485, 1, "ToServer::TradeSystem::SecondConfirm", "TradeTransactionService atomic settlement");
    put(32683, 1, "ToServer::TradeSystem::PutItem", "TradeTransactionService UID-verified escrow");
    put(37344, 1, "ToServer::TradeSystem::Cancel", "TradeTransactionService escrow rollback");
    put(42545, 1, "ToServer::TradeSystem::Answer", "TradeTransactionService bilateral accept");
    put(54652, 1, "ToServer::TradeSystem::FirstConfirm", "TradeTransactionService first lock");
    put(64968, 1, "ToServer::TradeSystem::Begin", "TradeTransactionService begin session");
    put(2123, 0, "ToServer::DevEnvSystem::UiMemoryProfile", "P12 dev_env_telemetry");
    put(3041, 0, "ToServer::DevEnvSystem::TotalMemoryProfile", "P12 dev_env_telemetry");
    put(3224, 0, "ToServer::DevEnvSystem::Cheat", "P12 dev_env_telemetry");
    put(5721, 0, "ToServer::DevEnvSystem::LuaAndSoundMemoryProfile", "P12 dev_env_telemetry");
    put(7390, 0, "ToServer::DevEnvSystem::FileBufferMemoryProfile", "P12 dev_env_telemetry");
    put(21955, 0, "ToServer::DevEnvSystem::RequestWatchMode", "P12 dev_env_telemetry");
    put(35026, 0, "ToServer::DevEnvSystem::CheatOptionList", "P12 dev_env_telemetry");
    put(45274, 0, "ToServer::DevEnvSystem::CheatCommandList", "P12 dev_env_telemetry");
    put(49955, 0, "ToServer::DevEnvSystem::CacheMemoryProfile", "P12 dev_env_telemetry");
  }
}
