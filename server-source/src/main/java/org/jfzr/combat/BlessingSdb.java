// 【模块职责】核对 SDBM 键、技能动作列表、动作授予片段、祝福等级、属性引用和完整数值映射。
// 【上游入口与下游输出】来自服务已筛选的静态规则与 XML，校验指定四张原表；按结构核验完整效果，不授予无关属性。
// 【线程模型与不变量】只读连接、按主键限长读取，不缓存 BLOB；一条引用必须只命中一次。
// 【安全修改指南（供人类与轻量 AI 阅读）】不能把动作中出现过的单个名字当作施法依据；必须校验包含类型的整段。
package org.jfzr.combat;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Arrays;
import java.util.Map;
import org.jfzr.combat.SkillBlessingBook.Row;
import org.jfzr.protocol.ItemHash;

final class BlessingSdb {
  private static final int MAX_BINARY = 65536;

  private BlessingSdb() {}

  static void verify(Path folder, Row row, BlessingXml.Proof proof) throws Exception {
    skill(read(folder, "SkillList", row.skill()), row);
    action(read(folder, "ActionList", row.actorKey() + row.action()), row);
    buff(read(folder, "BuffList", row.buff()), row, proof.visuals());
    numbers(read(folder, "StatusDeltaInfo", row.delta()), row, proof.changes());
  }

  static ByteBuffer read(Path folder, String table, String key) throws Exception {
    return read(folder, table, key, null);
  }

  static ByteBuffer read(Path folder, String table, String key, String owner) throws Exception {
    require(java.util.Set.of("SkillList", "ActionList", "BuffList", "StatusDeltaInfo",
        "ProjectileList", "BuffFloorInfo").contains(table));
    require(owner == null || table.equals("ActionList"));
    Path file = folder.resolve(table + ".db").normalize();
    require(file.startsWith(folder)
        && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
        && file.equals(file.toRealPath()));
    for (String extra : java.util.List.of("-journal", "-wal", "-shm")) {
      require(!Files.exists(Path.of(file + extra), LinkOption.NOFOLLOW_LINKS));
    }
    String filter = owner == null ? "" : " AND ClassId=?";
    String sql = "SELECT SerializedBinary FROM " + table + " WHERE Hash=?"
        + " AND typeof(SerializedBinary)='blob' AND length(SerializedBinary) BETWEEN 1 AND ?"
        + filter + " LIMIT 2";
    String uri = "jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var db = DriverManager.getConnection(uri); var statement = db.createStatement()) {
      statement.execute("PRAGMA query_only=1");
      statement.execute("PRAGMA trusted_schema=OFF");
      try (var query = db.prepareStatement(sql)) {
        query.setInt(1, ItemHash.of(key));
        query.setInt(2, MAX_BINARY);
        if (owner != null) {
          query.setString(3, owner);
        }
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
    require(NativeEffectReader.wide(body).equals(row.skill()));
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
    require(NativeEffectReader.wide(body).equals(row.action()) && NativeEffectReader.wide(body).equals("ALL"));
    require(NativeEffectReader.wide(body).equals("ATTACK_SPEED"));
    ByteBuffer grant = words().putInt(1);
    put(grant, row.buff());
    put(grant, "AddBuffLevel_1");
    grant.putFloat((float) row.delay()).putFloat((float) row.seconds());
    unique(body, grant);
  }

  static void buff(ByteBuffer body, Row row, java.util.List<NativeBuff.Visual> visuals) {
    var value = NativeBuff.decode(body, ItemHash.of(row.buff()));
    require(value.id().equals(row.buff()));
    var expected = new NativeBuff.Labels(row.locale(), row.buff(), "BLESS", "NONE", "DEFAULT", -1);
    require(expected.equals(value.labels()));
    require(value.display().equals(new NativeBuff.Display(true, true, "Dummy", row.icon())));
    require(value.lifecycle().equals(new NativeBuff.Lifecycle(1, false, true, true, true, false)));
    var level = new NativeBuff.Level(1, 1, (float) row.seconds(), Map.of(), row.action());
    require(value.levels().size() == 1 && value.levels().getFirst().equals(level));
    require(value.visuals().equals(visuals));
    require(value.timer().equals("ICON_AND_TIMER") && value.overrides().isEmpty());
    var limits = new NativeBuff.Limits(false, "UNKNOWN", 1, 666, "", "", "UNDEFINED", 0);
    require(limits.equals(value.limits()));
    // OverrideActionId and StatusDeltaInfoId may coincide; each has an independent position and contract.
    var rules = new NativeBuff.Rules(false, false, "ALL_OBJECT_TYPE", false, "", 0, false, row.delta());
    require(rules.equals(value.rules()));
  }

  static void numbers(ByteBuffer body, Row row, Map<String, Double> expected) {
    var delta = NativeDelta.decode(body, ItemHash.of(row.delta()));
    require(delta.id().equals(row.delta()) && delta.type().equals("ADD") && delta.scope().equals("UNKNOWN"));
    require(delta.tags().isEmpty() && expected.equals(delta.values()));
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


  private static void require(boolean ok) {
    if (!ok) {
      throw new IllegalArgumentException("Blessing SDB mismatch");
    }
  }
}
