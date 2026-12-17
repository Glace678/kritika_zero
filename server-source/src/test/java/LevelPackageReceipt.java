// 【模块职责】用独立生成的临时库存逐级验证开包、拒绝、账目、触发器回滚及满包保护。
// 【上游入口与下游输出】从脚本生成的有限静态子集创建私有副本，驱动生产 DAO，并核对真实写后状态。
// 【线程模型与不变量】每个场景独立角色；不连接生产服务，原始目录只读，临时副本不得复用。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留旧版失败对照及逐项数量断言，不能把这里当作真实客户端。
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ConsumableUseDao;

public final class LevelPackageReceipt {
  record Row(int owner, String source, int level, String reward, int units, String mode) {}

  private static void require(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
  }

  public static void main(String[] args) throws Exception {
    require(args.length == 3 && args[0].matches("test-[123]\\.sqlite"), "expected isolated test destination");
    Path seed = Path.of("test-input.sqlite");
    require(Files.isRegularFile(seed) && !Files.isSymbolicLink(seed), "fixture");
    require(Files.size(seed) < 16 * 1024 * 1024, "excessive input");
    byte[] bytes = Files.readAllBytes(seed);
    byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
    require(HexFormat.of().formatHex(digest).equals(args[1]), "unexpected fixture hash");
    require(args[2].equals("current") || args[2].equals("legacy"), "unknown build flag");
    Path dbPath = Path.of(args[0]).toAbsolutePath();
    Files.write(dbPath, bytes, java.nio.file.StandardOpenOption.CREATE_NEW);
    Database database = new Database(dbPath.toString());
    try (Connection inspect = database.open()) {
      examine(inspect, new ConsumableUseDao(database), args[2].equals("legacy"));
    } finally {
      database.close();
    }
  }

  private static List<Row> readCases(Connection conn) throws Exception {
    var result = new ArrayList<Row>();
    try (var statement = conn.createStatement();
        var rows = statement.executeQuery("SELECT * FROM zenith_level_case ORDER BY owner")) {
      while (rows.next()) {
        result.add(new Row(rows.getInt(1), rows.getString(2), rows.getInt(3),
            rows.getString(4), rows.getInt(5), rows.getString(6)));
      }
    }
    return result;
  }

  private static void examine(Connection conn, ConsumableUseDao dao, boolean legacy) throws Exception {
    List<Row> cases = readCases(conn);
    require(cases.size() == 403, "case count");
    int granted = 0;
    int late = 0;
    int full = 0;
    try (var statement = conn.createStatement()) {
      statement.execute("""
          CREATE TRIGGER reject_grant BEFORE INSERT ON character_item_use_event
          WHEN (SELECT mode FROM zenith_level_case WHERE owner=NEW.character_id)='audit'
          BEGIN SELECT RAISE(ABORT,'late level box fault'); END
          """);
    }
    for (var row : cases) {
      int changed = apply(conn, dao, row, legacy);
      granted += changed;
      if (!legacy && row.mode().equals("audit")) {
        late++;
      }
      if (!legacy && row.mode().equals("full")) {
        full++;
      }
    }
    int expected = legacy ? 0 : 325;
    int faults = legacy ? 0 : 4;
    require(granted == expected && late == faults && full == faults, "coverage mismatch");
    require(scalar(conn, "SELECT count(*) FROM character_item_use_event") == granted, "wrong total");
    require(scalar(conn, "SELECT count(*) FROM character_item_cooldown") == 0, "spurious cooldown");
    require(scalar(conn, "SELECT count(*) FROM character_inventory") == 403 + 4 * 31 + granted, "foreign grant");
    String label = legacy ? "legacy" : "current";
    System.out.printf("PASS %s %d grants=%d rollback=%d full=%d%n", label, cases.size(), granted, late, full);
  }

