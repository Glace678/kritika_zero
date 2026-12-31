/* 【模块职责】用隔离 SQLite 夹具回归验证 ClassSkillSlots 等级过滤与写槽已学校验。
 * 【上游入口与下游输出】接收临时目录参数；调用 ClassSkillDao 与 QuickSlotDao 读写最小 character_skill 表。
 * 【线程模型与不变量】单线程隔离测试库，不接触生产存档；所有断言基于真实 SQLite 持久化结果。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改槽位读写逻辑后运行本测试与 PromotionOptionalActionRegression。
 */

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.QuickSlotDao;

public final class ClassSkillSlotsRegression {
  private static void check(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }

  private static void initSchema(Statement sql) throws Exception {
    String ddl = """
        CREATE TABLE character_skill(
          character_id INTEGER NOT NULL,
          skill_id TEXT NOT NULL,
          level INTEGER NOT NULL DEFAULT 1,
          source TEXT NOT NULL DEFAULT 'initial',
          created_at TEXT,
          updated_at TEXT,
          slot_order INTEGER,
          PRIMARY KEY(character_id, skill_id)
        );
        CREATE TABLE character_item_quick_slot(
          character_id INTEGER NOT NULL,
          skill_tab INTEGER NOT NULL,
          slot INTEGER NOT NULL,
          item_id TEXT NOT NULL,
          PRIMARY KEY(character_id, skill_tab, slot)
        );
        INSERT INTO character_skill(character_id, skill_id, level, slot_order) VALUES
          (101, 'LearnedA', 2, 1),
          (101, 'LearnedB', 1, 2),
          (101, 'LearnedUnbound', 3, NULL),
          (101, 'ZeroResidual', 0, 3),
          (101, 'NegativeResidual', -1, 4),
          (101, 'ZeroUnbound', 0, NULL),
          (102, 'OtherCharSkill', 1, 1);
        """;
    for (String stmt : ddl.split(";")) {
      if (!stmt.isBlank()) {
        sql.execute(stmt);
      }
    }
  }

  private static Integer querySlot(Connection conn, long characterId, String skillId)
      throws Exception {
    try (PreparedStatement ps =
        conn.prepareStatement(
            "SELECT slot_order FROM character_skill WHERE character_id = ? AND skill_id = ?")) {
      ps.setLong(1, characterId);
      ps.setString(2, skillId);
      try (ResultSet rs = ps.executeQuery()) {
        check(rs.next(), "缺少预期技能行: " + characterId + "/" + skillId);
        return (Integer) rs.getObject(1);
      }
    }
  }

  private static void verifyReadLevelFilter(ClassSkillDao skills, QuickSlotDao quickSlots) {
    Map<Integer, String> map = skills.slotOrderMap(101);
    check(map.equals(Map.of(1, "LearnedA", 2, "LearnedB")),
        "slotOrderMap 必须过滤 level <= 0 残留行，实际: " + map);

    List<String> list = skills.slotOrderSkills(101);
    check(list.equals(List.of("LearnedA", "LearnedB")),
        "slotOrderSkills 必须过滤 level <= 0 残留行，实际: " + list);

    Map<Integer, QuickSlotDao.Entry> entries = quickSlots.entries(101);
    check(entries.size() == 2
            && "LearnedA".equals(entries.get(1).command())
            && "LearnedB".equals(entries.get(2).command()),
        "QuickSlotDao.entries 不得泄露 level <= 0 残留技能，实际: " + entries);
  }

  private static void verifyRejectUnlearnedWrite(ClassSkillDao skills, Connection conn)
      throws Exception {
    skills.setSlotOrder(101, "NeverLearnedSkill", 1);
    check(Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedA")),
        "传入未学技能不得清空原占位已学技能槽位");

    skills.setSlotOrder(101, "ZeroUnbound", 1);
    check(Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedA")),
        "传入 level=0 技能不得清空原占位已学技能槽位");
    check(querySlot(conn, 101, "ZeroUnbound") == null,
        "level=0 技能不得被写入槽位");

    skills.setSlotOrder(101, "ZeroResidual", 2);
    check(Integer.valueOf(2).equals(querySlot(conn, 101, "LearnedB")),
        "已有残留槽位的 level=0 技能不得置换已学技能槽位");
    check(Integer.valueOf(3).equals(querySlot(conn, 101, "ZeroResidual")),
        "未通过已学校验的 level=0 技能行不应被改写");

    skills.setSlotOrder(101, "NegativeResidual", 1);
    check(Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedA")),
        "level<0 技能不得清空原占位已学技能槽位");
  }

