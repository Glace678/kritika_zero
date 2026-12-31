// 【模块职责】汇集原版线协议操作码与出站帧编号。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】数字来自原版协议；门禁按所有 16 位操作码核对。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import org.jfzr.feature.P12EventSessionService;
import org.jfzr.protocol.P12BinaryWireCodec;

final class OpcodeCatalog {
  enum ScenePolicy {
    ANY,
    TOWN_ONLY,
    DUNGEON_ONLY;

    boolean allows(boolean inTown) {
      return switch (this) {
        case ANY -> true;
        case TOWN_ONLY -> inTown;
        case DUNGEON_ONLY -> !inTown;
      };
    }
  }

  static final int OP_SWITCH_CHANNEL = 46725;
  static final int OP_REQUEST_SWITCH_CHANNEL = 4761;
  static final int OP_SECOND_PASSWORD = 48859;
  static final int OP_CASH_PRODUCT_LIST = 30099;
  static final int F_CASH_PRODUCT_LIST = 46965;
  static final int OP_LIST_PLAYERS = 58300;
  static final int OP_STAGE_ENTER = 26606;
  static final int OP_STAGE_ENTER_MID = 53775;
  static final int OP_GUIDE_REPORT = 53327;
  static final int OP_QUEST_COMPLETED = 13090;
  static final int OP_REQUEST_SERVER_TIME = 43611;
  static final int F_SET_TUTORIAL = 62966;
  static final int F_REMOVE_TUTORIAL = 9147;
  static final int OP_STAGE_LOAD_REQUEST = 65175;
  static final int F_CREATE_PLAYER_ACTOR = 7641;
  static final int OP_STAGE_LOAD_REPORT = 36188;
  static final int OP_ACTORS_LOADED = 36915;
  static final int OP_SYNC_PROGRESS = 2828;
  static final int F_SYNC_PROGRESS = 4456;
  static final int F_JOIN_VILLAGE = 42021;
  static final int OP_CREATE_PLAYER = 52247;
  static final int OP_DELETE_PLAYER = 14686;
  static final int OP_RESTORE_PLAYER = 27262;
  static final int F_CREATE_PLAYER = 1230;
  static final int F_DELETE_PLAYER = 43570;
  static final int F_RESTORE_PLAYER = 11629;
  static final int OP_SELECT_PLAYER = 36015;
  static final int F_SELECT_PLAYER = 5564;
  static final int OP_RETURN_VILLAGE = 37951;
  static final int F_RETURN_VILLAGE = 41973;
  static final int OP_STAGE_CLEAR = 15295;
  static final int F_STAGE_CLEAR = 8773;
  static final int F_ALL_LOAD_END = 5623;
  static final int F_VILLAGE_LOAD_END = 12378;
  static final int OP_REQUEST_PROJECTILE_HIT = 42680;
  static final int OP_USE_SKILL = 43422;
  static final int OP_SKILL_ACTION_SYNC = 16108;
  static final int OP_START_STATUS_DELTA = 29041;
  static final int OP_CHANGE_STATUS = 2522;
  static final int F_CHANGE_HP_RESULT = 59254;
  static final int OP_CREATE_NPC = 27988;
  static final int OP_QUEST_ACCEPT = 1202;
  static final int OP_LOCATION_CONDITION = 54906;
  static final int OP_LOCATION_CONDITION_RESULT = 31693;
  static final int OP_DESTROY_ACTORS_S2C = 19648;
  static final int OP_UPDATE_LAST_MAIN_QUEST = 38903;
  static final int OP_SET_QUEST_STATES = 4227;
  static final int OP_QUEST_UPDATE_NOTICE_C2S = 61406;
  static final int OP_TOWN_TRAVEL_EE28 = 0xEE28;
  static final int OP_TOWN_TRAVEL_E760 = 0xE760;
  static final int OP_TOWN_SERVICE = 0xC660;
  static final int OP_FEATURE_REQUEST_3F91 = 0x3F91;
  static final int OP_FEATURE_REQUEST_5BE6 = 0x5BE6;
  static final int OP_FEATURE_REQUEST_6309 = 0x6309;
  static final int OP_FEATURE_REQUEST_7D77 = 0x7D77;
  static final int OP_FEATURE_REQUEST_9587 = 0x9587;
  static final int OP_FEATURE_REQUEST_9BE5 = 0x9BE5;
  static final int OP_FEATURE_REQUEST_B9DC = 0xB9DC;
  static final int OP_FEATURE_REQUEST_C1A1 = 0xC1A1;
  static final int OP_FEATURE_REQUEST_C30D = 0xC30D;
  static final int OP_FEATURE_REQUEST_44AF = 0x44AF;
  static final int OP_FEATURE_REQUEST_ECB5 = 0xECB5;
  static final int OP_FEATURE_OBSERVE = 0x16C3;
  static final int OP_GATEWAY_SELECTION_D102 = 0xD102;
  static final int OP_GATEWAY_SELECTION_F707 = 0xF707;
  static final int OP_GATEWAY_COMMAND = 0x97DB;
  static final int OP_LOGOFF = 0x7B9C;
  static final int F_LOGOFF = 0xD925;
  static final int OP_QUEST_ABANDON = 0x008D;
  static final int OP_QUEST_COMPLETE = 0x0138;
  static final int OP_QUEST_NPC = 0xBB91;
  static final int OP_QUEST_BATCH = 0xC752;
  static final int OP_QUEST_PROMOTION = 0x3BB9;
  static final int OP_STAGE_REWARD = 0x1B1D;
  static final int OP_STAGE_TOWER = 0x82C2;
  static final int OP_STAGE_WAVE = 0x59CB;
  static final int OP_STAGE_WARP = 0x65D5;
  static final int OP_STAGE_LICENSE_67B6 = 0x67B6;
  static final int OP_STAGE_LICENSE_A84E = 0xA84E;
  static final int OP_STAGE_GATE = 0x75AA;
  static final int OP_STAGE_DESTROY = 0x8C56;
  static final int OP_STAGE_SECTOR = 0xD753;
  static final int OP_COMBAT_REPORT_04B1 = 0x04B1;
  static final int OP_COMBAT_REPORT_2F74 = 0x2F74;
  static final int OP_COMBAT_REPORT_493E = 0x493E;
  static final int OP_COMBAT_REPORT_8FBC = 0x8FBC;
  static final int OP_COMBAT_PRESENTATION_BF6A = 0xBF6A;
  static final int OP_COMBAT_REVIVE = 0xBF61;
  static final int OP_CHARACTER_SKILL_FEDA = 0xFEDA;
  static final int OP_CHARACTER_SKILL_F8F0 = 0xF8F0;
  static final int OP_CHARACTER_SKILL_F395 = 0xF395;
  static final int OP_CHARACTER_EQUIPMENT_B566 = 0xB566;
  static final int OP_CHARACTER_EQUIPMENT_C43A = 0xC43A;
  static final int OP_CHARACTER_EQUIPMENT_AA2E = 0xAA2E;
  static final int OP_CHARACTER_CONSUMABLE = 0xBBC1;
  static final int OP_ECONOMY_ENHANCE = 0xE61E;
  static final int OP_ECONOMY_SHOP_2878 = 0x2878;
  static final int OP_ECONOMY_SHOP_BE87 = 0xBE87;
  static final int OP_INVENTORY_MOVE = 0x0C66;
  static final int OP_INVENTORY_PICKUP = 0x825B;
  static final int OP_INVENTORY_PACKAGE = 0xB11E;
  static final int OP_INVENTORY_CHANGE_C89D = 0xC89D;
  static final int OP_INVENTORY_CHANGE_E4DA = 0xE4DA;
  static final int OP_ECONOMY_DYE = 0xE036;
  static final int OP_CREATE_SECOND_PWD = 0x22E7;
  static final int OP_DELETE_SECOND_PWD_RESET = 0x3B22;
  static final int OP_RESET_SECOND_PWD = 0x6995;
  static final int OP_CHANGE_SECOND_PWD = 0x85BE;
  static final int OP_AUTH_SECOND_PWD = 0x9E2C;
  static final int OP_DELETE_SECOND_PWD = 0xD30B;
  static final int OP_SWAP_SELECT_SLOT = 0x3E07;
  static final int OP_SORT_SELECT_SLOT = 0xE411;

