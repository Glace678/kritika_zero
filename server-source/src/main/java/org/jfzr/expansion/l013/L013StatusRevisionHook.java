// 【模块职责】在纹章进阶提交时显式推进状态版本号、清理图鉴被动缓存并向城镇战力同步通道发出刷新信号。
// 【上游入口与下游输出】L013CrestAdvancementHandler 在事务内调用版本推进，提交后触发缓存失效与城镇战力同步。
// 【线程模型与不变量】事务内递增 p3_status_revision 仅随事务原子提交；提交后回调失败不回滚已落盘数据且仅广播成功变更。
// 【安全修改指南】调整版本号或同步信号后须运行 L013CrestAdvancementTest 验证单调递增与零误推。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Status revision increment and town combat power sync hook for L013 crest mutations. */
public final class L013StatusRevisionHook {
  private static final Logger LOG = LoggerFactory.getLogger(L013StatusRevisionHook.class);
  private static final List<Consumer<SyncSignal>> LISTENERS = new CopyOnWriteArrayList<>();

  public record SyncSignal(
      long accountId,
      long characterId,
      int opcode,
      String crestId,
      long statusRevision,
      OptionalLong townCombatPower) {}

  private L013StatusRevisionHook() {}

  public static void registerListener(Consumer<SyncSignal> listener) {
    if (listener != null) {
      LISTENERS.add(listener);
    }
  }

  public static void unregisterListener(Consumer<SyncSignal> listener) {
    if (listener != null) {
      LISTENERS.remove(listener);
    }
  }

  public static void clearListeners() {
    LISTENERS.clear();
  }

  public static void installTriggers(Connection connection) throws SQLException {
    if (!tableExists(connection, "p3_status_revision")
        || !tableExists(connection, "l013_crest_advancement")) {
      return;
    }
    try (Statement st = connection.createStatement()) {
      for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
        String ref = "DELETE".equals(op) ? "OLD" : "NEW";
        st.execute(
            "CREATE TRIGGER IF NOT EXISTS l013_rev_crest_"
                + op
                + " AFTER "
                + op
                + " ON l013_crest_advancement"
                + " BEGIN INSERT INTO p3_status_revision"
                + " SELECT ch.id, 1 FROM game_character ch WHERE ch.account_id="
                + ref
                + ".account_id"
                + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
      }
    }
  }

  /**
   * Ensures p3_status_revision is strictly incremented for all characters of the account inside
   * the active write transaction. Avoids double-bumping when SQLite triggers already incremented
   * the revision during the same transaction.
   */
  public static long ensureRevisionIncrementedInTxn(
      Connection connection, long accountId, long characterId, long revisionBefore)
      throws SQLException {
    long current = readRevision(connection, characterId);
    if (current > revisionBefore) {
      return current;
    }
    return bumpRevisionInTxn(connection, accountId, characterId);
  }

  /**
   * Explicitly increments p3_status_revision for all characters belonging to the account inside the
   * active SQLite write transaction, returning the new revision for characterId.
   */
  public static long bumpRevisionInTxn(Connection connection, long accountId, long characterId)
      throws SQLException {
    if (!tableExists(connection, "p3_status_revision")) {
      return 0L;
    }
    String upsert =
        "INSERT INTO p3_status_revision(character_id, revision)"
            + " SELECT ch.id, 1 FROM game_character ch WHERE ch.account_id=?"
            + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1";
    try (PreparedStatement ps = connection.prepareStatement(upsert)) {
      ps.setLong(1, accountId);
      ps.executeUpdate();
    }
    return readRevision(connection, characterId);
  }

  public static long readRevision(Connection connection, long characterId) throws SQLException {
    if (!tableExists(connection, "p3_status_revision")) {
      return 0L;
    }
    String sql = "SELECT coalesce((SELECT revision FROM p3_status_revision WHERE character_id=?), 0)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  /**
   * Post-commit notification: invalidates account passive cache, publishes updated actor status and
   * town combat power if an online session is present, and notifies registered listeners.
   */
  public static SyncSignal afterCommit(
      long accountId,
      long characterId,
      int opcode,
      String crestId,
      long statusRevision,
      GameContext gameContext,
      Session session) {
    L013ScopedPassiveCache cache = L013ScopedPassiveCache.shared();
    cache.onCollectionChanged(accountId);
    cache.onCharacterCrestChanged(accountId, characterId);
    OptionalLong combatPower = OptionalLong.empty();
    if (gameContext != null && session != null && session.characterId() == characterId) {
      try {
        ActorEquipmentStatusSync.publish(gameContext, session);
        combatPower =
            TownCombatPowerSync.computeAuthoritativeCombatPower(
                gameContext.database(), session, (int) characterId);
      } catch (RuntimeException ex) {
        LOG.warn(
            "[l013-sync] town status refresh failed char={} op=0x{}: {}",
            characterId,
            Integer.toHexString(opcode),
            ex.getMessage());
      }
    }
    SyncSignal signal =
        new SyncSignal(accountId, characterId, opcode, crestId, statusRevision, combatPower);
    for (Consumer<SyncSignal> listener : LISTENERS) {
      try {
        listener.accept(signal);
      } catch (RuntimeException ex) {
        LOG.warn("[l013-sync] listener failed: {}", ex.getMessage());
      }
    }
    return signal;
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    String sql = "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
