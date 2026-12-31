/* 【模块职责】回归验证 ClassSkillCatalog.parseHash 对无符号 32 位技能哈希与异常输入的解析语义。
 * 【上游入口与下游输出】在独立临时 SQLite 库中通过 ClassSkillDao.listByClass 与 listDefaults 读取 class_skill 静态表并断言 skillHash 位模式。
 * 【线程模型与不变量】每次运行使用独立临时目录并在结束时清理；不读取或修改任何既有玩家存档或生产数据库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖 0x80000000-0xFFFFFFFF、2147483648-4294967295、有符号负数、空白/空值及越界非法串。
 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ClassSkillDao;

public final class L130ClassSkillCatalogHashTest {
  private static final String TEST_CLASS = "TEST_HASH_CLASS";

  private record Case(String skillId, String rawHash, String source, int sortIdx, int expectedHash) {}

  private static void require(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createTempDirectory("l130-class-skill-hash-");
    Path dbPath = dir.resolve("class-skill-hash.sqlite");
    try (Database db = new Database(dbPath.toString())) {
      List<Case> cases = testCases();
      seedDatabase(db, cases);
      verifyDaoQueries(new ClassSkillDao(db), cases);
    } finally {
      for (String suffix : List.of("", "-wal", "-shm", "-journal")) {
        Files.deleteIfExists(dir.resolve("class-skill-hash.sqlite" + suffix));
      }
      Files.deleteIfExists(dir);
    }
    System.out.println(
        "PASS L130ClassSkillCatalogHashTest: unsigned 32-bit hex/decimal, legacy signed negative,"
            + " null/blank, and malformed skill_hash values verified via listByClass and listDefaults");
  }

  private static List<Case> testCases() {
    return List.of(
        new Case("hex_high_min", "0x80000000", "default", 1, Integer.MIN_VALUE),
        new Case("hex_high_max", "0xFFFFFFFF", "default", 2, -1),
        new Case("hex_upper_trimmed", "  0Xabcdef01  ", "default", 3, 0xABCDEF01),
        new Case("dec_high_min", "2147483648", "default", 4, Integer.MIN_VALUE),
        new Case("dec_high_max", "4294967295", "default", 5, -1),
        new Case("hex_signed_max", "0x7FFFFFFF", "default", 6, Integer.MAX_VALUE),
        new Case("dec_zero", "0", "default", 7, 0),
        new Case("dec_plus", "+123", "default", 8, 123),
        new Case("legacy_neg_one", "-1", "default", 9, -1),
        new Case("legacy_neg_min", "-2147483648", "default", 10, Integer.MIN_VALUE),
        new Case("null_hash", null, "learnable", 1, 0),
        new Case("empty_hash", "", "learnable", 2, 0),
        new Case("blank_hash", "   ", "learnable", 3, 0),
        new Case("hex_overflow", "0x100000000", "learnable", 4, 0),
        new Case("dec_overflow", "4294967296", "learnable", 5, 0),
        new Case("neg_underflow", "-2147483649", "learnable", 6, 0),
        new Case("signed_hex_invalid", "-0x1", "learnable", 7, 0),
        new Case("hex_prefix_only", "0x", "learnable", 8, 0),
        new Case("non_numeric", "not_a_hash", "learnable", 9, 0),
        new Case("default_malformed", "bad_default_hash", "default", 11, 0));
  }

  private static void seedDatabase(Database db, List<Case> cases) throws Exception {
    try (Connection conn = db.open();
        Statement ddl = conn.createStatement()) {
      ddl.execute(
          "CREATE TABLE class_skill("
              + "class_code TEXT, skill_id TEXT, skill_hash TEXT, source TEXT, sort_idx INTEGER)");
      try (PreparedStatement insert =
          conn.prepareStatement(
              "INSERT INTO class_skill(class_code, skill_id, skill_hash, source, sort_idx)"
                  + " VALUES(?, ?, ?, ?, ?)")) {
        for (Case entry : cases) {
          insert.setString(1, TEST_CLASS);
          insert.setString(2, entry.skillId());
          insert.setString(3, entry.rawHash());
          insert.setString(4, entry.source());
          insert.setInt(5, entry.sortIdx());
          insert.addBatch();
        }
        insert.executeBatch();
      }
    }
  }

  private static void verifyDaoQueries(ClassSkillDao dao, List<Case> cases) {
    List<ClassSkillDao.Skill> allSkills = dao.listByClass(TEST_CLASS);
    require(
        allSkills.size() == cases.size(),
        "listByClass size mismatch: expected " + cases.size() + ", got " + allSkills.size());
    Map<String, ClassSkillDao.Skill> byId = indexBySkillId(allSkills);
    for (Case entry : cases) {
      ClassSkillDao.Skill actual = byId.get(entry.skillId());
      require(actual != null, "Missing skill from listByClass: " + entry.skillId());
      require(
          actual.skillHash() == entry.expectedHash(),
          "listByClass hash mismatch for " + entry.skillId() + " (" + entry.rawHash() + "):"
              + " expected 0x" + Integer.toHexString(entry.expectedHash())
              + " (" + entry.expectedHash() + "), got 0x" + Integer.toHexString(actual.skillHash())
              + " (" + actual.skillHash() + ")");
    }

    List<Case> expectedDefaults =
        cases.stream().filter(entry -> "default".equalsIgnoreCase(entry.source())).toList();
    List<ClassSkillDao.Skill> actualDefaults = dao.listDefaults(TEST_CLASS);
    require(
        actualDefaults.size() == expectedDefaults.size(),
        "listDefaults size mismatch: expected "
            + expectedDefaults.size() + ", got " + actualDefaults.size());
    Map<String, ClassSkillDao.Skill> defaultsById = indexBySkillId(actualDefaults);
    for (Case entry : expectedDefaults) {
      ClassSkillDao.Skill actual = defaultsById.get(entry.skillId());
      require(actual != null, "Missing default skill from listDefaults: " + entry.skillId());
      require(
          actual.skillHash() == entry.expectedHash(),
          "listDefaults hash mismatch for " + entry.skillId() + " (" + entry.rawHash() + "):"
              + " expected " + entry.expectedHash() + ", got " + actual.skillHash());
    }
  }

  private static Map<String, ClassSkillDao.Skill> indexBySkillId(List<ClassSkillDao.Skill> skills) {
    Map<String, ClassSkillDao.Skill> indexed = new LinkedHashMap<>();
    for (ClassSkillDao.Skill skill : skills) {
      indexed.put(skill.skillId(), skill);
    }
    return indexed;
  }
}