  static boolean isPreCharacterSecondPassword(int opcode) {
    return switch (opcode) {
      case OP_CREATE_SECOND_PWD,
          OP_DELETE_SECOND_PWD_RESET,
          OP_RESET_SECOND_PWD,
          OP_CHANGE_SECOND_PWD,
          OP_AUTH_SECOND_PWD,
          OP_DELETE_SECOND_PWD -> true;
      default -> false;
    };
  }

  static boolean isPreCharacterSelectSlot(int opcode) {
    return opcode == OP_SWAP_SELECT_SLOT || opcode == OP_SORT_SELECT_SLOT;
  }

  static boolean isPreCharacterBinary(int opcode) {
    return isPreCharacterBinaryAllowed(opcode);
  }

  static boolean isPreCharacterBinaryAllowed(int opcode) {
    return isPreCharacterSecondPassword(opcode) || isPreCharacterSelectSlot(opcode);
  }

  static boolean isAllowedBeforeSecondPassword(int opcode) {
    return switch (opcode) {
      case OP_REQUEST_SWITCH_CHANNEL,
          OP_GATEWAY_SELECTION_D102,
          OP_GATEWAY_SELECTION_F707,
          OP_SWITCH_CHANNEL,
          OP_LIST_PLAYERS,
          OP_REQUEST_SERVER_TIME,
          OP_SECOND_PASSWORD,
          OP_CREATE_SECOND_PWD,
          OP_DELETE_SECOND_PWD_RESET,
          OP_RESET_SECOND_PWD,
          OP_CHANGE_SECOND_PWD,
          OP_AUTH_SECOND_PWD,
          OP_DELETE_SECOND_PWD,
          OP_GATEWAY_COMMAND,
          OP_LOGOFF,
          OP_CASH_PRODUCT_LIST,
          0x80EA -> true;
      default -> false;
    };
  }

