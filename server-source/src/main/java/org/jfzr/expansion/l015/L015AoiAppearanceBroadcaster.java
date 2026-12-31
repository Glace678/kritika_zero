// 【模块职责】统一 L015 外观 AOI 广播门面，实现函数式回调契约并隔离 0x3F91/0x78A0/0xB566/0x951F 语义。
// 【上游入口与下游输出】供 L015VisibilityCommitPipeline 与主路由直接调用；委托 PR1028 广播器与 L015AppearanceProjectionAdapter 下发 AOI 帧。
// 【线程模型与不变量】只读外观持久化表，绝不回滚已提交事务；0x78A0 仅同步 HiddenEquipments/DisableWeaponInVillage 与 0xA68F，绝不误发 0x58AE。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更签名或分派语义后必须运行 L015AppearanceBroadcastCoordinatorTest 与 L015AppearanceAoiBroadcastTest。

package org.jfzr.expansion.l015;

import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.net.aoi.SpatialAoiGrid;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Unified L015 AOI appearance broadcast facade.
 *
 * <p>Implements {@link L015AppearanceBroadcastCoordinator} so {@link L015VisibilityCommitPipeline}
 * can invoke it directly, while exposing explicit wiring entry points for 0x3F91 (avatar
 * visibility -> 0x58AE), 0x78A0 (hidden equipment / town weapon hiding -> patched 0x5EEB +
 * filtered 0xA68F), 0xB566 (dye -> filtered 0xA68F), and 0x951F (quick-slot -> WearSync +
 * filtered 0xA68F).
 */
public final class L015AoiAppearanceBroadcaster implements L015AppearanceBroadcastCoordinator {
  public static final int OP_DYE_AVATAR = 0xB566;
  public static final int OP_EQUIP_AVATAR_QUICKSLOT = 0x951F;

  private static final Logger LOG = LoggerFactory.getLogger(L015AoiAppearanceBroadcaster.class);

  private final Supplier<SpatialAoiGrid.Scenes> aoiScenesSupplier;
  private final LongSupplier epochSecondsClock;

  public L015AoiAppearanceBroadcaster(SpatialAoiGrid.Scenes aoiScenes) {
    this(() -> aoiScenes, () -> Instant.now().getEpochSecond());
  }

  public L015AoiAppearanceBroadcaster(Supplier<SpatialAoiGrid.Scenes> aoiScenesSupplier) {
    this(aoiScenesSupplier, () -> Instant.now().getEpochSecond());
  }

  public L015AoiAppearanceBroadcaster(
      Supplier<SpatialAoiGrid.Scenes> aoiScenesSupplier, LongSupplier epochSecondsClock) {
    this.aoiScenesSupplier = aoiScenesSupplier;
    this.epochSecondsClock = Objects.requireNonNull(epochSecondsClock, "epochSecondsClock");
  }

  @Override
  public void onAppearanceChanged(
      GameContext context, Session session, RoleBusinessFrames.Snapshot snapshot, int opcode) {
    SpatialAoiGrid.Scenes scenes = aoiScenesSupplier == null ? null : aoiScenesSupplier.get();
    long nowEpochSec = epochSecondsClock.getAsLong();
    switch (opcode) {
      case L015VisibilityCommitPipeline.OP_AVATAR_VISIBILITY ->
          broadcastAvatarVisibility(context, scenes, session);
      case L015VisibilityCommitPipeline.OP_EQUIPMENT_VISIBILITY ->
          broadcastHiddenEquipments(context, scenes, session, snapshot, nowEpochSec);
      case OP_EQUIP_AVATAR_QUICKSLOT ->
          onQuickSlotEquipped(context, scenes, session, nowEpochSec);
      case OP_DYE_AVATAR ->
          broadcastEquipment(context, scenes, session, nowEpochSec);
      default ->
          LOG.debug("[L015] Ignoring unsupported appearance broadcast opcode=0x{}",
              Integer.toHexString(opcode).toUpperCase());
    }
  }

  public int broadcastAvatarVisibility(GameContext ctx, Session actor) {
    return broadcastAvatarVisibility(ctx, currentAoiScenes(), actor);
  }

  public int broadcastHiddenEquipments(GameContext ctx, Session actor) {
    return broadcastHiddenEquipments(
        ctx, currentAoiScenes(), actor, null, epochSecondsClock.getAsLong());
  }

  public int broadcastEquipment(GameContext ctx, Session actor) {
    return broadcastEquipment(ctx, currentAoiScenes(), actor, epochSecondsClock.getAsLong());
  }

  public int onQuickSlotEquipped(GameContext ctx, Session actor) {
    return onQuickSlotEquipped(ctx, currentAoiScenes(), actor, epochSecondsClock.getAsLong());
  }

  public static int broadcastAvatarVisibility(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    return L015AppearanceBroadcastCoordinator_PR1028.broadcastVisibility(ctx, aoiScenes, actor);
  }

