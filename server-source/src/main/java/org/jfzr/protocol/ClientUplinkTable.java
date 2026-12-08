package org.jfzr.protocol;

import java.util.LinkedHashMap;
import java.util.Map;

public final class ClientUplinkTable {
  public static final int OP_SKILL_BAR_CHANGE = 65242;
  public static final int RECORD = 0;
  public static final int REPLY = 1;
  private static final Map<Integer, Object[]> T = new LinkedHashMap<>();

  private static void put(int var0, int var1, String var2, String var3) {
    T.put(var0, new Object[]{var1, var2, var3});
  }

  private ClientUplinkTable() {
  }

  public static boolean known(int var0) {
    return T.containsKey(var0);
  }

  public static String name(int var0) {
    Object[] var1 = T.get(var0);
    return var1 == null ? null : (String)var1[1];
  }

  public static int disposition(int var0) {
    Object[] var1 = T.get(var0);
    return var1 == null ? -1 : (Integer)var1[0];
  }

  public static String note(int var0) {
    Object[] var1 = T.get(var0);
    return var1 == null ? null : (String)var1[2];
  }

  public static Map<Integer, Object[]> all() {
    var snapshot=new LinkedHashMap<Integer,Object[]>();
    T.forEach((code,definition)->snapshot.put(code,definition.clone()));
    return java.util.Collections.unmodifiableMap(snapshot);
  }

