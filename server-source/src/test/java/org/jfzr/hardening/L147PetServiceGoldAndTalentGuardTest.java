/* 【模块职责】定向回归验证 PetAndServantLifecycleService 5 个实例版进化/改造方法的金币原子扣减与回滚，以及 setPetTalent 的长度上限和远征互斥护栏。
 * 【上游入口与下游输出】直接调用 PetAndServantLifecycleService 实例方法，在独立临时 SQLite 库中核对 game_character.gold、character_inventory 与宠物改造状态。
 * 【线程模型与不变量】金币或材料任一不足、缺列或角色已软删时必须失败关闭并完整回滚；goldCost=0 时不得访问 game_character.gold；远征中（含 pet_serial=0）与超长天赋禁止写入。
 * 【安全修改指南（供人类与轻量 AI 阅读）】仅使用临时 SQLite 文件，修改后通过 javac/java 直接运行本类及 PetAndServantLifecycleRegression、P12PetTransformBridgeRegression 验证。 */

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.MaterialCost;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;

public final class L147PetServiceGoldAndTalentGuardTest {
  private static final long CHAR_A = 2001L;
  private static final long CHAR_DELETED = 2002L;
  private static final long PET_1 = 910001L;
  private static final long PET_2 = 910002L;
  private static final String EVOLVE_MAT = "Pet_Evolve_Stone_L147";
  private static final String SHAPE_MAT = "Pet_Shape_Scroll_L147";
  private static final String RESTORE_MAT = "Pet_Restore_Scroll_L147";
  private static final String TRANSFER_MAT = "Pet_Transfer_Stone_L147";
  private static final String REROLL_MAT = "Pet_Reroll_Stone_L147";
  private static final int MAX_TALENT_LEN = 32;

  private L147PetServiceGoldAndTalentGuardTest() {}

  public static void main(String[] args) throws Exception {
    verifyPositiveGoldDeductionAndRollback();
    verifyPureGoldWithoutMaterialRules();
    verifyZeroCostUnauthorizedFailClosed();
    verifyZeroGoldCostSkipsGoldColumn();
    verifyMissingGoldColumnAndSoftDeletedFailClosed();
    verifySetPetTalentGuards();
    System.out.println("PASS: L147PetServiceGoldAndTalentGuardTest");
  }

