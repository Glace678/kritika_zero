/* 【模块职责】对拍 EnhanceService 与原版 Enhance.lua 全网格强化费用，并回归 settleOutcome 保底计数饱和防护。
 * 【上游入口与下游输出】直接调用 EnhanceService.vanillaEnhanceFee/vanillaLightEnhanceFee/settleOutcome 与 EnhancementPrd。
 * 【线程模型与不变量】纯内存无状态回归测试；普通/神器/宠物费用误差必须精确为 0 金币，失败计数永不回绕为负。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 EnhanceService 费用公式或保底结算后必须重跑本测试确保 0 失配。
 */

package org.jfzr.hardening;

import org.jfzr.balance.EnhanceService;
import org.jfzr.economy.zenith.EnhancementPrd;

public final class L127EnhanceLuaGridTest {
  private static final String[] ALL_GRADES = {
      "LOW", "MIDDLE", "HIGH", "RARE", "RARE1", "RARE2", "RARE3", "LEGENDARY", "MYTH", "HEAVEN"
  };
  private static final String[] LUA_DEFINED_SPECIAL_GRADES = {
      "LOW", "MIDDLE", "HIGH", "RARE", "LEGENDARY", "MYTH", "HEAVEN"
  };
  private static final int[] ARTIFACT_PARTS = {15, 17, 21};
  private static final int[] PET_PARTS = {27, 28, 29, 30, 31, 32};
  private static final double[] LUA_ARTIFACT_ENHANCE = {
      1.0, 1.2, 1.4, 1.5, 1.7, 1.9, 2.0, 2.1, 2.2, 2.4, 2.6, 2.7,
      3.7, 4.9, 6.1, 7.3, 9.5, 11.7, 13.9, 16.1, 18.3, 20.5, 22.7, 24.9, 27.0
  };

  public static void main(String[] args) {
    verifyNormalEquipmentGrid();
    verifyArtifactAndCatalapisGrid();
    verifyPetEquipmentGrid();
    verifyLightEnhanceFee();
    verifyOutOfBoundsCartesianSafety();
    verifySettleOutcomeSaturation();
    System.out.println("PASS: L127EnhanceLuaGridTest (l127-enhance-lua-grid-fee-mismatches=0)");
  }

  private static void verifyNormalEquipmentGrid() {
    int checked = 0;
    int mismatches = 0;
    for (int lv = 1; lv <= 150; lv++) {
      for (int e = 0; e <= 20; e++) {
        for (String grade : ALL_GRADES) {
          int expected = luaNormalFee(lv, grade, e);
          int fee3 = EnhanceService.vanillaEnhanceFee(lv, grade, e);
          int fee4 = EnhanceService.vanillaEnhanceFee(lv, grade, e, 0);
          if (fee3 != expected || fee4 != expected) {
            mismatches++;
          }
          checked++;
        }
      }
    }
    check(checked == 31500, "普通装备核心网格应覆盖 31500 格，实际=" + checked);
    check(mismatches == 0, "普通装备费用存在失配格数=" + mismatches);
  }

  private static void verifyArtifactAndCatalapisGrid() {
    int coreChecked = 0;
    int mismatches = 0;
    for (int lv = 70; lv <= 150; lv++) {
      for (int e = 0; e <= 20; e++) {
        for (String grade : LUA_DEFINED_SPECIAL_GRADES) {
          int expected = luaArtifactFee(grade, e);
          for (int part : ARTIFACT_PARTS) {
            int actual = EnhanceService.vanillaEnhanceFee(lv, grade, e, part);
            if (actual != expected) {
              mismatches++;
            }
          }
          coreChecked++;
        }
      }
    }
    check(coreChecked == 11907, "神器核心网格应覆盖 11907 格，实际=" + coreChecked);
    check(mismatches == 0, "神器/卡塔拉皮斯核心网格费用失配格数=" + mismatches);

    // 验证 +21..+24 查表与 lv <= 69 回退普通装备公式
    for (int part : ARTIFACT_PARTS) {
      for (int e = 21; e <= 24; e++) {
        for (String grade : LUA_DEFINED_SPECIAL_GRADES) {
          int expected = luaArtifactFee(grade, e);
          int actual = EnhanceService.vanillaEnhanceFee(70, grade, e, part);
          check(actual == expected, "神器 +" + e + " 费用不匹配: part=" + part + " grade=" + grade);
        }
      }
      for (int lv : new int[] {-5, 0, 1, 69}) {
        for (int e = 0; e <= 20; e++) {
          int expected = EnhanceService.vanillaEnhanceFee(lv, "LEGENDARY", e);
          int actual = EnhanceService.vanillaEnhanceFee(lv, "LEGENDARY", e, part);
          check(actual == expected, "lv<=69 神器部位必须回退普通分支: lv=" + lv + " e=" + e);
        }
      }
      // 验证 RARE1/RARE2/RARE3 安全回退（不抛异常且与 RARE 档一致）
      for (String rareSub : new String[] {"RARE1", "RARE2", "RARE3"}) {
        int actual = EnhanceService.vanillaEnhanceFee(70, rareSub, 10, part);
        int expected = luaArtifactFee("RARE", 10);
        check(actual == expected, "RARE 子品质安全回退不匹配: " + rareSub);
      }
    }
  }

