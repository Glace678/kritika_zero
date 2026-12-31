/* 【模块职责】红队 L070（V-B2）宠物远征互斥防线胶囊全矩阵边界压测套件。
 * 【上下游】直接验证 L070_PetExpeditionMutexGuard 与 PetAndServantLifecycleService 在真实 SQLite 事务中的阻断/放行行为。
 * 【线程模型与不变量】每次运行使用独立临时 SQLite 文件并在 finally 中彻底清理，零外部状态污染。
 * 【修改后的验证入口】使用 JDK 21 javac 编译并运行 org.jfzr.redteam.fuzz.L070_PetExpeditionMutexFuzzTest，确认退出码 0。
 */
package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService;
import org.jfzr.feature.PetAndServantLifecycleService.EvolveRule;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleRules;
import org.jfzr.feature.PetAndServantLifecycleService.PetInstance;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.redteam.guards.L070_PetExpeditionMutexGuard;

/**
 * L070 宠物远征互斥全矩阵红队压测套件。
 *
 * <p>覆盖以下对抗与正向场景：
 * <ul>
 *   <li>图鉴直派 {@code pet_serial = 0} 绑定阻断（V-B2 核心向量）；
 *   <li>同 {@code pet_id} 多实例 {@code max(item_serial)} 错配绑定阻断；
 *   <li>同角色非零 {@code pet_serial} 命中与零序列号不误伤其他宠物；
 *   <li>跨角色同名 {@code pet_id} 隔离放行与真实进化成功；
 *   <li>正常闲置宠物正向放行与真实进化成功；
 *   <li>无 {@code p9_explore_pet_binding} 表降级返回未绑定；
 *   <li>旧表仅含 {@code character_id} 列安全降级兼容；
 *   <li>边界输入、50 组多角色多实例模糊矩阵核验及 {@code SQLException} 不吞错透传。
 * </ul>
 */
public final class L070_PetExpeditionMutexFuzzTest {
  private static final long CHAR_A = 7001L;
  private static final long CHAR_B = 7002L;
  private static final long CHAR_C = 7003L;
  private static final long CHAR_DELETED = 7004L;
  private static final long ACC_1 = 81001L;
  private static final long ACC_2 = 81002L;

  private static final String PET_WOLF = "Pet_Wolf_Alpha";
  private static final String PET_FOX = "Pet_Fox_Beta";
  private static final String PET_SLIME = "Pet_Slime_Idle";
  private static final String PET_DRAGON = "Pet_Dragon_Legacy";

  private static int assertions;

  private L070_PetExpeditionMutexFuzzTest() {}

  public static void main(String[] args) throws Exception {
    verifyCatalogDirectDispatchZeroSerialBlocked();
    verifyMultiInstanceMaxSerialMismatchBlocked();
    verifySameOwnerSerialMatchAndZeroSerialIsolation();
    verifyCrossOwnerSamePetIdIsolationAndEvolve();
    verifyIdlePetPositiveEvolveAllowed();
    verifyMissingExpeditionTableDegradesToUnbound();
    verifyLegacyCharacterIdSchemaCompatibility();
    verifyBoundaryInputsFuzzMatrixAndSqlExceptionPropagation();
    verifySameAccountCrossCharacterCatalogDispatchAndConcurrency();
    verifySameAccountSummonedAndRidingExcludeExpeditionSelection();
    verifyNonActiveExpeditionStateDoesNotFalsePositive();
    verifyCrossAccountIsolationAcrossAllThreeStates();
    verifyLegacySchemaWithoutAccountIdOrStateDegradesSafely();
    System.out.println("L070_PetExpeditionMutexFuzzTest PASS assertions=" + assertions);
  }

