// 【模块职责】统一委托只读 RoleSnapshotProjector 生成 0x23B5/8002 称号帧，并处理 0x9484 即时卸载与状态刷新。
// 【上游入口与下游输出】供 L014 扩展层及后续 QuestAuxiliarySync/RoleBusinessFrames/P12ProgressionMiscService 接入。
// 【线程模型与不变量】按角色并发安全节流（默认 5 秒防抖）；仅当真实卸载过期槽位时才触发状态重算与同步包生成。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 L014TitleLifecycleGuardTest 与 LoopG09TitleSnapshotCombatPowerRegression。

package org.jfzr.expansion.l014;

import java.net.URI;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.TitleSelection;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.protocol.RoleSnapshotProjector;
import org.jfzr.protocol.StatusBundleCodec;
import org.jfzr.session.Session;

public final class L014TitleSyncCoordinator {
  public static final int OPCODE_ACTIVE_TITLE = 0x23B5;
  public static final int OPCODE_SELECTED_TITLES = 0x1F42;
  public static final int OPCODE_STATUS_BUNDLE = StatusBundleCodec.OPCODE;
  public static final int OPCODE_TITLE_EXPIRED_NOTIFY = 0x9484;
  public static final long DEFAULT_DEBOUNCE_SECONDS = 5L;

  private final long debounceSeconds;
  private final ConcurrentHashMap<Long, Long> lastExpireCheckSec = new ConcurrentHashMap<>();

  public record ExpireSyncResult(
      boolean throttled,
      List<String> prunedTitleIds,
      List<Packet> packets,
      Map<String, Double> activeBonuses) {
    static ExpireSyncResult throttledResult() {
      return new ExpireSyncResult(true, List.of(), List.of(), Map.of());
    }

    static ExpireSyncResult noChangeResult() {
      return new ExpireSyncResult(false, List.of(), List.of(), Map.of());
    }
  }

  private record RoleIdentity(String accountId, String playerId, int playerSerial) {}

  public L014TitleSyncCoordinator() {
    this(DEFAULT_DEBOUNCE_SECONDS);
  }

  public L014TitleSyncCoordinator(long debounceSeconds) {
    if (debounceSeconds < 0L) {
      throw new IllegalArgumentException("Invalid debounceSeconds: " + debounceSeconds);
    }
    this.debounceSeconds = debounceSeconds;
  }

  public void clearThrottle(long characterId) {
    lastExpireCheckSec.remove(characterId);
  }

  public void clearAllThrottles() {
    lastExpireCheckSec.clear();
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
    String safeAccount = accountId == null ? "" : accountId;
    String safePlayer = playerId == null ? "" : playerId;
    byte[] body =
        RolePartialNativeCodec.encode(
            OPCODE_SELECTED_TITLES,
            RoleProtocolDefaults.map(
                "AccountId",
                safeAccount,
                "PlayerId",
                safePlayer,
                "SelectedTitles",
                RoleSnapshotProjector.selectedTitleValuesAt(db, characterId, nowEpochSec)));
    return new Packet(OPCODE_SELECTED_TITLES, body);
  }

  public static Packet buildStatusBundlePacket(
      int playerSerial, Map<String, Double> statusValues) {
    Map<String, Double> safeValues = statusValues == null ? Map.of() : statusValues;
    return new Packet(OPCODE_STATUS_BUNDLE, StatusBundleCodec.build(playerSerial, safeValues));
  }

  public ExpireSyncResult handleTitleExpired0x9484(
      Connection conn, long characterId, long nowSec) throws SQLException {
    if (conn == null || characterId <= 0L) {
      throw new IllegalArgumentException("Invalid connection or characterId");
    }
    RoleIdentity identity = resolveIdentity(conn, characterId);
    try (Database db = openSoloDatabase(conn)) {
      return handleTitleExpired0x9484(
          db,
          characterId,
          identity.accountId(),
          identity.playerId(),
          identity.playerSerial(),
          nowSec);
    }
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
    if (isThrottledAndRecord(characterId, nowSec)) {
      return ExpireSyncResult.throttledResult();
    }
    List<String> pruned = TitleSelection.pruneExpiredAt(db, characterId, nowSec);
    if (pruned.isEmpty()) {
      return ExpireSyncResult.noChangeResult();
    }
    Packet selectedPacket =
        buildSelectedTitlesPacket(db, characterId, accountId, playerId, nowSec);
    Map<String, Double> activeBonuses = TitleSelection.bonusesAt(db, characterId, nowSec);
    Packet statusPacket = buildStatusBundlePacket(playerSerial, activeBonuses);
    return new ExpireSyncResult(
        false, pruned, List.of(selectedPacket, statusPacket), activeBonuses);
  }

