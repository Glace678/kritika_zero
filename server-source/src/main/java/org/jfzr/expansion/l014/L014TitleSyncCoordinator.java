// 【模块职责】统一委托只读 RoleSnapshotProjector 生成 0x23B5/8002 称号帧，并处理 0x9484 即时卸载与全量状态刷新契约。
// 【上游入口与下游输出】供 L014 扩展层及后续 QuestAuxiliarySync/RoleBusinessFrames/P12ProgressionMiscService 接入。
// 【线程模型与不变量】有界 LRU 并发安全节流（真实裁剪默认 5 秒、同秒空刷 1 秒、时钟回拨自动重置）；复用传入 Connection 且不构造残缺 StatusBundle。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L014TitleSyncAndMetaGuardTest 与 L014TitleLifecycleGuardTest。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.feature.TitleSelection;
import org.jfzr.feature.WriteTxn;
import org.jfzr.game.GameContext;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RoleSnapshotProjector;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;

public final class L014TitleSyncCoordinator {
  public static final int OPCODE_ACTIVE_TITLE = 0x23B5;
  public static final int OPCODE_SELECTED_TITLES = 0x1F42;
  public static final int OPCODE_STATUS_BUNDLE = StatusBundleCodec.OPCODE;
  public static final int OPCODE_TITLE_EXPIRED_NOTIFY = 0x9484;
  public static final long DEFAULT_DEBOUNCE_SECONDS = 5L;
  public static final long EMPTY_CHECK_DEBOUNCE_SECONDS = 1L;
  public static final int DEFAULT_MAX_THROTTLE_ENTRIES = 8192;

  private static final long UNSET_SEC = Long.MIN_VALUE;

  private final long debounceSeconds;
  private final int maxThrottleEntries;
  private final Object throttleLock = new Object();
  private final LinkedHashMap<Long, ThrottleState> throttleStates;

  public record ExpireSyncResult(
      boolean throttled,
      List<String> prunedTitleIds,
      List<Packet> packets,
      Map<String, Double> activeBonuses,
      boolean requiresFullStatusPublish) {
    public ExpireSyncResult(
        boolean throttled,
        List<String> prunedTitleIds,
        List<Packet> packets,
        Map<String, Double> activeBonuses) {
      this(throttled, prunedTitleIds, packets, activeBonuses, false);
    }

    static ExpireSyncResult throttledResult() {
      return new ExpireSyncResult(true, List.of(), List.of(), Map.of(), false);
    }

    static ExpireSyncResult noChangeResult() {
      return new ExpireSyncResult(false, List.of(), List.of(), Map.of(), false);
    }
  }

  private record ThrottleState(long lastPruneSec, long lastEmptyCheckSec) {}

  public L014TitleSyncCoordinator() {
    this(DEFAULT_DEBOUNCE_SECONDS, DEFAULT_MAX_THROTTLE_ENTRIES);
  }

  public L014TitleSyncCoordinator(long debounceSeconds) {
    this(debounceSeconds, DEFAULT_MAX_THROTTLE_ENTRIES);
  }

