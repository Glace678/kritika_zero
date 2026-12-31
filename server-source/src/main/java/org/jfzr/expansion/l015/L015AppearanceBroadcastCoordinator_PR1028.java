// 【模块职责】协调外观变更后的同场景 AOI 增量广播（0x58AE 显隐、0xA68F 装备染色与 0x951F 快捷换装）。
// 【上游入口与下游输出】四类外观提交后调用；组装原生快照并通过 GameContext.sendPacket 隔离推送给邻域会话。
// 【线程模型与不变量】只读外观库表，绝不回滚已提交事务；单邻居异常仅记录告警，不中断其他邻居投递。
// 【安全修改指南（供人类与轻量 AI 阅读）】改动组装逻辑后运行 L015AppearanceAoiBroadcastTest 校验本人与邻居收包边界。

package org.jfzr.expansion.l015;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec.RenderItem;
import org.jfzr.expansion.l015.L015AppearanceBroadcastCodec.RgbaColor;
import org.jfzr.feature.AppearanceCatalog;
import org.jfzr.feature.AvatarDyes;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.SoloGuildProgress;
import org.jfzr.feature.WearPreferences;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class L015AppearanceBroadcastCoordinator_PR1028 {
  private static final Logger LOG =
      LoggerFactory.getLogger(L015AppearanceBroadcastCoordinator_PR1028.class);

  private L015AppearanceBroadcastCoordinator_PR1028() {}

  public static int broadcastVisibility(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    if (ctx == null || aoiScenes == null || actor == null) {
      return 0;
    }
    try {
      if (!WearSync.selected(ctx, actor)) {
        return 0;
      }
      List<Session> neighbors =
          L015SafeAoiNeighborFilter.findNeighbors(aoiScenes, actor, ctx.sessions());
      if (neighbors.isEmpty()) {
        return 0;
      }
      CharacterDao.Character character = ctx.characters().findById(actor.characterId());
      if (character == null) {
        return 0;
      }
      int actorSerial = resolveActorSerial(ctx, actor);
      List<Map<String, Object>> visibleInfos =
          WearPreferences.avatar(ctx.database(), character.id());
      Packet packet =
          L015AppearanceBroadcastCodec.encodeSetOtherPlayerVisibleAvatar(
              character.name(), actorSerial, visibleInfos);
      return fanout(ctx, actor, neighbors, packet);
    } catch (RuntimeException failure) {
      LOG.warn(
          "[L015] Failed to broadcast visibility 0x58AE for characterId={}",
          actor.characterId(),
          failure);
      return 0;
    }
  }

  public static int broadcastEquipment(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    return broadcastEquipment(ctx, aoiScenes, actor, Instant.now().getEpochSecond());
  }

  public static int broadcastEquipment(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor, long nowEpochSec) {
    if (ctx == null || aoiScenes == null || actor == null) {
      return 0;
    }
    try {
      if (!WearSync.selected(ctx, actor)) {
        return 0;
      }
      List<Session> neighbors =
          L015SafeAoiNeighborFilter.findNeighbors(aoiScenes, actor, ctx.sessions());
      if (neighbors.isEmpty()) {
        return 0;
      }
      CharacterDao.Character character = ctx.characters().findById(actor.characterId());
      if (character == null) {
        return 0;
      }
      Packet packet = buildEquipmentPacket(ctx, actor, character, null, nowEpochSec);
      return fanout(ctx, actor, neighbors, packet);
    } catch (RuntimeException failure) {
      LOG.warn(
          "[L015] Failed to broadcast equipment 0xA68F for characterId={}",
          actor.characterId(),
          failure);
      return 0;
    }
  }

  public static int onQuickSlotEquipped(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    return onQuickSlotEquipped(ctx, aoiScenes, actor, Instant.now().getEpochSecond());
  }

  public static int onQuickSlotEquipped(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor, long nowEpochSec) {
    if (ctx == null || actor == null) {
      return 0;
    }
    try {
      if (!WearSync.selected(ctx, actor)) {
        return 0;
      }
      WearSync.publish(ctx, actor);
    } catch (RuntimeException failure) {
      LOG.warn(
          "[L015] Quick-slot self WearSync.publish failed for characterId={}",
          actor.characterId(),
          failure);
    }
    return broadcastEquipment(ctx, aoiScenes, actor, nowEpochSec);
  }

  static Packet buildEquipmentPacket(
      GameContext ctx,
      Session actor,
      CharacterDao.Character character,
      RoleBusinessFrames.Snapshot prebuiltSnapshot,
      long nowEpochSec) {
    int actorSerial = resolveActorSerial(ctx, actor);
    List<RenderItem> renderItems =
        collectRenderItems(ctx, actor, character, prebuiltSnapshot, nowEpochSec);
    return L015AppearanceBroadcastCodec.encodeSetOtherPlayerEquipment(
        character.name(), actorSerial, renderItems, Map.of(), List.of());
  }

  private static int resolveActorSerial(GameContext ctx, Session actor) {
    RoleBusinessFrames.Scene identity = actor.sceneIdentity();
    if (identity != null && identity.actorSerial() != 0) {
      return identity.actorSerial();
    }
    return ctx.sessions().sceneSerial(actor);
  }

  private static List<RenderItem> collectRenderItems(
      GameContext ctx,
      Session actor,
      CharacterDao.Character character,
      RoleBusinessFrames.Snapshot prebuiltSnapshot,
      long nowEpochSec) {
    List<RenderItem> items = new ArrayList<>();
    RoleBusinessFrames.Snapshot snapshot = prebuiltSnapshot;
    if (snapshot == null) {
      RoleBusinessFrames roles = new RoleBusinessFrames(ctx);
      snapshot = roles.snapshot(actor.account(), character, actor.villageEntry());
    }
    appendBaseEquipment(items, snapshot.equipment());
    appendWardrobeItems(items, ctx, character.id(), nowEpochSec);
    return items;
  }

  private static void appendBaseEquipment(
      List<RenderItem> target, EquipmentSnapshot equipment) {
    if (equipment == null) {
      return;
    }
    for (EquipmentSnapshot.Item item : equipment.items()) {
      int slotIndex = equipment.slotIndex(item.slot());
      target.add(
          new RenderItem(
              0,
              slotIndex,
              item.definitionId(),
              "",
              item.enhanceLevel(),
              item.durability(),
              true,
              item.durability() <= 0.0F,
              item.grade(),
              "",
              List.of(),
              "",
              0));
    }
  }

  private static void appendWardrobeItems(
      List<RenderItem> target, GameContext ctx, long characterId, long nowEpochSec) {
    List<Phase3Gear.Worn> rawWornItems = Phase3Gear.worn(ctx.database(), characterId);
    if (rawWornItems.isEmpty()) {
      return;
    }
    List<Phase3Gear.Worn> wornItems =
        filterActiveWorn(ctx, characterId, rawWornItems, nowEpochSec);
    if (wornItems.isEmpty()) {
      return;
    }
    List<Long> instances = wornItems.stream().map(Phase3Gear.Worn::instance).toList();
    Map<Long, Map<Integer, Integer>> palettes = AvatarDyes.palettes(ctx.database(), instances);
    AppearanceCatalog catalog = SoloGuildProgress.catalog(ctx.database());
    Map<Integer, List<Float>> colorTable =
        catalog == null ? AppearanceCatalog.fallback().colors : catalog.colors;

    for (Phase3Gear.Worn worn : wornItems) {
      Map<Integer, Integer> channels = palettes.getOrDefault(worn.instance(), Map.of());
      List<RgbaColor> colors = L015AppearanceBroadcastCodec.resolveColors(colorTable, channels);
      target.add(
          new RenderItem(
              worn.tab(),
              worn.slot(),
              worn.id(),
              "",
              worn.enhance(),
              worn.durability(),
              worn.visible(),
              worn.durability() <= 0.0F,
              worn.grade(),
              "",
              colors,
              worn.pet(),
              0));
    }
  }

  private static List<Phase3Gear.Worn> filterActiveWorn(
      GameContext ctx, long characterId, List<Phase3Gear.Worn> wornItems, long nowEpochSec) {
    try (Connection conn = ctx.database().open()) {
      return L015AppearanceValidator.filterActiveWornVisuals(
          conn, characterId, wornItems, nowEpochSec);
    } catch (SQLException failure) {
      throw new IllegalStateException("Filter active worn visuals failed", failure);
    }
  }

  static int fanout(
      GameContext ctx, Session actor, List<Session> neighbors, Packet packet) {
    int delivered = 0;
    for (Session peer : neighbors) {
      try {
        ctx.sendPacket(peer, packet);
        delivered++;
      } catch (RuntimeException sendFailure) {
        LOG.warn(
            "[L015] Failed to send opcode=0x{} from actor={} to peer={}",
            Integer.toHexString(packet.opcode()).toUpperCase(),
            actor.id(),
            peer.id(),
            sendFailure);
      }
    }
    return delivered;
  }
}
