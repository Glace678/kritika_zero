// 【模块职责】从经过摘要对照的私有原版索引取得单一 NPC 的可观察形体与决策记录。
// 【上下游】道场提供只读 SQLite，返回原版字符串与顺序；行动文件名候选不是原版命中帧。
// 【线程模型与不变量】构建时单连接读取；返回不可变值；不触碰玩家状态、游戏数据库、协议。
// 【修改指南】遇到同名原版记录必须指定来源；不可默取最后一行或从概率捏造命中窗口。
package org.jfzr.feature.dojo;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.jfzr.admin.AdminSupport;

public final class StockNpcDecisionBook implements AutoCloseable {
  public record Condition(
      int band, String distance, int order, String action, String probability) {}

  public record ActionFile(String path, String explicitTag, boolean looseExact, String linkKind) {}

  public record Actor(
      String source,
      int order,
      String id,
      String rank,
      String actionList,
      String defaultAction,
      String sight,
      String radius,
      String height,
      List<Condition> options,
      List<ActionFile> references) {
    public Actor {
      options = List.copyOf(options);
      references = List.copyOf(references);
    }
  }

  private record NativeRow(
      String source,
      int ord,
      String id,
      String rank,
      String actions,
      String start,
      String sight,
      String radius,
      String height) {}

  private final Connection db;

  public StockNpcDecisionBook(Path file, String expected) throws IOException, SQLException {
    if (Files.isSymbolicLink(file) || !Files.isRegularFile(file) || !hash(file).equals(expected)) {
      throw new IOException("NPC index differs from the separate SHA-256");
    }
    String uri = file.toAbsolutePath().toUri().toASCIIString() + "?mode=ro&immutable=1";
    Connection opened = DriverManager.getConnection("jdbc:sqlite:" + uri);
    try {
      try (var init = opened.createStatement()) {
        init.execute("PRAGMA query_only=ON");
        init.execute("PRAGMA trusted_schema=OFF");
      }
      if (AdminSupport.scalar(opened, "PRAGMA application_id") != 0x5031384eL
          || AdminSupport.scalar(opened, "PRAGMA user_version") != 1) {
        throw new SQLException("not a Phase 18 NPC decision index");
      }
      db = opened;
    } catch (SQLException | RuntimeException error) {
      opened.close();
      throw error;
    }
  }

  private static String hash(Path file) throws IOException {
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      try (var stream = new DigestInputStream(Files.newInputStream(file), digest)) {
        stream.transferTo(OutputStream.nullOutputStream());
      }
      return HexFormat.of().formatHex(digest.digest());
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 is required by this JDK", error);
    }
  }

  /** Null source means the native ID must have one and only one exact registered row. */
  public Actor find(String id, String source) throws SQLException {
    String sql =
        "SELECT n.source,n.ord,n.id,n.rank,n.action_list,n.default_action,n.sight,n.radius,n.height"
            + " FROM npc n JOIN source s ON s.path=n.source WHERE n.kind='Apple::Sdb::Npc' AND"
            + " n.id=? AND s.match='exact' AND s.parse='parsed' AND (? IS NULL OR n.source=?) ORDER"
            + " BY n.source,n.ord";
    NativeRow row;
    try (var stmt = db.prepareStatement(sql)) {
      stmt.setString(1, id);
      stmt.setString(2, source);
      stmt.setString(3, source);
      try (var result = stmt.executeQuery()) {
        if (!result.next()) {
          throw new SQLException("no exact native NPC: " + id);
        }
        row =
            new NativeRow(
                result.getString(1),
                result.getInt(2),
                result.getString(3),
                result.getString(4),
                result.getString(5),
                result.getString(6),
                result.getString(7),
                result.getString(8),
                result.getString(9));
        if (result.next()) {
          throw new SQLException("ambiguous native NPC; supply an unambiguous source: " + id);
        }
      }
    }
    return new Actor(
        row.source(),
        row.ord(),
        row.id(),
        row.rank(),
        row.actions(),
        row.start(),
        row.sight(),
        row.radius(),
        row.height(),
        options(row),
        references(row));
  }

  private List<Condition> options(NativeRow raw) throws SQLException {
    String sql =
        "SELECT b.ord,b.distance,c.ord,c.action_id,c.probability FROM band b JOIN choice c "
            + "ON c.source=b.source AND c.npc_ord=b.npc_ord AND c.band_ord=b.ord "
            + "WHERE b.source=? AND b.npc_ord=? ORDER BY b.ord,c.ord";
    var rows = new ArrayList<Condition>();
    try (var stmt = db.prepareStatement(sql)) {
      stmt.setString(1, raw.source());
      stmt.setInt(2, raw.ord());
      try (var result = stmt.executeQuery()) {
        while (result.next()) {
          rows.add(
              new Condition(
                  result.getInt(1),
                  result.getString(2),
                  result.getInt(3),
                  result.getString(4),
                  result.getString(5)));
        }
      }
    }
    return rows;
  }

  private List<ActionFile> references(NativeRow raw) throws SQLException {
    String sql =
        "SELECT path,alias,loose_exact FROM registry WHERE family='ActionListFilePath' "
            + "AND (alias=? OR (alias='' AND stem=?)) ORDER BY ord";
    var rows = new ArrayList<ActionFile>();
    try (var stmt = db.prepareStatement(sql)) {
      stmt.setString(1, raw.actions());
      stmt.setString(2, raw.actions());
      try (var result = stmt.executeQuery()) {
        while (result.next()) {
          String alias = result.getString(2);
          String link = alias.isEmpty() ? "filename_stem_candidate" : "explicit_tag";
          rows.add(new ActionFile(result.getString(1), alias, result.getInt(3) == 1, link));
        }
      }
    }
    return rows;
  }

  @Override
  public void close() throws SQLException {
    db.close();
  }
}
