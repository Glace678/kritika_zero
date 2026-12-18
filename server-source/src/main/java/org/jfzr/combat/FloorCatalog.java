// 【模块职责】给服主一个只读领域表预检命令，启动前发现版本漂移；不会连接玩家库或监听端口。
// 【上游入口与下游输出】ServerEntry --inspect-floors 接收静态 SDB 目录，输出类型化摘要和覆盖计数。
// 【线程模型与不变量】逐行核实主键、布局与长度。只接受已关闭的普通文件，拒绝旁挂日志与间接路径。
// 【安全修改指南（供人类与轻量 AI 阅读）】这是资产核验而非实服凭证；不能将筛选数量当作房间中实际发生的效果。
package org.jfzr.combat;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;
import java.util.List;

public final class FloorCatalog {
  private static final int MAX_ROW = 65536;
  private static final String QUERY = "SELECT Hash,typeof(SerializedBinary),length(SerializedBinary),"
      + "substr(SerializedBinary,1,65537) FROM BuffFloorInfo ORDER BY Hash";

  private FloorCatalog() {}

  public static void inspect(Path folder, PrintStream output) throws Exception {
    Path file = folder.toAbsolutePath().normalize().resolve("BuffFloorInfo.db");
    require(file.equals(file.toRealPath()) && Files.isRegularFile(file));
    require(Files.size(file) <= 32L * 1024 * 1024);
    for (String extra : List.of("-journal", "-wal", "-shm")) {
      require(!Files.exists(Path.of(file + extra), LinkOption.NOFOLLOW_LINKS));
    }
    var digest = MessageDigest.getInstance("SHA-256");
    var counter = new Counts();
    String uri = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(uri);
        var sql = db.createStatement();
        var sink = new DigestOutputStream(OutputStream.nullOutputStream(), digest);
        var data = new DataOutputStream(sink)) {
      sql.execute("PRAGMA query_only=ON");
      sql.execute("PRAGMA trusted_schema=OFF");
      sql.execute("PRAGMA temp_store=MEMORY");
      try (var rows = sql.executeQuery(QUERY)) {
        while (rows.next()) {
          counter.accept(rows, data);
        }
      }
    }
    require(counter.floors > 0);
    output.println("floors=" + counter.floors);
    output.println("targets=" + counter.targets);
    output.println("bytes=" + counter.bytes);
    output.println("used=" + counter.used);
    output.println("sha256=" + HexFormat.of().formatHex(digest.digest()));
  }

  private static final class Counts {
    private long previous = Long.MIN_VALUE;
    private int floors;
    private long bytes;
    private long targets;
    private long used;

    private void accept(java.sql.ResultSet row, DataOutputStream sink) throws Exception {
      long key = row.getLong(1);
      require(!row.wasNull() && key == (int) key && key > previous);
      previous = key;
      require("blob".equals(row.getString(2)));
      long size = row.getLong(3);
      require(size > 0 && size <= MAX_ROW && floors < 65536);
      byte[] payload = row.getBytes(4);
      require(payload != null && payload.length == size);
      var floor = NativeFloor.decode(ByteBuffer.wrap(payload), (int) key);
      sink.writeInt((int) key);
      sink.writeInt(payload.length);
      floor.write(sink);
      floors++;
      bytes += size;
      used += floor.used();
      targets += floor.targets().size();
    }
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Invalid static BuffFloorInfo archive");
    }
  }
}
