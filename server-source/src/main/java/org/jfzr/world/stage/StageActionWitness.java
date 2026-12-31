/* 【模块职责】对非战斗脚本限定的无动画动作头做第二来源校验，仅核至 PlayTime 和 NextActionId。
 * 【上游入口与下游输出】以 ActionInfo 原表行及 ActionList.xml 的动作簇查询原生 ActionList.db 的已登记键。
 * 【线程模型与不变量】启动后按目录首次绑定时只读静态原件；同名不同动作簇不能互换，缺失不推算。
 * 【安全修改指南（供人类与轻量 AI 阅读）】此处不解析战斗盒、事件尾或速度曲线，扩展前先补逐字段反例。
 */

package org.jfzr.world.stage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import org.jfzr.protocol.ItemHash;

final class StageActionWitness {
  record Signature(String owner, String action, String type, String speed, float seconds, String next) {
    int key() {
      return ItemHash.of(owner + action);
    }
  }

  record Results(int verified, int rows, int rejected) {}

  private StageActionWitness() {}

  static Results check(Connection registry, Path source, Map<?, StageActionCatalog.Program> programs)
      throws SQLException {
    if (programs.isEmpty()) {
      return new Results(0, 0, 0);
    }
    if (source == null || !Files.isRegularFile(source)) {
      int rejected = programs.size();
      programs.clear();
      return new Results(0, 0, rejected);
    }
    int rejected = 0;
    var seen = new HashSet<Long>();
    String uri = source.toAbsolutePath().normalize().toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + uri)) {
      var entries = programs.values().iterator();
      while (entries.hasNext()) {
        var program = entries.next();
        if (matches(db, registry, program)) {
          seen.addAll(program.rows());
        } else {
          entries.remove();
          rejected++;
        }
      }
    }
    return new Results(programs.size(), seen.size(), rejected);
  }

  private static boolean matches(Connection db, Connection registry, StageActionCatalog.Program program)
      throws SQLException {
    var path = program.source();
    String owner = path.substring(path.lastIndexOf('/') + 1, path.length() - 4);
    String action = program.action();
    for (long id : program.rows()) {
      var expected = lookup(registry, id, path, owner);
      if (expected == null || !expected.action().equals(action) || !matches(db, expected)) {
        return false;
      }
      action = expected.next();
    }
    return action.isEmpty();
  }

  private static Signature lookup(Connection db, long id, String path, String owner) throws SQLException {
    String sql = "SELECT Id,ActionType,SpeedDependency,PlayTime,NextActionId "
        + "FROM ActionInfo WHERE row_id=? AND src_file=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, id);
      query.setString(2, path);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var record = new Signature(owner, rows.getString(1), rows.getString(2), rows.getString(3),
            Float.parseFloat(rows.getString(4)), rows.getString(5));
        return rows.next() ? null : record;
      }
    }
  }

  private static boolean matches(Connection db, Signature expected) throws SQLException {
    String sql = "SELECT ClassId,SerializedBinary FROM ActionList WHERE Hash=?";
    try (var query = db.prepareStatement(sql)) {
      query.setInt(1, expected.key());
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !expected.owner().equals(rows.getString(1))) {
          return false;
        }
        return matches(rows.getBytes(2), expected) && !rows.next();
      }
    }
  }

  static boolean matches(byte[] blob, Signature expected) {
    try {
      var input = new StageListInput(blob);
      if (!expected.action().equals(input.key()) || !expected.type().equals(input.key())
          || !expected.speed().equals(input.key()) || !input.string().isEmpty()) {
        return false;
      }
      input.zero(20);
      input.require("NONE".equals(input.key()), "Unsupported object timing branch");
      input.fixed(26);
      input.require("OLD".equals(input.key()), "Unsupported object animation branch");
      input.fixed(96);
      for (int i = 0; i < 6; i++) {
        input.bool();
      }
      float seconds = input.number();
      input.zero(4);
      return seconds > 0 && seconds == expected.seconds() && expected.next().equals(input.string());
    } catch (IllegalArgumentException malformed) {
      return false;
    }
  }
}
