/* 【模块职责】验证 ReturneeWishlistService.loadFromResourceRoot 对畸形 ReturneeInfo.xml 强校验（Fail-Closed）。
 * 【上游入口与下游输出】独立 main 入口，在临时目录写入合成 XML 并校验合法加载与 9 类负例均抛出 IllegalArgumentException。
 * 【线程模型与不变量】单线程只读写临时目录，不触碰线上数据库或原版资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行 L029ReturneeXmlValidationTest.main 验证全部 10 项 ReturneePolicyAudit 约束。
 */

package org.jfzr.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import org.jfzr.feature.zenith.ReturneeWishlistService;

public final class L029ReturneeXmlValidationTest {
  private L029ReturneeXmlValidationTest() {}

  public static void main(String[] args) throws Exception {
    Path temp = Files.createTempDirectory("l029-returnee-xml-");
    try {
      verifyValidStockStructureAndBounds(temp);
      verifyInvalidBooleans(temp);
      verifyInvalidExpBonusRates(temp);
      verifyInvalidExtraBoxes(temp);
      verifyEmptyAndDuplicateGrades(temp);
      verifyInvalidGradePeriods(temp);
      verifyInvalidGiftsAndCounts(temp);
      verifyStockKeyedStructureAccepted(temp);
      verifyMultipleReturneeInfoRejected(temp);
      verifyDuplicateTagsRejected(temp);
      verifyKeyIdMismatchRejected(temp);
      verifyUnknownGradeInfoChildRejected(temp);
      System.out.println("L029_RETURNEE_XML_VALIDATION_PASSED");
    } finally {
      deleteTree(temp);
    }
  }

