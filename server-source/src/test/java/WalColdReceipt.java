// 【模块职责】测量冻结服务端异步写入确认与显式 SQLite WAL 检查点，核实数据对单独读连接可见。
// 【上游入口与下游输出】指定一个空白隔离目录；以 CSV 按轮输出两个原始 ns 和已提交行数。
// 【线程模型与不变量】真实写器提交后才交回结果，单读连接不持有跨轮快照，临时数据库不得已存在。
// 【安全修改指南（供人类与轻量 AI 阅读）】不接触真实存档；普通提交确认与检查点不等价于物理断电实验。
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Locale;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;

public final class WalColdReceipt {
  private static final int ROUNDS = 128;
  private static final int ROWS = 8;

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }

  private static void insert(Connection connection, int first) throws Exception {
    try (var statement = connection.prepareStatement(
        "INSERT INTO synthetic_wal(id, payload) VALUES(?, zeroblob(3072))")) {
      for (int index = 0; index < ROWS; index++) {
        statement.setInt(1, first + index);
        require(statement.executeUpdate() == 1, "expected one inserted row");
      }
    }
  }

  private static long count(Statement statement) throws Exception {
    try (var rows = statement.executeQuery("SELECT COUNT(*) FROM synthetic_wal")) {
      require(rows.next(), "missing readback");
      return rows.getLong(1);
    }
  }

  private static void checkpoint(Statement statement) throws Exception {
    try (var rows = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")) {
      require(rows.next() && rows.getInt(1) == 0 && rows.getInt(2) == 0 && rows.getInt(3) == 0,
          "WAL checkpoint could not fully complete");
    }
  }

  private static int syncMode(Connection connection) throws Exception {
    try (var statement = connection.createStatement();
         var rows = statement.executeQuery("PRAGMA synchronous")) {
      require(rows.next(), "missing synchronization mode");
      return rows.getInt(1);
    }
  }

  private static void sample(SqliteWriteBatchEngine engine, Path wal, Statement read) throws Exception {
    for (int index = 0; index < ROUNDS; index++) {
      int first = ROWS * index;
      long before = System.nanoTime();
      engine.write(true, connection -> {
        insert(connection, first);
        return null;
      });
      long acknowledged = System.nanoTime() - before;
      long pendingBytes = Files.size(wal);
      require(pendingBytes > 32 && count(read) == first + ROWS, "missing committed WAL or readback");
      before = System.nanoTime();
      checkpoint(read);
      long flushed = System.nanoTime() - before;
      require(Files.size(wal) == 0, "WAL was not truncated");
      System.out.printf(Locale.ROOT, "sample,%d,%d,%d,%d,%d%n",
          index, acknowledged, flushed, pendingBytes, first + ROWS);
    }
  }

  public static void main(String[] args) throws Exception {
    require(args.length == 1, "provide one empty private directory");
    Path directory = Path.of(args[0]).toRealPath();
    try (var files = Files.list(directory)) {
      require(files.findAny().isEmpty(), "database directory must be empty");
    }
    Path target = directory.resolve("synthetic.sqlite");
    Database database = new Database(target.toString());
    try (var connection = database.open(); var read = connection.createStatement()) {
      read.execute("CREATE TABLE synthetic_wal(id INTEGER PRIMARY KEY, payload BLOB NOT NULL)");
      require(syncMode(connection) == 1, "expected connection synchronous=NORMAL");
      try (var rows = read.executeQuery("PRAGMA journal_mode")) {
        require(rows.next() && rows.getString(1).equals("wal"), "must use WAL mode");
      }
      checkpoint(read);
      try (var engine = new SqliteWriteBatchEngine(database, 5, 1)) {
        require(engine.write(true, WalColdReceipt::syncMode) == 1, "production writer mode changed");
        System.out.printf(Locale.ROOT, "meta,%d,%d,%d%n", ProcessHandle.current().pid(), ROUNDS, ROWS);
        sample(engine, target.resolveSibling("synthetic.sqlite-wal"), read);
        require(engine.errors() == 0 && engine.commits() == ROUNDS + 1, "write accounting mismatch");
      }
    } finally {
      database.close();
    }
  }
}