  public ExpireSyncResult handleTitleExpired0x9484(
      GameContext context, Session session, long nowSec) {
    if (context == null || session == null || session.characterId() <= 0) {
      return ExpireSyncResult.noChangeResult();
    }
    long characterId = session.characterId();
    if (isThrottledAndRecord(characterId, nowSec)) {
      return ExpireSyncResult.throttledResult();
    }
    List<String> pruned =
        TitleSelection.pruneExpiredAt(context.database(), characterId, nowSec);
    if (pruned.isEmpty()) {
      return ExpireSyncResult.noChangeResult();
    }
    var character = context.characters().findById(characterId);
    String playerName = character == null ? "" : character.name();
    Packet selectedPacket =
        buildSelectedTitlesPacket(
            context.database(), characterId, session.account(), playerName, nowSec);
    context.sendPacket(session, selectedPacket);
    ActorEquipmentStatusSync.publish(context, session);
    Map<String, Double> activeBonuses =
        TitleSelection.bonusesAt(context.database(), characterId, nowSec);
    return new ExpireSyncResult(false, pruned, List.of(selectedPacket), activeBonuses);
  }

  private boolean isThrottledAndRecord(long characterId, long nowSec) {
    if (debounceSeconds == 0L) {
      lastExpireCheckSec.put(characterId, nowSec);
      return false;
    }
    AtomicBoolean throttled = new AtomicBoolean(false);
    lastExpireCheckSec.compute(
        characterId,
        (id, last) -> {
          if (last != null && nowSec >= last && (nowSec - last) < debounceSeconds) {
            throttled.set(true);
            return last;
          }
          return nowSec;
        });
    return throttled.get();
  }

  private static Database openSoloDatabase(Connection conn) throws SQLException {
    String url = conn.getMetaData().getURL();
    String dbPath = extractSqlitePath(url);
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.phase4.enabled", "true");
    return new Database(dbPath, SoloBalance.from(props));
  }

  private static String extractSqlitePath(String jdbcUrl) {
    if (jdbcUrl == null || !jdbcUrl.startsWith("jdbc:sqlite:")) {
      throw new IllegalArgumentException("Unsupported JDBC URL: " + jdbcUrl);
    }
    String raw = jdbcUrl.substring("jdbc:sqlite:".length());
    int queryIdx = raw.indexOf('?');
    if (queryIdx >= 0) {
      raw = raw.substring(0, queryIdx);
    }
    if (raw.startsWith("file:")) {
      return URI.create(raw).getPath();
    }
    if (raw.isBlank() || ":memory:".equals(raw)) {
      throw new IllegalArgumentException("File-backed SQLite database required for 0x9484 sync");
    }
    return raw;
  }

  private static RoleIdentity resolveIdentity(Connection conn, long characterId)
      throws SQLException {
    String fallbackName = "char_" + characterId;
    int serial = (int) characterId;
    boolean hasName = hasColumn(conn, "game_character", "name");
    boolean hasAccount = hasColumn(conn, "game_character", "account");
    if (!hasName && !hasAccount) {
      return new RoleIdentity("", fallbackName, serial);
    }
    String cols =
        (hasAccount ? "account" : "''") + "," + (hasName ? "name" : "''");
    String sql = "SELECT " + cols + " FROM game_character WHERE id=?";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new RoleIdentity("", fallbackName, serial);
        }
        String account = rs.getString(1);
        String name = rs.getString(2);
        String safeAccount = account == null ? "" : account;
        String safeName = (name == null || name.isBlank()) ? fallbackName : name;
        return new RoleIdentity(safeAccount, safeName, serial);
      }
    }
  }

  private static boolean hasColumn(Connection conn, String table, String column)
      throws SQLException {
    String sql = "SELECT 1 FROM pragma_table_info('" + table + "') WHERE name=? COLLATE NOCASE";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, column);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
