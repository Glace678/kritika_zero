// 【模块职责】从技能、动作、自身祝福和属性增量的共同配置编译一个可证明的窄子集。
// 【上游入口与下游输出】GameContext 启动时读取自有服务的静态投影与客户端原表，向已付费施法提供只读规则。
// 【线程模型与不变量】每个服务独立持有，绝不跨资源根复用；多义、残缺或值冲突不得授予数值。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩充前逐字段补 XML 和二进制对账；不能把缺省概率或未知脚本当作必得。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import org.jfzr.data.Database;
import org.slf4j.LoggerFactory;

public final class SkillBlessingBook {
  private static final org.slf4j.Logger LOG = LoggerFactory.getLogger(SkillBlessingBook.class);
  private static final String QUERY = """
      SELECT k.Id AS skill, k.src_file AS skillFile, k.OwnerClassType AS ownerType,
             k.ActionListInfo_ActionIdList AS actions, k.SkillDetailInfo_MinLevelToLearn AS minLv,
             k.SkillDetailInfo_LearnInterval AS stepLv, k.SkillDetailInfo_MaxLevel AS maxLv,
             c.ClassType AS classId, c.ActionListId AS actorKey, i.Id AS action,
             i.PlayTime AS play, a.StartTime AS delay, a.Duration AS seconds, a.Probability AS chance,
             b.Id AS buff, b.src_file AS buffFile, b.IconPath AS icon, b.Name AS locale,
             d.Id AS delta, d.NumberParams_key AS firstKey, d.NumberParams_value AS firstValue
        FROM AddBuffInfo a JOIN ActionInfo i ON i.row_id=a._parent_row_id AND i.src_file=a.src_file
        JOIN Buff b ON b.Id=a.BuffId AND b._parent_table IS NULL
        JOIN StatusDeltaInfo d ON d.Id=b.StatusDeltaInfoId AND d.src_file='StatusDeltaInfo.xml'
        JOIN Skill k ON i.Id=k.ActionListInfo_StartActionId AND k.SkillType='ACTIVE'
        JOIN ClassInfo c ON c.Id=k.OwnerClassType AND k.UsableClassTypeList=c.Id
       WHERE a._parent_table='ActionInfo' AND a._parent_type='Apple::Sdb::ActionInfo'
         AND a.ConditionFunc='AddBuffLevel_1' AND a.Level IS NULL AND a.Probability IS NOT NULL
         AND a.StartTime IS NOT NULL AND a.Duration IS NOT NULL AND i.ActionType='ALL'
         AND i.SpeedDependency='ATTACK_SPEED' AND k.SkillActivateCondition_ScriptFuncName IS NULL
         AND COALESCE(k.SkillActivateCondition_Enable,'false')='false'
         AND b.BuffType='BLESS' AND b.StateId='Dummy' AND b.GlobalBuffType='NONE'
         AND b.MaxDuplicationCount='1' AND b.Category=b.Id AND b.RemoveWhenDie='true'
         AND b.ShowUi='true' AND b.AddType IS NULL AND d.StatusDeltaType='ADD'
         AND NOT EXISTS (SELECT 1 FROM AddBuffInfo x WHERE x._parent_table=a._parent_table
                         AND x._parent_row_id=a._parent_row_id AND x.row_id<>a.row_id)
       LIMIT 257
      """;

  record Row(
      String skill, String skillFile, String ownerType, String actions, int minLv, int stepLv,
      int maxLv, int classId, String actorKey, String action, double delay, double seconds,
      String buff, String buffFile, String icon, String locale, String delta,
      String firstKey, double firstValue) {
    static Row read(ResultSet row) throws SQLException {
      return new Row(
          row.getString("skill"), row.getString("skillFile"), row.getString("ownerType"), row.getString("actions"),
          integer(row, "minLv"), integer(row, "stepLv"), integer(row, "maxLv"), integer(row, "classId"),
          row.getString("actorKey"), row.getString("action"), number(row, "delay"), number(row, "seconds"),
          row.getString("buff"), row.getString("buffFile"), row.getString("icon"), row.getString("locale"),
          row.getString("delta"), row.getString("firstKey"), number(row, "firstValue"));
    }

    boolean eligible(ResultSet row) throws SQLException {
      return number(row, "chance") == 1 && delay > 0 && delay <= number(row, "play") && delay <= 60
          && seconds > 0 && seconds <= 3600 && minLv > 0 && stepLv >= 0 && maxLv > 0 && classId > 0
          && !skill.isBlank() && !actorKey.isBlank() && !action.isBlank() && !delta.isBlank()
          && !buff.isBlank();
    }

    private static double number(ResultSet row, String key) throws SQLException {
      double n = Double.parseDouble(row.getString(key));
      if (!Double.isFinite(n)) {
        throw new IllegalArgumentException(key);
      }
      return n;
    }

    private static int integer(ResultSet row, String key) throws SQLException {
      return Integer.parseInt(row.getString(key));
    }
  }