  private static void verifyRejectInvalidBounds(ClassSkillDao skills, Connection conn)
      throws Exception {
    skills.setSlotOrder(101, "LearnedA", -1);
    check(Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedA")),
        "负数槽位必须被忽略而不得误清槽");

    skills.setSlotOrder(101, "LearnedA", 33);
    check(Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedA")),
        "超过 32 的槽位必须被忽略");

    skills.setSlotOrder(0, "LearnedA", 5);
    skills.setSlotOrder(-5, "LearnedA", 5);
    skills.setSlotOrder(101, null, 1);
    skills.setSlotOrder(101, "   ", 1);
    check(Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedA")),
        "非法 characterId 或空白 skillId 不得产生副作用");
  }

  private static void verifyNormalLearnedOperations(ClassSkillDao skills, Connection conn)
      throws Exception {
    skills.setSlotOrder(101, "LearnedA", 2);
    check(Integer.valueOf(2).equals(querySlot(conn, 101, "LearnedA"))
            && Integer.valueOf(1).equals(querySlot(conn, 101, "LearnedB")),
        "已学技能互换槽位应保持原有行为");

    skills.setSlotOrder(101, "LearnedUnbound", 32);
    check(Integer.valueOf(32).equals(querySlot(conn, 101, "LearnedUnbound")),
        "边界槽位 32 应允许已学技能写入");

    skills.setSlotOrder(101, "LearnedUnbound", 3);
    check(Integer.valueOf(3).equals(querySlot(conn, 101, "LearnedUnbound")),
        "目标槽位仅有 level=0 残留行时已学技能应正常写入");
    check(Integer.valueOf(3).equals(querySlot(conn, 101, "ZeroResidual")),
        "level=0 残留行不应被当作已学占位技能换到旧槽位 32");
    check(skills.slotOrderMap(101).equals(
            Map.of(1, "LearnedB", 2, "LearnedA", 3, "LearnedUnbound")),
        "同槽存在 level=0 残留行时 slotOrderMap 仍仅返回已学技能");

    skills.setSlotOrder(101, "LearnedA", 0);
    check(querySlot(conn, 101, "LearnedA") == null,
        "slot=0 应保留解绑清槽语义");
    check(skills.slotOrderSkills(101).equals(List.of("LearnedB", "LearnedUnbound")),
        "解绑后 slotOrderSkills 应只剩其余已学技能");
    check(Integer.valueOf(1).equals(querySlot(conn, 102, "OtherCharSkill")),
        "其他角色的技能槽位不得受影响");
  }

  public static void main(String[] args) throws Exception {
    Path base = args.length > 0 ? Path.of(args[0]).toRealPath() : Path.of("/tmp").toRealPath();
    Path root = Files.createTempDirectory(base, "class-skill-slots-test-");
    Path dbPath = root.resolve("slots-regression.sqlite");
    try (Database db = new Database(dbPath.toString());
        Connection conn = db.open();
        Statement sql = conn.createStatement()) {
      initSchema(sql);
      ClassSkillDao skills = new ClassSkillDao(db);
      QuickSlotDao quickSlots = new QuickSlotDao(db);

      verifyReadLevelFilter(skills, quickSlots);
      verifyRejectUnlearnedWrite(skills, conn);
      verifyRejectInvalidBounds(skills, conn);
      verifyNormalLearnedOperations(skills, conn);
    }
    System.out.println("PASS ClassSkillSlotsRegression: 等级过滤、未学拦截、边界校验与正常换槽/解绑全部通过");
  }
}
