// 【模块职责】保管当前机主自选的私有攻略收藏、每职业置顶和本地喜欢；只接受经原表审核的攻略。
// 【上下游】本地命令使用攻略目录与独立 SQLite；分享 KRB1 需要机主自行取出，不向别人推送。
// 【不变量】不写装备、货币或技能；重复导入不改变编号／创建时间；喜欢不是全服人气或职业强度。
// 【修改指南】新玩法先验原表关系，不能通过放宽验证凑出毕业套装或成本。
package org.jfzr.feature.zenith;

import static org.jfzr.feature.zenith.guides.GuideDocument.require;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.sql.*;
import java.util.*;
import org.jfzr.admin.AdminSupport;
import org.jfzr.feature.WriteTxn;
import org.jfzr.feature.zenith.guides.*;

public final class CommunityBuildGuideService implements AutoCloseable {
  public static final int MAX_PAGE_SIZE = 50;
  public static final int MAX_GUIDES_PER_ROLE = 50;
  private static final int APP = 0x50313847;
  private final StockBuildCatalog stock;
  private final Connection shelf;

  public record ReactionSummary(
      String role,
      String id,
      int likeCount,
      int favoriteCount,
      boolean likedByActor,
      boolean favoritedByActor) {}

  public record BuildPage(
      int page,
      int pageSize,
      int totalItems,
      int totalPages,
      boolean hasPrev,
      boolean hasNext,
      List<Map<String, Object>> items) {}

  public CommunityBuildGuideService(StockBuildCatalog stock, Path privateShelf)
      throws IOException, SQLException {
    this.stock = stock;
    boolean existed = Files.exists(privateShelf, LinkOption.NOFOLLOW_LINKS);
    if (!existed) {
      createFile(privateShelf);
    }
    require(
        !Files.isSymbolicLink(privateShelf) && Files.isRegularFile(privateShelf),
        "regular private guide shelf required");
    String url =
        "jdbc:sqlite:" + privateShelf.toAbsolutePath().toUri().toASCIIString() + "?mode=rw";
    var c = DriverManager.getConnection(url);
    try (var s = c.createStatement()) {
      s.execute("PRAGMA busy_timeout=5000");
      s.execute("PRAGMA trusted_schema=OFF");
      s.execute("PRAGMA foreign_keys=ON");
      if (!existed) {
        initialize(c);
      }
      require(
          AdminSupport.scalar(c, "PRAGMA application_id") == APP
              && AdminSupport.scalar(c, "PRAGMA user_version") == 1,
          "not a private P18 guide collection");
      ensureReactionTables(c);
      shelf = c;
    } catch (SQLException | RuntimeException e) {
      c.close();
      throw e;
    }
  }

