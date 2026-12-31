// 【模块职责】统一编排 0x78A0 与 0x3F91 显隐上行的限流、严格校验、脏位差分幂等抑制与单快照发布。
// 【上游入口与下游输出】未来由 P4FeatureRouter/FeatureHandler 委托调用；写库经 WearPreferences/Phase3Gear，发包经 GameContext。
// 【线程模型与不变量】按 sessionId/characterId 隔离限流配额；单次合法变更同步写库且仅构建一次 RoleBusinessFrames.snapshot。
// 【安全修改指南（供人类与轻量 AI 阅读）】保持 15724/56648/48117/16326/8730 帧序不变，改动后运行 L015VisibilityGuardTest。

package org.jfzr.expansion.l015;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.Phase3Gear;
import org.jfzr.feature.WearPreferences;
import org.jfzr.feature.WearSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PlayerEquipInfoBuilder;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Unified rate-limited, dirty-diff idempotent, single-snapshot visibility commit pipeline. */
public final class L015VisibilityCommitPipeline {
  private static final Logger LOG = LoggerFactory.getLogger(L015VisibilityCommitPipeline.class);
  public static final int OP_EQUIPMENT_VISIBILITY = 0x78A0;
  public static final int OP_AVATAR_VISIBILITY = 0x3F91;
  private static final int OP_DYNAMIC_INFO = 15724;
  private static final int[] WEAR_SYNC_OPCODES = {56648, 48117, 16326};

  private final L015VisibilityRateLimiter rateLimiter;
  private final L015AppearanceBroadcastCoordinator broadcastCoordinator;
  private final AtomicLong snapshotBuilds = new AtomicLong();
  private final AtomicLong writeCommits = new AtomicLong();
  private final AtomicLong idempotentSkips = new AtomicLong();
  private final AtomicLong rateLimitedDrops = new AtomicLong();
  private final AtomicLong invalidRejects = new AtomicLong();

  public L015VisibilityCommitPipeline() {
    this(new L015VisibilityRateLimiter(), null);
  }

  public L015VisibilityCommitPipeline(
      L015VisibilityRateLimiter rateLimiter,
      L015AppearanceBroadcastCoordinator broadcastCoordinator) {
    this.rateLimiter = Objects.requireNonNull(rateLimiter, "rateLimiter");
    this.broadcastCoordinator = broadcastCoordinator;
  }

  public boolean handle(GameContext ctx, Session session, Packet packet) {
    if (packet == null) {
      return false;
    }
    if (packet.opcode() == OP_EQUIPMENT_VISIBILITY) {
      return handleEquipmentVisibility(ctx, session, packet);
    }
    if (packet.opcode() == OP_AVATAR_VISIBILITY) {
      return handleAvatarVisibility(ctx, session, packet);
    }
    return false;
  }

  public boolean handleEquipmentVisibility(GameContext ctx, Session session, Packet packet) {
    try {
      Map<Integer, Boolean> requested = L015StrictVisibilityValidator.decode(packet);
      if (!passPreChecks(ctx, session)) {
        return true;
      }
      Map<Integer, Boolean> current =
          indexHiddenPreferences(WearPreferences.hidden(ctx.database(), session.characterId()));
      Map<Integer, Boolean> diff = diffHidden(requested, current);
      if (diff.isEmpty()) {
        idempotentSkips.incrementAndGet();
        return true;
      }
      WearPreferences.setHidden(ctx.database(), session.characterId(), diff);
      writeCommits.incrementAndGet();
      publishSingleSnapshot(ctx, session, true, OP_EQUIPMENT_VISIBILITY);
      return true;
    } catch (IllegalArgumentException | IndexOutOfBoundsException denied) {
      invalidRejects.incrementAndGet();
      LOG.debug(
          "Rejected 0x78A0 visibility request length={} reason={}",
          packet == null ? -1 : packet.bodyLength(),
          denied.getMessage());
      return true;
    }
  }

  public boolean handleAvatarVisibility(GameContext ctx, Session session, Packet packet) {
    try {
      if (packet == null) {
        throw new IllegalArgumentException("Missing avatar visibility packet");
      }
      Map<Integer, Map<Integer, Boolean>> requested = PlayerEquipInfoBuilder.visibility(packet);
      validateAvatarTabsAndSlots(requested);
      if (!passPreChecks(ctx, session)) {
        return true;
      }
      Map<Integer, Map<Integer, Boolean>> current =
          indexAvatarPreferences(WearPreferences.avatar(ctx.database(), session.characterId()));
      Map<Integer, Map<Integer, Boolean>> diff = diffAvatar(requested, current);
      if (diff.isEmpty()) {
        idempotentSkips.incrementAndGet();
        return true;
      }
      Phase3Gear.visibility(ctx.database(), session.characterId(), diff);
      writeCommits.incrementAndGet();
      publishSingleSnapshot(ctx, session, false, OP_AVATAR_VISIBILITY);
      return true;
    } catch (IllegalArgumentException | IndexOutOfBoundsException denied) {
      invalidRejects.incrementAndGet();
      LOG.debug(
          "Rejected 0x3F91 visibility request length={} reason={}",
          packet == null ? -1 : packet.bodyLength(),
          denied.getMessage());
      return true;
    }
  }

  public void onSessionDisconnect(Session session) {
    if (session != null && session.id() != null) {
      rateLimiter.evictSession(session.id());
    }
  }

  public L015VisibilityRateLimiter rateLimiter() {
    return rateLimiter;
  }

  public long snapshotBuildCount() {
    return snapshotBuilds.get();
  }

  public long writeCommitCount() {
    return writeCommits.get();
  }

  public long idempotentSkipCount() {
    return idempotentSkips.get();
  }

  public long rateLimitedCount() {
    return rateLimitedDrops.get();
  }

