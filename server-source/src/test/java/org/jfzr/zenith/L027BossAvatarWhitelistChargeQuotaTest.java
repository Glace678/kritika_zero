/* 【模块职责】验证 BossAvatarEncounterService 的场景白名单、服务端权威充能状态机与变身准入配额。
 * 【上游入口与下游输出】独立 main 入口运行全部正反例与并发/持久化测试，退出码 0 代表全部通过。
 * 【线程模型与不变量】仅使用临时目录 XML 与临时 SQLite 库，绝不触碰线上数据库或仓库资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更充能阈值、白名单或配额逻辑后须重新编译并运行本测试。
 */

package org.jfzr.zenith;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.zenith.BossAvatarEncounterService;

public final class L027BossAvatarWhitelistChargeQuotaTest {
  private static final String ENCOUNTER_ID = "Rg08_Ed_RolePlay";
  private static final String CUSTOM_SCENE_ID = "Rg08_Ed_RolePlay_Arena";

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l027-boss-avatar-");
    try {
      Path resourceRoot = createRoleCombatFixture(tempDir);
      testSceneWhitelistAndCustomConfig(resourceRoot);
      testAuthoritativeChargeStateMachine(resourceRoot);
      testAuthorizedEncounterAtomicityAndDbPersistence(resourceRoot, tempDir);
      testConcurrentAuthorizedEncounterSingleConsume(resourceRoot);
      testPublicStartEncounterQuotaAndP14Compatibility(resourceRoot);
      System.out.println("PASS L027BossAvatarWhitelistChargeQuotaTest (5/5)");
    } finally {
      deleteRecursively(tempDir);
    }
  }

  private static void testSceneWhitelistAndCustomConfig(Path resourceRoot) throws Exception {
    var svc = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);
    check(svc.isAllowedScene(ENCOUNTER_ID), "已加载 RoleCombatInfo 的 encounterId 应默认在白名单中");
    check(!svc.isAllowedScene("Town_01") && !svc.isAllowedScene("City_Main")
        && !svc.isAllowedScene("Rg01_Normal"), "城镇、主城及普通副本不得在白名单中");

    for (String illegalScene : List.of("Town_01", "City_Main", "Rg01_Normal")) {
      boolean chargeRejected = false;
      try {
        svc.recordAvatarCharge(1001L, illegalScene, 20.0, "COMBAT_DAMAGE");
      } catch (IllegalStateException expected) {
        chargeRejected = true;
      }
      check(chargeRejected, "非法场景充能累计必须被拒绝: " + illegalScene);
      check(svc.currentAvatarCharge(1001L, illegalScene) == 0.0, "被拒场景充能必须保持为 0");

      boolean startRejected = false;
      try {
        svc.startAuthorizedEncounter(
            "sess-illegal-" + illegalScene, illegalScene, ENCOUNTER_ID,
            1001L, 1, 100_000.0, "2026-12-30");
      } catch (IllegalStateException expected) {
        startRejected = true;
      }
      check(startRejected, "非法场景触发权威变身必须被拒绝: " + illegalScene);
      check(!svc.isSessionActive("sess-illegal-" + illegalScene), "失败请求不得残留活跃会话");
    }
    check(svc.remainingAttempts(1001L, ENCOUNTER_ID, "2026-12-30") == 3,
        "非法场景拦截不得消耗每日配额");

    var customSvc = svc.withAllowedScenes(Set.of(CUSTOM_SCENE_ID));
    check(customSvc.isAllowedScene(CUSTOM_SCENE_ID) && !customSvc.isAllowedScene(ENCOUNTER_ID),
        "自定义场景白名单应准确生效");
    double charged = customSvc.recordAvatarCharge(1001L, CUSTOM_SCENE_ID, 25.0, "BOSS_HIT");
    check(Math.abs(charged - 25.0) < 1e-9, "自定义白名单场景应允许合法充能");
  }

  private static void testAuthoritativeChargeStateMachine(Path resourceRoot) throws Exception {
    var svc = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);

    for (double badDelta : new double[] {-10.0, 0.0, Double.NaN, Double.POSITIVE_INFINITY, 25.1, 100.0}) {
      boolean rejected = false;
      try {
        svc.recordAvatarCharge(2001L, ENCOUNTER_ID, badDelta, "CLIENT_INJECT");
      } catch (IllegalArgumentException expected) {
        rejected = true;
      }
      check(rejected, "非法充能增量必须被拒绝: " + badDelta);
    }
    check(svc.currentAvatarCharge(2001L, ENCOUNTER_ID) == 0.0, "非法增量后充能必须保持 0");

    // 累计未满 100 时触发变身必须被拒绝且不扣配额
    svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 25.0, "SKILL_HIT");
    svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 25.0, "SKILL_HIT");
    svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 25.0, "SKILL_HIT");
    check(Math.abs(svc.currentAvatarCharge(2001L, ENCOUNTER_ID) - 75.0) < 1e-9, "应精确累计至 75");
    check(svc.currentAvatarCharge(2002L, ENCOUNTER_ID) == 0.0, "不同玩家充能必须隔离");

    boolean underchargedRejected = false;
    try {
      svc.startAuthorizedEncounter(
          "sess-under", ENCOUNTER_ID, ENCOUNTER_ID, 2001L, 1, 100_000.0, "2026-12-30");
    } catch (IllegalStateException expected) {
      underchargedRejected = true;
    }
    check(underchargedRejected, "未满 100 充能触发变身必须被拒绝");
    check(svc.remainingAttempts(2001L, ENCOUNTER_ID, "2026-12-30") == 3, "未满充能拒绝不得扣配额");
    check(!svc.isSessionActive("sess-under"), "未满充能拒绝不得注册活跃会话");

    // 补满并验证封顶 100
    svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 25.0, "SKILL_HIT");
    double capped = svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 15.0, "SKILL_HIT");
    check(Math.abs(capped - BossAvatarEncounterService.MAX_CHARGE) < 1e-9, "充能上限必须封顶 100");

    // 满额触发变身成功并原子清零充能，无法二次复用
    var session = svc.startAuthorizedEncounter(
        "sess-ok-1", ENCOUNTER_ID, ENCOUNTER_ID, 2001L, 2, 100_000.0, "2026-12-30");
    check(session.active() && svc.isSessionActive("sess-ok-1"), "满额权威变身应注册活跃会话");
    check(svc.currentAvatarCharge(2001L, ENCOUNTER_ID) == 0.0, "变身成功瞬间充能必须原子清零");
    check(svc.remainingAttempts(2001L, ENCOUNTER_ID, "2026-12-30") == 2, "变身成功应扣减 1 次配额");

    boolean reuseRejected = false;
    try {
      svc.startAuthorizedEncounter(
          "sess-reuse", ENCOUNTER_ID, ENCOUNTER_ID, 2001L, 2, 100_000.0, "2026-12-30");
    } catch (IllegalStateException expected) {
      reuseRejected = true;
    }
    check(reuseRejected, "清零后不得二次复用充能开启下一局");

    // 切图/离场重置充能 & endEncounter 清理活跃会话与充能
    svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 20.0, "SKILL_HIT");
    svc.resetAvatarCharge(2001L, ENCOUNTER_ID);
    check(svc.currentAvatarCharge(2001L, ENCOUNTER_ID) == 0.0, "单场景 resetAvatarCharge 必须清零");

    svc.recordAvatarCharge(2001L, ENCOUNTER_ID, 20.0, "SKILL_HIT");
    svc.endEncounter(session);
    check(!svc.isSessionActive("sess-ok-1"), "endEncounter 后必须移除活跃会话");
    check(svc.currentAvatarCharge(2001L, ENCOUNTER_ID) == 0.0, "endEncounter 必须清零玩家充能");
  }

  private static void testAuthorizedEncounterAtomicityAndDbPersistence(
      Path resourceRoot, Path tempDir) throws Exception {
    var svc = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);
    String dbPath = tempDir.resolve("l027_avatar.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      // 非法场景 + 未满充能均不扣 DB 配额
      boolean illegalSceneRejected = false;
      try {
        svc.startAuthorizedEncounter(
            db, "db-bad-scene", "Town_01", ENCOUNTER_ID, 3001L, 1, 50_000.0, "2026-12-30");
      } catch (IllegalStateException expected) {
        illegalSceneRejected = true;
      }
      check(illegalSceneRejected && svc.remainingAttempts(db, 3001L, ENCOUNTER_ID, "2026-12-30") == 3,
          "DB 模式下非法场景不得扣减配额");

      // 连续合法充能并开启 3 局
      for (int i = 1; i <= BossAvatarEncounterService.MAX_DAILY_ATTEMPTS; i++) {
        fillCharge(svc, 3001L, ENCOUNTER_ID);
        var s = svc.startAuthorizedEncounter(
            db, "db-sess-" + i, ENCOUNTER_ID, ENCOUNTER_ID, 3001L, 1, 50_000.0, "2026-12-30");
        check(s.active() && svc.isSessionActive("db-sess-" + i), "第 " + i + " 局应成功启动");
        check(svc.currentAvatarCharge(3001L, ENCOUNTER_ID) == 0.0, "第 " + i + " 局启动后充能应归零");
        var defeated = svc.applyDamage(s, 60_000.0, 20_000.0);
        check(!defeated.active() && !svc.isSessionActive("db-sess-" + i), "击败后活跃会话应自动清理");
      }
      check(svc.remainingAttempts(db, 3001L, ENCOUNTER_ID, "2026-12-30") == 0, "3 局后 DB 剩余配额应为 0");

      // 第 4 局即使满充能也必须被配额拒绝，且不注册活跃会话
      fillCharge(svc, 3001L, ENCOUNTER_ID);
      boolean fourthRejected = false;
      try {
        svc.startAuthorizedEncounter(
            db, "db-sess-4", ENCOUNTER_ID, ENCOUNTER_ID, 3001L, 1, 50_000.0, "2026-12-30");
      } catch (IllegalStateException expected) {
        fourthRejected = true;
      }
      check(fourthRejected && !svc.isSessionActive("db-sess-4"), "配额耗尽后第 4 次权威变身必须被拒");
    }
  }

  private static void testConcurrentAuthorizedEncounterSingleConsume(Path resourceRoot)
      throws Exception {
    var svc = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);
    fillCharge(svc, 4001L, ENCOUNTER_ID);

    int workers = 6;
    ExecutorService pool = Executors.newFixedThreadPool(workers);
    CountDownLatch ready = new CountDownLatch(workers);
    CountDownLatch go = new CountDownLatch(1);
    AtomicInteger okCount = new AtomicInteger();
    AtomicInteger rejectCount = new AtomicInteger();
    try {
      List<Future<?>> futures = new ArrayList<>();
      for (int i = 0; i < workers; i++) {
        final String sid = "conc-sess-" + i;
        futures.add(pool.submit(() -> {
          ready.countDown();
          try {
            go.await();
            svc.startAuthorizedEncounter(
                sid, ENCOUNTER_ID, ENCOUNTER_ID, 4001L, 1, 50_000.0, "2026-12-30");
            okCount.incrementAndGet();
          } catch (IllegalStateException expected) {
            rejectCount.incrementAndGet();
          } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
          }
        }));
      }
      ready.await();
      go.countDown();
      for (Future<?> f : futures) {
        f.get();
      }
    } finally {
      pool.shutdownNow();
    }
    check(okCount.get() == 1 && rejectCount.get() == workers - 1,
        "并发满充能触发只允许 1 次成功，实际成功=" + okCount.get() + " 拒绝=" + rejectCount.get());
    check(svc.remainingAttempts(4001L, ENCOUNTER_ID, "2026-12-30") == 2, "并发竞争只应扣减 1 次配额");
    check(svc.currentAvatarCharge(4001L, ENCOUNTER_ID) == 0.0, "并发成功后充能应归零");
  }

  private static void testPublicStartEncounterQuotaAndP14Compatibility(Path resourceRoot)
      throws Exception {
    var svc = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);

    // 兼容 P14FinalCompletionRegression.testBossAvatar 单次调用全链路
    var s1 = svc.startEncounter("sess-p14-1", ENCOUNTER_ID, 9001L, 4, 1_000_000.0);
    check(s1.maxHp() > 2_500_000.0 && s1.active() && !s1.enraged(), "P14 兼容：4 人血量缩放正确");
    s1 = svc.castAvatarSkill(s1, "ROLE_ATTACKER_NEAR", 1000L, 5000L);
    boolean cdRejected = false;
    try {
      svc.castAvatarSkill(s1, "ROLE_ATTACKER_NEAR", 2000L, 5000L);
    } catch (IllegalStateException expected) {
      cdRejected = true;
    }
    check(cdRejected, "P14 兼容：技能冷却内施法必须被拒");
    s1 = svc.applyDamage(s1, 1_900_000.0, s1.superArmor() + 10.0);
    check(s1.enraged() && s1.superArmor() == 0.0, "P14 兼容：低于 40% 血量狂暴且破霸体");
    s1 = svc.endEncounter(s1);
    check(!s1.active() && s1.currentHp() == 0.0, "P14 兼容：安全退场清零");

    // 封堵 PROBE-7：公开 startEncounter 连续开启 10 次，仅允许前 3 次，第 4~10 次全部被拒
    int started = 0;
    int blocked = 0;
    for (int i = 1; i <= 10; i++) {
      try {
        svc.startEncounter("probe7-sess-" + i, ENCOUNTER_ID, 7777L, 1, 100_000.0);
        started++;
      } catch (IllegalStateException expected) {
        blocked++;
      }
    }
    check(started == BossAvatarEncounterService.MAX_DAILY_ATTEMPTS && blocked == 7,
        "PROBE-7 封堵失败：期望 3 次成功 7 次拒绝，实际成功=" + started + " 拒绝=" + blocked);
  }

  private static void fillCharge(BossAvatarEncounterService svc, long playerId, String sceneId) {
    for (int i = 0; i < 4; i++) {
      svc.recordAvatarCharge(playerId, sceneId, 25.0, "COMBAT_DAMAGE");
    }
    check(Math.abs(svc.currentAvatarCharge(playerId, sceneId)
        - BossAvatarEncounterService.MAX_CHARGE) < 1e-9, "充能应达到 100");
  }

  private static Path createRoleCombatFixture(Path root) throws Exception {
    Path dbDir = root.resolve("Common").resolve("Database");
    Files.createDirectories(dbDir);
    String xml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <RoleCombatInfo>
          <item>
            <Id value="Rg08_Ed_RolePlay" />
            <Role>
              <item>
                <key value="ROLE_ATTACKER_NEAR" />
                <value value="BossSlash" />
              </item>
            </Role>
          </item>
        </RoleCombatInfo>
        """;
    Files.writeString(dbDir.resolve("RoleCombatInfo.xml"), xml, StandardCharsets.UTF_8);
    return root;
  }

  private static void deleteRecursively(Path path) throws Exception {
    if (!Files.exists(path)) {
      return;
    }
    try (var stream = Files.walk(path)) {
      for (Path p : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