  public L014TitleSyncCoordinator(long debounceSeconds, int maxThrottleEntries) {
    if (debounceSeconds < 0L) {
      throw new IllegalArgumentException("Invalid debounceSeconds: " + debounceSeconds);
    }
    if (maxThrottleEntries <= 0) {
      throw new IllegalArgumentException("Invalid maxThrottleEntries: " + maxThrottleEntries);
    }
    this.debounceSeconds = debounceSeconds;
    this.maxThrottleEntries = maxThrottleEntries;
    int initialCapacity = Math.min(256, maxThrottleEntries);
    this.throttleStates =
        new LinkedHashMap<>(initialCapacity, 0.75f, true) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<Long, ThrottleState> eldest) {
            return size() > L014TitleSyncCoordinator.this.maxThrottleEntries;
          }
        };
  }

  public void clearThrottle(long characterId) {
    synchronized (throttleLock) {
      throttleStates.remove(characterId);
    }
  }

  public void clearAllThrottles() {
    synchronized (throttleLock) {
      throttleStates.clear();
    }
  }

  public int throttleEntryCount() {
    synchronized (throttleLock) {
      return throttleStates.size();
    }
  }

  public static List<Packet> buildActiveTitlePackets(
      Database db, long characterId, long nowEpochSec) {
    if (db == null || characterId <= 0L) {
      return List.of();
    }
    List<RoleSnapshotProjector.ActiveTitleView> views =
        RoleSnapshotProjector.activeOwnedTitleViews(db, characterId, nowEpochSec);
    var packets = new ArrayList<Packet>(views.size());
    for (RoleSnapshotProjector.ActiveTitleView view : views) {
      packets.add(new Packet(OPCODE_ACTIVE_TITLE, RoleSnapshotProjector.activeTitlePayload(view)));
    }
    return List.copyOf(packets);
  }

  public static Packet buildSelectedTitlesPacket(
      Database db, long characterId, String accountId, String playerId, long nowEpochSec) {
    if (db == null || characterId <= 0L) {
      throw new IllegalArgumentException("Invalid character target for 8002 frame");
    }
    List<Map<String, Object>> selected =
        RoleSnapshotProjector.selectedTitleValuesAt(db, characterId, nowEpochSec);
    return L014TitleConnectionSync.encodeSelectedTitlesPacket(accountId, playerId, selected);
  }

  public static Packet buildStatusBundlePacket(
      int playerSerial, PlayerStatusCalculator.Result fullStatus) {
    if (fullStatus == null || fullStatus.values() == null) {
      throw new IllegalArgumentException("Missing full player status for 0x221A frame");
    }
    return new Packet(
        OPCODE_STATUS_BUNDLE, StatusBundleCodec.build(playerSerial, fullStatus.values()));
  }

  public ExpireSyncResult handleTitleExpired0x9484(
      Connection conn, long characterId, long nowSec) throws SQLException {
    if (conn == null || characterId <= 0L) {
      throw new IllegalArgumentException("Invalid connection or characterId");
    }
    if (isThrottled(characterId, nowSec)) {
      return ExpireSyncResult.throttledResult();
    }
    var scan = L014TitleConnectionSync.scanSelected(conn, characterId, nowSec);
    if (scan.expiredSlots().isEmpty()) {
      recordThrottle(characterId, nowSec, false);
      return ExpireSyncResult.noChangeResult();
    }
    L014TitleConnectionSync.deleteExpiredSlotsInSavepoint(conn, characterId, scan.expiredSlots());
    recordThrottle(characterId, nowSec, true);
    WriteTxn.onRollback(c -> clearThrottle(characterId));
    var identity = L014TitleConnectionSync.resolveIdentity(conn, characterId);
    var selectedValues = L014TitleConnectionSync.buildSelectedTitleValues(scan.activeSlots());
    Packet selectedPacket =
        L014TitleConnectionSync.encodeSelectedTitlesPacket(
            identity.accountId(), identity.playerId(), selectedValues);
    return new ExpireSyncResult(
        false, scan.expiredIds(), List.of(selectedPacket), scan.activeBonuses(), true);
  }

  public ExpireSyncResult handleTitleExpired0x9484(
      Database db, long characterId, long nowSec) {
    return handleTitleExpired0x9484(
        db, characterId, "", "char_" + characterId, (int) characterId, nowSec);
  }

  public ExpireSyncResult handleTitleExpired0x9484(
      Database db,
      long characterId,
      String accountId,
      String playerId,
      int playerSerial,
      long nowSec) {
    if (db == null || characterId <= 0L) {
      throw new IllegalArgumentException("Invalid database or characterId");
    }
    if (isThrottled(characterId, nowSec)) {
      return ExpireSyncResult.throttledResult();
    }
    TitleSelection.BonusSummary summary = TitleSelection.bonusSummary(db, characterId, nowSec);
    List<String> pruned = summary.expiredUnequipped();
    if (pruned.isEmpty()) {
      recordThrottle(characterId, nowSec, false);
      return ExpireSyncResult.noChangeResult();
    }
    recordThrottle(characterId, nowSec, true);
    Packet selectedPacket =
        buildSelectedTitlesPacket(db, characterId, accountId, playerId, nowSec);
    return new ExpireSyncResult(
        false, pruned, List.of(selectedPacket), summary.totalBonuses(), true);
  }

  public ExpireSyncResult handleTitleExpired0x9484(
      GameContext context, Session session, long nowSec) {
    if (context == null || session == null || session.characterId() <= 0) {
      return ExpireSyncResult.noChangeResult();
    }
    long characterId = session.characterId();
    if (isThrottled(characterId, nowSec)) {
      return ExpireSyncResult.throttledResult();
    }
    TitleSelection.BonusSummary summary =
        TitleSelection.bonusSummary(context.database(), characterId, nowSec);
    List<String> pruned = summary.expiredUnequipped();
    if (pruned.isEmpty()) {
      recordThrottle(characterId, nowSec, false);
      return ExpireSyncResult.noChangeResult();
    }
    recordThrottle(characterId, nowSec, true);
    var character = context.characters().findById(characterId);
    String playerName = character == null ? "" : character.name();
    Packet selectedPacket =
        buildSelectedTitlesPacket(
            context.database(), characterId, session.account(), playerName, nowSec);
    context.sendPacket(session, selectedPacket);
    ActorEquipmentStatusSync.publish(context, session);
    return new ExpireSyncResult(
        false, pruned, List.of(selectedPacket), summary.totalBonuses(), false);
  }

  private boolean isThrottled(long characterId, long nowSec) {
    if (debounceSeconds == 0L) {
      return false;
    }
    synchronized (throttleLock) {
      ThrottleState state = throttleStates.get(characterId);
      if (state == null) {
        return false;
      }
      long lastPrune = state.lastPruneSec();
      long lastEmpty = state.lastEmptyCheckSec();
      boolean rolledBack = false;
      if (lastPrune != UNSET_SEC && nowSec < lastPrune) {
        lastPrune = UNSET_SEC;
        rolledBack = true;
      }
      if (lastEmpty != UNSET_SEC && nowSec < lastEmpty) {
        lastEmpty = UNSET_SEC;
        rolledBack = true;
      }
      if (rolledBack) {
        updateOrRemoveThrottleLocked(characterId, lastPrune, lastEmpty);
      }
      long emptyWindow = Math.min(debounceSeconds, EMPTY_CHECK_DEBOUNCE_SECONDS);
      return isWithinWindow(nowSec, lastPrune, debounceSeconds)
          || isWithinWindow(nowSec, lastEmpty, emptyWindow);
    }
  }

  private void recordThrottle(long characterId, long nowSec, boolean pruned) {
    if (debounceSeconds == 0L) {
      return;
    }
    synchronized (throttleLock) {
      ThrottleState previous = throttleStates.get(characterId);
      long lastPrune = previous == null ? UNSET_SEC : previous.lastPruneSec();
      long lastEmpty = previous == null ? UNSET_SEC : previous.lastEmptyCheckSec();
      if (pruned) {
        lastPrune = nowSec;
      } else {
        lastEmpty = nowSec;
      }
      throttleStates.put(characterId, new ThrottleState(lastPrune, lastEmpty));
    }
  }

  private void updateOrRemoveThrottleLocked(long characterId, long lastPrune, long lastEmpty) {
    if (lastPrune == UNSET_SEC && lastEmpty == UNSET_SEC) {
      throttleStates.remove(characterId);
    } else {
      throttleStates.put(characterId, new ThrottleState(lastPrune, lastEmpty));
    }
  }

  private static boolean isWithinWindow(long nowSec, long lastSec, long windowSec) {
    if (lastSec == UNSET_SEC || windowSec <= 0L || nowSec < lastSec) {
      return false;
    }
    long elapsed = nowSec - lastSec;
    return elapsed >= 0L && elapsed < windowSec;
  }
}
