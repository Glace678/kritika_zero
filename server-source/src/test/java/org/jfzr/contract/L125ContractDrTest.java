/* 【模块职责】通过现网只读快照与核心 DAO 契约校验灾备恢复库并输出 RTO/RPO 演练报告。
 * 【上游入口与下游输出】接收 l125_snapshot_dr_drill_pr1509.py 传入的快照、基线与报告路径，输出合并后的 dr_drill_report.json。
 * 【线程模型与不变量】单线程只读执行；严格验证 readOnlySnapshot 不可变模式与写拒绝，绝不修改被测快照文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅在 /tmp 模拟恢复库上运行 main 入口，禁止修改 src/main 下任意数据层契约。
 */

package org.jfzr.contract;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.AccountDao;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.InventoryDao;

public final class L125ContractDrTest {
  private static final long DEFAULT_MAX_RTO_MS = 5000L;
  private static final int MAX_RPO_CHECKPOINT_CYCLES = 1;

  private L125ContractDrTest() {}

  public static void main(String[] args) throws Exception {
    CliArgs cli = parseArgs(args);
    Map<String, Object> baseline =
        asObject(JsonCodec.parse(Files.readString(cli.baselinePath, StandardCharsets.UTF_8)));
    Map<String, Object> report = loadExistingReport(cli.reportPath);

    long t0 = System.nanoTime();
    Map<String, Object> daoChecks = verifySnapshotContract(cli.dbPath, baseline);
    double javaRoLoadMs = roundMs((System.nanoTime() - t0) / 1_000_000.0);

    long dbSizeBytes = Files.size(cli.dbPath);
    String restoredSha256 = sha256Hex(cli.dbPath);
    String expectedSha = readString(report, baseline, "restored_sha256", "");
    if (!expectedSha.isEmpty()) {
      assertEquals(expectedSha.toLowerCase(Locale.ROOT), restoredSha256, "restored_sha256");
    }

    double pythonRestoreMs = readDouble(report, baseline, "python_restore_ms", 0.0);
    double totalRtoMs = roundMs(pythonRestoreMs + javaRoLoadMs);
    int rpoCycles = (int) readLong(report, baseline, "rpo_checkpoint_cycles", 0L);
    assertTrue(
        totalRtoMs <= cli.maxRtoMs,
        "端到端 RTO 超出阈值: total_rto_ms=" + totalRtoMs + ", max=" + cli.maxRtoMs);
    assertTrue(
        rpoCycles <= MAX_RPO_CHECKPOINT_CYCLES,
        "RPO 检查点周期超出阈值: rpo_checkpoint_cycles=" + rpoCycles);

    Map<String, Object> merged =
        buildFinalReport(
            report, baseline, daoChecks, dbSizeBytes, restoredSha256,
            pythonRestoreMs, javaRoLoadMs, totalRtoMs, cli.maxRtoMs, rpoCycles);
    writeReport(cli.reportPath, merged);
    System.out.println(
        "L125ContractDrTest 通过: java_ro_load_ms="
            + javaRoLoadMs + ", total_rto_ms=" + totalRtoMs + ", db_size_bytes=" + dbSizeBytes);
  }

  private static Map<String, Object> verifySnapshotContract(
      Path dbPath, Map<String, Object> baseline) throws SQLException {
    try (Database db = Database.readOnlySnapshot(dbPath, SoloBalance.VANILLA)) {
      assertTrue(db.isReadOnlySnapshot(), "Database.readOnlySnapshot 必须返回只读快照实例");
      int accounts = verifyAccounts(new AccountDao(db), asList(baseline.get("accounts")));
      int[] chars =
          verifyCharacters(
              new CharacterDao(db), new InventoryDao(db), new EquipmentDao(db),
              asList(baseline.get("characters")));
      long[] ledger = verifySqliteIntegrityAndLedger(db, asObject(baseline.get("ledger")));

      Map<String, Object> checks = new LinkedHashMap<>();
      checks.put("read_only_snapshot_flag", true);
      checks.put("integrity_check_ok", true);
      checks.put("write_rejected", true);
      checks.put("accounts_verified", accounts);
      checks.put("characters_verified", chars[0]);
      checks.put("inventory_items_verified", chars[1]);
      checks.put("equipment_entries_verified", chars[2]);
      checks.put("ledger_row_count", ledger[0]);
      checks.put("ledger_total_amount", ledger[1]);
      checks.put("all_passed", true);
      return checks;
    }
  }

