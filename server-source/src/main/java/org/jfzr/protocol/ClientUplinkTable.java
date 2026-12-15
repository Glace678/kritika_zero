/*
 * 【模块职责】提供已知上行的诊断名称与去向说明。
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
    put(2408, 0, "ToServer::ActionSystem::RebirthPositionSyncPacket", "P12 record-only rebirth position sync");
    put(26505, 0, "ToServer::ActionSystem::StartAirSyncPacket", "P12 record-only air sync, no solo broadcast");
    put(55910, 0, "ToServer::ActionSystem::ReserveAirSyncPacket", "P12 record-only reserved air sync");
    put(46357, 0, "ToServer::ActionSystem::CancelAirSyncPacket", "P12 record-only cancel air sync");
    put(43186, 0, "ToServer::ActionSystem::PositionSyncPacket", "P12 record-only position report");
    put(
      55286,
      0,
      "ToServer::ActionSystem::InternalVillageActionSyncPacket",
      "P12 record-only village action sync");
    put(13521, 0, "ToServer::ActionSystem::_HitEventOptionSyncPacket", "P12 record-only hit event option sync");
    put(23207, 0, "ToServer::ActionSystem::EventOptionSyncPacket", "P12 record-only event option sync");
    put(47072, 0, "ToServer::ActionSystem::FallingActors", "P12 record-only falling actors report");
    put(63800, 0, "ToServer::ActionSystem::ProjectileSerialBound", "P12 record-only projectile serial bound");
    put(56416, 0, "ToServer::ActionSystem::DestroyProjectile", "P12 record-only destroy projectile");
    put(
      3165,
      0,
      "ToServer::StageSystem::LocalPlayerDead",
      "P12 record-only death notice; revive flow is ReviveSync");
    put(27871, 0, "ToServer::StageSystem::RenewSector", "P12 record-only sector renewal notice");
    put(60248, 0, "ToServer::StageSystem::StageFail", "P12 record-only stage failure notice");
    put(42293, 0, "ToServer::StageSystem::RequestUpdateDps", "P12 record-only dps update");
    put(27432, 0, "ToServer::StageSystem::StopScoreCountingForPopupItem", "P12 record-only popup score stop");
    put(59922, 0, "ToServer::StageSystem::RequestSwitchOnForPopupItem", "P12 record-only popup switch report");
    put(1345, 0, "ToServer::BuffSystem::DetachAll", "P12 record-only detach all buffs");
    put(5544, 0, "ToServer::BuffSystem::DetachById", "P12 record-only detach buff by id");
    put(30711, 0, "ToServer::BuffSystem::Detach", "P12 record-only detach buff");
    put(61218, 0, "ToServer::BuffSystem::DetachByCategory", "P12 record-only detach buffs by category");
    put(64824, 0, "ToServer::BuffSystem::RemoveBuffFloor", "P12 record-only remove buff floor");
    put(48911, 0, "ToServer::BuffSystem::_AddBuffFloor", "P12 record-only add buff floor");
    put(4372, 0, "ToServer::BuffSystem::ChangeBuffFloorEffect", "P12 record-only change buff floor effect");
    put(32596, 0, "ToServer::DeadlySkillSystem::DeadlySkillFullGaugeChanged", "P12 record-only deadly gauge full");
    put(18750, 0, "ToServer::StatusSystem::Damage", "P12 structured record, no reply");
    put(36796, 0, "ToServer::StatusSystem::Heal", "P12 structured record, no reply");
    put(12148, 0, "ToServer::StatusSystem::ChangeHpResults", "P12 record, no reply");
    put(1201, 0, "ToServer::StatusSystem::ChangeMpResults", "P12 record, no reply");
    put(
        843,
        0,
        "ToServer::AutoBattleSystem::SelectCard",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        11970,
        0,
        "ToServer::AutoBattleSystem::CardPositioningEnded",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        12808,
        0,
        "ToServer::AutoBattleSystem::SelectCardFinished",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        18721,
        0,
        "ToServer::AutoBattleSystem::GetRoomList",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        24930,
        0,
        "ToServer::AutoBattleSystem::KickPlayer",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        28663,
        0,
        "ToServer::AutoBattleSystem::TeleportToVillage",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        36605,
        0,
        "ToServer::AutoBattleSystem::LeaveRoom",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        37576,
        0,
        "ToServer::AutoBattleSystem::ChangeCardPosition",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        41942,
        0,
        "ToServer::AutoBattleSystem::ChangeReadyState",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        52768,
        0,
        "ToServer::AutoBattleSystem::CreateRoom",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        53537,
        0,
        "ToServer::AutoBattleSystem::StartNextRound",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        55083,
        0,
        "ToServer::AutoBattleSystem::BattleCountDownEnded",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        56781,
        0,
        "ToServer::AutoBattleSystem::EndBattle",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        60202,
        0,
        "ToServer::AutoBattleSystem::JoinRoom",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
    put(
        60251,
        0,
        "ToServer::AutoBattleSystem::StartingCountDownEnded",
        "P12 exempt_absent_feature: no auto-battle channels offlin...");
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
        0,
        "ToServer::GuildExpeditionSystem::RequestMyGuildExpeditionStageRecordList",
        "P12 exempt_absent_feature: no offline guild expedition; p...");
    put(
        10099,
        0,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionMyRankList",
        "P12 exempt_absent_feature: no offline guild expedition; p...");
    put(
        28261,
        0,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionMyRankInfo",
        "P12 exempt_absent_feature: no offline guild expedition; p...");
    put(
        54874,
        0,
        "ToServer::GuildExpeditionSystem::RequestGuildExpeditionStageTopRecordList",
        "P12 exempt_absent_feature: no offline guild expedition; p...");
    put(
        7511,
        0,
        "ToServer::LuckyNumbersSystem::ChangeMyLuckyNumber",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        9292,
        0,
        "ToServer::LuckyNumbersSystem::Draw",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        17099,
        0,
        "ToServer::LuckyNumbersSystem::DrawLuckyLantern",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        22515,
        0,
        "ToServer::LuckyNumbersSystem::LuckyNumbersEventExpired",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        23004,
        0,
        "ToServer::LuckyNumbersSystem::GetLuckyNumbersRankInfo",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        49502,
        0,
        "ToServer::LuckyNumbersSystem::FixAffixBoard",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        51751,
        0,
        "ToServer::LuckyNumbersSystem::GetLuckyLanternRankInfo",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        52546,
        0,
        "ToServer::LuckyNumbersSystem::RerollAffixBoard",
        "P12 exempt_absent_feature: no offline draw events; preced...");
    put(
        671,
        0,
        "ToServer::PartyMiniGameSystem::Start",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        25534,
        0,
        "ToServer::PartyMiniGameSystem::Action",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        29585,
        0,
        "ToServer::PartyMiniGameSystem::GoalEventStage",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        32907,
        0,
        "ToServer::PartyMiniGameSystem::AutoMatching",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        33384,
        0,
        "ToServer::PartyMiniGameSystem::Ready",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        34343,
        0,
        "ToServer::PartyMiniGameSystem::SelectMode",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        47213,
        0,
        "ToServer::PartyMiniGameSystem::EndEventStage",
        "P12 exempt_absent_feature: mini-game parties need other p...");
    put(
        2095,
        0,
        "ToServer::PartySystem::RequestCreateParty",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        8931,
        0,
        "ToServer::PartySystem::ChangePartyEnterWaitingState",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(12927, 0, "ToServer::PartySystem::Invite", "P12 exempt_absent_feature: parties need other players; so...");
    put(
        16483,
        0,
        "ToServer::PartySystem::RequestMyPartyInfo",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        16967,
        0,
        "ToServer::PartySystem::StartPartyEnterWaiting",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(17232, 0, "ToServer::PartySystem::Accept", "P12 exempt_absent_feature: parties need other players; so...");
    put(
        28376,
        0,
        "ToServer::PartySystem::RequestChangePartyInfo",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        28619,
        0,
        "ToServer::PartySystem::RequestJoinParty",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        30674,
        0,
        "ToServer::PartySystem::AcceptJoinParty",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        33170,
        0,
        "ToServer::PartySystem::RequestPlayerListForInvite",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(34420, 0, "ToServer::PartySystem::Kick", "P12 exempt_absent_feature: parties need other players; so...");
    put(
        34578,
        0,
        "ToServer::PartySystem::ChangeLeader",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        41259,
        0,
        "ToServer::PartySystem::CancelPartyEnterWaiting",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        49178,
        0,
        "ToServer::PartySystem::RequestPartyInfoList",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        50081,
        0,
        "ToServer::PartySystem::RequestPartyInfo",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(
        59905,
        0,
        "ToServer::PartySystem::StepInWarpGate",
        "P12 exempt_absent_feature: parties need other players; so...");
    put(61622, 0, "ToServer::PartySystem::Leave", "P12 exempt_absent_feature: parties need other players; so...");
    put(
        859,
        0,
        "ToServer::PvpSystem::CancelPvpTournamentPreliminaryMatching",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        1438,
        0,
        "ToServer::PvpSystem::RequestEntrySelect",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        2076,
        0,
        "ToServer::PvpSystem::RequestEntrySelectTimeOut",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        2176,
        0,
        "ToServer::PvpSystem::RequestLeaveRoom",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        2863,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentParticipationInfo",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        2907,
        0,
        "ToServer::PvpSystem::RequestCreatePvpItem",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        4211,
        0,
        "ToServer::PvpSystem::RequestKick",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        4318,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentRankingInfo",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        4838,
        0,
        "ToServer::PvpSystem::JoinGuildSiegeEntry",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        5245,
        0,
        "ToServer::PvpSystem::GetGuildSiegeBattleResult",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        6421,
        0,
        "ToServer::PvpSystem::RequestChangingLeader",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(8429, 0, "ToServer::PvpSystem::GiveUpPvp", "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        9794,
        0,
        "ToServer::PvpSystem::RefreshCurrentGuildSiegeState",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        9969,
        0,
        "ToServer::PvpSystem::RequestTeamBattleRoundStart",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        12788,
        0,
        "ToServer::PvpSystem::KickGuildSiegeEntry",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        14294,
        0,
        "ToServer::PvpSystem::RequestJoinRoom",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        14546,
        0,
        "ToServer::PvpSystem::RequestRoomList",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        16448,
        0,
        "ToServer::PvpSystem::JoinChannel",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        17069,
        0,
        "ToServer::PvpSystem::RequestJoinedRoomInfoForWatch",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        17367,
        0,
        "ToServer::PvpSystem::RequestPlayerListForInvite",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        20844,
        0,
        "ToServer::PvpSystem::RequestEntryShow",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        23311,
        0,
        "ToServer::PvpSystem::RequestAddScore",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        23727,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentFinalsInfo",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        24768,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentMatchList",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        26678,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentRankingList",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        26775,
        0,
        "ToServer::PvpSystem::RequestPvpRankList",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(27587, 0, "ToServer::PvpSystem::StartPvp", "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        28515,
        0,
        "ToServer::PvpSystem::CancelApplyPvpTournament",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        29689,
        0,
        "ToServer::PvpSystem::RequestRevive",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        31865,
        0,
        "ToServer::PvpSystem::RequestReady",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        33935,
        0,
        "ToServer::PvpSystem::RequestMvp",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        34710,
        0,
        "ToServer::PvpSystem::RequestJoinChannel",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        34971,
        0,
        "ToServer::PvpSystem::JoinPvpTournamentFinalsRoom",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        35799,
        0,
        "ToServer::PvpSystem::RequestChangeRoomInfo",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        36066,
        0,
        "ToServer::PvpSystem::RequestChannelList",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        37369,
        0,
        "ToServer::PvpSystem::RequestChangeListType",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        38105,
        0,
        "ToServer::PvpSystem::JoinPvpTournamentPreliminaryMatching",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        38422,
        0,
        "ToServer::PvpSystem::ReturnChannel",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        41150,
        0,
        "ToServer::PvpSystem::RequestReturnRoom",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        42803,
        0,
        "ToServer::PvpSystem::LeaveGuildSiegeEntry",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        42917,
        0,
        "ToServer::PvpSystem::RequestScoreBoard",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        43304,
        0,
        "ToServer::PvpSystem::ChangeSlowDestroyRatio",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        44213,
        0,
        "ToServer::PvpSystem::RequestInvitePlayer",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        46393,
        0,
        "ToServer::PvpSystem::RequestReturnChannel",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        50283,
        0,
        "ToServer::PvpSystem::ApplyPvpTournament",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        51073,
        0,
        "ToServer::PvpSystem::JoinGuildSiege",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        53624,
        0,
        "ToServer::PvpSystem::RequestCreateRoom",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        57082,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentParticipationReward",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        57358,
        0,
        "ToServer::PvpSystem::RequestPvpTournamentFinalsRoomInfo",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        59605,
        0,
        "ToServer::PvpSystem::RequestSlotClose",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        60404,
        0,
        "ToServer::PvpSystem::CountdownEnd",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        61961,
        0,
        "ToServer::PvpSystem::WinSubstage",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        62466,
        0,
        "ToServer::PvpSystem::RequestTrial",
        "P12 exempt_absent_feature: pvp needs opponents; uplink pr...");
    put(
        6847,
        0,
        "ToServer::RaidSystem::RefreshWorldBoss",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        13914,
        0,
        "ToServer::RaidSystem::RaidFail",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        17278,
        0,
        "ToServer::RaidSystem::UpdateAllRaidStageState",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        17460,
        0,
        "ToServer::RaidSystem::UnregisterJoinRaidRequester",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        18177,
        0,
        "ToServer::RaidSystem::KickMemberFromRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        18702,
        0,
        "ToServer::RaidSystem::InviteJoinRaidRequester",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        21343,
        0,
        "ToServer::RaidSystem::LeaveWaitingVillage",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        21853,
        0,
        "ToServer::RaidSystem::AutoJoinDelayMember",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        22405,
        0,
        "ToServer::RaidSystem::RequestJoinRaidList",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        22512,
        0,
        "ToServer::RaidSystem::UpdateRaidMemberInfo",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        22947,
        0,
        "ToServer::RaidSystem::EditRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        26714,
        0,
        "ToServer::RaidSystem::CreateRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        27466,
        0,
        "ToServer::RaidSystem::AnswerJoinRaidRequester",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        29246,
        0,
        "ToServer::RaidSystem::CancelKickMemberFromRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        34139,
        0,
        "ToServer::RaidSystem::SetRaidParty",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        37624,
        0,
        "ToServer::RaidSystem::RequestJoinRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        38896,
        0,
        "ToServer::RaidSystem::AnswerKickMemberFromRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        41248,
        0,
        "ToServer::RaidSystem::JoinWaitingVillage",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        41335,
        0,
        "ToServer::RaidSystem::RequestRaidList",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        47891,
        0,
        "ToServer::RaidSystem::RegisterJoinRaidList",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        50425,
        0,
        "ToServer::RaidSystem::RequestStartRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        51811,
        0,
        "ToServer::RaidSystem::LeaveRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        54748,
        0,
        "ToServer::RaidSystem::ChangeLeader",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        55759,
        0,
        "ToServer::RaidSystem::RemoveTimeoutMembers",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        58656,
        0,
        "ToServer::RaidSystem::RegisterJoinRaidRequester",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        61963,
        0,
        "ToServer::RaidSystem::RequestRaidSimpleInfo",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        64728,
        0,
        "ToServer::RaidSystem::ChangeRaidReadyState",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        64838,
        0,
        "ToServer::RaidSystem::AnswerJoinRaid",
        "P12 exempt_absent_feature: raids need a party; solo offli...");
    put(
        16654,
        0,
        "ToServer::TradeSystem::PutGold",
        "P12 exempt_absent_feature: trade needs a partner; solo of...");
    put(
        20485,
        0,
        "ToServer::TradeSystem::SecondConfirm",
        "P12 exempt_absent_feature: trade needs a partner; solo of...");
    put(
        32683,
        0,
        "ToServer::TradeSystem::PutItem",
        "P12 exempt_absent_feature: trade needs a partner; solo of...");
    put(37344, 0, "ToServer::TradeSystem::Cancel", "P12 exempt_absent_feature: trade needs a partner; solo of...");
    put(42545, 0, "ToServer::TradeSystem::Answer", "P12 exempt_absent_feature: trade needs a partner; solo of...");
    put(
        54652,
        0,
        "ToServer::TradeSystem::FirstConfirm",
        "P12 exempt_absent_feature: trade needs a partner; solo of...");
    put(64968, 0, "ToServer::TradeSystem::Begin", "P12 exempt_absent_feature: trade needs a partner; solo of...");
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