  private static void verifyPetEquipmentGrid() {
    int mismatches = 0;
    for (int part : PET_PARTS) {
      for (int lv : new int[] {-5, 1, 69, 70, 150, 200}) {
        for (int e = 0; e <= 20; e++) {
          for (String grade : LUA_DEFINED_SPECIAL_GRADES) {
            int expected = luaPetFee(grade, e);
            int actual = EnhanceService.vanillaEnhanceFee(lv, grade, e, part);
            if (actual != expected) {
              mismatches++;
            }
          }
        }
      }
    }
    check(mismatches == 0, "宠物装备(27..32)费用失配格数=" + mismatches);
  }

  private static void verifyLightEnhanceFee() {
    check(EnhanceService.vanillaLightEnhanceFee() == 400L, "GetLightEnhanceFee 必须固定返回 400L");
  }

  private static void verifyOutOfBoundsCartesianSafety() {
    int[] sampleParts = {0, 15, 17, 21, 27, 32};
    String[] sampleGrades = {"LOW", "RARE", "RARE1", "LEGENDARY", "MYTH", "", null};
    for (int part : sampleParts) {
      for (int lv = -5; lv <= 200; lv++) {
        for (int e = -3; e <= 25; e++) {
          for (String grade : sampleGrades) {
            int fee = EnhanceService.vanillaEnhanceFee(lv, grade, e, part);
            check(fee >= 1, "越界输入必须返回正费用: part=" + part + " lv=" + lv + " e=" + e);
          }
        }
      }
    }
    // 神器越界强化阶数 (<0 或 >24) 须回退 artifact_enhance=1.0
    check(
        EnhanceService.vanillaEnhanceFee(70, "LEGENDARY", -3, 15) == 40000,
        "神器 e=-3 应回退 artifact_enhance=1.0");
    check(
        EnhanceService.vanillaEnhanceFee(70, "LEGENDARY", 25, 15) == 40000,
        "神器 e=25 应回退 artifact_enhance=1.0");
  }

  private static void verifySettleOutcomeSaturation() {
    var saturated = EnhanceService.settleOutcome(true, 10, Integer.MAX_VALUE, false, false);
    check(saturated.blessing() == Integer.MAX_VALUE, "misses=MAX_VALUE 失败后必须饱和保持 MAX_VALUE");
    check(saturated.legacyBlessing() == 10, "legacyBlessing 必须保持上限 10");
    check(saturated.nextLevel() == 10, "solo 失败不得掉级");
    double nextChance = EnhancementPrd.profile(10).chance(saturated.blessing());
    check(nextChance == 1.0, "饱和后下次 PRD 概率必须为 1.0 且不抛异常");

    for (int badMisses : new int[] {-1, -42, Integer.MIN_VALUE}) {
      var recovered = EnhanceService.settleOutcome(true, 5, badMisses, false, false);
      check(recovered.blessing() == 1, "负 misses 必须先归零再自增为 1，实际=" + recovered.blessing());
      check(recovered.legacyBlessing() == 1, "负 misses 恢复后 legacyBlessing 应为 1");
      double chance = EnhancementPrd.profile(5).chance(recovered.blessing());
      check(chance > 0.0 && chance <= 1.0, "恢复后 PRD 概率应在 (0,1] 区间");
    }
  }

  private static int luaNormalFee(int lv, String grade, int e) {
    double gradeRate =
        switch (grade) {
          case "LOW" -> 1.0;
          case "MIDDLE" -> 1.2;
          case "HIGH" -> 1.5;
          case "RARE" -> 2.0;
          case "RARE1" -> 2.1;
          case "RARE2" -> 2.3;
          default -> 2.5;
        };
    double sellPrice = (lv >= 65 && !"RARE".equals(grade)) ? Math.floor((19.0 * lv) * 2.5 * 1.2) : 1.0;
    double result =
        sellPrice / 1.2 * gradeRate / 2.5 * (((double) e * e * e) / 5.0 + 10.0) * 0.8 * 0.95 * 0.8 * 0.5;
    return Math.max(1, (int) Math.floor(result));
  }

  private static int luaArtifactFee(String grade, int e) {
    double artifactGrade =
        switch (grade) {
          case "LOW", "MIDDLE" -> 1.0;
          case "HIGH" -> 1.5;
          case "RARE" -> 2.0;
          case "LEGENDARY" -> 2.5;
          default -> 5.0;
        };
    double artifactEnhance = (e >= 1 && e < LUA_ARTIFACT_ENHANCE.length) ? LUA_ARTIFACT_ENHANCE[e] : 1.0;
    return (int) Math.floor(16000.0 * artifactGrade * artifactEnhance);
  }

  private static int luaPetFee(String grade, int e) {
    double petGrade =
        switch (grade) {
          case "LOW", "MIDDLE", "HIGH" -> 1.0;
          case "RARE" -> 2.0;
          case "LEGENDARY" -> 4.0;
          default -> 8.0;
        };
    return (int) Math.floor((8000.0 + 2000.0 * (e + 1)) * petGrade);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