  private static int verifyAccounts(AccountDao accountDao, List<Object> expectedAccounts) {
    assertTrue(!expectedAccounts.isEmpty(), "基线账号列表不能为空");
    for (Object item : expectedAccounts) {
      Map<String, Object> exp = asObject(item);
      String login = requireString(exp, "login");
      AccountDao.Account actual = accountDao.findByLogin(login);
      assertTrue(actual != null, "只读快照缺少基线账号: " + login);
      assertEquals(login.toLowerCase(Locale.ROOT), actual.login().toLowerCase(Locale.ROOT), "account.login");
      assertEquals(requireString(exp, "publisher"), actual.publisher(), "account.publisher");
      assertEquals(requireBool(exp, "banned"), actual.banned(), "account.banned");
      assertEquals((int) requireLong(exp, "cash_point"), actual.cashPoint(), "account.cash_point");
    }
    return expectedAccounts.size();
  }

  private static int[] verifyCharacters(
      CharacterDao characterDao, InventoryDao inventoryDao, EquipmentDao equipmentDao,
      List<Object> expectedChars) {
    assertTrue(!expectedChars.isEmpty(), "基线角色列表不能为空");
    int invCount = 0;
    int equipCount = 0;
    for (Object item : expectedChars) {
      Map<String, Object> exp = asObject(item);
      String login = requireString(exp, "login");
      String name = requireString(exp, "name");
      CharacterDao.Character ch = characterDao.findByLoginAndName(login, name);
      assertTrue(ch != null, "只读快照缺少基线角色: " + login + "/" + name);
      assertEquals((int) requireLong(exp, "slot_index"), ch.slot(), "character.slot_index");
      assertEquals((int) requireLong(exp, "class_id"), ch.classId(), "character.class_id");
      assertEquals((int) requireLong(exp, "level"), ch.level(), "character.level");
      assertEquals(requireLong(exp, "exp"), ch.exp(), "character.exp");
      assertEquals(requireLong(exp, "gold"), ch.gold(), "character.gold");
      assertEquals(requireLong(exp, "dia"), ch.dia(), "character.dia");
      invCount += verifyInventory(inventoryDao.listByCharacter(ch.id()), asList(exp.get("inventory")));
      equipCount += verifyEquipment(equipmentDao.equipIds(ch.id()), asList(exp.get("equip_ids")));
    }
    return new int[] {expectedChars.size(), invCount, equipCount};
  }

  private static int verifyInventory(List<InventoryDao.Item> actual, List<Object> expectedList) {
    assertEquals(expectedList.size(), actual.size(), "inventory.size");
    for (int i = 0; i < expectedList.size(); i++) {
      Map<String, Object> exp = asObject(expectedList.get(i));
      InventoryDao.Item item = actual.get(i);
      assertEquals((int) requireLong(exp, "slot_index"), item.slotIndex(), "inventory.slot_index");
      assertEquals((int) requireLong(exp, "slot_key"), item.slotKey(), "inventory.slot_key");
      assertEquals(requireLong(exp, "item_serial"), item.serial(), "inventory.item_serial");
      assertEquals(requireLong(exp, "item_serial_hi"), item.serialHi(), "inventory.item_serial_hi");
      assertEquals(requireString(exp, "item_id"), item.itemId(), "inventory.item_id");
      assertEquals(requireLong(exp, "item_row_id"), item.rowId(), "inventory.item_row_id");
      assertEquals(requireString(exp, "grade"), item.grade(), "inventory.grade");
      assertTrue(Math.abs(requireDouble(exp, "durability") - item.durability()) < 1e-6, "inventory.durability");
      assertEquals((int) requireLong(exp, "stack_count"), item.stackCount(), "inventory.stack_count");
      assertEquals(requireBool(exp, "equipped"), item.equipped(), "inventory.equipped");
    }
    return actual.size();
  }

  private static int verifyEquipment(List<Integer> actual, List<Object> expectedList) {
    List<Integer> expected = new ArrayList<>(expectedList.size());
    for (Object value : expectedList) {
      expected.add((int) ((Number) value).longValue());
    }
    assertEquals(expected, actual, "equipment.equip_ids");
    return actual.size();
  }