  private static void verifyValidStockStructureAndBounds(Path dir) throws Exception {
    String xml = buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "Gift_Returnee_Box", "1")
            + gradeXml("64", "3650", "365", "Gift_Max_01", "10000"));
    var svc = loadXml(dir.resolve("valid_stock"), xml);
    check(svc.policy().enabled(), "enabled must be true");
    check(svc.policy().expBonusRate() == 1.5, "expBonusRate must be 1.5");
    check(svc.policy().extraRewardBoxes() == 2, "extraRewardBoxes must be 2");
    check(svc.policy().grades().size() == 2, "must load 2 unique grades");
    check("Gift_Max_01".equals(svc.policy().grades().get(64).giftItemId()), "grade 64 gift must match");

    String minBounds = buildXml("false", "0.0", "0",
        gradeXml("1", "1", "1", "A", "1"));
    var minSvc = loadXml(dir.resolve("valid_min"), minBounds);
    check(!minSvc.policy().enabled() && minSvc.policy().expBonusRate() == 0.0
        && minSvc.policy().extraRewardBoxes() == 0, "lower bounds must be accepted");

    String maxScalar = buildXml("true", "10.0", "99",
        gradeXml("2", "30", "15", "Gift_Upper_99", "5"));
    var maxSvc = loadXml(dir.resolve("valid_max"), maxScalar);
    check(maxSvc.policy().expBonusRate() == 10.0 && maxSvc.policy().extraRewardBoxes() == 99,
        "upper scalar bounds must be accepted");
  }

  private static void verifyInvalidBooleans(Path dir) throws Exception {
    String grade = gradeXml("1", "14", "30", "Gift_Returnee_Box", "1");
    expectReject(dir, "bool_yes", buildXml("yes", "1.5", "2", grade), "non-boolean 'yes'");
    expectReject(dir, "bool_upper", buildXml("TRUE", "1.5", "2", grade), "uppercase 'TRUE'");
    expectReject(dir, "bool_num", buildXml("1", "1.5", "2", grade), "numeric '1'");
    expectReject(dir, "bool_blank", buildXml("   ", "1.5", "2", grade), "blank boolean");
    String missingAttr = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>""" + grade + "</ReturneeGradeInfos></ReturneeInfo>";
    expectReject(dir, "bool_missing_attr", missingAttr, "missing value attribute on boolean");
  }

  private static void verifyInvalidExpBonusRates(Path dir) throws Exception {
    String grade = gradeXml("1", "14", "30", "Gift_Returnee_Box", "1");
    expectReject(dir, "exp_nan", buildXml("true", "NaN", "2", grade), "NaN exp bonus");
    expectReject(dir, "exp_inf", buildXml("true", "Infinity", "2", grade), "Infinity exp bonus");
    expectReject(dir, "exp_ninf", buildXml("true", "-Infinity", "2", grade), "-Infinity exp bonus");
    expectReject(dir, "exp_neg", buildXml("true", "-0.1", "2", grade), "negative exp bonus");
    expectReject(dir, "exp_high", buildXml("true", "10.01", "2", grade), "exp bonus > 10.0");
    expectReject(dir, "exp_text", buildXml("true", "abc", "2", grade), "non-numeric exp bonus");
  }

  private static void verifyInvalidExtraBoxes(Path dir) throws Exception {
    String grade = gradeXml("1", "14", "30", "Gift_Returnee_Box", "1");
    expectReject(dir, "box_neg", buildXml("true", "1.5", "-1", grade), "negative extra boxes");
    expectReject(dir, "box_high", buildXml("true", "1.5", "100", grade), "extra boxes > 99");
    expectReject(dir, "box_plus", buildXml("true", "1.5", "+2", grade), "noncanonical +2 boxes");
  }

  private static void verifyEmptyAndDuplicateGrades(Path dir) throws Exception {
    expectReject(dir, "empty_grades", buildXml("true", "1.5", "2", ""), "empty ReturneeGradeInfos");
    String dup = gradeXml("1", "14", "30", "Gift_A", "1")
        + gradeXml("1", "30", "30", "Gift_B", "2");
    expectReject(dir, "dup_grade", buildXml("true", "1.5", "2", dup), "duplicate grade Id");
    expectReject(dir, "id_zero", buildXml("true", "1.5", "2",
        gradeXml("0", "14", "30", "Gift_A", "1")), "grade Id 0");
    expectReject(dir, "id_high", buildXml("true", "1.5", "2",
        gradeXml("65", "14", "30", "Gift_A", "1")), "grade Id 65");
  }

  private static void verifyInvalidGradePeriods(Path dir) throws Exception {
    expectReject(dir, "period_zero", buildXml("true", "1.5", "2",
        gradeXml("1", "0", "30", "Gift_A", "1")), "ReturneePeriod 0");
    expectReject(dir, "period_neg", buildXml("true", "1.5", "2",
        gradeXml("1", "-7", "30", "Gift_A", "1")), "negative ReturneePeriod");
    expectReject(dir, "period_high", buildXml("true", "1.5", "2",
        gradeXml("1", "3651", "30", "Gift_A", "1")), "ReturneePeriod > 3650");
    expectReject(dir, "pref_zero", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "0", "Gift_A", "1")), "ReturneePreferentialDate 0");
    expectReject(dir, "pref_neg", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "-1", "Gift_A", "1")), "negative ReturneePreferentialDate");
    expectReject(dir, "pref_high", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "366", "Gift_A", "1")), "ReturneePreferentialDate > 365");
  }

  private static void verifyInvalidGiftsAndCounts(Path dir) throws Exception {
    expectReject(dir, "gift_empty", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "", "1")), "empty ReturneeGift");
    expectReject(dir, "gift_bad_char", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "Gift-Bad!", "1")), "illegal chars in ReturneeGift");
    expectReject(dir, "gift_too_long", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "A".repeat(161), "1")), "ReturneeGift > 160 chars");
    String missingGiftAttr = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos><item><value>
            <Id value="1"/><ReturneePeriod value="14"/><ReturneePreferentialDate value="30"/>
            <ReturneeGift/><ReturneeGiftValue value="1"/>
          </value></item></ReturneeGradeInfos>
        </ReturneeInfo>""";
    expectReject(dir, "gift_missing_attr", missingGiftAttr, "missing value attr on ReturneeGift");
    expectReject(dir, "count_zero", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "Gift_A", "0")), "ReturneeGiftValue 0");
    expectReject(dir, "count_neg", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "Gift_A", "-3")), "negative ReturneeGiftValue");
    expectReject(dir, "count_high", buildXml("true", "1.5", "2",
        gradeXml("1", "14", "30", "Gift_A", "10001")), "ReturneeGiftValue > 10000");
  }

  private static void verifyStockKeyedStructureAccepted(Path dir) throws Exception {
    String stockXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <allm>
          <ReturneeInfo>
            <IsEnableReturneeSystem value="true"/>
            <ExpBonusRateForReturnee value="0.2"/>
            <RewardItemCountForReturnee value="2"/>
            <ReturneeGradeInfos>
              <!-- stock comment inside ReturneeGradeInfos must be ignored -->
              <item>
                <key value="1"/>
                <value>
                  <Id value="1"/>
                  <ReturneePeriod value="28"/>
                  <ReturneePreferentialDate value="14"/>
                  <ReturneeGift value="Returnee_Welcome_Box"/>
                  <ReturneeGiftValue value="1"/>
                </value>
              </item>
            </ReturneeGradeInfos>
          </ReturneeInfo>
        </allm>
        """;
    var svc = loadXml(dir.resolve("valid_stock_keyed"), stockXml);
    check(svc.policy().enabled(), "stock keyed enabled must be true");
    check(svc.policy().grades().size() == 1, "stock keyed must load 1 grade");
    check(svc.policy().grades().get(1).absentDays() == 28, "stock keyed absentDays must be 28");
  }

  private static void verifyMultipleReturneeInfoRejected(Path dir) throws Exception {
    String grade = gradeXml("1", "14", "30", "Gift_A", "1");
    String block = """
          <ReturneeInfo>
            <IsEnableReturneeSystem value="true"/>
            <ExpBonusRateForReturnee value="1.5"/>
            <RewardItemCountForReturnee value="2"/>
            <ReturneeGradeInfos>%s</ReturneeGradeInfos>
          </ReturneeInfo>""".formatted(grade);
    String multiRoot = "<?xml version=\"1.0\" encoding=\"UTF-8\"?><allm>" + block + block + "</allm>";
    expectReject(dir, "multi_returnee_info", multiRoot, "multiple <ReturneeInfo> blocks");
    expectReject(dir, "zero_returnee_info",
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?><allm/>", "zero <ReturneeInfo> blocks");
  }

  private static void verifyDuplicateTagsRejected(Path dir) throws Exception {
    String grade = gradeXml("1", "14", "30", "Gift_A", "1");
    String dupTopScalar = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <IsEnableReturneeSystem value="false"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>%s</ReturneeGradeInfos>
        </ReturneeInfo>""".formatted(grade);
    expectReject(dir, "dup_top_scalar", dupTopScalar, "duplicate top-level scalar tag");

    String dupGradeScalar = """
        <item><value>
          <Id value="1"/><Id value="1"/>
          <ReturneePeriod value="14"/><ReturneePreferentialDate value="30"/>
          <ReturneeGift value="Gift_A"/><ReturneeGiftValue value="1"/>
        </value></item>""";
    expectReject(dir, "dup_grade_scalar", buildXml("true", "1.5", "2", dupGradeScalar),
        "duplicate grade scalar tag");

    String dupKey = """
        <item>
          <key value="1"/><key value="1"/>
          <value>
            <Id value="1"/><ReturneePeriod value="14"/><ReturneePreferentialDate value="30"/>
            <ReturneeGift value="Gift_A"/><ReturneeGiftValue value="1"/>
          </value>
        </item>""";
    expectReject(dir, "dup_key_tag", buildXml("true", "1.5", "2", dupKey),
        "duplicate <key> tag in <item>");

    String dupGradeInfos = """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="true"/>
          <ExpBonusRateForReturnee value="1.5"/>
          <RewardItemCountForReturnee value="2"/>
          <ReturneeGradeInfos>%s</ReturneeGradeInfos>
          <ReturneeGradeInfos>%s</ReturneeGradeInfos>
        </ReturneeInfo>""".formatted(grade, grade);
    expectReject(dir, "dup_grade_infos", dupGradeInfos, "duplicate <ReturneeGradeInfos> tag");
  }

  private static void verifyKeyIdMismatchRejected(Path dir) throws Exception {
    String mismatched = """
        <item>
          <key value="2"/>
          <value>
            <Id value="1"/><ReturneePeriod value="14"/><ReturneePreferentialDate value="30"/>
            <ReturneeGift value="Gift_A"/><ReturneeGiftValue value="1"/>
          </value>
        </item>""";
    expectReject(dir, "key_id_mismatch", buildXml("true", "1.5", "2", mismatched),
        "<key> not equal to <value>/<Id>");

    String invalidKey = """
        <item>
          <key value="0"/>
          <value>
            <Id value="1"/><ReturneePeriod value="14"/><ReturneePreferentialDate value="30"/>
            <ReturneeGift value="Gift_A"/><ReturneeGiftValue value="1"/>
          </value>
        </item>""";
    expectReject(dir, "key_out_of_bounds", buildXml("true", "1.5", "2", invalidKey),
        "out-of-bounds <key>");
  }

  private static void verifyUnknownGradeInfoChildRejected(Path dir) throws Exception {
    String withUnknown = gradeXml("1", "14", "30", "Gift_A", "1") + "<extra value=\"99\"/>";
    expectReject(dir, "unknown_grade_child", buildXml("true", "1.5", "2", withUnknown),
        "unknown child element in <ReturneeGradeInfos>");
  }

  private static String buildXml(String enabled, String exp, String boxes, String grades) {
    return """
        <?xml version="1.0" encoding="UTF-8"?>
        <ReturneeInfo>
          <IsEnableReturneeSystem value="%s"/>
          <ExpBonusRateForReturnee value="%s"/>
          <RewardItemCountForReturnee value="%s"/>
          <ReturneeGradeInfos>
            %s
          </ReturneeGradeInfos>
        </ReturneeInfo>
        """.formatted(enabled, exp, boxes, grades);
  }

  private static String gradeXml(
      String id, String period, String prefDate, String gift, String giftCount) {
    return """
        <item>
          <value>
            <Id value="%s"/>
            <ReturneePeriod value="%s"/>
            <ReturneePreferentialDate value="%s"/>
            <ReturneeGift value="%s"/>
            <ReturneeGiftValue value="%s"/>
          </value>
        </item>
        """.formatted(id, period, prefDate, gift, giftCount);
  }

  private static ReturneeWishlistService loadXml(Path resRoot, String xml) throws Exception {
    Path dbDir = Files.createDirectories(resRoot.resolve("Common/Database"));
    Files.writeString(dbDir.resolve("ReturneeInfo.xml"), xml);
    return ReturneeWishlistService.loadFromResourceRoot(resRoot);
  }

  private static void expectReject(Path dir, String name, String xml, String reason)
      throws Exception {
    Path resRoot = dir.resolve(name);
    try {
      loadXml(resRoot, xml);
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException for " + reason);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAILED: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