  public long invalidRejectCount() {
    return invalidRejects.get();
  }

  private boolean passPreChecks(GameContext ctx, Session session) {
    if (ctx == null || session == null || !WearSync.selected(ctx, session)) {
      return false;
    }
    String key = L015VisibilityRateLimiter.sessionKey(session);
    if (!rateLimiter.tryAcquire(key)) {
      rateLimitedDrops.incrementAndGet();
      LOG.debug("Rate-limited visibility uplink sessionKey={}", key);
      return false;
    }
    return true;
  }

  private void publishSingleSnapshot(
      GameContext ctx, Session session, boolean includeDynamicInfo, int opcode) {
    CharacterDao.Character player = ctx.characters().findById(session.characterId());
    if (player == null) {
      return;
    }
    RoleBusinessFrames frames = new RoleBusinessFrames(ctx);
    RoleBusinessFrames.Snapshot snap =
        L015AppearanceProjectionAdapter.enrichSnapshot(
            ctx.database(), frames.snapshot(session.account(), player, session.villageEntry()));
    snapshotBuilds.incrementAndGet();
    if (includeDynamicInfo) {
      ctx.sendPacket(session, frames.byOpcode(snap, OP_DYNAMIC_INFO));
    }
    session.equipmentSnapshot(snap.equipment());
    for (int op : WEAR_SYNC_OPCODES) {
      ctx.sendPacket(session, frames.byOpcode(snap, op));
    }
    ActorEquipmentStatusSync.publish(ctx, session);
    if (broadcastCoordinator != null) {
      broadcastCoordinator.onAppearanceChanged(ctx, session, snap, opcode);
    }
  }

  private static Map<Integer, Boolean> indexHiddenPreferences(List<Map<String, Object>> rows) {
    Map<Integer, Boolean> indexed = new LinkedHashMap<>();
    for (Map<String, Object> row : rows) {
      int selector = ((Number) row.get("Key")).intValue();
      boolean hidden = ((Number) row.get("Value")).intValue() != 0;
      indexed.put(selector, hidden);
    }
    return indexed;
  }

  public static Map<Integer, Boolean> diffHidden(
      Map<Integer, Boolean> requested, Map<Integer, Boolean> current) {
    Map<Integer, Boolean> diff = new LinkedHashMap<>();
    for (Map.Entry<Integer, Boolean> entry : requested.entrySet()) {
      Boolean existing = current.get(entry.getKey());
      Boolean normalized = existing != null ? existing : Boolean.FALSE;
      if (!entry.getValue().equals(normalized)) {
        diff.put(entry.getKey(), entry.getValue());
      }
    }
    return diff;
  }

  private static void validateAvatarTabsAndSlots(Map<Integer, Map<Integer, Boolean>> requested) {
    if (requested.isEmpty() || requested.size() > 2) {
      throw new IllegalArgumentException("Invalid wardrobe update");
    }
    for (Map.Entry<Integer, Map<Integer, Boolean>> tabEntry : requested.entrySet()) {
      int tab = tabEntry.getKey();
      Map<Integer, Boolean> slots = tabEntry.getValue();
      if ((tab != 1 && tab != 2) || slots == null || slots.isEmpty() || slots.size() > 15) {
        throw new IllegalArgumentException("Invalid avatar preference tab");
      }
      for (Map.Entry<Integer, Boolean> slotEntry : slots.entrySet()) {
        int slot = slotEntry.getKey();
        if (slot < 0 || slot >= 15 || slotEntry.getValue() == null) {
          throw new IllegalArgumentException("Unsupported wear slot");
        }
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, Map<Integer, Boolean>> indexAvatarPreferences(
      List<Map<String, Object>> tabRows) {
    Map<Integer, Map<Integer, Boolean>> indexed = new LinkedHashMap<>();
    for (Map<String, Object> tabRow : tabRows) {
      int tab = ((Number) tabRow.get("Key")).intValue();
      List<Map<String, Object>> slotRows = (List<Map<String, Object>>) tabRow.get("Value");
      Map<Integer, Boolean> slots = new LinkedHashMap<>();
      for (Map<String, Object> slotRow : slotRows) {
        int slot = ((Number) slotRow.get("Key")).intValue();
        boolean visible = ((Number) slotRow.get("Value")).intValue() != 0;
        slots.put(slot, visible);
      }
      indexed.put(tab, slots);
    }
    return indexed;
  }

  private static Map<Integer, Map<Integer, Boolean>> diffAvatar(
      Map<Integer, Map<Integer, Boolean>> requested,
      Map<Integer, Map<Integer, Boolean>> current) {
    Map<Integer, Map<Integer, Boolean>> diff = new LinkedHashMap<>();
    for (Map.Entry<Integer, Map<Integer, Boolean>> tabEntry : requested.entrySet()) {
      int tab = tabEntry.getKey();
      Map<Integer, Boolean> currentSlots = current.getOrDefault(tab, Map.of());
      Map<Integer, Boolean> changedSlots = diffSlots(tabEntry.getValue(), currentSlots);
      if (!changedSlots.isEmpty()) {
        diff.put(tab, changedSlots);
      }
    }
    return diff;
  }

  public static Map<Integer, Boolean> diffSlots(
      Map<Integer, Boolean> requestedSlots, Map<Integer, Boolean> currentSlots) {
    Map<Integer, Boolean> changed = new LinkedHashMap<>();
    for (Map.Entry<Integer, Boolean> entry : requestedSlots.entrySet()) {
      Boolean existing = currentSlots.get(entry.getKey());
      Boolean normalized = existing != null ? existing : Boolean.TRUE;
      if (!entry.getValue().equals(normalized)) {
        changed.put(entry.getKey(), entry.getValue());
      }
    }
    return changed;
  }
}