  private static long[] verifySqliteIntegrityAndLedger(
      Database db, Map<String, Object> expectedLedger) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      try (ResultSet rs = st.executeQuery("PRAGMA integrity_check")) {
        assertTrue(rs.next() && "ok".equals(rs.getString(1)) && !rs.next(), "PRAGMA integrity_check 异常");
      }
      long rowCount;
      long totalAmount;
      try (ResultSet rs = st.executeQuery("SELECT COUNT(*), COALESCE(SUM(amount), 0) FROM dr_gold_ledger")) {
        assertTrue(rs.next(), "dr_gold_ledger 汇总查询无返回行");
        rowCount = rs.getLong(1);
        totalAmount = rs.getLong(2);
      }
      assertEquals(requireLong(expectedLedger, "row_count"), rowCount, "dr_gold_ledger.row_count");
      assertEquals(requireLong(expectedLedger, "total_amount"), totalAmount, "dr_gold_ledger.total_amount");
      assertWriteRejected(st);
      return new long[] {rowCount, totalAmount};
    }
  }

  private static void assertWriteRejected(Statement st) {
    boolean rejected = false;
    try {
      st.executeUpdate("UPDATE account SET cash_point = cash_point + 1 WHERE id = 1");
    } catch (SQLException expected) {
      rejected = true;
    }
    assertTrue(rejected, "只读快照必须拒绝写入操作，但 UPDATE 未抛出 SQLException");
  }

  private static Map<String, Object> buildFinalReport(
      Map<String, Object> existingReport, Map<String, Object> baseline, Map<String, Object> daoChecks,
      long dbSizeBytes, String restoredSha256, double pythonRestoreMs,
      double javaRoLoadMs, double totalRtoMs, long maxRtoMs, int rpoCycles) {
    Map<String, Object> merged = new LinkedHashMap<>(existingReport);
    merged.put("db_size_bytes", dbSizeBytes);
    merged.put("snapshot_sha256", readString(existingReport, baseline, "snapshot_sha256", restoredSha256));
    merged.put("restored_sha256", restoredSha256);
    merged.put("python_restore_ms", pythonRestoreMs);
    merged.put("java_ro_load_ms", javaRoLoadMs);
    merged.put("total_rto_ms", totalRtoMs);
    merged.put("max_rto_ms", maxRtoMs);
    merged.put("rpo_checkpoint_cycles", rpoCycles);
    merged.put("recovery_chain", appendJavaStep(existingReport, baseline, javaRoLoadMs, restoredSha256));
    merged.put("dao_contract_checks", daoChecks);
    merged.put("passed", true);
    return merged;
  }

  private static List<Object> appendJavaStep(
      Map<String, Object> report, Map<String, Object> baseline, double javaRoLoadMs, String sha256) {
    Object raw = report.containsKey("recovery_chain") ? report.get("recovery_chain") : baseline.get("recovery_chain");
    List<Object> chain = raw instanceof List<?> list ? new ArrayList<>(list) : new ArrayList<>();
    Map<String, Object> step = new LinkedHashMap<>();
    step.put("stage", "java21_readonly_dao_contract_verify");
    step.put("duration_ms", javaRoLoadMs);
    step.put("restored_sha256", sha256);
    step.put("passed", true);
    chain.add(step);
    return chain;
  }

  private static Map<String, Object> loadExistingReport(Path reportPath) throws Exception {
    if (!Files.isRegularFile(reportPath)) {
      return new LinkedHashMap<>();
    }
    String raw = Files.readString(reportPath, StandardCharsets.UTF_8).trim();
    return raw.isEmpty() ? new LinkedHashMap<>() : asObject(JsonCodec.parse(raw));
  }

  private static void writeReport(Path reportPath, Map<String, Object> report) throws Exception {
    Path parent = reportPath.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    Files.writeString(reportPath, JsonCodec.stringify(report) + "\n", StandardCharsets.UTF_8);
  }

  private static String sha256Hex(Path path) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[65536];
    try (InputStream in = Files.newInputStream(path)) {
      int read;
      while ((read = in.read(buffer)) != -1) {
        md.update(buffer, 0, read);
      }
    }
    StringBuilder hex = new StringBuilder(64);
    for (byte b : md.digest()) {
      hex.append(Character.forDigit((b >>> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
    }
    return hex.toString();
  }

  private static CliArgs parseArgs(String[] args) {
    Path db = null;
    Path baseline = null;
    Path report = null;
    long maxRtoMs = DEFAULT_MAX_RTO_MS;
    for (int i = 0; i < args.length; i++) {
      String flag = args[i];
      assertTrue(i + 1 < args.length, "参数缺少值: " + flag);
      String value = args[++i];
      switch (flag) {
        case "--db" -> db = Path.of(value);
        case "--baseline" -> baseline = Path.of(value);
        case "--report" -> report = Path.of(value);
        case "--max-rto-ms" -> maxRtoMs = Long.parseLong(value);
        default -> throw new IllegalArgumentException("未知参数: " + flag);
      }
    }
    assertTrue(db != null && Files.isRegularFile(db), "无效的 --db 路径: " + db);
    assertTrue(baseline != null && Files.isRegularFile(baseline), "无效的 --baseline 路径: " + baseline);
    assertTrue(report != null && maxRtoMs > 0, "无效的 --report 或 --max-rto-ms");
    return new CliArgs(db, baseline, report, maxRtoMs);
  }

  private static double roundMs(double value) {
    return Math.round(value * 100.0) / 100.0;
  }

  private static void assertTrue(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void assertEquals(Object expected, Object actual, String field) {
    if (!Objects.equals(expected, actual)) {
      throw new AssertionError(field + " 不匹配: expected=" + expected + ", actual=" + actual);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asObject(Object value) {
    assertTrue(value instanceof Map<?, ?>, "期望 JSON 对象");
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> asList(Object value) {
    assertTrue(value instanceof List<?>, "期望 JSON 数组");
    return (List<Object>) value;
  }

  private static String requireString(Map<String, Object> map, String key) {
    Object val = map.get(key);
    assertTrue(val instanceof String, "缺少字符串字段: " + key);
    return (String) val;
  }

  private static long requireLong(Map<String, Object> map, String key) {
    Object val = map.get(key);
    assertTrue(val instanceof Number, "缺少整数字段: " + key);
    return ((Number) val).longValue();
  }

  private static double requireDouble(Map<String, Object> map, String key) {
    Object val = map.get(key);
    assertTrue(val instanceof Number, "缺少数值字段: " + key);
    return ((Number) val).doubleValue();
  }

  private static boolean requireBool(Map<String, Object> map, String key) {
    Object val = map.get(key);
    assertTrue(val instanceof Boolean, "缺少布尔字段: " + key);
    return (Boolean) val;
  }

  private static double readDouble(
      Map<String, Object> primary, Map<String, Object> fallback, String key, double def) {
    Object val = primary.containsKey(key) ? primary.get(key) : fallback.get(key);
    return val instanceof Number n ? n.doubleValue() : def;
  }

  private static long readLong(
      Map<String, Object> primary, Map<String, Object> fallback, String key, long def) {
    Object val = primary.containsKey(key) ? primary.get(key) : fallback.get(key);
    return val instanceof Number n ? n.longValue() : def;
  }

  private static String readString(
      Map<String, Object> primary, Map<String, Object> fallback, String key, String def) {
    Object val = primary.containsKey(key) ? primary.get(key) : fallback.get(key);
    return val instanceof String s ? s : def;
  }

  private record CliArgs(Path dbPath, Path baselinePath, Path reportPath, long maxRtoMs) {}

  private static final class JsonCodec {
    private final String src;
    private int pos;

    private JsonCodec(String src) {
      this.src = src;
    }

    static Object parse(String text) {
      JsonCodec p = new JsonCodec(text);
      Object val = p.readValue();
      p.skipWs();
      assertTrue(p.pos == p.src.length(), "JSON 尾部存在多余字符");
      return val;
    }

    private Object readValue() {
      skipWs();
      assertTrue(pos < src.length(), "JSON 意外结束");
      return switch (src.charAt(pos)) {
        case '{' -> readObject();
        case '[' -> readArray();
        case '"' -> readString();
        case 't', 'f', 'n' -> readLiteral();
        default -> readNumber();
      };
    }

    private Map<String, Object> readObject() {
      pos++;
      Map<String, Object> map = new LinkedHashMap<>();
      skipWs();
      if (peek('}')) {
        pos++;
        return map;
      }
      while (true) {
        skipWs();
        String key = readString();
        skipWs();
        expect(':');
        map.put(key, readValue());
        skipWs();
        if (peek('}')) {
          pos++;
          return map;
        }
        expect(',');
      }
    }

    private List<Object> readArray() {
      pos++;
      List<Object> list = new ArrayList<>();
      skipWs();
      if (peek(']')) {
        pos++;
        return list;
      }
      while (true) {
        list.add(readValue());
        skipWs();
        if (peek(']')) {
          pos++;
          return list;
        }
        expect(',');
      }
    }

    private String readString() {
      expect('"');
      StringBuilder sb = new StringBuilder();
      while (pos < src.length()) {
        char c = src.charAt(pos++);
        if (c == '"') {
          return sb.toString();
        }
        sb.append(c == '\\' ? readEscape() : c);
      }
      throw new AssertionError("JSON 字符串未闭合");
    }

    private char readEscape() {
      char esc = src.charAt(pos++);
      return switch (esc) {
        case '"', '\\', '/' -> esc;
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        case 'u' -> {
          String hex = src.substring(pos, pos + 4);
          pos += 4;
          yield (char) Integer.parseInt(hex, 16);
        }
        default -> throw new AssertionError("非法 JSON 转义: \\" + esc);
      };
    }

    private Object readLiteral() {
      if (src.startsWith("true", pos)) {
        pos += 4;
        return Boolean.TRUE;
      }
      if (src.startsWith("false", pos)) {
        pos += 5;
        return Boolean.FALSE;
      }
      if (src.startsWith("null", pos)) {
        pos += 4;
        return null;
      }
      throw new AssertionError("非法 JSON 字面量位置: " + pos);
    }

    private Number readNumber() {
      int start = pos;
      while (pos < src.length() && "0123456789+-eE.".indexOf(src.charAt(pos)) >= 0) {
        pos++;
      }
      String token = src.substring(start, pos);
      if (token.indexOf('.') >= 0 || token.indexOf('e') >= 0 || token.indexOf('E') >= 0) {
        return Double.valueOf(token);
      }
      return Long.valueOf(token);
    }

    private void skipWs() {
      while (pos < src.length() && Character.isWhitespace(src.charAt(pos))) {
        pos++;
      }
    }

    private boolean peek(char expected) {
      return pos < src.length() && src.charAt(pos) == expected;
    }

    private void expect(char expected) {
      assertTrue(peek(expected), "期望字符 '" + expected + "' 位于位置 " + pos);
      pos++;
    }

    static String stringify(Object value) {
      StringBuilder sb = new StringBuilder();
      writeJson(sb, value, 0);
      return sb.toString();
    }

    private static void writeJson(StringBuilder sb, Object value, int indent) {
      if (value == null) {
        sb.append("null");
      } else if (value instanceof String s) {
        writeQuoted(sb, s);
      } else if (value instanceof Number || value instanceof Boolean) {
        sb.append(value);
      } else if (value instanceof Map<?, ?> map) {
        writeMap(sb, map, indent);
      } else if (value instanceof List<?> list) {
        writeList(sb, list, indent);
      } else {
        writeQuoted(sb, value.toString());
      }
    }

    private static void writeMap(StringBuilder sb, Map<?, ?> map, int indent) {
      if (map.isEmpty()) {
        sb.append("{}");
        return;
      }
      sb.append("{\n");
      int i = 0;
      for (Map.Entry<?, ?> entry : map.entrySet()) {
        sb.append("  ".repeat(indent + 1));
        writeQuoted(sb, String.valueOf(entry.getKey()));
        sb.append(": ");
        writeJson(sb, entry.getValue(), indent + 1);
        sb.append(++i < map.size() ? ",\n" : "\n");
      }
      sb.append("  ".repeat(indent)).append('}');
    }

    private static void writeList(StringBuilder sb, List<?> list, int indent) {
      if (list.isEmpty()) {
        sb.append("[]");
        return;
      }
      sb.append("[\n");
      for (int i = 0; i < list.size(); i++) {
        sb.append("  ".repeat(indent + 1));
        writeJson(sb, list.get(i), indent + 1);
        sb.append(i + 1 < list.size() ? ",\n" : "\n");
      }
      sb.append("  ".repeat(indent)).append(']');
    }

    private static void writeQuoted(StringBuilder sb, String text) {
      sb.append('"');
      for (int i = 0; i < text.length(); i++) {
        char c = text.charAt(i);
        switch (c) {
          case '"' -> sb.append("\\\"");
          case '\\' -> sb.append("\\\\");
          case '\n' -> sb.append("\\n");
          case '\r' -> sb.append("\\r");
          case '\t' -> sb.append("\\t");
          default -> sb.append(c < 0x20 ? String.format("\\u%04x", (int) c) : c);
        }
      }
      sb.append('"');
    }
  }
}