  private static void verifyPositiveGoldDeductionAndRollback() throws Exception {
    withTempDb("l147-gold-positive-", db -> {
      initTables(db, true);
      insertCharacter(db, CHAR_A, 7001L, 1000L, null);
      PetAndServantLifecycleService svc = newService(db, positiveGoldRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      svc.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_B", 50, 100, "Shape_Base_B");
      svc.addExperience(CHAR_A, PET_1, 150L);
      svc.setPetTalent(CHAR_A, PET_1, "Talent_Alpha");

      verifyEvolveGold(db, svc);
      verifyChangeAndRestoreShapeGold(db, svc);
      verifyTransferTalentGold(db, svc);
      verifyRerollStatusPercentageGold(db, svc);
    });
  }

  private static void verifyEvolveGold(Database db, PetAndServantLifecycleService svc)
      throws Exception {
    // 金币不足时拒绝并保留材料与进化阶段
    setGold(db, CHAR_A, 499L);
    insertMaterial(db, CHAR_A, 0, EVOLVE_MAT, 3);
    expectFailure(
        () -> svc.evolvePet(CHAR_A, PET_1, "Shape_Evolved_A"),
        Reason.EVOLVE_REQUIREMENT_NOT_MET,
        "evolvePet 金币不足应抛 EVOLVE_REQUIREMENT_NOT_MET");
    require(getGold(db, CHAR_A) == 499L, "evolvePet 失败后金币不得扣减");
    require(countMaterial(db, CHAR_A, EVOLVE_MAT) == 3, "evolvePet 失败后材料不得扣减");
    require(svc.getPet(CHAR_A, PET_1).orElseThrow().evolveStage() == 0, "进化阶段应保持 0");

    // 金币充足但材料不足时，金币也必须完整回滚
    setGold(db, CHAR_A, 600L);
    deleteMaterial(db, CHAR_A, EVOLVE_MAT);
    expectFailure(
        () -> svc.evolvePet(CHAR_A, PET_1, "Shape_Evolved_A"),
        Reason.INSUFFICIENT_ITEM,
        "evolvePet 材料不足应抛 INSUFFICIENT_ITEM");
    require(getGold(db, CHAR_A) == 600L, "evolvePet 材料不足时已扣金币必须回滚");

    // 金币与材料都充足时原子扣减
    insertMaterial(db, CHAR_A, 1, EVOLVE_MAT, 2);
    PetInstance evolved = svc.evolvePet(CHAR_A, PET_1, "Shape_Evolved_A");
    require(evolved.evolveStage() == 1, "evolvePet 成功后阶段应为 1");
    require(getGold(db, CHAR_A) == 100L, "evolvePet 应扣减 500 金币");
    require(countMaterial(db, CHAR_A, EVOLVE_MAT) == 0, "evolvePet 应扣减 2 个进化材料");
  }

  private static void verifyChangeAndRestoreShapeGold(
      Database db, PetAndServantLifecycleService svc) throws Exception {
    // 换形：金币不足回滚
    setGold(db, CHAR_A, 199L);
    insertMaterial(db, CHAR_A, 2, SHAPE_MAT, 1);
    expectFailure(
        () -> svc.changePetShape(CHAR_A, PET_1, "Shape_New_A"),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "changePetShape 金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
    require(getGold(db, CHAR_A) == 199L, "changePetShape 失败后金币不变");
    require(countMaterial(db, CHAR_A, SHAPE_MAT) == 1, "changePetShape 失败后材料不变");

    // 换形：成功扣 200 金币
    setGold(db, CHAR_A, 250L);
    PetInstance changed = svc.changePetShape(CHAR_A, PET_1, "Shape_New_A");
    require("Shape_New_A".equals(changed.shapeId()), "changePetShape 应更新外观");
    require(getGold(db, CHAR_A) == 50L, "changePetShape 应扣减 200 金币");
    require(countMaterial(db, CHAR_A, SHAPE_MAT) == 0, "changePetShape 应扣减材料");

    // 恢复原形：金币不足回滚
    setGold(db, CHAR_A, 149L);
    insertMaterial(db, CHAR_A, 3, RESTORE_MAT, 1);
    expectFailure(
        () -> svc.restorePetShape(CHAR_A, PET_1),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "restorePetShape 金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
    require(getGold(db, CHAR_A) == 149L, "restorePetShape 失败后金币不变");
    require(countMaterial(db, CHAR_A, RESTORE_MAT) == 1, "restorePetShape 失败后材料不变");

    // 恢复原形：成功扣 150 金币
    setGold(db, CHAR_A, 200L);
    PetInstance restored = svc.restorePetShape(CHAR_A, PET_1);
    require("Shape_Evolved_A".equals(restored.shapeId()), "restorePetShape 应恢复原形");
    require(getGold(db, CHAR_A) == 50L, "restorePetShape 应扣减 150 金币");
    require(countMaterial(db, CHAR_A, RESTORE_MAT) == 0, "restorePetShape 应扣减材料");
  }

  private static void verifyTransferTalentGold(Database db, PetAndServantLifecycleService svc)
      throws Exception {
    setGold(db, CHAR_A, 299L);
    insertMaterial(db, CHAR_A, 4, TRANSFER_MAT, 1);
    expectFailure(
        () -> svc.transferPetTalent(CHAR_A, PET_1, PET_2),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "transferPetTalent 金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
    require(getGold(db, CHAR_A) == 299L, "transferPetTalent 失败后金币不变");
    require(countMaterial(db, CHAR_A, TRANSFER_MAT) == 1, "transferPetTalent 失败后材料不变");
    require("Talent_Alpha".equals(svc.getPet(CHAR_A, PET_1).orElseThrow().talentData()), "源天赋不变");
    require("".equals(svc.getPet(CHAR_A, PET_2).orElseThrow().talentData()), "目标天赋不变");

    setGold(db, CHAR_A, 350L);
    PetInstance target = svc.transferPetTalent(CHAR_A, PET_1, PET_2);
    require("Talent_Alpha".equals(target.talentData()), "transferPetTalent 应转移天赋到目标宠物");
    require("".equals(svc.getPet(CHAR_A, PET_1).orElseThrow().talentData()), "源宠物天赋应清空");
    require(getGold(db, CHAR_A) == 50L, "transferPetTalent 应扣减 300 金币");
    require(countMaterial(db, CHAR_A, TRANSFER_MAT) == 0, "transferPetTalent 应扣减材料");
  }

  private static void verifyRerollStatusPercentageGold(
      Database db, PetAndServantLifecycleService svc) throws Exception {
    setGold(db, CHAR_A, 249L);
    insertMaterial(db, CHAR_A, 5, REROLL_MAT, 1);
    expectFailure(
        () -> svc.changePetStatusPercentage(CHAR_A, PET_2, 125),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "changePetStatusPercentage 金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
    require(getGold(db, CHAR_A) == 249L, "changePetStatusPercentage 失败后金币不变");
    require(countMaterial(db, CHAR_A, REROLL_MAT) == 1, "changePetStatusPercentage 失败后材料不变");
    require(svc.getPet(CHAR_A, PET_2).orElseThrow().statusPercentage() == 100, "属性百分比不变");

    setGold(db, CHAR_A, 250L);
    PetInstance rerolled = svc.changePetStatusPercentage(CHAR_A, PET_2, 125);
    require(rerolled.statusPercentage() == 125, "changePetStatusPercentage 应更新属性百分比");
    require(getGold(db, CHAR_A) == 0L, "changePetStatusPercentage 应扣减 250 金币");
    require(countMaterial(db, CHAR_A, REROLL_MAT) == 0, "changePetStatusPercentage 应扣减材料");
  }

  private static void verifyPureGoldWithoutMaterialRules() throws Exception {
    withTempDb("l147-pure-gold-", db -> {
      initTables(db, true);
      insertCharacter(db, CHAR_A, 7001L, 0L, null);
      PetAndServantLifecycleService svc = newService(db, pureGoldRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      svc.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_B", 50, 100, "Shape_Base_B");
      svc.setPetTalent(CHAR_A, PET_1, "Talent_PureGold");

      // 换形：纯金币无材料，金币不足拒绝且无副作用，充足时扣减成功
      setGold(db, CHAR_A, 199L);
      expectFailure(
          () -> svc.changePetShape(CHAR_A, PET_1, "Shape_PureGold"),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "纯金币换形金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
      require(getGold(db, CHAR_A) == 199L, "纯金币换形失败后金币不变");
      require("Shape_Base_A".equals(svc.getPet(CHAR_A, PET_1).orElseThrow().shapeId()), "外观不变");

      setGold(db, CHAR_A, 250L);
      PetInstance changed = svc.changePetShape(CHAR_A, PET_1, "Shape_PureGold");
      require("Shape_PureGold".equals(changed.shapeId()), "纯金币无材料换形应放行");
      require(getGold(db, CHAR_A) == 50L, "纯金币换形应扣减 200 金币");

      // 恢复原形：纯金币无材料
      setGold(db, CHAR_A, 149L);
      expectFailure(
          () -> svc.restorePetShape(CHAR_A, PET_1),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "纯金币恢复原形金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
      require(getGold(db, CHAR_A) == 149L, "纯金币恢复原形失败后金币不变");

      setGold(db, CHAR_A, 200L);
      PetInstance restored = svc.restorePetShape(CHAR_A, PET_1);
      require("Shape_Base_A".equals(restored.shapeId()), "纯金币无材料恢复原形应放行");
      require(getGold(db, CHAR_A) == 50L, "纯金币恢复原形应扣减 150 金币");

      // 转移天赋：纯金币无材料
      setGold(db, CHAR_A, 299L);
      expectFailure(
          () -> svc.transferPetTalent(CHAR_A, PET_1, PET_2),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "纯金币转移天赋金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
      require(getGold(db, CHAR_A) == 299L, "纯金币转移天赋失败后金币不变");
      require("Talent_PureGold".equals(svc.getPet(CHAR_A, PET_1).orElseThrow().talentData()), "源天赋不变");

      setGold(db, CHAR_A, 350L);
      PetInstance transferred = svc.transferPetTalent(CHAR_A, PET_1, PET_2);
      require("Talent_PureGold".equals(transferred.talentData()), "纯金币无材料转移天赋应放行");
      require(getGold(db, CHAR_A) == 50L, "纯金币转移天赋应扣减 300 金币");

      // 洗属性百分比：纯金币无材料
      setGold(db, CHAR_A, 249L);
      expectFailure(
          () -> svc.changePetStatusPercentage(CHAR_A, PET_2, 130),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "纯金币洗百分比金币不足应抛 TRANSFORM_REQUIREMENT_NOT_MET");
      require(getGold(db, CHAR_A) == 249L, "纯金币洗百分比失败后金币不变");
      require(svc.getPet(CHAR_A, PET_2).orElseThrow().statusPercentage() == 100, "百分比不变");

      setGold(db, CHAR_A, 250L);
      PetInstance rerolled = svc.changePetStatusPercentage(CHAR_A, PET_2, 130);
      require(rerolled.statusPercentage() == 130, "纯金币无材料洗百分比应放行");
      require(getGold(db, CHAR_A) == 0L, "纯金币洗百分比应扣减 250 金币");
    });
  }

  private static void verifyZeroCostUnauthorizedFailClosed() throws Exception {
    withTempDb("l147-zero-unauthorized-", db -> {
      // 不建 gold 列，验证未授权全零规则在触碰 game_character.gold 前即失败关闭
      initTables(db, false);
      insertCharacterNoGold(db, CHAR_A, 7001L, null);
      PetAndServantLifecycleService svc = newService(db, zeroCostUnauthorizedRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      svc.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_B", 50, 100, "Shape_Base_B");
      svc.setPetTalent(CHAR_A, PET_1, "Talent_Unauthorized");

      // 构造已换形状态以覆盖 restorePetShape 的未授权校验路径
      try (Connection conn = db.open();
          PreparedStatement ps =
              conn.prepareStatement(
                  "UPDATE p19_pet_instance SET shape_id = ? WHERE pet_serial = ?")) {
        ps.setString(1, "Shape_Other");
        ps.setLong(2, PET_2);
        ps.executeUpdate();
      }

      expectFailure(
          () -> svc.changePetShape(CHAR_A, PET_1, "Shape_New"),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "未授权全零 changePetShape 应失败关闭");
      expectFailure(
          () -> svc.restorePetShape(CHAR_A, PET_2),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "未授权全零 restorePetShape 应失败关闭");
      expectFailure(
          () -> svc.transferPetTalent(CHAR_A, PET_1, PET_2),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "未授权全零 transferPetTalent 应失败关闭");
      expectFailure(
          () -> svc.reidentifyPet(CHAR_A, PET_1, "Talent_New"),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "未授权全零 reidentifyPet 应失败关闭");
      expectFailure(
          () -> svc.changePetStatusPercentage(CHAR_A, PET_1, 120),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "未授权全零 changePetStatusPercentage 应失败关闭");
    });
  }

  private static void verifyZeroGoldCostSkipsGoldColumn() throws Exception {
    withTempDb("l147-gold-zero-", db -> {
      initTables(db, false);
      insertCharacterNoGold(db, CHAR_A, 7001L, null);
      PetAndServantLifecycleService svc = newService(db, zeroGoldRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      svc.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_B", 50, 100, "Shape_Base_B");
      svc.addExperience(CHAR_A, PET_1, 150L);
      svc.setPetTalent(CHAR_A, PET_1, "Talent_Zero");
      insertMaterial(db, CHAR_A, 0, EVOLVE_MAT, 2);

      require(svc.evolvePet(CHAR_A, PET_1).evolveStage() == 1, "goldCost=0 进化应跳过 gold 列");
      require("Shape_Z".equals(svc.changePetShape(CHAR_A, PET_1, "Shape_Z").shapeId()), "goldCost=0 换形通过");
      require("Shape_Base_A".equals(svc.restorePetShape(CHAR_A, PET_1).shapeId()), "goldCost=0 恢复原形通过");
      require("Talent_Zero".equals(svc.transferPetTalent(CHAR_A, PET_1, PET_2).talentData()), "goldCost=0 转移天赋通过");
      require(svc.changePetStatusPercentage(CHAR_A, PET_2, 110).statusPercentage() == 110, "goldCost=0 洗百分比通过");
    });
  }

  private static void verifyMissingGoldColumnAndSoftDeletedFailClosed() throws Exception {
    // 缺少 gold 列且配置正金币成本 -> 失败关闭
    withTempDb("l147-no-gold-col-", db -> {
      initTables(db, false);
      insertCharacterNoGold(db, CHAR_A, 7001L, null);
      PetAndServantLifecycleService svc = newService(db, positiveGoldRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      svc.addExperience(CHAR_A, PET_1, 150L);
      insertMaterial(db, CHAR_A, 0, EVOLVE_MAT, 2);
      insertMaterial(db, CHAR_A, 1, SHAPE_MAT, 1);

      expectFailure(
          () -> svc.evolvePet(CHAR_A, PET_1),
          Reason.EVOLVE_REQUIREMENT_NOT_MET,
          "缺少 gold 列时正金币进化必须失败关闭");
      expectFailure(
          () -> svc.changePetShape(CHAR_A, PET_1, "Shape_Fail"),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "缺少 gold 列时正金币换形必须失败关闭");
      require(countMaterial(db, CHAR_A, EVOLVE_MAT) == 2, "缺列失败后进化材料不变");
      require(countMaterial(db, CHAR_A, SHAPE_MAT) == 1, "缺列失败后换形材料不变");
    });

    // 角色已软删（delete_at IS NOT NULL）-> 失败关闭
    withTempDb("l147-soft-deleted-", db -> {
      initTables(db, true);
      insertCharacter(db, CHAR_DELETED, 7002L, 99999L, "2026-01-01T00:00:00Z");
      PetAndServantLifecycleService svc = newService(db, positiveGoldRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_DELETED, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      insertMaterial(db, CHAR_DELETED, 0, REROLL_MAT, 1);

      expectFailure(
          () -> svc.changePetStatusPercentage(CHAR_DELETED, PET_1, 120),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "软删角色正金币改造必须失败关闭");
      require(getGold(db, CHAR_DELETED) == 99999L, "软删角色金币不得扣减");
      require(countMaterial(db, CHAR_DELETED, REROLL_MAT) == 1, "软删角色材料不得扣减");
    });
  }

  private static void verifySetPetTalentGuards() throws Exception {
    withTempDb("l147-talent-guard-", db -> {
      initTables(db, true);
      insertCharacter(db, CHAR_A, 7001L, 1000L, null);
      PetAndServantLifecycleService svc = newService(db, positiveGoldRules());
      PetAndServantLifecycleService.ensureSchema(db);

      svc.hatchOrAdoptPet(CHAR_A, PET_1, "Pet_Wolf_A", 50, 100, "Shape_Base_A");
      svc.hatchOrAdoptPet(CHAR_A, PET_2, "Pet_Fox_B", 50, 100, "Shape_Base_B");

      // 合法边界长度（含首尾空格 trim 后等于上限）允许写入
      String exactMax = "T".repeat(MAX_TALENT_LEN);
      PetInstance updated = svc.setPetTalent(CHAR_A, PET_1, "  " + exactMax + "  ");
      require(exactMax.equals(updated.talentData()), "trim 后恰好等于上限应允许写入");

      // 超长天赋拒绝且原值不受影响
      String tooLong = "X".repeat(MAX_TALENT_LEN + 1);
      expectFailure(
          () -> svc.setPetTalent(CHAR_A, PET_1, tooLong),
          Reason.INVALID_ARGUMENT,
          "超过 maxTalentDataLength 应抛 INVALID_ARGUMENT");
      require(exactMax.equals(svc.getPet(CHAR_A, PET_1).orElseThrow().talentData()), "超长失败后原天赋不变");

      // 空串与 null 用于清空天赋
      require("".equals(svc.setPetTalent(CHAR_A, PET_1, "   ").talentData()), "空白串应清空天赋");
      svc.setPetTalent(CHAR_A, PET_1, "Talent_Valid");
      require("".equals(svc.setPetTalent(CHAR_A, PET_1, null).talentData()), "null 应清空天赋");

      // 正数 pet_serial 远征绑定拒绝写入
      createExploreBindingTable(db);
      insertExploreBinding(db, CHAR_A, "Pet_Other", PET_1);
      expectFailure(
          () -> svc.setPetTalent(CHAR_A, PET_1, "Talent_Blocked_Serial"),
          Reason.PET_ON_EXPEDITION,
          "正数 pet_serial 远征中应拒绝 setPetTalent");
      require("".equals(svc.getPet(CHAR_A, PET_1).orElseThrow().talentData()), "远征拒绝后天赋不变");

      // 图鉴 pet_serial = 0（按 owner + pet_id 绑定）远征拒绝写入
      insertExploreBinding(db, CHAR_A, "Pet_Fox_B", 0L);
      expectFailure(
          () -> svc.setPetTalent(CHAR_A, PET_2, "Talent_Blocked_Catalog"),
          Reason.PET_ON_EXPEDITION,
          "图鉴 pet_serial=0 远征中应拒绝 setPetTalent");
      require("".equals(svc.getPet(CHAR_A, PET_2).orElseThrow().talentData()), "图鉴远征拒绝后天赋不变");
    });
  }

  private static LifecycleRules positiveGoldRules() {
    TransformRules tr =
        new TransformRules(
            50,
            150,
            100,
            MAX_TALENT_LEN,
            Optional.of(new MaterialCost(SHAPE_MAT, 1)),
            Optional.of(new MaterialCost(RESTORE_MAT, 1)),
            Optional.of(new MaterialCost(TRANSFER_MAT, 1)),
            Optional.empty(),
            Optional.of(new MaterialCost(REROLL_MAT, 1)),
            300L,
            200L,
            150L,
            250L);
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        60,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_MAT, 2, 500L)),
        tr);
  }

  private static LifecycleRules pureGoldRules() {
    TransformRules tr =
        new TransformRules(
            50,
            150,
            100,
            MAX_TALENT_LEN,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            300L,
            200L,
            150L,
            250L);
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        60,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_MAT, 2, 0L)),
        tr);
  }

  private static LifecycleRules zeroCostUnauthorizedRules() {
    TransformRules tr =
        new TransformRules(
            50,
            150,
            100,
            MAX_TALENT_LEN,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            0L,
            0L,
            0L,
            0L);
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        60,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_MAT, 2, 0L)),
        tr);
  }

  private static LifecycleRules zeroGoldRules() {
    TransformRules tr =
        new TransformRules(
                50,
                150,
                100,
                MAX_TALENT_LEN,
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                0L,
                0L,
                0L,
                0L)
            .withZeroCostAllowed(true);
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        60,
        2,
        Map.of(1, new EvolveRule(1, 2, EVOLVE_MAT, 2, 0L)),
        tr);
  }

  private static PetAndServantLifecycleService newService(Database db, LifecycleRules rules) {
    Clock clock = Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);
    return new PetAndServantLifecycleService(db, rules, clock, (conn, cid, sid, serial) -> false);
  }

  private static void initTables(Database db, boolean withGoldColumn) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      String goldDef = withGoldColumn ? ", gold INTEGER NOT NULL DEFAULT 0" : "";
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character ("
              + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, delete_at TEXT"
              + goldDef
              + ")");
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_key INTEGER NOT NULL DEFAULT 0,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL DEFAULT 0,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL,
            item_row_id INTEGER NOT NULL DEFAULT 0,
            grade TEXT NOT NULL DEFAULT 'LOW',
            durability REAL NOT NULL DEFAULT 100.0,
            stack_count INTEGER NOT NULL,
            equipped INTEGER NOT NULL DEFAULT 0,
            tab INTEGER NOT NULL DEFAULT 0
          )
          """);
    }
  }

  private static void createExploreBindingTable(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE IF NOT EXISTS p9_explore_pet_binding (
            owner INTEGER NOT NULL,
            pet_id TEXT NOT NULL,
            pet_serial INTEGER NOT NULL
          )
          """);
    }
  }

  private static void insertExploreBinding(
      Database db, long owner, String petId, long petSerial) throws Exception {
    String sql = "INSERT INTO p9_explore_pet_binding (owner, pet_id, pet_serial) VALUES (?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setString(2, petId);
      ps.setLong(3, petSerial);
      ps.executeUpdate();
    }
  }

  private static void insertCharacter(
      Database db, long id, long accountId, long gold, String deleteAt) throws Exception {
    String sql = "INSERT INTO game_character (id, account_id, delete_at, gold) VALUES (?, ?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, accountId);
      ps.setString(3, deleteAt);
      ps.setLong(4, gold);
      ps.executeUpdate();
    }
  }

  private static void insertCharacterNoGold(
      Database db, long id, long accountId, String deleteAt) throws Exception {
    String sql = "INSERT INTO game_character (id, account_id, delete_at) VALUES (?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, id);
      ps.setLong(2, accountId);
      ps.setString(3, deleteAt);
      ps.executeUpdate();
    }
  }

  private static void setGold(Database db, long charId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setLong(2, charId);
      ps.executeUpdate();
    }
  }

  private static long getGold(Database db, long charId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setLong(1, charId);
      try (ResultSet rs = ps.executeQuery()) {
        require(rs.next(), "character row must exist: " + charId);
        return rs.getLong(1);
      }
    }
  }

  private static void insertMaterial(
      Database db, long charId, int slot, String itemId, int count) throws Exception {
    String sql =
        """
        INSERT INTO character_inventory (character_id, slot_index, item_id, stack_count, equipped, tab)
        VALUES (?, ?, ?, ?, 0, ?)
        """;
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setInt(2, slot);
      ps.setString(3, itemId);
      ps.setInt(4, count);
      ps.setInt(5, PetAndServantLifecycleService.PET_MATERIAL_TAB);
      ps.executeUpdate();
    }
  }

  private static void deleteMaterial(Database db, long charId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "DELETE FROM character_inventory WHERE character_id = ? AND item_id = ?")) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      ps.executeUpdate();
    }
  }

  private static int countMaterial(Database db, long charId, String itemId) throws Exception {
    String sql =
        "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
            + "WHERE character_id = ? AND item_id = ? AND equipped = 0";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, charId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  @FunctionalInterface
  private interface DbConsumer {
    void accept(Database db) throws Exception;
  }

  private static void withTempDb(String prefix, DbConsumer consumer) throws Exception {
    Path dbFile = Files.createTempFile(prefix, ".db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      consumer.accept(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void expectFailure(Runnable action, Reason expected, String msg) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == expected,
          msg + " (expected=" + expected + ", actual=" + ex.reason() + ", message=" + ex.getMessage() + ")");
      return;
    }
    throw new AssertionError("Expected LifecycleException(" + expected + "): " + msg);
  }

  private static void require(boolean condition, String msg) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + msg);
    }
  }
}