  private static int apply(Connection conn, ConsumableUseDao dao, Row row, boolean legacy) throws Exception {
    var before = snapshot(conn, row.owner());
    ConsumableUseDao.Outcome decision;
    try {
      decision = open(dao, row);
    } catch (IllegalStateException failure) {
      if (legacy || !row.mode().equals("audit") || !isInjection(failure)) {
        throw failure;
      }
      require(snapshot(conn, row.owner()).equals(before), "late failure committed rows");
      return 0;
    }
    String witness = row.owner() + "/" + row.level() + "/" + row.mode() + "/" + decision.code();
    if (legacy || row.reward().isEmpty()) {
      require(!decision.ok() && decision.rewards().isEmpty() && decision.before() == null, witness);
      require(snapshot(conn, row.owner()).equals(before), "rejection changed " + witness);
      if (!legacy) {
        checkReason(row, decision.code(), witness);
      }
      return 0;
    }
    require(decision.ok() && decision.before().itemId().equals(row.source()), witness);
    require(decision.remaining() == 3 - row.units() && decision.rewards().size() == 1, witness);
    checkGrant(conn, row);
    return 1;
  }

  private static boolean isInjection(Throwable cause) {
    while (cause != null) {
      if (String.valueOf(cause.getMessage()).contains("late level box fault")) {
        return true;
      }
      cause = cause.getCause();
    }
    return false;
  }

  private static void checkReason(Row row, String code, String witness) {
    String reason = switch (row.mode()) {
      case "full" -> "INVENTORY_FULL";
      case "duration" -> "UNSUPPORTED_PACKAGE";
      case "invalid-count" -> "INVALID_OPEN_COUNT";
      case "wrong-key" -> "ITEM_MISMATCH";
      case "selected" -> "INVALID_PACKAGE_SELECTION";
      case "use" -> "LEVEL_LIMIT";
      default -> throw new AssertionError("unexpected refusal " + witness);
    };
    require(reason.equals(code), witness);
  }

  private static ConsumableUseDao.Outcome open(ConsumableUseDao dao, Row row) {
    int owner = row.owner();
    return switch (row.mode()) {
      case "batch" -> dao.open(owner, 1, 0, false, false, row.source(), row.units(), Map.of());
      case "selected" -> dao.open(owner, 1, 0, false, false, row.source(), 1, Map.of(row.source(), 1));
      case "wrong-key" -> dao.open(owner, 1, 0, false, false, "different", 1, Map.of());
      case "invalid-count" -> dao.open(owner, 1, 0, false, false, row.source(), 4, Map.of());
      default -> dao.use(owner, 1, 0, false, false);
    };
  }

  private static int scalar(Connection conn, String sql) throws Exception {
    try (var statement = conn.createStatement(); var result = statement.executeQuery(sql)) {
      require(result.next(), "missing count");
      return result.getInt(1);
    }
  }

  private static void checkGrant(Connection conn, Row row) throws Exception {
    String sql = """
        SELECT v.item_id,v.stack_count,v.tab,v.slot_index FROM character_inventory v
        JOIN ItemInfo i ON i.row_id = v.item_row_id AND i.Id = v.item_id
        WHERE v.character_id=? ORDER BY v.slot_index
        """;
    try (var query = conn.prepareStatement(sql)) {
      query.setInt(1, row.owner());
      try (var result = query.executeQuery()) {
        require(result.next() && result.getString(1).equals(row.source()), "source");
        require(result.getInt(2) == 3 - row.units() && result.getInt(3) == 1 && result.getInt(4) == 0, "debit");
        require(result.next() && result.getString(1).equals(row.reward()), "wrong reward");
        require(result.getInt(2) == row.units() && result.getInt(3) == 1 && result.getInt(4) == 1, "credit");
        require(!result.next(), "unexpected reward");
      }
    }
    require(snapshot(conn, row.owner()).size() == 3, "source, reward and exactly one event required");
  }

  private static List<List<String>> snapshot(Connection conn, int actor) throws Exception {
    var result = new ArrayList<List<String>>();
    for (String table : List.of("character_inventory", "character_item_use_event", "character_item_cooldown")) {
      try (var query = conn.prepareStatement("SELECT * FROM " + table + " WHERE character_id=? ORDER BY rowid")) {
        query.setInt(1, actor);
        try (var rows = query.executeQuery()) {
          collect(rows, result);
        }
      }
    }
    return result;
  }

  private static void collect(java.sql.ResultSet rows, List<List<String>> output) throws Exception {
    while (rows.next()) {
      var record = new ArrayList<String>();
      for (int field = 1; field <= rows.getMetaData().getColumnCount(); ++field) {
        record.add(rows.getString(field));
      }
      output.add(record);
    }
  }
}