  static {
    put(1601, 1, "ToServer::TitleSystem::RequestList", "Own earned titles");
    put(29803, 1, "ToServer::TitleSystem::RequestSelect", "Select owned title and update its passive status");
    put(65356, 1, "ToServer::DailyTodoSystem::AcceptOnceDailyTodo", "Verified native once-mission vector");
    put(54234, 1, "ToServer::DailyTodoSystem::RequestDailyTodoComplete", "Verified once-mission completion");
    put(41269, 1, "ToServer::RankSystem::GetWeeklyDpsTopRankersName", "No offline global ranking entrants");
    put(19385, 0, "ToServer::RankSystem::GetWorldBossReward", "Native identity verified; reward state contract pending");
    put(50006, 0, "ToServer::RankSystem::GetWorldBossInfo", "Native identity verified; arena behavior pending");
    put(19958, 0, "Both::DeadlySkillSystem::DeadlySkillModeChangePacket", "Not a standalone offline query");
    put(63650, 0, "Both::ActionSystem::VillageActionSyncPacket", "Not a standalone offline query");
    put(12058, 1, "ToServer::PvpSystem::GetPvpTournamentFinalPlayerIds", "No local tournament finalists");
    put(30880, 1, "ToServer::SessionSystem::ShowHideEquipments","Validated local equipment preference");
    put(61776, 1, "ToServer::MailSystem::MailList","Owned local mailbox list");
    put(40140, 1, "ToServer::MailSystem::MailContents","Owned local message");
    put(12438, 1, "ToServer::MailSystem::GetAttachments","Idempotent atomic local claim");
    put(10486, 1, "ToServer::MailSystem::MailRemove","Owned, read and empty or claimed");
    put(55371, 1, "ToServer::GuildExpeditionSystem::RequestGuildExpeditionTopRankList","Verified empty offline ranking");
    put(
      65242,
      1,
      "ToServer::ActorSystem::SetQuickSlot",
      "u32 \u69fd\u4f4d\u53f7 + wstr \u6280\u80fd\u540d\uff1b\u6280\u80fd\u680f\u62d6\u62fd\u6362\u4f4d\uff0c\u843d\u5e93\u5230 character_skill.slot_order"
    );
    put(
      26332,
      0,
      "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
      "53B: u32 serial + u32 idx + u32 hash + f32x4 + ...\uff1b\u79fb\u52a8/\u671d\u5411\u540c\u6b65\uff0c\u5b98\u65b9\u5e7f\u64ad\u7ed9\u4ed6\u4eba"
    );
    put(45832, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "16B: u32 serial + u32 2 + u32 hash + u32\uff1b\u52a8\u4f5c/\u72b6\u6001\u540c\u6b65");
    put(
      2522, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "17B: u32 serial + u32 hash + wstr(\u5982 3\"-1\") + ...\uff1b\u72b6\u6001\u53d8\u66f4(ChangeStatus)"
    );
    put(4985, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "27B: u32 serial + f32 x + f32 y + f32 z + f32x2\uff1b\u4f4d\u7f6e\u4e0a\u62a5");
    put(
      16108,
      0,
      "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
      "60B: u32 serial + u32 0x79 + u32 hash + f32xN\uff1b\u6280\u80fd\u52a8\u4f5c\u540c\u6b65(SkillActionSync)"
    );
    put(7810, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "263B: u32 magic 0xCE8E35FB + u32 count + count x \u8bb0\u5f55\uff1b\u6218\u6597\u540c\u6b65");
    put(5785, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "7B: u32 serial + u24\uff1bactor \u901a\u77e5");
    put(29041, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "23B: u32 serial + u32 2 + u32 hash + f32 x2\uff1b\u72b6\u6001\u589e\u91cf(StartStatusDelta)");
    put(241, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "11B: u32 serial + u32 4 + u24\uff1bserial \u7ea7\u901a\u77e5");
    put(11466, 0, "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)", "85B: u32 magic 0x393C9441 + u32 count + u32 hash + serial x3 + ...\uff1b\u6279\u91cf(3 actor)");
    put(
      36188,
      0,
      "(\u65e0\u540d/\u7ed3\u6784\u8fd8\u539f)",
      "677B: u32 magic 0x393CF08B + u32 count + count x \u8bb0\u5f55(\u542b TIME_EXECUTION_LOGIN / \u8017\u65f6\u5b57\u7b26\u4e32)\uff1b\u5ba2\u6237\u7aef\u9065\u6d4b\u4e0a\u62a5"
    );
    put(28971, 1, "ToServer::SessionSystem::LogOn", "\u767b\u5f55");
    put(58300, 1, "ToServer::SessionSystem::ListPlayers", "\u89d2\u8272\u5217\u8868");
    put(36015, 1, "ToServer::SessionSystem::SelectPlayer", "\u9009\u89d2");
    put(63239, 1, "ToServer::SessionSystem::RequestChannelList", "\u9891\u9053\u5217\u8868");
    put(4761, 1, "ToServer::SessionSystem::RequestSwitchChannel", "\u8bf7\u6c42\u5207\u9891\u9053");
    put(46725, 1, "ToServer::SessionSystem::SwitchChannel", "\u5207\u9891\u9053(\u4e0a\u884c)");
    put(48859, 1, "ToServer::SessionSystem::RequestSecondPasswordState", "\u4e8c\u7ea7\u5bc6\u7801\u72b6\u6001");
    put(43611, 1, "ToServer::SessionSystem::RequestServerTime", "\u8bf7\u6c42\u670d\u52a1\u5668\u65f6\u95f4");
    put(58185, 0, "ToServer::SessionSystem::ShutDown", "\u5ba2\u6237\u7aef\u8bf7\u6c42\u5173\u95ed");
    put(33002, 1, "ToServer::SessionSystem::GetAccountOption", "Owned persisted account options");
    put(
      63849,
      0,
      "ToServer::SessionSystem::UpdateAccountOption",
      "\u8d26\u53f7\u9009\u9879\u4e0a\u62a5\uff08body \u542b\u660e\u6587 Base64\uff09\uff1b\u5b98\u65b9\u4e0d\u56de\u5305"
    );
    put(26606, 1, "ToServer::StageSystem::JoinVillage", "\u8fdb\u5165\u6751\u5e84/\u5173\u5361");
    put(53775, 1, "ToServer::StageSystem::StartStage", "\u5f00\u59cb\u5173\u5361(\u5730\u56fe\u6570\u636e)");
    put(65175, 1, "ToServer::StageSystem::LoadEnd", "\u5ba2\u6237\u7aef\u52a0\u8f7d\u5b8c\u6210(\u2192 0x7B86)");
    put(36915, 1, "ToServer::StageSystem::ActorsLoaded", "actor \u52a0\u8f7d\u5b8c\u6210");
    put(2828, 1, "ToServer::StageSystem::SyncProgressBarValue", "\u8fdb\u5ea6\u4e0a\u62a5(\u2192 0x1168)");
    put(55123, 1, "ToServer::StageSystem::ChangeSector", "\u6362\u533a\u8bf7\u6c42");
    put(6941, 1, "ToServer::StageSystem::StageReward", "\u7ed3\u7b97\u7ffb\u724c\u786e\u8ba4(\u2192 \u5956\u52b1\u5e27 334-340)");
    put(35926, 1, "ToServer::StageSystem::DestroyActors", "\u9500\u6bc1 actor(\u2192 0xF7C0)");
    put(
      26069,
      1,
      "ToServer::StageSystem::_EnterPopStageWarpGate",
      "\u8e0f\u5165\u526f\u672c\u9009\u62e9\u4f20\u9001\u95e8(\u2192 0x9D7F \u53ef\u8fdb\u5165\u5173\u5361\u5217\u8868)"
    );
    put(30122, 1, "ToServer::ActorSystem::StepInWarpGate", "\u8e0f\u5165\u4f20\u9001\u95e8\u4e0a\u62a5");
    put(42680, 1, "ToServer::ActionSystem::RequestProjectileHit", "\u547d\u4e2d\u4e0a\u62a5(\u2192 0xE776)");
    put(43422, 0, "ToServer::ActionSystem::UseSkill", "\u6280\u80fd\u4f7f\u7528\u4e0a\u62a5");
    put(49002, 0, "ToServer::ActorSystem::Activity", "\u6d3b\u52a8/\u884c\u4e3a\u4e0a\u62a5");
    put(13090, 1, "ToServer::QuestSystem::RequestCompletedQuestList", "\u5df2\u5b8c\u6210\u4efb\u52a1\u5217\u8868");
    put(54906, 1, "ToServer::SectorSpecificEventSystem::LocationConditionAchieve", "\u4f4d\u7f6e\u6761\u4ef6\u8fbe\u6210\u4e0a\u62a5(\u2192 0x7BCD)");
    put(61406, 1, "ToServer::QuestSystem::UpdateNotice", "\u8ffd\u8e2a\u5217\u8868\u53d8\u66f4\u4e0a\u62a5(\u2192 0x3D7E)");
    put(1202, 1, "ToServer::QuestSystem::Accept", "\u4efb\u52a1\u63a5\u53d6\u4e0e\u521d\u59cb\u6761\u4ef6\u540c\u6b65");
    put(312, 1, "ToServer::QuestSystem::Complete", "\u4efb\u52a1 NPC \u4ea4\u4ed8");
    put(141, 1, "ToServer::QuestSystem::GiveUp", "\u653e\u5f03\u4efb\u52a1\u5e76\u79fb\u9664\u8ffd\u8e2a");
    put(53327, 1, "ToServer::TutorialSystem::SetTutorial", "\u6559\u5b66\u72b6\u6001");
    put(65316, 1, "ToServer::QuestSystem::RequestCompletedPvpMissions", "\u5df2\u5b8c\u6210 PvP \u4efb\u52a1");
    put(10444, 0, "ToServer::EventSystem::RequestConnectionTimeSave", "\u5b98\u65b9\u4e0d\u56de\u5305\uff08\u65e7\u7aef\u5df2\u6838\u5b9e\uff09");
    put(10952, 0, "ToServer::GuildSystem::RequestFloatingUIGuildInfo", "\u5355\u673a\u65e0\u516c\u4f1a");
    put(44505, 1, "ToServer::CashShopSystem::RequestDiscountCouponList", "\u5355\u673a\u65e0\u5546\u57ce");
    put(32119, 0, "ToServer::CashShopSystem::_RequestCashInfo", "\u5355\u673a\u65e0\u5546\u57ce");
    put(30099, 0, "ToServer::CashShopSystem::RequestDirectPurchaseProductInfoList", "\u5355\u673a\u65e0\u5546\u57ce");
    put(52904, 1, "ToServer::CashShopSystem::RequestPeriodPackageInfoList", "\u5355\u673a\u65e0\u5546\u57ce");
    put(16273, 1, "ToServer::InventorySystem::ChangeVisibleAvatar", "\u5916\u89c2\u53ef\u89c1\u6027");
    put(19214, 0, "ToServer::ActorSystem::ExpireMembership", "\u4f1a\u5458\u5230\u671f");
    put(6147, 1, "ToServer::FriendSystem::RequestFriendApplyInfos", "\u5355\u673a\u65e0\u597d\u53cb");
    put(9255, 1, "ToServer::FriendSystem::RequestBlockingList", "\u5355\u673a\u65e0\u597d\u53cb");
    put(42678, 1, "ToServer::FriendSystem::RequestFriendInfos", "\u5355\u673a\u65e0\u597d\u53cb");
    put(25998, 0, "ToServer::PvpSystem::GetPvpTournamentWinner", "\u5355\u673a\u65e0 PvP");
    put(26100, 0, "ToServer::PvpSystem::UpdatePvpTournamentCancel", "\u5355\u673a\u65e0 PvP");
    put(28089, 0, "ToServer::PvpSystem::RequestSetPvpAwaiting", "\u5355\u673a\u65e0 PvP");
    put(31786, 1, "ToServer::GuildExpeditionSystem::RequestGuildExpeditionClearInfo", "\u5355\u673a\u65e0\u516c\u4f1a\u8fdc\u5f81");
    put(42501, 0, "ToServer::GuildSystem::RequestMyGuildInfo", "\u5355\u673a\u65e0\u516c\u4f1a");
    put(47732, 0, "ToServer::GuildSystem::GetSiegeOwners", "\u5355\u673a\u65e0\u653b\u57ce");
    put(55613, 0, "ToServer::GuildSystem::GetSiegeBidList", "\u5355\u673a\u65e0\u653b\u57ce");
    put(50651, 0, "ToServer::BettingSystem::RequestActivatedBettingList", "\u5355\u673a\u65e0\u7ade\u731c");
    put(63939, 0, "ToServer::AutoBattleSystem::GetAutoBattleChannelList", "\u5355\u673a\u65e0\u81ea\u52a8\u6218\u6597\u9891\u9053");
  }
}