  public static int broadcastHiddenEquipments(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    return broadcastHiddenEquipments(
        ctx, aoiScenes, actor, null, Instant.now().getEpochSecond());
  }

  public static int broadcastHiddenEquipments(
      GameContext ctx,
      SpatialAoiGrid.Scenes aoiScenes,
      Session actor,
      RoleBusinessFrames.Snapshot snapshot,
      long nowEpochSec) {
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
      RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
      RoleBusinessFrames.Snapshot baseSnapshot =
          snapshot != null
              ? snapshot
              : frames.snapshot(actor.account(), character, actor.villageEntry());
      RoleBusinessFrames.Snapshot enriched =
          L015AppearanceProjectionAdapter.enrichSnapshot(ctx.database(), baseSnapshot);

      int otherDelivered =
          fanoutPatchedOtherPlayer(ctx, actor, character, frames, enriched, neighbors);
      Packet equipmentPacket =
          L015AppearanceBroadcastCoordinator_PR1028.buildEquipmentPacket(
              ctx, actor, character, enriched, nowEpochSec);
      int equipDelivered =
          L015AppearanceBroadcastCoordinator_PR1028.fanout(ctx, actor, neighbors, equipmentPacket);
      return Math.max(otherDelivered, equipDelivered);
    } catch (RuntimeException failure) {
      LOG.warn(
          "[L015] Failed to broadcast hidden equipment 0x78A0 for characterId={}",
          actor.characterId(),
          failure);
      return 0;
    }
  }

  public static int broadcastEquipment(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    return L015AppearanceBroadcastCoordinator_PR1028.broadcastEquipment(ctx, aoiScenes, actor);
  }

  public static int broadcastEquipment(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor, long nowEpochSec) {
    return L015AppearanceBroadcastCoordinator_PR1028.broadcastEquipment(
        ctx, aoiScenes, actor, nowEpochSec);
  }

  public static int onQuickSlotEquipped(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor) {
    return L015AppearanceBroadcastCoordinator_PR1028.onQuickSlotEquipped(ctx, aoiScenes, actor);
  }

  public static int onQuickSlotEquipped(
      GameContext ctx, SpatialAoiGrid.Scenes aoiScenes, Session actor, long nowEpochSec) {
    return L015AppearanceBroadcastCoordinator_PR1028.onQuickSlotEquipped(
        ctx, aoiScenes, actor, nowEpochSec);
  }

  private SpatialAoiGrid.Scenes currentAoiScenes() {
    return aoiScenesSupplier == null ? null : aoiScenesSupplier.get();
  }

  private static int fanoutPatchedOtherPlayer(
      GameContext ctx,
      Session actor,
      CharacterDao.Character character,
      RoleBusinessFrames frames,
      RoleBusinessFrames.Snapshot enrichedSnapshot,
      List<Session> neighbors) {
    RoleBusinessFrames.Scene scene = resolveCurrentScene(actor);
    if (scene == null) {
      return 0;
    }
    try {
      Packet rawOther = frames.otherPlayer(enrichedSnapshot, scene);
      Packet patchedOther =
          L015AppearanceProjectionAdapter.patchOtherPlayerPacket(
              ctx.database(), character.id(), rawOther);
      return L015AppearanceBroadcastCoordinator_PR1028.fanout(ctx, actor, neighbors, patchedOther);
    } catch (RuntimeException failure) {
      LOG.warn(
          "[L015] Failed to build patched 0x5EEB for hidden equipment characterId={}",
          character.id(),
          failure);
      return 0;
    }
  }

  private static RoleBusinessFrames.Scene resolveCurrentScene(Session actor) {
    RoleBusinessFrames.Scene base = actor.sceneIdentity();
    if (base == null) {
      return null;
    }
    float[] pos = actor.scenePosition();
    float[] dir = actor.sceneDirection();
    float x = isValidVec3(pos) ? pos[0] : base.x();
    float y = isValidVec3(pos) ? pos[1] : base.y();
    float z = isValidVec3(pos) ? pos[2] : base.z();
    float dx = isValidVec3(dir) ? dir[0] : base.dx();
    float dy = isValidVec3(dir) ? dir[1] : base.dy();
    float dz = isValidVec3(dir) ? dir[2] : base.dz();
    return new RoleBusinessFrames.Scene(
        base.actorSerial(),
        base.objectType(),
        base.collisionGroup(),
        base.team(),
        x,
        y,
        z,
        dx,
        dy,
        dz,
        base.sx(),
        base.sy(),
        base.sz(),
        base.randomSeed(),
        base.stageMaster(),
        base.village());
  }

  private static boolean isValidVec3(float[] vec) {
    return vec != null
        && vec.length >= 3
        && Float.isFinite(vec[0])
        && Float.isFinite(vec[1])
        && Float.isFinite(vec[2]);
  }
}