  /** 用例 1：图鉴直派写入 pet_serial = 0，验证胶囊阻断并对比基线单参漏洞。 */
  private static void verifyCatalogDirectDispatchZeroSerialBlocked() throws Exception {
    withTempDb(
        "l070-zero-serial-",
        db -> {
          createCurrentBindingTable(db);
          insertCurrentBinding(db, CHAR_A, 0, PET_WOLF, 0L);

          try (Connection conn = db.open()) {
            long targetSerial = 910001L;
            require(
                !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, targetSerial),
                "基线单参 isPetInExpeditionInTx 无法识别 pet_serial=0 远征绑定（V-B2 复现确认）");
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_WOLF, targetSerial),
                "胶囊应识别同 owner + pet_id 且 pet_serial=0 的图鉴直派远征绑定");
            expectExpeditionRejected(conn, CHAR_A, PET_WOLF, targetSerial, "图鉴直派 pet_serial=0");
          }
        });
  }

  /** 用例 2：同 pet_id 多实例场景下，resolvePetSerial 仅取 max(item_serial) 导致错配绑定。 */
  private static void verifyMultiInstanceMaxSerialMismatchBlocked() throws Exception {
    withTempDb(
        "l070-multi-instance-",
        db -> {
          createCurrentBindingTable(db);
          long serialLow = 920001L;
          long serialHigh = 920002L;
          insertCurrentBinding(db, CHAR_A, 1, PET_FOX, serialHigh);

          try (Connection conn = db.open()) {
            require(
                !PetAndServantLifecycleService.isPetInExpeditionInTx(conn, serialLow),
                "基线单参检查对同 pet_id 低序列号实例失效");
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_FOX, serialHigh),
                "胶囊应阻断已绑定高序列号实例");
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_FOX, serialLow),
                "胶囊应按 UNIQUE(owner, pet_id) 键空间阻断同 pet_id 低序列号实例");
            expectExpeditionRejected(conn, CHAR_A, PET_FOX, serialLow, "多实例序列号错配");
          }
        });
  }

  /** 用例 3：同角色仅非零 pet_serial 命中时应阻断，零序列号不得误伤无关 pet_id。 */
  private static void verifySameOwnerSerialMatchAndZeroSerialIsolation() throws Exception {
    withTempDb(
        "l070-serial-or-id-",
        db -> {
          createCurrentBindingTable(db);
          insertCurrentBinding(db, CHAR_A, 0, PET_WOLF, 0L);
          insertCurrentBinding(db, CHAR_A, 1, PET_DRAGON, 930001L);

          try (Connection conn = db.open()) {
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, "Pet_Renamed_Alias", 930001L),
                "同 owner 非零 pet_serial 命中时即便 pet_id 不同也应阻断");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_SLIME, 0L),
                "表中存在 pet_serial=0 行时不得误伤其他 pet_id 的零序列号查询");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_SLIME, 930999L),
                "同角色未远征的不同宠物应正常放行");
          }
        });
  }

  /** 用例 4：跨角色同名 pet_id 隔离，角色 A 远征不影响角色 B 正常进化同名宠物。 */
  private static void verifyCrossOwnerSamePetIdIsolationAndEvolve() throws Exception {
    withTempDb(
        "l070-cross-owner-",
        db -> {
          LifecycleRules rules = buildTestRules();
          PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
          PetAndServantLifecycleService.ensureSchema(db);
          createCurrentBindingTable(db);

          long charBPetSerial = 940001L;
          lifecycle.hatchOrAdoptPet(CHAR_B, charBPetSerial, PET_WOLF, 80, 100, "Shape_Wolf_Orig");
          lifecycle.addExperience(CHAR_B, charBPetSerial, 150L);

          insertCurrentBinding(db, CHAR_A, 0, PET_WOLF, 0L);
          insertCurrentBinding(db, CHAR_A, 1, PET_FOX, 940002L);

          try (Connection conn = db.open()) {
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_B, PET_WOLF, charBPetSerial),
                "角色 A 远征同名宠物不应影响角色 B");
            L070_PetExpeditionMutexGuard.requireNotInExpedition(
                conn, CHAR_B, PET_WOLF, charBPetSerial);

            PetInstance evolved =
                PetAndServantLifecycleService.evolvePetInTx(
                    conn, CHAR_B, charBPetSerial, "Shape_Wolf_Stage1", rules, 1_700_000_000L);
            require(evolved.evolveStage() == 1, "角色 B 放行后应成功完成进化至 1 阶");
            require("Shape_Wolf_Stage1".equals(evolved.shapeId()), "角色 B 进化后外观应更新");
          }
        });
  }

  /** 用例 5：同角色闲置宠物正向放行并成功完成真实进化。 */
  private static void verifyIdlePetPositiveEvolveAllowed() throws Exception {
    withTempDb(
        "l070-idle-evolve-",
        db -> {
          LifecycleRules rules = buildTestRules();
          PetAndServantLifecycleService lifecycle = new PetAndServantLifecycleService(db, rules);
          PetAndServantLifecycleService.ensureSchema(db);
          createCurrentBindingTable(db);

          long idleSerial = 950001L;
          lifecycle.hatchOrAdoptPet(CHAR_A, idleSerial, PET_SLIME, 80, 100, "Shape_Slime_Orig");
          lifecycle.addExperience(CHAR_A, idleSerial, 150L);
          insertCurrentBinding(db, CHAR_A, 0, PET_WOLF, 0L);

          try (Connection conn = db.open()) {
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_SLIME, idleSerial),
                "闲置宠物不应被同角色其他远征宠物误拦截");
            L070_PetExpeditionMutexGuard.requireNotInExpedition(
                conn, CHAR_A, PET_SLIME, idleSerial);

            PetInstance evolved =
                PetAndServantLifecycleService.evolvePetInTx(
                    conn, CHAR_A, idleSerial, "Shape_Slime_Stage1", rules, 1_700_000_100L);
            require(evolved.evolveStage() == 1, "闲置宠物正向进化应成功");
          }
        });
  }

  /** 用例 6：缺失 p9_explore_pet_binding 表时安全降级返回未绑定。 */
  private static void verifyMissingExpeditionTableDegradesToUnbound() throws Exception {
    withTempDb(
        "l070-missing-table-",
        db -> {
          try (Connection conn = db.open()) {
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_WOLF, 960001L),
                "远征绑定表不存在时应安全降级返回 false");
            L070_PetExpeditionMutexGuard.requireNotInExpedition(conn, CHAR_A, PET_WOLF, 960001L);
          }
        });
  }

  /** 用例 7：旧表仅含 character_id 与 pet_serial 列时安全降级兼容且隔离角色。 */
  private static void verifyLegacyCharacterIdSchemaCompatibility() throws Exception {
    withTempDb(
        "l070-legacy-schema-",
        db -> {
          try (Connection conn = db.open();
              Statement st = conn.createStatement()) {
            st.execute(
                "CREATE TABLE p9_explore_pet_binding("
                    + "character_id INTEGER NOT NULL,"
                    + "pet_serial INTEGER NOT NULL)");
            st.execute(
                "INSERT INTO p9_explore_pet_binding(character_id, pet_serial) VALUES("
                    + CHAR_A
                    + ", 970001)");
            st.execute(
                "INSERT INTO p9_explore_pet_binding(character_id, pet_serial) VALUES("
                    + CHAR_A
                    + ", 0)");

            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_WOLF, 970001L),
                "旧表 character_id 列应命中同角色非零 pet_serial");
            expectExpeditionRejected(conn, CHAR_A, PET_WOLF, 970001L, "旧表 character_id 命中");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_B, PET_WOLF, 970001L),
                "旧表 character_id 列应对跨角色保持隔离");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_A, PET_WOLF, 0L),
                "旧表 character_id 列不得误匹配 pet_serial=0");
          }
        });
  }

  /** 用例 8：边界输入、确定性 50 组模糊矩阵核验与 SQLException 原样透传。 */
  private static void verifyBoundaryInputsFuzzMatrixAndSqlExceptionPropagation() throws Exception {
    withTempDb(
        "l070-fuzz-matrix-",
        db -> {
          createCurrentBindingTable(db);
          Map<Long, Map<String, Long>> model = seedDeterministicMatrix(db);

          try (Connection conn = db.open()) {
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_A, null, 0L),
                "null petId 且 petSerial=0 应返回 false");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_A, "   ", 0L),
                "空白 petId 且 petSerial=0 应返回 false");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, 0L, PET_WOLF, 980001L),
                "非正 characterId 应返回 false");

            assertDeterministicMatrix(conn, model);
          }

          Connection closedConn = db.open();
          closedConn.close();
          boolean sqlThrew = false;
          try {
            L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                closedConn, CHAR_A, PET_WOLF, 980001L);
          } catch (SQLException expected) {
            sqlThrew = true;
          }
          require(sqlThrew, "关闭连接时 SQLException 必须原样向上抛出，不得静默吞错");
        });
  }

  /** 用例 9：同账号角色 A 图鉴直派（pet_serial=0, state='ACTIVE'）后，角色 B 并发召唤/乘骑/进化/变身均被拦截。 */
  private static void verifySameAccountCrossCharacterCatalogDispatchAndConcurrency()
      throws Exception {
    withTempDb(
        "l070-account-cross-char-",
        db -> {
          createGameCharacterTable(db, true);
          insertGameCharacter(db, CHAR_A, ACC_1, null);
          insertGameCharacter(db, CHAR_B, ACC_1, null);
          createAccountBindingTableWithState(db);
          insertAccountBindingWithState(db, CHAR_A, 0, PET_WOLF, 0L, ACC_1, "ACTIVE");

          try (Connection conn = db.open()) {
            long charBSerial = 991001L;
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_B, PET_WOLF, charBSerial),
                "同账号角色 A 图鉴直派后，角色 B 应命中账号级活跃远征锁");
            expectExpeditionRejected(conn, CHAR_B, PET_WOLF, charBSerial, "同账号跨角色召唤/进化拦截");
            expectExpeditionRejected(conn, CHAR_B, PET_WOLF, 0L, "同账号跨角色乘骑/图鉴拦截");
            require(
                !L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_B, PET_WOLF),
                "同账号角色 A 活跃远征中的宠物对角色 B 不应可用");
          }

          ExecutorService pool = Executors.newFixedThreadPool(4);
          try {
            List<Callable<Boolean>> tasks = new ArrayList<>();
            for (int i = 0; i < 16; i++) {
              final long serial = 992000L + i;
              tasks.add(
                  () -> {
                    try (Connection c = db.open()) {
                      try {
                        L070_PetExpeditionMutexGuard.requireNotInExpedition(
                            c, CHAR_B, PET_WOLF, serial);
                        return false;
                      } catch (LifecycleException ex) {
                        return ex.reason() == Reason.PET_ON_EXPEDITION;
                      }
                    }
                  });
            }
            for (Future<Boolean> future : pool.invokeAll(tasks)) {
              require(Boolean.TRUE.equals(future.get()), "并发跨角色变换校验必须 100% 抛出 PET_ON_EXPEDITION");
            }
          } finally {
            pool.shutdownNow();
          }
        });
  }

  /** 用例 10：同账号角色 A 出战或乘骑共享图鉴宠物时，角色 B 账号级选宠自动排除，且已软删角色不误拦。 */
  private static void verifySameAccountSummonedAndRidingExcludeExpeditionSelection()
      throws Exception {
    withTempDb(
        "l070-account-3state-",
        db -> {
          PetAndServantLifecycleService.ensureSchema(db);
          createGameCharacterTable(db, true);
          createAccountCollectionTable(db);
          createAccountBindingTableWithState(db);

          insertGameCharacter(db, CHAR_A, ACC_1, null);
          insertGameCharacter(db, CHAR_B, ACC_1, null);
          insertGameCharacter(db, CHAR_DELETED, ACC_1, "2026-01-01 00:00:00");

          insertAccountPetCollection(db, ACC_1, PET_FOX);
          insertAccountPetCollection(db, ACC_1, PET_SLIME);
          insertAccountPetCollection(db, ACC_1, PET_WOLF);

          try (Connection conn = db.open();
              Statement st = conn.createStatement()) {
            // 角色 A 出战 PET_FOX，乘骑 PET_SLIME；软删角色占着 PET_WOLF 不应阻塞角色 B
            st.execute(
                "INSERT INTO p19_pet_instance"
                    + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
                    + " VALUES(993001,"
                    + CHAR_A
                    + ",'"
                    + PET_FOX
                    + "',2,0,80,100,0,1,'',1)");
            st.execute(
                "INSERT INTO p19_servant_ride_state"
                    + "(character_id,servant_id,servant_serial,riding,updated_at)"
                    + " VALUES("
                    + CHAR_A
                    + ",'"
                    + PET_SLIME
                    + "',993002,1,1)");
            st.execute(
                "INSERT INTO p19_pet_instance"
                    + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
                    + " VALUES(993003,"
                    + CHAR_DELETED
                    + ",'"
                    + PET_WOLF
                    + "',2,0,80,100,0,1,'',1)");

            require(
                !L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_B, PET_FOX),
                "同账号角色 A 出战(summoned=1)的宠物应对角色 B 不可选");
            require(
                !L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_B, PET_SLIME),
                "同账号角色 A 乘骑(riding=1)的宠物应对角色 B 不可选");
            require(
                L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_B, PET_WOLF),
                "已软删同账号角色的出战记录不应阻塞存活角色 B");
            String picked = L070_PetExpeditionMutexGuard.pickAvailablePetForAccount(conn, CHAR_B);
            require(
                PET_WOLF.equals(picked),
                "账号级选宠应跳过出战与乘骑宠物并选中空闲的 PET_WOLF，实际=" + picked);
          }
        });
  }

  /** 用例 11：state != 'ACTIVE'（COMPLETED/CANCELLED/空串/NULL）历史记录不触发误拦截，大小写 active 正常拦截。 */
  private static void verifyNonActiveExpeditionStateDoesNotFalsePositive() throws Exception {
    withTempDb(
        "l070-state-filter-",
        db -> {
          createGameCharacterTable(db, true);
          createAccountCollectionTable(db);
          createAccountBindingTableWithState(db);
          insertGameCharacter(db, CHAR_A, ACC_1, null);
          insertGameCharacter(db, CHAR_B, ACC_1, null);
          insertAccountPetCollection(db, ACC_1, PET_WOLF);

          insertAccountBindingWithState(db, CHAR_A, 0, PET_WOLF, 0L, ACC_1, "COMPLETED");
          insertAccountBindingWithState(db, CHAR_A, 1, PET_FOX, 994001L, ACC_1, "CANCELLED");
          insertAccountBindingWithState(db, CHAR_A, 2, PET_SLIME, 994002L, ACC_1, null);
          insertAccountBindingWithState(db, CHAR_A, 3, PET_DRAGON, 0L, ACC_1, "active");

          try (Connection conn = db.open()) {
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_B, PET_WOLF, 0L),
                "COMPLETED 历史远征记录不得触发误拦截");
            require(
                L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_B, PET_WOLF),
                "COMPLETED 历史记录不应阻塞账号级远征选宠");
            require(
                PET_WOLF.equals(
                    L070_PetExpeditionMutexGuard.pickAvailablePetForAccount(conn, CHAR_B)),
                "COMPLETED 后角色 B 应可重新选中 PET_WOLF");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_FOX, 994001L),
                "CANCELLED 历史记录不得触发误拦截");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_A, PET_SLIME, 994002L),
                "NULL state 历史记录不得触发误拦截");
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_B, PET_DRAGON, 0L),
                "小写 active 状态应按 UPPER(COALESCE(state,''))='ACTIVE' 命中拦截");
          }
        });
  }

  /** 用例 12：不同账号之间的同 pet_id 在远征、出战、乘骑三态下完全隔离互不干扰。 */
  private static void verifyCrossAccountIsolationAcrossAllThreeStates() throws Exception {
    withTempDb(
        "l070-cross-account-",
        db -> {
          PetAndServantLifecycleService.ensureSchema(db);
          createGameCharacterTable(db, true);
          createAccountCollectionTable(db);
          createAccountBindingTableWithState(db);

          insertGameCharacter(db, CHAR_A, ACC_1, null);
          insertGameCharacter(db, CHAR_C, ACC_2, null);
          insertAccountPetCollection(db, ACC_2, PET_WOLF);
          insertAccountPetCollection(db, ACC_2, PET_FOX);
          insertAccountPetCollection(db, ACC_2, PET_SLIME);

          insertAccountBindingWithState(db, CHAR_A, 0, PET_WOLF, 0L, ACC_1, "ACTIVE");
          try (Connection conn = db.open();
              Statement st = conn.createStatement()) {
            st.execute(
                "INSERT INTO p19_pet_instance"
                    + "(pet_serial,character_id,pet_id,level,exp,satiety,max_satiety,evolve_stage,summoned,shape_id,updated_at)"
                    + " VALUES(995001,"
                    + CHAR_A
                    + ",'"
                    + PET_FOX
                    + "',2,0,80,100,0,1,'',1)");
            st.execute(
                "INSERT INTO p19_servant_ride_state"
                    + "(character_id,servant_id,servant_serial,riding,updated_at)"
                    + " VALUES("
                    + CHAR_A
                    + ",'"
                    + PET_SLIME
                    + "',995002,1,1)");

            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(
                    conn, CHAR_C, PET_WOLF, 995999L),
                "账号 1 的活跃远征不得干扰账号 2 的同名宠物");
            require(
                L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_C, PET_WOLF),
                "账号 1 远征 PET_WOLF 不影响账号 2 选宠");
            require(
                L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_C, PET_FOX),
                "账号 1 出战 PET_FOX 不影响账号 2 选宠");
            require(
                L070_PetExpeditionMutexGuard.isPetAvailableForAccountExpedition(
                    conn, CHAR_C, PET_SLIME),
                "账号 1 乘骑 PET_SLIME 不影响账号 2 选宠");
            String picked = L070_PetExpeditionMutexGuard.pickAvailablePetForAccount(conn, CHAR_C);
            require(PET_FOX.equals(picked), "账号 2 应按字典序选中首只空闲宠物 PET_FOX，实际=" + picked);
          }
        });
  }

  /** 用例 13：缺失 account_id 或 state 列的旧表结构通过 game_character 联表平滑兼容，缺失 game_character 时回退单角色检查。 */
  private static void verifyLegacySchemaWithoutAccountIdOrStateDegradesSafely() throws Exception {
    withTempDb(
        "l070-legacy-join-",
        db -> {
          createGameCharacterTable(db, false);
          insertGameCharacterNoDeleteCol(db, CHAR_A, ACC_1);
          insertGameCharacterNoDeleteCol(db, CHAR_B, ACC_1);
          insertGameCharacterNoDeleteCol(db, CHAR_C, ACC_2);
          // 旧版 p9_explore_pet_binding：无 account_id 列、无 state 列
          createCurrentBindingTable(db);
          insertCurrentBinding(db, CHAR_A, 0, PET_WOLF, 0L);

          try (Connection conn = db.open()) {
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_B, PET_WOLF, 0L),
                "无 account_id 列时应通过 game_character 联表命中同账号角色 A 的绑定");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_C, PET_WOLF, 0L),
                "无 account_id 列联表查询应对不同账号保持隔离");
          }
        });

    withTempDb(
        "l070-no-character-table-",
        db -> {
          createCurrentBindingTable(db);
          insertCurrentBinding(db, CHAR_A, 0, PET_WOLF, 0L);
          try (Connection conn = db.open()) {
            require(
                L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_A, PET_WOLF, 0L),
                "无 game_character 表时应回退单角色 owner=? 并命中角色 A");
            require(
                !L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, CHAR_B, PET_WOLF, 0L),
                "无 game_character 表时角色 B 不应误命中角色 A");
            require(
                L070_PetExpeditionMutexGuard.pickAvailablePetForAccount(conn, CHAR_A) == null,
                "无图鉴与角色表时 pickAvailablePetForAccount 应安全返回 null");
          }
        });
  }

  private static Map<Long, Map<String, Long>> seedDeterministicMatrix(Database db)
      throws SQLException {
    long[] owners = {CHAR_A, CHAR_B, CHAR_C};
    String[] pets = {PET_WOLF, PET_FOX, PET_SLIME, PET_DRAGON};
    Random rnd = new Random(70_2026L);
    Map<Long, Map<String, Long>> model = new HashMap<>();

    for (long owner : owners) {
      Map<String, Long> bound = new HashMap<>();
      model.put(owner, bound);
      for (int slot = 0; slot < 2; slot++) {
        String petId = pets[rnd.nextInt(pets.length)];
        if (bound.containsKey(petId)) {
          continue;
        }
        long serial = rnd.nextBoolean() ? 0L : 980000L + owner * 10L + slot;
        insertCurrentBinding(db, owner, slot, petId, serial);
        bound.put(petId, serial);
      }
    }
    return model;
  }

  private static void assertDeterministicMatrix(
      Connection conn, Map<Long, Map<String, Long>> model) throws SQLException {
    long[] owners = {CHAR_A, CHAR_B, CHAR_C, 7099L};
    String[] pets = {PET_WOLF, PET_FOX, PET_SLIME, PET_DRAGON, "Pet_Unbound_X"};
    Random rnd = new Random(70_9999L);

    for (int i = 0; i < 50; i++) {
      long owner = owners[rnd.nextInt(owners.length)];
      String petId = pets[rnd.nextInt(pets.length)];
      long probeSerial = selectProbeSerial(rnd, owner);
      boolean expected = computeModelExpectation(model, owner, petId, probeSerial);
      boolean actual =
          L070_PetExpeditionMutexGuard.isPetBoundToExpedition(conn, owner, petId, probeSerial);
      require(
          actual == expected,
          "fuzz#" + i + " owner=" + owner + " petId=" + petId + " serial=" + probeSerial);
    }
  }

  private static long selectProbeSerial(Random rnd, long owner) {
    int mode = rnd.nextInt(4);
    if (mode == 0) {
      return 0L;
    }
    if (mode == 1) {
      return 980000L + owner * 10L;
    }
    if (mode == 2) {
      return 980000L + owner * 10L + 1L;
    }
    return 999000L + rnd.nextInt(100);
  }

  private static boolean computeModelExpectation(
      Map<Long, Map<String, Long>> model, long owner, String petId, long probeSerial) {
    Map<String, Long> bound = model.get(owner);
    if (bound == null) {
      return false;
    }
    if (bound.containsKey(petId)) {
      return true;
    }
    if (probeSerial <= 0L) {
      return false;
    }
    for (long serial : bound.values()) {
      if (serial > 0L && serial == probeSerial) {
        return true;
      }
    }
    return false;
  }

  private static void expectExpeditionRejected(
      Connection conn, long characterId, String petId, long petSerial, String label)
      throws SQLException {
    try {
      L070_PetExpeditionMutexGuard.requireNotInExpedition(conn, characterId, petId, petSerial);
      throw new AssertionError("预期抛出 PET_ON_EXPEDITION 但未拦截: " + label);
    } catch (LifecycleException ex) {
      require(
          ex.reason() == Reason.PET_ON_EXPEDITION,
          label + " 异常原因码应为 PET_ON_EXPEDITION，实际=" + ex.reason());
    }
  }

  private static void createGameCharacterTable(Database db, boolean withDeleteAt)
      throws SQLException {
    String deleteCol = withDeleteAt ? ", delete_at TEXT" : "";
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS game_character("
              + "id INTEGER PRIMARY KEY,"
              + "account_id INTEGER NOT NULL DEFAULT 0"
              + deleteCol
              + ")");
    }
  }

  private static void insertGameCharacter(
      Database db, long characterId, long accountId, String deleteAt) throws SQLException {
    String sql = "INSERT INTO game_character(id, account_id, delete_at) VALUES(?, ?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      ps.setString(3, deleteAt);
      ps.executeUpdate();
    }
  }

  private static void insertGameCharacterNoDeleteCol(
      Database db, long characterId, long accountId) throws SQLException {
    String sql = "INSERT INTO game_character(id, account_id) VALUES(?, ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setLong(2, accountId);
      ps.executeUpdate();
    }
  }

  private static void createAccountCollectionTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_account_collection("
              + "account_id INTEGER NOT NULL,"
              + "category TEXT NOT NULL,"
              + "collection_id TEXT NOT NULL,"
              + "PRIMARY KEY(account_id, category, collection_id))");
    }
  }

  private static void insertAccountPetCollection(Database db, long accountId, String petId)
      throws SQLException {
    String sql =
        "INSERT INTO p4_account_collection(account_id, category, collection_id)"
            + " VALUES(?, 'PET', ?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, petId);
      ps.executeUpdate();
    }
  }

  private static void createAccountBindingTableWithState(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding("
              + "owner INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,"
              + "repeat_count INTEGER NOT NULL DEFAULT 0 CHECK(repeat_count>=0),"
              + "account_id INTEGER NOT NULL DEFAULT 0,"
              + "state TEXT,"
              + "PRIMARY KEY(owner,slot))");
    }
  }

  private static void insertAccountBindingWithState(
      Database db,
      long owner,
      int slot,
      String petId,
      long petSerial,
      long accountId,
      String state)
      throws SQLException {
    String sql =
        "INSERT INTO p9_explore_pet_binding"
            + "(owner,slot,pet_id,pet_serial,repeat_count,account_id,state)"
            + " VALUES(?,?,?,?,0,?,?)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      ps.setString(3, petId);
      ps.setLong(4, petSerial);
      ps.setLong(5, accountId);
      ps.setString(6, state);
      ps.executeUpdate();
    }
  }

  private static void createCurrentBindingTable(Database db) throws SQLException {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p9_explore_pet_binding("
              + "owner INTEGER NOT NULL,"
              + "slot INTEGER NOT NULL,"
              + "pet_id TEXT NOT NULL,"
              + "pet_serial INTEGER NOT NULL,"
              + "repeat_count INTEGER NOT NULL DEFAULT 0 CHECK(repeat_count>=0),"
              + "PRIMARY KEY(owner,slot),"
              + "UNIQUE(owner,pet_id))");
    }
  }

  private static void insertCurrentBinding(
      Database db, long owner, int slot, String petId, long petSerial) throws SQLException {
    String sql =
        "INSERT INTO p9_explore_pet_binding(owner,slot,pet_id,pet_serial,repeat_count)"
            + " VALUES(?,?,?,?,0)";
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, slot);
      ps.setString(3, petId);
      ps.setLong(4, petSerial);
      ps.executeUpdate();
    }
  }

  private static LifecycleRules buildTestRules() {
    return new LifecycleRules(
        5,
        List.of(100L, 200L, 300L, 400L),
        100,
        80,
        2,
        Map.of(1, new EvolveRule(1, 2, "Pet_Evolve_Stone_T1", 2, 1000L)),
        new TransformRules(
            "Pet_Talent_Stone", 1, 600L,
            "Pet_Shape_Stone", 1, 400L,
            "Pet_Restore_Stone", 1, 200L,
            "Pet_Reroll_Stone", 1, 500L,
            50, 150));
  }

  @FunctionalInterface
  private interface DbCase {
    void run(Database db) throws Exception;
  }

  private static void withTempDb(String prefix, DbCase body) throws Exception {
    Path dbFile = Files.createTempFile(prefix, ".db");
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA)) {
      body.run(db);
    } finally {
      Files.deleteIfExists(dbFile);
      Files.deleteIfExists(Path.of(dbFile + "-wal"));
      Files.deleteIfExists(Path.of(dbFile + "-shm"));
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L070 assertion failed: " + message);
    }
    assertions++;
  }
}
