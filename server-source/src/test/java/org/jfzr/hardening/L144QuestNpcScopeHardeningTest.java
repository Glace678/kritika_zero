/* 【模块职责】验证 QuestNpcScope.problem() 与 permits() 对属性击杀目标显式空/非法 ApprovedStages 的 Fail-Closed 拦截。
 * 【上游入口与下游输出】直接调用 QuestNpcScope 与 QuestRulesDao，使用内存 SQLite 连接独立运行，不触碰真实存档。
 * 【线程模型与不变量】单 JVM 无状态断言；严格隔离“省略 ApprovedStages（不限关）”与“显式空数组（零允许关卡）”。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变动 QuestNpcScope.problem() 或属性目标关卡判定时重跑本测试与 QuestNpcScopeRegression。
 */

package org.jfzr.hardening;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Rule;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.world.quest.QuestNpcScope;

public final class L144QuestNpcScopeHardeningTest {
  private static final long OWNER = 1L;

  private L144QuestNpcScopeHardeningTest() {}

  public static void main(String[] args) throws Exception {
    try (Connection db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      verifySingleAttributeExplicitEmptyRejected(db);
      verifySingleAttributeMalformedStagesRejected(db);
      verifyMixedQuestExplicitEmptyRejectedWithoutShortCircuit(db);
      verifyOmittedApprovedStagesAllowed(db);
      verifyValidMultiStageAttributeAllowedAndCrossMapRejected(db);
      verifyXmlParsedExplicitEmptyVsOmitted(db);
      verifyIdTypeInheritanceAndExplicitEmptyPreserved(db);
    }
    System.out.println("PASS: L144QuestNpcScopeHardeningTest");
  }