  static boolean isPreCharacterAllowed(int opcode) {
    return switch (opcode) {
      case OP_REQUEST_SWITCH_CHANNEL,
          OP_GATEWAY_SELECTION_D102,
          OP_GATEWAY_SELECTION_F707,
          OP_SWITCH_CHANNEL,
          OP_LIST_PLAYERS,
          OP_CREATE_PLAYER,
          OP_SELECT_PLAYER,
          OP_RESTORE_PLAYER,
          OP_DELETE_PLAYER,
          OP_REQUEST_SERVER_TIME,
          OP_SECOND_PASSWORD,
          OP_CREATE_SECOND_PWD,
          OP_DELETE_SECOND_PWD_RESET,
          OP_RESET_SECOND_PWD,
          OP_CHANGE_SECOND_PWD,
          OP_AUTH_SECOND_PWD,
          OP_DELETE_SECOND_PWD,
          OP_SWAP_SELECT_SLOT,
          OP_SORT_SELECT_SLOT,
          OP_GATEWAY_COMMAND,
          OP_LOGOFF,
          0x80EA -> true;
      default -> false;
    };
  }

  static boolean isAllowedDuringLoading(int opcode) {
    return switch (opcode) {
      case OP_STAGE_LOAD_REQUEST,
          OP_STAGE_LOAD_REPORT,
          OP_ACTORS_LOADED,
          OP_SYNC_PROGRESS,
          OP_STAGE_ENTER_MID,
          OP_RETURN_VILLAGE,
          OP_REQUEST_SERVER_TIME,
          OP_LOGOFF -> true;
      default -> false;
    };
  }

  static boolean isAllowedDuringCaptcha(int opcode) {
    return switch (opcode) {
      case P12EventSessionService.OP_VALIDATE_CAPTCHA,
          OP_LOGOFF,
          OP_REQUEST_SERVER_TIME,
          OP_GATEWAY_COMMAND,
          OP_GATEWAY_SELECTION_D102,
          OP_GATEWAY_SELECTION_F707,
          OP_LIST_PLAYERS,
          OP_SELECT_PLAYER,
          OP_REQUEST_SWITCH_CHANNEL,
          OP_SWITCH_CHANNEL -> true;
      default -> false;
    };
  }

  static ScenePolicy scenePolicyFor(int opcode, String routeName) {
    if (opcode == OP_STAGE_ENTER_MID
        || opcode == OP_RETURN_VILLAGE
        || opcode == OP_TOWN_SERVICE
        || opcode == OP_CHARACTER_CONSUMABLE) {
      return ScenePolicy.ANY;
    }
    ScenePolicy byOpcode = scenePolicyByOpcode(opcode);
    if (byOpcode != null) {
      return byOpcode;
    }
    if (routeName == null || routeName.isEmpty()) {
      return ScenePolicy.ANY;
    }
    if (routeName.startsWith("combat.")) {
      return ScenePolicy.DUNGEON_ONLY;
    }
    if ("binary".equals(routeName)) {
      return scenePolicyForP12Binary(opcode);
    }
    return scenePolicyByRoute(routeName);
  }

  private static ScenePolicy scenePolicyByOpcode(int opcode) {
    return switch (opcode) {
      case 0x4DF6 -> ScenePolicy.DUNGEON_ONLY;
      case 0x1089, 0x2D1E, 0xD823, 0xDE4F, 0x1C9A -> ScenePolicy.TOWN_ONLY;
      default -> null;
    };
  }

  private static ScenePolicy scenePolicyByRoute(String routeName) {
    return switch (routeName) {
      case "stage.sector",
          "stage.wave",
          "stage.clear",
          "stage.reward",
          "stage.destroy",
          "stage.gate",
          "stage.tower" -> ScenePolicy.DUNGEON_ONLY;
      case "endgame.Market",
          "endgame.Fishing",
          "endgame.Plant",
          "endgame.Collection",
          "endgame.Force",
          "economy.shop",
          "economy.enhance",
          "economy.dye",
          "economy.order",
          "character.bank",
          "town.travel" -> ScenePolicy.TOWN_ONLY;
      default -> ScenePolicy.ANY;
    };
  }

  private static ScenePolicy scenePolicyForP12Binary(int opcode) {
    P12BinaryWireCodec.RouteSchema schema = P12BinaryWireCodec.route(opcode);
    if (schema == null) {
      return ScenePolicy.ANY;
    }
    if (schema.wave() == 1) {
      return ScenePolicy.DUNGEON_ONLY;
    }
    if (schema.wave() == 2 && isTownOnlyP12Wave2System(schema.systemName())) {
      return ScenePolicy.TOWN_ONLY;
    }
    return ScenePolicy.ANY;
  }

  private static boolean isTownOnlyP12Wave2System(String systemName) {
    return switch (systemName) {
      case "BankSystem",
          "BettingSystem",
          "CashExchangeSystem",
          "CashShopSystem",
          "ItemTransformSystem",
          "LuckyNumbersSystem",
          "ShopSystem" -> true;
      default -> false;
    };
  }
}
