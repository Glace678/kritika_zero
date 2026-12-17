// 【模块职责】核对 SDBM 键、技能动作列表、动作授予片段、祝福等级、属性引用和完整数值映射。
// 【上游入口与下游输出】来自服务已筛选的静态规则与 XML，校验指定四张原表；不解析或授予无关字段。
// 【线程模型与不变量】只读连接、按主键限长读取，不缓存 BLOB；一条引用必须只命中一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】不能把动作中出现过的单个名字当作施法依据；必须校验包含类型的整段。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.combat.SkillBlessingBook.Row;
import org.jfzr.protocol.ItemHash;

final class BlessingSdb {
  private static final int MAX_BINARY = 65536;

  private BlessingSdb() {}

  static void verify(Path folder, Row row, Map<String, Double> delta) throws Exception {
    skill(read(folder, "SkillList", row.skill()), row);
    action(read(folder, "ActionList", row.actorKey() + row.action()), row);
    buff(read(folder, "BuffList", row.buff()), row);
    numbers(read(folder, "StatusDeltaInfo", row.delta()), row, delta);
  }

  static ByteBuffer read(Path folder, String table, String key) throws Exception {
    require(java.util.Set.of(
        "SkillList", "ActionList", "BuffList", "StatusDeltaInfo", "ProjectileList").contains(table));
    Path file = folder.resolve(table + ".db");
    require(Files.isRegularFile(file) && file.equals(file.toRealPath()));
    String sql = "SELECT SerializedBinary FROM " + table + " WHERE Hash=?"
        + " AND typeof(SerializedBinary)='blob' AND length(SerializedBinary) BETWEEN 1 AND ? LIMIT 2";
    String uri = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(uri); var statement = db.createStatement()) {
      statement.execute("PRAGMA query_only=1");
      statement.execute("PRAGMA trusted_schema=OFF");
      try (var query = db.prepareStatement(sql)) {
        query.setInt(1, ItemHash.of(key));
        query.setInt(2, MAX_BINARY);
        return uniqueRow(query);
      }
    }
  }

  private static ByteBuffer uniqueRow(java.sql.PreparedStatement query) throws Exception {
    try (var result = query.executeQuery()) {
      require(result.next());
      byte[] bytes = result.getBytes(1);
      require(!result.next() && bytes.length % 1024 == 0);
      return ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
    }
  }

  static void skill(ByteBuffer body, Row row) {
    require(wide(body).equals(row.skill()));
    String[] ids = row.actions().split("[|]", -1);
    ByteBuffer actions = words(row.action()).putInt(ids.length);
    for (String id : ids) {
      put(actions, id);
    }
    unique(body, actions);
    ByteBuffer owner = words("CLASS", row.ownerType()).putInt(1);
    put(owner, row.ownerType());
    unique(body, owner);
  }

  static void action(ByteBuffer body, Row row) {
    require(wide(body).equals(row.action()) && wide(body).equals("ALL"));
    require(wide(body).equals("ATTACK_SPEED"));
    ByteBuffer grant = words().putInt(1);
    put(grant, row.buff());
    put(grant, "AddBuffLevel_1");
    grant.putFloat((float) row.delay()).putFloat((float) row.seconds());
    unique(body, grant);
  }

  static void buff(ByteBuffer body, Row row) {
    require(wide(body).equals(row.buff()) && wide(body).equals(row.locale()));
    require(wide(body).equals(row.buff()) && wide(body).equals("BLESS"));
    require(wide(body).equals("NONE") && wide(body).equals("DEFAULT"));
    require(body.getFloat() == -1 && body.get() == 1 && body.get() == 1);
    require(body.getInt() == 6);
    byte[] state = new byte[6];
    body.get(state);
    require(Arrays.equals(state, "Dummy\0".getBytes(StandardCharsets.US_ASCII)));
    require(wide(body).equals(row.icon()) && body.getInt() == 1);
    for (byte marker : new byte[] {0, 1, 1, 1, 0}) {
      require(body.get() == marker);
    }
    require(body.getInt() == 1 && body.getInt() == 1);
    require(body.getFloat() == 1 && body.getFloat() == (float) row.seconds());
    require(body.getInt() == 0 && wide(body).equals(row.action()));
    // OverrideActionId above is not StatusDeltaInfoId, even when their text is identical.
    ByteBuffer reference = words("ALL_OBJECT_TYPE").putShort((short) 256).put(new byte[10]);
    put(reference, row.delta());
    body.position(unique(body, reference));
    padding(body);
  }

  static void numbers(ByteBuffer body, Row row, Map<String, Double> expected) {
    require(wide(body).equals(row.delta()) && wide(body).equals("ADD"));
    require(wide(body).equals("UNKNOWN") && body.getInt() == 0);
    int count = body.getInt();
    require(count == expected.size());
    var actual = new HashMap<String, Double>();
    for (int i = 0; i < count; i++) {
      String name = wide(body);
      double value = body.getDouble();
      require(Double.isFinite(value) && actual.putIfAbsent(name, value) == null);
    }
    require(expected.equals(actual));
    padding(body);
  }

  static String wide(ByteBuffer body) {
    int units = body.getInt();
    require(units >= 1 && units <= 1024);
    var result = new StringBuilder(units - 1);
    for (int i = 1; i < units; i++) {
      char c = body.getChar();
      require(c != 0 && !Character.isSurrogate(c));
      result.append(c);
    }
    require(body.getChar() == 0);
    return result.toString();
  }

  static ByteBuffer words(String... values) {
    ByteBuffer result = ByteBuffer.allocate(8192).order(ByteOrder.LITTLE_ENDIAN);
    for (String value : values) {
      put(result, value);
    }
    return result;
  }

  private static void put(ByteBuffer target, String value) {
    require(!value.isBlank() && value.indexOf(0) < 0);
    target.putInt(value.length() + 1).put(value.getBytes(StandardCharsets.UTF_16LE)).putChar((char) 0);
  }

  static int unique(ByteBuffer data, ByteBuffer pattern) {
    int length = pattern.position();
    int end = -1;
    for (int start = data.position(); start + length <= data.limit(); start++) {
      if (Arrays.equals(data.array(), start, start + length, pattern.array(), 0, length)) {
        require(end < 0);
        end = start + length;
      }
    }
    require(end >= 0);
    return end;
  }

  private static void padding(ByteBuffer body) {
    while (body.hasRemaining()) {
      require(body.get() == 0);
    }
  }

  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Blessing SDB mismatch");
    }
  }
}