  private static void createFile(Path p) throws IOException {
    if (p.getFileSystem().supportedFileAttributeViews().contains("posix")) {
      Files.createFile(
          p, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    } else {
      Files.createFile(p);
    }
  }

  private static void initialize(Connection connection) throws SQLException {
    connection.setAutoCommit(false);
    try (var s = connection.createStatement()) {
      s.execute("PRAGMA application_id=" + APP);
      s.execute("PRAGMA user_version=1");
      s.execute(
          "CREATE TABLE p18_community_builds(role TEXT,id TEXT,title TEXT,card TEXT,created INTEGER"
              + " NOT NULL,liked INTEGER NOT NULL DEFAULT 0,PRIMARY KEY(role,id))");
      s.execute(
          "CREATE TABLE p18_pinned_builds(role TEXT PRIMARY KEY,id TEXT NOT NULL,FOREIGN"
              + " KEY(role,id) REFERENCES p18_community_builds(role,id))");
      createReactionTables(s);
      connection.commit();
    } catch (SQLException e) {
      connection.rollback();
      throw e;
    } finally {
      connection.setAutoCommit(true);
    }
  }

  private static void ensureReactionTables(Connection connection) throws SQLException {
    if (reactionTablesReady(connection) && !hasUnbackfilledLegacyLikes(connection)) {
      return;
    }
    if (connection.isReadOnly() || AdminSupport.scalar(connection, "PRAGMA query_only") != 0) {
      return;
    }
    try (var tx = WriteTxn.withFiveSecondWait(connection);
        var s = connection.createStatement()) {
      createReactionTables(s);
      s.execute(
          "INSERT OR IGNORE INTO p18_build_likes(role,id,actor_id,created_at_ms) "
              + "SELECT b.role,b.id,0,"
              + "CASE WHEN b.created>0 THEN b.created*1000 ELSE unixepoch()*1000 END "
              + "FROM p18_community_builds b WHERE b.liked<>0 AND NOT EXISTS ("
              + "SELECT 1 FROM p18_build_likes l WHERE l.role=b.role AND l.id=b.id)");
      tx.commit();
    }
  }

  private static boolean reactionTablesReady(Connection connection) throws SQLException {
    var rows =
        AdminSupport.rows(
            connection,
            "SELECT COUNT(*) AS cnt FROM sqlite_master WHERE type='table' "
                + "AND name IN ('p18_build_likes','p18_build_favorites')");
    return !rows.isEmpty() && ((Number) rows.get(0).get("cnt")).intValue() == 2;
  }

  private static boolean hasUnbackfilledLegacyLikes(Connection connection) throws SQLException {
    var rows =
        AdminSupport.rows(
            connection,
            "SELECT 1 AS hit FROM p18_community_builds b WHERE b.liked<>0 AND NOT EXISTS ("
                + "SELECT 1 FROM p18_build_likes l WHERE l.role=b.role AND l.id=b.id) LIMIT 1");
    return !rows.isEmpty();
  }

  private static void createReactionTables(Statement s) throws SQLException {
    s.execute(
        "CREATE TABLE IF NOT EXISTS p18_build_likes("
            + "role TEXT NOT NULL,id TEXT NOT NULL,actor_id INTEGER NOT NULL,"
            + "created_at_ms INTEGER NOT NULL,PRIMARY KEY(role,id,actor_id),"
            + "FOREIGN KEY(role,id) REFERENCES p18_community_builds(role,id) ON DELETE CASCADE)");
    s.execute(
        "CREATE TABLE IF NOT EXISTS p18_build_favorites("
            + "role TEXT NOT NULL,id TEXT NOT NULL,actor_id INTEGER NOT NULL,"
            + "created_at_ms INTEGER NOT NULL,PRIMARY KEY(role,id,actor_id),"
            + "FOREIGN KEY(role,id) REFERENCES p18_community_builds(role,id) ON DELETE CASCADE)");
  }

  public String importCode(String role, String code) throws IOException, SQLException {
    return save(role, GuideShareCode.decode(code));
  }

  public String save(String role, String json) throws SQLException {
    var card = stock.verify(role, json);
    return put(id(card.canonical()), card);
  }

  private String put(String id, GuideDocument g) throws SQLException {
    String data = g.canonical();
    try (var tx = WriteTxn.withFiveSecondWait(shelf)) {
      var existing = AdminSupport.rows(
          shelf, "SELECT card FROM p18_community_builds WHERE role=? AND id=?", g.role(), id);
      if (!existing.isEmpty()) {
        require(data.equals(existing.get(0).get("card")),
            "guide reference collision; no existing entry changed");
        tx.commit();
        return id;
      }
      if (!"stock".equals(id)) {
        var cntRows = AdminSupport.rows(
            shelf, "SELECT COUNT(*) AS cnt FROM p18_community_builds WHERE role=? AND id<>'stock'",
            g.role());
        int count = cntRows.isEmpty() ? 0 : ((Number) cntRows.get(0).get("cnt")).intValue();
        require(count < MAX_GUIDES_PER_ROLE, "guide collection quota reached for role");
      }
      AdminSupport.update(
          shelf,
          "INSERT INTO p18_community_builds(role,id,title,card,created) VALUES(?,?,?,?,unixepoch())"
              + " ON CONFLICT(role,id) DO NOTHING",
          g.role(), id, g.title(), data);
      require(stored(g.role(), id).equals(data),
          "guide reference collision; no existing entry changed");
      tx.commit();
      return id;
    }
  }

  private static String id(String canonical) {
    try {
      return "g" + AdminSupport.sha(canonical).substring(0, 20);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException("JDK SHA-256 required", e);
    }
  }

  public String ensureReference(String role) throws SQLException {
    return put("stock", stock.verify(role, stock.preset(role)));
  }

  private String stored(String role, String id) throws SQLException {
    var r =
        AdminSupport.rows(
            shelf, "SELECT card FROM p18_community_builds WHERE role=? AND id=?", role, id);
    require(r.size() == 1, "no guide in this role's private collection");
    return (String) r.get(0).get("card");
  }

  private static void requireRole(String role) {
    require(role != null && !role.isBlank(), "non-blank role required");
  }

  private static void requirePage(int page, int pageSize) {
    require(page >= 1, "page must be >= 1");
    require(pageSize >= 1 && pageSize <= MAX_PAGE_SIZE, "pageSize must be 1.." + MAX_PAGE_SIZE);
  }

  @FunctionalInterface
  private interface SqlSupplier<T> {
    T get() throws SQLException;
  }

  private <T> T readSnapshot(SqlSupplier<T> action) throws SQLException {
    shelf.setAutoCommit(false);
    try {
      T result = action.get();
      shelf.commit();
      return result;
    } catch (SQLException | RuntimeException e) {
      try {
        shelf.rollback();
      } catch (SQLException suppressed) {
        e.addSuppressed(suppressed);
      }
      throw e;
    } finally {
      shelf.setAutoCommit(true);
    }
  }

  private String currentUnchecked(String role) throws SQLException {
    var rows = AdminSupport.rows(shelf, "SELECT id FROM p18_pinned_builds WHERE role=?", role);
    return rows.isEmpty() ? "stock" : (String) rows.get(0).get("id");
  }

  public String current(String role) throws SQLException {
    requireRole(role);
    return currentUnchecked(role);
  }

  public String pin(String role, String id) throws SQLException {
    requireRole(role);
    stored(role, id);
    AdminSupport.update(
        shelf,
        "INSERT INTO p18_pinned_builds VALUES(?,?) ON CONFLICT(role) DO UPDATE SET id=excluded.id",
        role,
        id);
    return id;
  }

  public boolean like(String role, String id, boolean liked) throws SQLException {
    requireRole(role);
    try (var tx = WriteTxn.withFiveSecondWait(shelf)) {
      stored(role, id);
      if (liked && countReactions("p18_build_likes", role, id) == 0) {
        AdminSupport.update(
            shelf,
            "INSERT OR IGNORE INTO p18_build_likes(role,id,actor_id,created_at_ms)"
                + " VALUES(?,?,0,unixepoch()*1000)",
            role, id);
      } else if (!liked) {
        AdminSupport.update(
            shelf, "DELETE FROM p18_build_likes WHERE role=? AND id=? AND actor_id=0", role, id);
      }
      int likeCount = countReactions("p18_build_likes", role, id);
      AdminSupport.update(
          shelf, "UPDATE p18_community_builds SET liked=? WHERE role=? AND id=?",
          likeCount, role, id);
      tx.commit();
      return liked;
    }
  }

  public ReactionSummary toggleLike(
      String role, String id, long actorId, boolean liked, long nowMs) throws SQLException {
    return toggleReaction("p18_build_likes", role, id, actorId, liked, nowMs);
  }

  public ReactionSummary toggleFavorite(
      String role, String id, long actorId, boolean favorited, long nowMs) throws SQLException {
    return toggleReaction("p18_build_favorites", role, id, actorId, favorited, nowMs);
  }

  private ReactionSummary toggleReaction(
      String table, String role, String id, long actorId, boolean active, long nowMs)
      throws SQLException {
    requireRole(role);
    require(actorId > 0 && nowMs >= 0, "positive actorId and non-negative timestamp required");
    boolean isLikes = "p18_build_likes".equals(table);
    try (var tx = WriteTxn.withFiveSecondWait(shelf)) {
      stored(role, id);
      if (active) {
        AdminSupport.update(
            shelf,
            "INSERT OR IGNORE INTO " + table + "(role,id,actor_id,created_at_ms) VALUES(?,?,?,?)",
            role, id, actorId, nowMs);
      } else {
        AdminSupport.update(
            shelf, "DELETE FROM " + table + " WHERE role=? AND id=? AND actor_id=?",
            role, id, actorId);
      }
      var summary = readReactionSummary(role, id, actorId);
      if (isLikes) {
        AdminSupport.update(
            shelf, "UPDATE p18_community_builds SET liked=? WHERE role=? AND id=?",
            summary.likeCount(), role, id);
      }
      tx.commit();
      return summary;
    }
  }

  public ReactionSummary reactionSummary(String role, String id, long actorId) throws SQLException {
    requireRole(role);
    require(actorId > 0, "positive actorId required");
    return readSnapshot(
        () -> {
          stored(role, id);
          return readReactionSummary(role, id, actorId);
        });
  }

  private ReactionSummary readReactionSummary(String role, String id, long actorId)
      throws SQLException {
    int likes = countReactions("p18_build_likes", role, id);
    int favs = countReactions("p18_build_favorites", role, id);
    boolean likedByActor = hasReaction("p18_build_likes", role, id, actorId);
    boolean favByActor = hasReaction("p18_build_favorites", role, id, actorId);
    return new ReactionSummary(role, id, likes, favs, likedByActor, favByActor);
  }

  private int countReactions(String table, String role, String id) throws SQLException {
    var rows = AdminSupport.rows(
        shelf, "SELECT COUNT(DISTINCT actor_id) AS cnt FROM " + table + " WHERE role=? AND id=?",
        role, id);
    return rows.isEmpty() ? 0 : ((Number) rows.get(0).get("cnt")).intValue();
  }

  private boolean hasReaction(String table, String role, String id, long actorId)
      throws SQLException {
    var rows =
        AdminSupport.rows(
            shelf,
            "SELECT 1 AS hit FROM " + table + " WHERE role=? AND id=? AND actor_id=?",
            role,
            id,
            actorId);
    return !rows.isEmpty();
  }

  private static final String BUILD_LIST_SELECT =
      "SELECT b.id,b.title,"
          + "COALESCE(lc.cnt,0) AS like_count,"
          + "COALESCE(lc.cnt,0) AS liked,"
          + "b.id=? AS pinned "
          + "FROM p18_community_builds b "
          + "LEFT JOIN (SELECT role,id,COUNT(DISTINCT actor_id) AS cnt FROM p18_build_likes "
          + "WHERE role=? GROUP BY role,id) lc ON lc.role=b.role AND lc.id=b.id "
          + "WHERE b.role=? ORDER BY pinned DESC,like_count DESC,b.title,b.id";

  private static final String FAVORITE_LIST_SELECT =
      "SELECT b.id,b.title,"
          + "COALESCE(lc.cnt,0) AS like_count,"
          + "COALESCE(lc.cnt,0) AS liked,"
          + "b.id=? AS pinned,f.created_at_ms AS favorited_at_ms "
          + "FROM p18_build_favorites f JOIN p18_community_builds b "
          + "ON f.role=b.role AND f.id=b.id "
          + "LEFT JOIN (SELECT role,id,COUNT(DISTINCT actor_id) AS cnt FROM p18_build_likes "
          + "WHERE role=? GROUP BY role,id) lc ON lc.role=b.role AND lc.id=b.id "
          + "WHERE f.role=? AND f.actor_id=? ORDER BY f.created_at_ms DESC,b.id ASC";

  public List<Map<String, Object>> listFavorites(String role, long actorId) throws SQLException {
    requireRole(role);
    require(actorId > 0, "positive actorId required");
    return readSnapshot(
        () ->
            AdminSupport.rows(
                shelf, FAVORITE_LIST_SELECT, currentUnchecked(role), role, role, actorId));
  }

  public BuildPage listFavoritesPage(String role, long actorId, int page, int pageSize)
      throws SQLException {
    requireRole(role);
    require(actorId > 0, "positive actorId required");
    requirePage(page, pageSize);
    return readSnapshot(
        () -> {
          var cntRows =
              AdminSupport.rows(
                  shelf,
                  "SELECT COUNT(*) AS cnt FROM p18_build_favorites f JOIN p18_community_builds b "
                      + "ON f.role=b.role AND f.id=b.id WHERE f.role=? AND f.actor_id=?",
                  role,
                  actorId);
          int totalItems = cntRows.isEmpty() ? 0 : ((Number) cntRows.get(0).get("cnt")).intValue();
          int totalPages = Math.max(1, (totalItems + pageSize - 1) / pageSize);
          if (totalItems == 0 || page > totalPages) {
            return new BuildPage(page, pageSize, totalItems, totalPages, false, false, List.of());
          }
          int offset = (page - 1) * pageSize;
          List<Map<String, Object>> items =
              AdminSupport.rows(
                  shelf,
                  FAVORITE_LIST_SELECT + " LIMIT ? OFFSET ?",
                  currentUnchecked(role),
                  role,
                  role,
                  actorId,
                  pageSize,
                  offset);
          return new BuildPage(
              page, pageSize, totalItems, totalPages, page > 1, page < totalPages, List.copyOf(items));
        });
  }

  public List<Map<String, Object>> list(String role) throws SQLException {
    requireRole(role);
    return readSnapshot(
        () -> AdminSupport.rows(shelf, BUILD_LIST_SELECT, currentUnchecked(role), role, role));
  }

  public BuildPage listPage(String role, int page, int pageSize) throws SQLException {
    requireRole(role);
    requirePage(page, pageSize);
    return readSnapshot(
        () -> {
          var cntRows =
              AdminSupport.rows(
                  shelf, "SELECT COUNT(*) AS cnt FROM p18_community_builds WHERE role=?", role);
          int totalItems = cntRows.isEmpty() ? 0 : ((Number) cntRows.get(0).get("cnt")).intValue();
          int totalPages = Math.max(1, (totalItems + pageSize - 1) / pageSize);
          if (totalItems == 0 || page > totalPages) {
            return new BuildPage(page, pageSize, totalItems, totalPages, false, false, List.of());
          }
          int offset = (page - 1) * pageSize;
          List<Map<String, Object>> items =
              AdminSupport.rows(
                  shelf,
                  BUILD_LIST_SELECT + " LIMIT ? OFFSET ?",
                  currentUnchecked(role),
                  role,
                  role,
                  pageSize,
                  offset);
          return new BuildPage(
              page, pageSize, totalItems, totalPages, page > 1, page < totalPages, List.copyOf(items));
        });
  }

  public String export(String role, String id) throws SQLException, IOException {
    requireRole(role);
    return GuideShareCode.encode(stored(role, id));
  }

  public GuideDocument read(String role, String id) throws SQLException {
    requireRole(role);
    return stock.verify(role, stored(role, id));
  }

  public void close() throws SQLException {
    shelf.close();
  }
}
