// 【模块职责】从自有角色、装备、任务和场景状态产生普通展示快照。
// 【上游入口与下游输出】ServerFrameCatalog 传入既有一次性角色快照，未匹配与明确不发布仍是不同结果。
// 【线程模型与不变量】读取当前或同批次的不可变角色投影，不新增登录、权限或资源访问。
// 【安全修改指南（供人类与轻量 AI 阅读）】用独立角色的装备与任务清单比对普通回执；专属发送器负责的种类保持不重复。

package org.jfzr.protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.session.Session;
import static org.jfzr.protocol.ServerFrameCatalog.NO_CATALOG_ROUTE;

final class CatalogWorldViews {
  private CatalogWorldViews() {}

  static Packet villageDpsPacket(GameContext context, RoleBusinessFrames.Snapshot role,
      int packetIndex, CharacterDao.Character currentCharacter) {
    if (currentCharacter == null) {
      return null;
    }
    long value = RoleSnapshotProjector.combatPower(context, role, currentCharacter);
    return NativeScalarCodec.encode(packetIndex, Map.of("Value", value));
  }

  private static boolean usesDedicatedSender(int opcode) {
    return switch (opcode) {
      case 59316, 49492, 38355, 9317, 11708, 60812,
          30112, 2300, 25271, 6821, 47950, 43787,
          30711, 47658, 62935, 55338, 10534, 6758,
          62966, 63012, 24299, 63236, 27988, 3872 -> true;
      default -> false;
    };
  }

  static Packet stageAndRolePacket(GameContext context, boolean useSnapshot,
      RoleBusinessFrames.Snapshot snapshot, Session actor, int opcode, CharacterDao.Character character) {
    if (usesDedicatedSender(opcode)) {
      return null;
    }
    if (character != null && RoleBusinessFrames.supports(opcode)) {
      var roles = new RoleBusinessFrames(context);
      var current = useSnapshot ? snapshot : roles.snapshot(actor.account(), character, actor.villageEntry());
      if (opcode == 8002) {
        return RoleSnapshotProjector.selectedTitlesPacket(context, current);
      }
      if (opcode == 15724) {
        return new Packet(
            15724,
            RoleDynamicNativeCodec.encode(
                RoleAppearanceValues.identity(
                    current, "DynamicInfo", RoleSnapshotProjector.enrichDynamicInfo(context, current))));
      }
      if (opcode == 16947) {
        return new Packet(
            16947,
            RolePartialNativeCodec.encode(
                16947,
                RoleAppearanceValues.withIdentity(
                    current,
                    RoleAppearanceValues.m(
                        "DailyTodoAchievement",
                        RoleSnapshotProjector.dailyTodoAchievement(
                            context.database(), character.id())))));
      }
      return roles.byOpcode(current, opcode);
    }
    return switch (opcode) {
      case 60229 -> new StageBusinessFrames(context).clock();
      case 36249 -> new StageBusinessFrames(context).start(actor);
      case 40805 -> new StageBusinessFrames(context).loadEnd(actor);
      case 7263 -> new StageBusinessFrames(context).miscs(actor);
      default -> NO_CATALOG_ROUTE;
    };
  }

  static Packet questSnapshotPacket(GameContext context,
      int packetIndex, CharacterDao.Character currentCharacter, String text) {
    if (packetIndex == 5389) {
      return new Packet(
          packetIndex,
          QuestCodec.completed(
              currentCharacter == null
                  ? List.of()
                  : context.quests().snapshot(currentCharacter.id()).completed()));
    } else if (packetIndex == 4227) {
      return new Packet(
          packetIndex,
          QuestCodec.states(
              currentCharacter == null
                  ? List.of()
                  : context.quests().snapshot(currentCharacter.id()).states()));
    } else if (packetIndex == 15742) {
      return new Packet(
          packetIndex,
          QuestCodec.notice(
              currentCharacter == null
                  ? List.of()
                  : context.quests().snapshot(currentCharacter.id()).notices()));
    } else if (packetIndex == 38903) {
      return new Packet(
          packetIndex,
          RoleListBuilder.wstr(
              currentCharacter == null
                  ? ""
                  : context.quests().snapshot(currentCharacter.id()).mainQuestId()));
    } else if (packetIndex == 54262) {
      return new Packet(packetIndex, QuestSceneCodec.marks(text, List.of()));
    } else if (packetIndex == 21494) {
      return new Packet(
          packetIndex,
          StageLicenseCodec.licenses(
              currentCharacter == null
                  ? List.of()
                  : context.stageLicenses().refresh(currentCharacter.id())));
    }
    return NO_CATALOG_ROUTE;
  }

  static Packet equipment(GameContext context, Session clientSession, CharacterDao.Character inputCharacter) {
    EquipmentSnapshot equipmentSnapshot = context.equipment().snapshot(inputCharacter.id());
    var entries = new ArrayList<Map<String, Object>>();

    for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
      entries.add(
          Map.of(
              "Key",
              Map.of("Tab", 0L, "Slot", (long) equipmentSnapshot.slotIndex(item.slot())),
              "Value",
              InventoryItemBusiness.equipped(item)));
    }

    if (equipmentSnapshot.mainWeapon() == null) {
      entries.add(
          Map.of("Key", Map.of("Tab", 0L, "Slot", 0L), "Value", InventoryItemBusiness.empty()));
    }

    return new Packet(
        19427,
        ActorInventoryNativeCodec.encode(
            19427,
            Map.of(
                "PlayerId",
                inputCharacter.name(),
                "Serial",
                Integer.toUnsignedLong(clientSession.playerSerial()),
                "EquipmentChangeType",
                "INVALIDATE",
                "EquipInfo",
                entries,
                "OldSubAvatarSlots",
                List.of(),
                "NewSubAvatarSlots",
                List.of(),
                "AvatarSetVisualEffectInfos",
                List.of())));
  }
}