  record Entry(Row rule, Map<String, Double> changes) {}

  private final Map<String, Entry> bySkill;
  private final Database source;
  private final Path resources;

  private SkillBlessingBook(Database db, Path root, Map<String, Entry> rules) {
    source = db;
    resources = root;
    bySkill = Map.copyOf(rules);
  }

  public static SkillBlessingBook load(Database db, Path resources) {
    Path root = resources.toAbsolutePath().normalize();
    try {
      root = resolveRoot(resources);
    } catch (Exception unavailable) {
      LOG.warn("[blessings] unavailable resource root: {} ({})",
          unavailable.getClass().getSimpleName(), unavailable.getMessage());
      return new SkillBlessingBook(db, root, Map.of());
    }
    if (db.solo().enabled()) {
      try {
        Path xml = root.resolve("Common/Database");
        Path binary = xml.resolve("Sdb");
        if (!Files.exists(binary)) {
          binary = root.resolveSibling("kritika_test/resource/Common/Database/Sdb");
        }
        if (Files.isDirectory(binary)) {
          return new SkillBlessingBook(db, root, compile(db, xml, binary.toRealPath()));
        }
        LOG.warn("[blessings] SDB directory not found under Common/Database/Sdb or sibling "
            + "kritika_test/resource/Common/Database/Sdb; solo skill blessings running with empty table");
      } catch (Exception unavailable) {
        LOG.warn("[blessings] unavailable projection: {} ({})",
            unavailable.getClass().getSimpleName(), unavailable.getMessage());
      }
    }
    return new SkillBlessingBook(db, root, Map.of());
  }

  private static Path resolveRoot(Path path) throws java.io.IOException {
    return Files.exists(path) ? path.toRealPath() : path.toAbsolutePath().normalize();
  }

  private static Map<String, Entry> compile(Database db, Path xml, Path binary) throws Exception {
    var entries = new HashMap<String, Entry>();
    var seen = new HashSet<String>();
    int count = 0;
    try (var connection = db.open();
        var query = connection.prepareStatement(QUERY);
        var rows = query.executeQuery()) {
      while (rows.next()) {
        if (++count > 256) {
          throw new IllegalArgumentException("Too many blessing candidates");
        }
        readEntry(rows, seen, entries, xml, binary);
      }
    }
    LOG.info("[blessings] verified {} of {} candidate rows", entries.size(), count);
    return entries;
  }

  private static void readEntry(ResultSet rows, HashSet<String> seen, Map<String, Entry> entries,
      Path xml, Path binary) throws SQLException {
    String key = rows.getString("skill");
    if (!seen.add(key)) {
      entries.remove(key);
      return;
    }
    try {
      var row = Row.read(rows);
      if (!row.eligible(rows)) {
        return;
      }
      var proof = BlessingXml.verify(xml, row);
      BlessingSdb.verify(binary, row, proof);
      entries.put(key, new Entry(row, proof.changes()));
    } catch (Exception mismatch) {
      LOG.warn("[blessings] discarded inconsistent row for skill {}: {} ({})",
          key, mismatch.getClass().getSimpleName(), mismatch.getMessage());
    }
  }

  Entry find(Database db, Path root, String skill) {
    if (db != source || bySkill.isEmpty() || root == null) {
      return null;
    }
    Path resolved;
    try {
      resolved = resolveRoot(root);
    } catch (java.io.IOException unavailable) {
      LOG.warn("[blessings] failed to resolve resource root for skill {}: {} ({})",
          skill, unavailable.getClass().getSimpleName(), unavailable.getMessage());
      return null;
    }
    if (!resources.equals(resolved)) {
      return null;
    }
    return bySkill.get(skill);
  }
}