  private static void verifySingleAttributeExplicitEmptyRejected(Connection db) throws Exception {
    for (String type : List.of("RANK", "RACE", "GROUP", "rank")) {
      Rule rule = questRule("Q_EMPTY_" + type, List.of("Stage_Root"),
          List.of(npcGoal(type, "BOSS", "1", explicitStages(List.of()))));
      check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, rule)),
          type + " 显式空 ApprovedStages 必须返回 ApprovedStages");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_Root", "MOB_ANY"),
          type + " 显式空 ApprovedStages 在 permits() 中必须返回 false");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_Other", "MOB_ANY"),
          type + " 显式空 ApprovedStages 不得在任意关卡放行");
    }
  }

  private static void verifySingleAttributeMalformedStagesRejected(Connection db) throws Exception {
    List<List<String>> invalidStageLists = List.of(
        List.of("   "),
        List.of("", "\t"),
        List.of("Stage_A|Stage_B"),
        List.of("|"),
        List.of("Stage_A", "Stage_B|Stage_C"),
        List.of("Stage_A\0"));

    int index = 0;
    for (List<String> badStages : invalidStageLists) {
      Rule rule = questRule("Q_BAD_" + index++, List.of("Stage_A"),
          List.of(npcGoal("RANK", "ELITE", "3", explicitStages(badStages))));
      check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, rule)),
          "非法显式 ApprovedStages=" + badStages + " 必须返回 ApprovedStages");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_A", "MOB_ELITE"),
          "非法显式 ApprovedStages=" + badStages + " 在 permits() 中必须返回 false");
    }
  }

  private static void verifyMixedQuestExplicitEmptyRejectedWithoutShortCircuit(Connection db)
      throws Exception {
    Value validIdGoal = npcGoal("ID", "MOB_VALID", "1", explicitStages(List.of("Stage_A")));
    Value validAttrGoal = npcGoal("RACE", "UNDEAD", "2", null);

    for (String type : List.of("RANK", "RACE", "GROUP")) {
      Value emptyAttrGoal = npcGoal(type, "BOSS", "1", explicitStages(List.of()));

      Rule idThenEmptyAttr = questRule("Q_MIX_ID_FIRST_" + type, List.of("Stage_A"),
          List.of(validIdGoal, emptyAttrGoal));
      check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, idThenEmptyAttr)),
          "混合任务（合法 ID + 显式空 " + type + "）必须返回 ApprovedStages");
      check(!QuestNpcScope.permits(db, OWNER, idThenEmptyAttr, "Stage_A", "MOB_VALID"),
          "混合任务命中合法 ID 目标时亦不得短路放行");

      Rule emptyAttrThenId = questRule("Q_MIX_ATTR_FIRST_" + type, List.of("Stage_A"),
          List.of(emptyAttrGoal, validIdGoal));
      check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, emptyAttrThenId)),
          "混合任务（显式空 " + type + " + 合法 ID）必须返回 ApprovedStages");
      check(!QuestNpcScope.permits(db, OWNER, emptyAttrThenId, "Stage_A", "MOB_VALID"),
          "混合任务（显式空属性在前）在 permits() 中必须返回 false");

      Rule attrThenEmptyAttr = questRule("Q_MIX_ATTR_PAIR_" + type, List.of("Stage_A"),
          List.of(validAttrGoal, emptyAttrGoal));
      check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, attrThenEmptyAttr)),
          "混合任务（省略关卡属性 + 显式空 " + type + "）必须返回 ApprovedStages");
      check(!QuestNpcScope.permits(db, OWNER, attrThenEmptyAttr, "Stage_A", "MOB_ANY"),
          "混合任务命中另一条合法属性目标时亦不得短路放行");
    }
  }

  private static void verifyOmittedApprovedStagesAllowed(Connection db) throws Exception {
    for (String type : List.of("RANK", "RACE", "GROUP")) {
      Rule rule = questRule("Q_OMIT_" + type, List.of(),
          List.of(npcGoal(type, "BOSS", "1", null)));
      check(QuestNpcScope.problem(db, OWNER, rule).isEmpty(),
          type + " 省略 ApprovedStages 必须返回空串放行");
      check(QuestNpcScope.permits(db, OWNER, rule, "Stage_A", "MOB_ANY"),
          type + " 省略 ApprovedStages 应允许在 Stage_A 推进");
      check(QuestNpcScope.permits(db, OWNER, rule, "Stage_Z", "MOB_ANY"),
          type + " 省略 ApprovedStages 应允许在任意合法关卡推进");
    }
  }

  private static void verifyValidMultiStageAttributeAllowedAndCrossMapRejected(Connection db)
      throws Exception {
    for (String type : List.of("RANK", "RACE", "GROUP")) {
      Rule rule = questRule("Q_MULTI_" + type, List.of("Stage_A", "Stage_B"),
          List.of(npcGoal(type, "ELITE", "5", explicitStages(List.of("Stage_A", "Stage_B")))));
      check(QuestNpcScope.problem(db, OWNER, rule).isEmpty(),
          type + " 合法多关卡 ApprovedStages 必须返回空串放行");
      check(QuestNpcScope.permits(db, OWNER, rule, "Stage_A", "MOB_1"),
          type + " 合法多关卡应允许 Stage_A");
      check(QuestNpcScope.permits(db, OWNER, rule, "Stage_B", "MOB_2"),
          type + " 合法多关卡应允许 Stage_B");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_C", "MOB_1"),
          type + " 跨地图 Stage_C 隔空击杀必须拒绝");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_A_EXT", "MOB_1"),
          type + " 前缀关卡 Stage_A_EXT 必须拒绝");
      check(!QuestNpcScope.permits(db, OWNER, rule, "Stage_A|Stage_B", "MOB_1"),
          type + " 含竖线分隔符的伪造关卡名必须拒绝");
      check(!QuestNpcScope.permits(db, OWNER, rule, "", "MOB_1"),
          type + " 空关卡名必须拒绝");
    }
  }

  private static void verifyXmlParsedExplicitEmptyVsOmitted(Connection db) throws Exception {
    String explicitEmptyXml = """
        <Quest type="Apple::StaticDatabase::Quest::QuestInfo">
          <StageIds type="array"><item type="wstring" value="Stage_A"/></StageIds>
          <CompleteCondition type="Apple::StaticDatabase::Quest::Condition::CompleteCondition">
            <NpcConditions type="array">
              <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
                <Type type="NpcConditionType" value="ID"/>
                <Key type="wstring" value="MOB_A"/>
                <Value type="uint32" value="1"/>
                <ApprovedStages type="array"><item type="wstring" value="Stage_A"/></ApprovedStages>
              </item>
              <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
                <Type type="NpcConditionType" value="RANK"/>
                <Key type="wstring" value="BOSS"/>
                <Value type="uint32" value="1"/>
                <ApprovedStages type="array"/>
              </item>
            </NpcConditions>
          </CompleteCondition>
        </Quest>
        """;
    Rule parsedEmpty = new Rule("Q_XML_EMPTY", "SIDE", 10, QuestRulesDao.parse(explicitEmptyXml));
    check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, parsedEmpty)),
        "XML 解析出的显式空 <ApprovedStages type=\"array\"/> 必须返回 ApprovedStages");
    check(!QuestNpcScope.permits(db, OWNER, parsedEmpty, "Stage_A", "MOB_A"),
        "XML 解析出的混合显式空属性任务必须被 permits() 拦截");

    String omittedXml = """
        <Quest type="Apple::StaticDatabase::Quest::QuestInfo">
          <CompleteCondition type="Apple::StaticDatabase::Quest::Condition::CompleteCondition">
            <NpcConditions type="array">
              <item type="Apple::StaticDatabase::Quest::Condition::NpcCondition">
                <Type type="NpcConditionType" value="GROUP"/>
                <Key type="wstring" value="GOBLIN"/>
                <Value type="uint32" value="3"/>
              </item>
            </NpcConditions>
          </CompleteCondition>
        </Quest>
        """;
    Rule parsedOmitted = new Rule("Q_XML_OMIT", "SIDE", 10, QuestRulesDao.parse(omittedXml));
    check(QuestNpcScope.problem(db, OWNER, parsedOmitted).isEmpty(),
        "XML 解析出的省略 ApprovedStages 属性任务必须放行");
    check(QuestNpcScope.permits(db, OWNER, parsedOmitted, "Stage_Any", "MOB_G"),
        "XML 解析出的省略 ApprovedStages 属性任务应允许任意关卡");
  }

  private static void verifyIdTypeInheritanceAndExplicitEmptyPreserved(Connection db)
      throws Exception {
    Value idOmitted = npcGoal("ID", "MOB_SINGLE", "1", null);
    Rule inheritsRoot = questRule("Q_ID_INHERIT", List.of("Stage_Single"), List.of(idOmitted));
    check("Stage_Single".equals(QuestNpcScope.stages(inheritsRoot, idOmitted, "")),
        "Type=ID 省略 ApprovedStages 时必须保留单关根继承语义");
    check(QuestNpcScope.problem(db, OWNER, inheritsRoot).isEmpty(),
        "Type=ID 单关根继承任务必须放行");
    check(QuestNpcScope.permits(db, OWNER, inheritsRoot, "Stage_Single", "MOB_SINGLE"),
        "Type=ID 单关根继承应允许根关卡击杀");
    check(!QuestNpcScope.permits(db, OWNER, inheritsRoot, "Stage_Wrong", "MOB_SINGLE"),
        "Type=ID 单关根继承应拒绝错误关卡击杀");

    Value idExplicitEmpty = npcGoal("ID", "MOB_EMPTY", "1", explicitStages(List.of()));
    Rule idEmptyRule = questRule("Q_ID_EMPTY", List.of("Stage_Single"), List.of(idExplicitEmpty));
    check(QuestNpcScope.STAGE.equals(QuestNpcScope.problem(db, OWNER, idEmptyRule)),
        "Type=ID 显式空 ApprovedStages 必须保持拒绝");
  }

  private static Rule questRule(String id, List<String> rootStages, List<Value> goals) {
    Value stageIds = new Value("StageIds", "array", "",
        rootStages.stream().map(s -> leaf("item", "wstring", s)).toList());
    Value npcs = new Value("NpcConditions", "array", "", goals);
    Value complete = new Value("CompleteCondition", "owned", "", List.of(npcs));
    return new Rule(id, "SIDE", 1, new Value("Quest", "owned", "", List.of(stageIds, complete)));
  }

  private static Value npcGoal(String type, String key, String value, Value approvedStages) {
    Value typeLeaf = leaf("Type", "NpcConditionType", type);
    Value keyLeaf = leaf("Key", "wstring", key);
    Value valLeaf = leaf("Value", "uint32", value);
    List<Value> children = approvedStages == null
        ? List.of(typeLeaf, keyLeaf, valLeaf)
        : List.of(typeLeaf, keyLeaf, valLeaf, approvedStages);
    return new Value("item", "Apple::StaticDatabase::Quest::Condition::NpcCondition", "", children);
  }

  private static Value explicitStages(List<String> stages) {
    return new Value(QuestNpcScope.STAGE, "array", "",
        stages.stream().map(s -> leaf("item", "wstring", s)).toList());
  }

  private static Value leaf(String name, String type, String value) {
    return new Value(name, type, value, List.of());
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
