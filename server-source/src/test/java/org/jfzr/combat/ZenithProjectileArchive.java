// 【模块职责】用实际生产解析器流式遍历整张静态弹体表，产生可跨语言逐字段重算的摘要。
// 【上游入口与下游输出】zenith_projectile_observations 调用，仅输出记录数、前缀消耗、总字节和类型化指纹。
// 【线程模型与不变量】单线程、只读封存表，不接触玩家库。不保存商业资源、素材路径或行内容。
// 【安全修改指南（供人类与轻量 AI 阅读）】两端摘要均须覆盖每一行；零尺寸、异常间隔与不同版本不算已接入战斗。
package org.jfzr.combat;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.util.HexFormat;

public final class ZenithProjectileArchive {
  private ZenithProjectileArchive() {}

  public static void main(String[] args) throws Exception {
    require(args.length == 1);
    Path file = Path.of(args[0]).toAbsolutePath().normalize();
    require(file.getFileName().toString().equals("ProjectileList.db") && file.equals(file.toRealPath()));
    for (String suffix : new String[] {"-wal", "-shm", "-journal"}) {
      require(!Files.exists(Path.of(file.toString() + suffix)));
    }
    MessageDigest hash = MessageDigest.getInstance("SHA-256");
    String uri = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var sink = new DigestOutputStream(OutputStream.nullOutputStream(), hash);
        var output = new DataOutputStream(sink);
        var db = DriverManager.getConnection(uri);
        var statement = db.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
      statement.execute("PRAGMA trusted_schema=OFF");
      String query = "SELECT Hash, length(SerializedBinary), substr(SerializedBinary,1,65537) "
          + "FROM ProjectileList ORDER BY Hash";
      try (var rows = statement.executeQuery(query)) {
        collect(rows, output);
      }
    }
    System.out.println("sha256=" + HexFormat.of().formatHex(hash.digest()));
    System.out.println("pid=" + ProcessHandle.current().pid());
  }

  private static void collect(java.sql.ResultSet rows, DataOutputStream output) throws Exception {
    long last = Long.MIN_VALUE;
    int count = 0;
    int stationary = 0;
    long total = 0;
    long used = 0;
    while (rows.next()) {
      long key = rows.getLong(1);
      require(!rows.wasNull() && key > last && key == (int) key);
      last = key;
      byte[] bytes = rows.getBytes(3);
      require(bytes != null && bytes.length == rows.getInt(2));
      var row = NativeShotProfile.decode(ByteBuffer.wrap(bytes), (int) key);
      write(output, row, (int) key, bytes.length);
      count++;
      total += bytes.length;
      used += row.prefixEnd();
      if (row.simpleStationary()) {
        stationary++;
      }
    }
    require(count > 0 && used < total);
    System.out.println("rows=" + count);
    System.out.println("stationary=" + stationary);
    System.out.println("total=" + total);
    System.out.println("prefix=" + used);
  }

  private static void write(DataOutputStream out, NativeShotProfile row, int key, int length) throws Exception {
    out.writeInt(key);
    out.writeInt(length);
    out.writeInt(row.prefixEnd());
    text(out, row.id());
    text(out, row.type());
    out.writeFloat(row.sx());
    out.writeFloat(row.sy());
    out.writeFloat(row.sz());
    text(out, row.shape());
    out.writeInt(row.size().size());
    for (double value : row.size()) {
      out.writeDouble(value);
    }
    text(out, row.freeze());
    out.writeFloat(row.freezeTime());
    out.writeFloat(row.animation());
    out.writeFloat(row.speed());
    out.writeFloat(row.duration());
    out.writeFloat(row.interval());
    out.writeInt(row.contacts());
    out.writeInt(row.ttl());
    text(out, row.actionGroup());
    text(out, row.action());
    out.writeBoolean(row.simpleStationary());
  }

  private static void text(DataOutputStream out, String value) throws Exception {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static void require(boolean value) {
    if (!value) {
      throw new IllegalArgumentException("Unexpected archive shape");
    }
  }
}
