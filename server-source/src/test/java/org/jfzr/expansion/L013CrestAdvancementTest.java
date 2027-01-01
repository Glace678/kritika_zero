// 【模块职责】验证 L013 纹章阶梯强化、满级拦截、并发重放、分槽位成长、付费重置回落及面板战力零偏差比对。
// 【上游入口与下游输出】独立命令行测试入口，使用临时 SQLite 与只读 XML 夹具测试 org.jfzr.expansion.l013 全链路。
// 【线程模型与不变量】包含多线程 CyclicBarrier 并发重放测试；所有断言零容忍偏差，临时目录测试后自动清理。
// 【安全修改指南】新增纹章星级、词条或协议字段时须同步扩展本用例并保持全部断言通过。
package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.expansion.l013.L013CrestAdvancementHandler;
import org.jfzr.expansion.l013.L013CrestAdvancementHandler.DispatchResult;
import org.jfzr.expansion.l013.L013CrestCurveTable;
import org.jfzr.expansion.l013.L013CrestCurveTable.CrestMeta;
import org.jfzr.expansion.l013.L013CrestCurveTable.EnhanceCost;
import org.jfzr.expansion.l013.L013CrestCurveTable.GrowthCost;
import org.jfzr.expansion.l013.L013CrestPassiveAggregator;
import org.jfzr.expansion.l013.L013CrestPassiveAggregator.PassiveBreakdown;
import org.jfzr.expansion.l013.L013CrestPassiveAggregator.ProjectedStatus;
import org.jfzr.expansion.l013.L013StatusRevisionHook;
import org.jfzr.expansion.l013.L013StatusRevisionHook.SyncSignal;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.protocol.Phase9Wire;

public final class L013CrestAdvancementTest {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.ofEpochSecond(1_760_000_000L), ZoneOffset.UTC);
  private static int assertions;

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L013 FAIL: " + message);
    }
    assertions++;
  }

  public static void main(String[] args) throws Exception {
    Path tmp = Files.createTempDirectory("l013-crest-test-");
    try {
      writeResources(tmp);
      SoloBalance solo = new SoloBalance(true, 0, 0, 0, 1, 150, 0);
      try (Database db = new Database(tmp.resolve("l013.db").toString(), solo)) {
        seedDatabase(db);
        L013CrestAdvancementHandler.install(db);
        String root = tmp.toString();

        testEnhanceProgressionAndCap(db, root);
        testPerSlotGrowthAndPaidResetZeroDrift(db, root);
        testConcurrentReplayEnhanceAndGrowth(db, root);
        testOfficialEmptyValueXmlAndMalformedStarCompat(db, tmp.resolve("official-empty-xml"));
      }
      System.out.println("PASS L013CrestAdvancementTest assertions=" + assertions);
    } finally {
      L013StatusRevisionHook.clearListeners();
      L013CrestCurveTable.clearCache();
      try (var walk = Files.walk(tmp)) {
        walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testEnhanceProgressionAndCap(Database db, String root) throws Exception {
    List<SyncSignal> signals = new CopyOnWriteArrayList<>();
    Consumer<SyncSignal> listener = signals::add;
    L013StatusRevisionHook.registerListener(listener);
    try {
      PlayerStatusCalculator statusCalc = new PlayerStatusCalculator(db, root);
      StageCombatPowerCalculator powerCalc = new StageCombatPowerCalculator(db);
      EquipmentSnapshot snap = new EquipmentSnapshot(1L, List.of(), "unarmed", Map.of());

      // Unowned crest must be rejected with 0 deduction
      long goldStart = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      long revStart = revision(db, 1L);
      DispatchResult unowned =
          L013CrestAdvancementHandler.dispatch(
              db,
              root,
              1L,
              buildEnhancePacket(List.of(new Phase9Wire.Trace(3, 1, 1)), "Crest_Star3_Unowned"),
              FIXED_CLOCK,
              "unowned-1");
      check(unowned.status() == L013CrestAdvancementHandler.STATUS_NOT_OWNED, "unowned crest rejected");
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldStart, "unowned 0 gold spent");
      check(revision(db, 1L) == revStart, "unowned 0 rev bump");
      check(signals.isEmpty(), "unowned 0 sync signals");

      // Enhance 1-star crest Crest_Star1 from Lv 0 -> Lv 5 (maxEnhanceLevel = 5)
      ProjectedStatus beforeEnhance =
          L013CrestPassiveAggregator.projectPlayerStatus(db, root, statusCalc, "WARRIOR", 60, snap);
      for (int lv = 0; lv < L013CrestCurveTable.maxEnhanceLevel(1); lv++) {
        EnhanceCost cost = L013CrestCurveTable.enhanceCost(1, lv);
        int matSlot = cost.toLevel() >= 5 ? 2 : 1; // slot 1 = NormalGrowth, slot 2 = AdvancedGrowth
        long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
        long matBefore =
            scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index="
                    + matSlot);
        long revBefore = revision(db, 1L);

        DispatchResult res =
            L013CrestAdvancementHandler.dispatch(
                db,
                root,
                1L,
                buildEnhancePacket(
                    List.of(new Phase9Wire.Trace(3, matSlot, cost.materialCount())), "Crest_Star1"),
                FIXED_CLOCK,
                "enh-star1-" + lv);
        check(res.succeeded(), "enhance Lv " + lv + " -> " + cost.toLevel() + " succeeded");
        check(res.enhanceLevel() == cost.toLevel(), "new enhance level matches");
        check(res.statusRevision() == revBefore + 1, "revision monotonically incremented");
        verifyEnhanceReply(res.reply(), 0, "Crest_Star1", cost.toLevel());
        check(
            scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - cost.goldCost(),
            "exact gold deducted at Lv " + cost.toLevel());
        check(
            scalar(
                    db,
                    "SELECT coalesce((SELECT stack_count FROM character_inventory WHERE character_id=1"
                        + " AND tab=3 AND slot_index="
                        + matSlot
                        + "),0)")
                == matBefore - cost.materialCount(),
            "exact material deducted at Lv " + cost.toLevel());
        check(
            scalar(db, "SELECT v FROM p9_traits WHERE owner=1 AND k='enhance:Crest_Star1'")
                == cost.toLevel(),
            "p9_traits mirror equals real level");
      }

      // Verify zero-deviation PlayerStatusCalculator & StageCombatPowerCalculator after Lv 5
      ProjectedStatus afterLv5 =
          L013CrestPassiveAggregator.projectPlayerStatus(db, root, statusCalc, "WARRIOR", 60, snap);
      Map<String, Double> expectedEnh = L013CrestCurveTable.enhanceBonuses(1, 5);
      verifyZeroDrift(statusCalc, powerCalc, "WARRIOR", 60, snap, afterLv5, expectedEnh);
      check(
          afterLv5.combatPower() > beforeEnhance.combatPower(),
          "combat power increased after Lv 5 enhance");
      check(signals.size() == 5, "5 sync signals emitted for 5 successful enhances");

      // Cap interception: Lv 5 -> Lv 6 MUST be rejected with 0 deduction & 0 revision bump
      long goldAtCap = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      long matAtCap =
          scalar(
              db,
              "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=2");
      long revAtCap = revision(db, 1L);
      DispatchResult overCap =
          L013CrestAdvancementHandler.dispatch(
              db,
              root,
              1L,
              buildEnhancePacket(List.of(new Phase9Wire.Trace(3, 2, 6)), "Crest_Star1"),
              FIXED_CLOCK,
              "enh-over-cap");
      check(
          overCap.status() == L013CrestAdvancementHandler.STATUS_CAP_REACHED,
          "over-cap enhance rejected with STATUS_CAP_REACHED");
      verifyEnhanceReply(overCap.reply(), L013CrestAdvancementHandler.STATUS_CAP_REACHED, "Crest_Star1", 0);
      check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAtCap, "cap 0 gold spent");
      check(
          scalar(
                  db,
                  "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=2")
              == matAtCap,
          "cap 0 material spent");
      check(revision(db, 1L) == revAtCap, "cap 0 revision bump");
      check(signals.size() == 5, "cap 0 extra sync signals");
    } finally {
      L013StatusRevisionHook.unregisterListener(listener);
    }
  }

  private static void testPerSlotGrowthAndPaidResetZeroDrift(Database db, String root)
      throws Exception {
    PlayerStatusCalculator statusCalc = new PlayerStatusCalculator(db, root);
    StageCombatPowerCalculator powerCalc = new StageCombatPowerCalculator(db);
    EquipmentSnapshot snap = new EquipmentSnapshot(1L, List.of(), "unarmed", Map.of());

    ProjectedStatus preGrowth =
        L013CrestPassiveAggregator.projectPlayerStatus(db, root, statusCalc, "WARRIOR", 60, snap);

    // Invalid slot / negative steps / overflow rejected cleanly
    DispatchResult badSlot =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildGrowthPacket("Crest_Star1", 4, 1), FIXED_CLOCK, "bad-slot");
    check(badSlot.status() == L013CrestAdvancementHandler.STATUS_INVALID_REQUEST, "slot=4 rejected");

    DispatchResult negSteps =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildGrowthPacket("Crest_Star1", 0, -1), FIXED_CLOCK, "neg-steps");
    check(negSteps.status() == L013CrestAdvancementHandler.STATUS_INVALID_REQUEST, "steps=-1 rejected");

    // Grow slots 0 (+6), 1 (+4), 2 (+8), 3 (+5) on 1-star crest (maxSlotGrowth = 10)
    int[] targetSlots = {6, 4, 8, 5};
    for (int slot = 0; slot < 4; slot++) {
      GrowthCost cost = L013CrestCurveTable.growthCost(1, slot, 0, targetSlots[slot]);
      long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
      long essBefore = scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'");
      long revBefore = revision(db, 1L);

      DispatchResult res =
          L013CrestAdvancementHandler.dispatch(
              db,
              root,
              1L,
              buildGrowthPacket("Crest_Star1", slot, targetSlots[slot]),
              FIXED_CLOCK,
              "grow-s" + slot);
      check(res.succeeded(), "growth slot " + slot + " succeeded");
      check(res.statusRevision() == revBefore + 1, "growth bumped revision");
      check(
          scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBefore - cost.goldCost(),
          "growth exact gold deducted");
      check(
          scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'")
              == essBefore - cost.essenceCount(),
          "growth exact essence deducted");
    }

    // Verify 0x1AA4 DetailGrowthRate contains exact 4-slot values on next valid increment (+2 on slot 0 -> 8)
    DispatchResult growMore =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildGrowthPacket("Crest_Star1", 0, 2), FIXED_CLOCK, "grow-s0-more");
    check(growMore.succeeded(), "slot 0 second growth succeeded");
    verifyGrowthReply(growMore.reply(), 0, "Crest_Star1", new int[] {8, 4, 8, 5});

    // Overflow slot 0 (+3 -> 11 > 10) rejected with 0 deduction
    long essBeforeOverflow = scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'");
    DispatchResult overflow =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildGrowthPacket("Crest_Star1", 0, 3), FIXED_CLOCK, "grow-overflow");
    check(overflow.status() == L013CrestAdvancementHandler.STATUS_CAP_REACHED, "growth cap enforced");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'") == essBeforeOverflow,
        "overflow 0 essence deducted");

    // Verify zero-deviation stats & combat power with enhance + growth + base collection
    ProjectedStatus withGrowth =
        L013CrestPassiveAggregator.projectPlayerStatus(db, root, statusCalc, "WARRIOR", 60, snap);
    Map<String, Double> expectedCombined = new TreeMap<>(L013CrestCurveTable.enhanceBonuses(1, 5));
    L013CrestCurveTable.growthBonuses(1, new int[] {8, 4, 8, 5})
        .forEach((k, v) -> expectedCombined.merge(k, v, Double::sum));
    verifyZeroDrift(statusCalc, powerCalc, "WARRIOR", 60, snap, withGrowth, expectedCombined);
    check(withGrowth.combatPower() > preGrowth.combatPower(), "combat power increased after growth");

    // Verify base collection + crest breakdown
    PassiveBreakdown breakdown = L013CrestPassiveAggregator.aggregate(db, root, 1L);
    check(
        Math.abs(breakdown.baseCollectionBonuses().getOrDefault("AttackPower", 0.0) - 25.0) < 1e-9,
        "base crest collection group AttackPower=25.0");
    check(
        Math.abs(
                breakdown.totalBonuses().get("AttackPower")
                    - (25.0 + expectedCombined.get("AttackPower")))
            < 1e-9,
        "total passive AttackPower = base + crest");

    // Paid reset (0x70E6) with insufficient gold rejected
    long savedGold = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    execSql(db, "UPDATE game_character SET gold=100 WHERE id=1");
    DispatchResult poorReset =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildResetPacket("Crest_Star1"), FIXED_CLOCK, "reset-poor");
    check(
        poorReset.status() == L013CrestAdvancementHandler.STATUS_INSUFFICIENT_RESOURCES,
        "reset rejected when gold insufficient");
    check(scalar(db, "SELECT gold FROM game_character WHERE id=1") == 100, "poor reset 0 gold spent");

    // Restore gold and execute paid reset (0x70E6)
    execSql(db, "UPDATE game_character SET gold=" + savedGold + " WHERE id=1");
    long revBeforeReset = revision(db, 1L);
    long resetCost = L013CrestCurveTable.resetGoldCost(1);
    DispatchResult resetOk =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildResetPacket("Crest_Star1"), FIXED_CLOCK, "reset-ok");
    check(resetOk.succeeded(), "paid reset succeeded");
    verifyResetReply(resetOk.reply(), 0, "Crest_Star1");
    check(resetOk.enhanceLevel() == 5, "reset preserves enhance level");
    check(resetOk.statusRevision() == revBeforeReset + 1, "reset bumps revision");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == savedGold - resetCost,
        "reset deducted exact gold cost");
    check(
        scalar(db, "SELECT count(*) FROM p9_traits WHERE owner=1 AND k='growth:Crest_Star1'") == 0,
        "reset cleared p9_traits growth");

    // Verify exact 0.0 deviation rollback to pre-growth stats and combat power
    ProjectedStatus postReset =
        L013CrestPassiveAggregator.projectPlayerStatus(db, root, statusCalc, "WARRIOR", 60, snap);
    check(postReset.values().equals(preGrowth.values()), "post-reset stats rolled back with 0 drift");
    check(
        Float.compare(postReset.combatPower(), preGrowth.combatPower()) == 0,
        "post-reset combat power rolled back with 0 drift");

    // Second reset with zero growth must be rejected cleanly
    long goldAfterReset = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    DispatchResult doubleReset =
        L013CrestAdvancementHandler.dispatch(
            db, root, 1L, buildResetPacket("Crest_Star1"), FIXED_CLOCK, "reset-empty");
    check(!doubleReset.succeeded(), "reset on zero growth rejected");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldAfterReset,
        "zero-growth reset 0 gold spent");
  }

  private static void testConcurrentReplayEnhanceAndGrowth(Database db, String root)
      throws Exception {
    // Prepare Crest_Star2 (2-star: maxEnhanceLevel=7, maxSlotGrowth=15) at enhance_level=6, slot0=14
    execSql(
        db,
        "INSERT OR REPLACE INTO l013_crest_advancement("
            + "account_id,character_id,crest_id,star_tier,enhance_level,"
            + "slot0_growth,slot1_growth,slot2_growth,slot3_growth,updated_at)"
            + " VALUES(10,1,'Crest_Star2',2,6,14,0,0,0,1760000000)");
    EnhanceCost lastEnhCost = L013CrestCurveTable.enhanceCost(2, 6); // 6 -> 7
    long goldBefore = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long matBefore =
        scalar(
            db,
            "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=2");

    int threads = 8;
    CyclicBarrier enhBarrier = new CyclicBarrier(threads);
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Future<DispatchResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        final int idx = i;
        futures.add(
            pool.submit(
                () -> {
                  enhBarrier.await(10, TimeUnit.SECONDS);
                  return L013CrestAdvancementHandler.dispatch(
                      db,
                      root,
                      1L,
                      buildEnhancePacket(
                          List.of(new Phase9Wire.Trace(3, 2, lastEnhCost.materialCount())),
                          "Crest_Star2"),
                      FIXED_CLOCK,
                      "race-enh-" + idx);
                }));
      }
      int okCount = 0;
      int capCount = 0;
      for (Future<DispatchResult> f : futures) {
        DispatchResult r = f.get(20, TimeUnit.SECONDS);
        if (r.succeeded()) {
          okCount++;
        } else if (r.status() == L013CrestAdvancementHandler.STATUS_CAP_REACHED) {
          capCount++;
        }
      }
      check(okCount == 1 && capCount == threads - 1, "concurrent enhance replay: exactly 1 succeeds");
    }
    check(
        scalar(
                db,
                "SELECT enhance_level FROM l013_crest_advancement WHERE account_id=10 AND crest_id='Crest_Star2'")
            == 7,
        "concurrent enhance final level == 7");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1")
            == goldBefore - lastEnhCost.goldCost(),
        "concurrent enhance gold deducted exactly once");
    check(
        scalar(
                db,
                "SELECT stack_count FROM character_inventory WHERE character_id=1 AND tab=3 AND slot_index=2")
            == matBefore - lastEnhCost.materialCount(),
        "concurrent enhance material deducted exactly once");

    // Concurrent growth replay at slot0 = 14 -> 15 (maxSlotGrowth = 15) with identical requestKey
    GrowthCost lastGrowCost = L013CrestCurveTable.growthCost(2, 0, 14, 1);
    long essBefore = scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'");
    long goldBeforeGrow = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    CyclicBarrier growBarrier = new CyclicBarrier(threads);
    try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
      List<Future<DispatchResult>> futures = new ArrayList<>();
      for (int i = 0; i < threads; i++) {
        futures.add(
            pool.submit(
                () -> {
                  growBarrier.await(10, TimeUnit.SECONDS);
                  return L013CrestAdvancementHandler.dispatch(
                      db,
                      root,
                      1L,
                      buildGrowthPacket("Crest_Star2", 0, 1),
                      FIXED_CLOCK,
                      "same-replay-key");
                }));
      }
      int okCount = 0;
      for (Future<DispatchResult> f : futures) {
        if (f.get(20, TimeUnit.SECONDS).succeeded()) {
          okCount++;
        }
      }
      check(okCount == 1, "concurrent growth replay: exactly 1 succeeds");
    }
    check(
        scalar(
                db,
                "SELECT slot0_growth FROM l013_crest_advancement WHERE account_id=10 AND crest_id='Crest_Star2'")
            == 15,
        "concurrent growth final slot0 == 15");
    check(
        scalar(db, "SELECT n FROM p9_goods WHERE owner=1 AND item='P9_Essence'")
            == essBefore - lastGrowCost.essenceCount(),
        "concurrent growth essence deducted once");
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1")
            == goldBeforeGrow - lastGrowCost.goldCost(),
        "concurrent growth gold deducted once");
    check(
        scalar(db, "SELECT count(*) FROM l013_crest_audit_log WHERE request_key='same-replay-key'")
            == 1,
        "audit log recorded replay key exactly once");
  }

  private static void testOfficialEmptyValueXmlAndMalformedStarCompat(
      Database db, Path officialRoot) throws Exception {
    Path dbDir = Files.createDirectories(officialRoot.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CrestCollectionInfo_CN.xml"),
        """
        <allm><CrestCollectionInfo>
          <Crests>
            <item><key value="Crest_Official_A"/><value/></item>
            <item><key value="Crest_Official_Legend"/><value/></item>
            <item><key value="Crest_Official_Bad"/><value value="BAD"/></item>
            <item><key value="Crest_Official_NaN"/><value value="NaN"/></item>
            <item><key value="Crest_Official_Explicit3"/><value value="3"/></item>
          </Crests>
          <CollectionGroups><item><Collections>
            <item><Id value="CrestGroup_Official"/>
              <Crests>
                <item value="Crest_Official_A"/>
                <item value="Crest_Official_Legend"/>
                <item value="Crest_Official_Bad"/>
                <item value="Crest_Official_NaN"/>
                <item value="Crest_Official_Explicit3"/>
              </Crests>
            </item>
          </Collections></item></CollectionGroups>
          <CollectionEffects>
            <item><Id value="CrestGroup_Official"/>
              <Crests>
                <item value="Crest_Official_A"/>
                <item value="Crest_Official_Legend"/>
                <item value="Crest_Official_Bad"/>
                <item value="Crest_Official_NaN"/>
                <item value="Crest_Official_Explicit3"/>
              </Crests>
              <Status><item><key value="AttackPower"/><value value="15.0"/></item></Status>
            </item>
          </CollectionEffects>
        </CrestCollectionInfo></allm>
        """);
    String resRoot = officialRoot.toString();

    // Malformed <value value="BAD"/> and <value value="NaN"/> must not break parsing of sibling entries
    Map<String, Integer> explicitStars = L013CrestCurveTable.loadXmlStars(resRoot);
    check(explicitStars.size() == 1, "only valid explicit integer star loaded into explicitStars");
    check(
        Integer.valueOf(3).equals(explicitStars.get("Crest_Official_Explicit3")),
        "sibling valid explicit star parsed normally");

    // 1. Empty <value/> without ItemInfo table -> fallback starTier=1
    try (Connection conn = db.open()) {
      CrestMeta officialA = L013CrestCurveTable.resolveMeta(conn, resRoot, "Crest_Official_A");
      check(officialA.starTier() == 1, "empty <value/> without ItemInfo falls back to star 1");
      check(officialA.maxEnhanceLevel() == 5, "fallback star 1 maxEnhanceLevel=5");

      CrestMeta badValNoItem = L013CrestCurveTable.resolveMeta(conn, resRoot, "Crest_Official_Bad");
      check(badValNoItem.starTier() == 1, "<value value='BAD'/> without ItemInfo falls back to star 1");

      CrestMeta explicit3 =
          L013CrestCurveTable.resolveMeta(conn, resRoot, "Crest_Official_Explicit3");
      check(explicit3.starTier() == 3, "explicit star 3 preserved alongside empty/bad entries");
    }

    // 2. Empty <value/> and <value value="NaN"/> with ItemInfo(REGISTER_CREST) -> Grade mapped star
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " UsableInfo_UseEffect TEXT, UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    execSql(
        db,
        "INSERT INTO ItemInfo(row_id,Id,Grade,UsableInfo_UseEffect,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + "(1,'Maker_Official_Legend','LOW','MAKE_SPECIFIC_CREST','CrestId','Crest_Official_Legend'),"
            + "(2,'Item_Official_Legend','LEGEND','REGISTER_CREST','CrestId','Crest_Official_Legend'),"
            + "(3,'Item_Official_NaN','HIGH','REGISTER_CREST','CrestId','Crest_Official_NaN')");
    try (Connection conn = db.open()) {
      CrestMeta legendMeta =
          L013CrestCurveTable.resolveMeta(conn, resRoot, "Crest_Official_Legend");
      check(legendMeta.starTier() == 4, "empty <value/> with ItemInfo Grade=LEGEND resolves to star 4");
      check(legendMeta.maxEnhanceLevel() == 12, "star 4 maxEnhanceLevel=12");

      CrestMeta nanMeta = L013CrestCurveTable.resolveMeta(conn, resRoot, "Crest_Official_NaN");
      check(nanMeta.starTier() == 3, "<value value='NaN'/> with ItemInfo Grade=HIGH resolves to star 3");

      boolean threwUnknown = false;
      try {
        L013CrestCurveTable.resolveMeta(conn, resRoot, "Crest_Totally_Unknown");
      } catch (IllegalArgumentException expected) {
        threwUnknown = expected.getMessage().contains("Unknown crestId");
      }
      check(threwUnknown, "unknown crest absent from catalogue and ItemInfo throws IllegalArgumentException");
    }

    // 3. Dispatch on owned empty-<value/> crest succeeds with star-1 curve
    execSql(db, "INSERT OR IGNORE INTO p4_account_collection VALUES(10,'CREST','Crest_Official_A')");
    EnhanceCost star1Lv0 = L013CrestCurveTable.enhanceCost(1, 0);
    DispatchResult officialEnh =
        L013CrestAdvancementHandler.dispatch(
            db,
            resRoot,
            1L,
            buildEnhancePacket(
                List.of(new Phase9Wire.Trace(3, 1, star1Lv0.materialCount())), "Crest_Official_A"),
            FIXED_CLOCK,
            "official-empty-enh-1");
    check(officialEnh.succeeded(), "dispatch enhance on official empty <value/> crest succeeded");
    check(officialEnh.enhanceLevel() == 1, "official empty <value/> crest enhanced to Lv 1");
    verifyEnhanceReply(officialEnh.reply(), 0, "Crest_Official_A", 1);

    // 4. Dispatch on unknown crestId returns structured non-zero rejection without uncaught exception
    long goldBeforeUnknown = scalar(db, "SELECT gold FROM game_character WHERE id=1");
    long revBeforeUnknown = revision(db, 1L);
    DispatchResult unknownRes =
        L013CrestAdvancementHandler.dispatch(
            db,
            resRoot,
            1L,
            buildEnhancePacket(List.of(new Phase9Wire.Trace(3, 1, 1)), "Crest_Totally_Unknown"),
            FIXED_CLOCK,
            "unknown-crest-1");
    check(
        unknownRes.status() == L013CrestAdvancementHandler.STATUS_INVALID_REQUEST,
        "unknown crestId returns STATUS_INVALID_REQUEST");
    verifyEnhanceReply(
        unknownRes.reply(),
        L013CrestAdvancementHandler.STATUS_INVALID_REQUEST,
        "Crest_Totally_Unknown",
        0);
    check(
        scalar(db, "SELECT gold FROM game_character WHERE id=1") == goldBeforeUnknown,
        "unknown crestId deducts 0 gold");
    check(revision(db, 1L) == revBeforeUnknown, "unknown crestId bumps 0 revision");
  }

  private static void verifyZeroDrift(
      PlayerStatusCalculator statusCalc,
      StageCombatPowerCalculator powerCalc,
      String classCode,
      int level,
      EquipmentSnapshot snap,
      ProjectedStatus projected,
      Map<String, Double> expectedCrestDelta) {
    PlayerStatusCalculator.Result base = statusCalc.calculate(classCode, level, snap);
    check(projected.crestDelta().equals(expectedCrestDelta), "crest delta matches curve table");
    Map<String, Double> expectedMerged = new TreeMap<>(base.values());
    expectedCrestDelta.forEach((k, v) -> expectedMerged.merge(k, v, Double::sum));
    check(projected.values().equals(expectedMerged), "merged player stats have 0.0 drift");
    float expectedPower = powerCalc.calculate(classCode, level, expectedMerged);
    check(
        Float.compare(projected.combatPower(), expectedPower) == 0,
        "StageCombatPowerCalculator has 0.0 drift");
  }

  private static void verifyEnhanceReply(
      Packet reply, int expectedStatus, String expectedCrest, int expectedLevel) {
    check(reply != null && reply.opcode() == 0x6AE5, "0x6AE5 reply opcode");
    ByteBuffer buf = ByteBuffer.wrap(reply.body()).order(ByteOrder.LITTLE_ENDIAN);
    check(buf.getInt() == expectedStatus, "0x6AE5 status");
    check(expectedCrest.equals(readWide(buf)), "0x6AE5 crestId");
    check(buf.getInt() == expectedLevel, "0x6AE5 level");
    check(!buf.hasRemaining(), "0x6AE5 no trailing bytes");
  }

  private static void verifyGrowthReply(
      Packet reply, int expectedStatus, String expectedCrest, int[] expectedSlots) {
    check(reply != null && reply.opcode() == 0x1AA4, "0x1AA4 reply opcode");
    ByteBuffer buf = ByteBuffer.wrap(reply.body()).order(ByteOrder.LITTLE_ENDIAN);
    check(buf.getInt() == expectedStatus, "0x1AA4 status");
    check(expectedCrest.equals(readWide(buf)), "0x1AA4 crestId");
    int expectedTotal = 0;
    for (int v : expectedSlots) {
      expectedTotal += v;
    }
    check(buf.getInt() == expectedTotal, "0x1AA4 totalGrowthRate");
    check(buf.getInt() == expectedSlots.length, "0x1AA4 detail count");
    check(Short.toUnsignedInt(buf.getShort()) == OpcodeHash.hash16("DetailGrowthRate"), "DetailGrowthRate tag");
    check(Short.toUnsignedInt(buf.getShort()) == Phase8EconomyCodec.ARRAY_TAG, "DetailGrowthRate array tag");
    check(buf.getInt() == expectedSlots.length, "DetailGrowthRate array length");
    for (int expected : expectedSlots) {
      check(buf.getInt() == expected, "DetailGrowthRate slot value");
    }
    check(!buf.hasRemaining(), "0x1AA4 no trailing bytes");
  }

  private static void verifyResetReply(Packet reply, int expectedStatus, String expectedCrest) {
    check(reply != null && reply.opcode() == 0xAD16, "0xAD16 reply opcode");
    ByteBuffer buf = ByteBuffer.wrap(reply.body()).order(ByteOrder.LITTLE_ENDIAN);
    check(buf.getInt() == expectedStatus, "0xAD16 status");
    check(expectedCrest.equals(readWide(buf)), "0xAD16 crestId");
    check(!buf.hasRemaining(), "0xAD16 no trailing bytes");
  }

  private static String readWide(ByteBuffer buf) {
    int n = Short.toUnsignedInt(buf.getShort());
    byte[] raw = new byte[(n - 1) * 2];
    buf.get(raw);
    check(Short.toUnsignedInt(buf.getShort()) == 0, "wide string NUL terminator");
    return new String(raw, StandardCharsets.UTF_16LE);
  }

  private static Packet buildEnhancePacket(List<Phase9Wire.Trace> traces, String crestId) {
    return wirePacket(0x2267, traces, crestId);
  }

  private static Packet buildGrowthPacket(String crestId, int slot, int steps) {
    return wirePacket(0xAA10, crestId, slot, steps);
  }

  private static Packet buildResetPacket(String crestId) {
    return wirePacket(0x70E6, crestId);
  }

  private static Packet wirePacket(int opcode, Object... fields) {
    Phase9Wire.Shape shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == opcode).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 0; // sequence byte
    int total = org.jfzr.protocol.FrameCodec.HEADER_LEN + body.length;
    int stream = org.jfzr.protocol.FrameCodec.HASH_NETSTREAM;
    int crc = 0;
    crc = crcStep(crc, total);
    crc = crcStep(crc, total >>> 8);
    crc = crcStep(crc, stream);
    crc = crcStep(crc, stream >>> 8);
    crc = crcStep(crc, opcode);
    crc = crcStep(crc, opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) (crc >>> 8);
    body[body.length - 1] = (byte) crc;
    return new Packet(opcode, body);
  }

  private static int crcStep(int crc, int input) {
    int v = crc ^ ((input & 0xFF) << 8);
    for (int bit = 0; bit < 8; bit++) {
      v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
    }
    return v;
  }

  private static void writeResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CrestCollectionInfo_CN.xml"),
        """
        <allm><CrestCollectionInfo>
          <Crests>
            <item><key value="Crest_Star1"/><value value="1"/></item>
            <item><key value="Crest_Star2"/><value value="2"/></item>
            <item><key value="Crest_Star3_Unowned"/><value value="3"/></item>
          </Crests>
          <CollectionGroups><item><Collections>
            <item><Id value="CrestGroup_Starter"/>
              <Crests><item value="Crest_Star1"/><item value="Crest_Star2"/></Crests>
            </item>
          </Collections></item></CollectionGroups>
          <CollectionEffects>
            <item><Id value="CrestGroup_Starter"/>
              <Crests><item value="Crest_Star1"/><item value="Crest_Star2"/></Crests>
              <Status><item><key value="AttackPower"/><value value="25.0"/></item></Status>
            </item>
          </CollectionEffects>
        </CrestCollectionInfo></allm>
        """);
    Path formulaDir = Files.createDirectories(root.resolve("Common/Script/Formula"));
    Files.writeString(
        formulaDir.resolve("PlayerStatus.lua"),
        """
        PlayerStatus["DEFAULT"]["AttackPower"].Basis = 100;
        PlayerStatus["DEFAULT"]["AttackPower"].Increment = 10;
        PlayerStatus["DEFAULT"]["CriticalRating"].Basis = 200;
        PlayerStatus["DEFAULT"]["CriticalRating"].Increment = 5;
        PlayerStatus["DEFAULT"]["MaxHp"].Basis = 1000;
        PlayerStatus["DEFAULT"]["MaxHp"].Increment = 50;
        PlayerStatus["DEFAULT"]["AttackSpeed"].Basis = 100;
        PlayerStatus["DEFAULT"]["AttackSpeed"].Increment = 0;
        PlayerStatus["WARRIOR"]["AttackPower"].Basis = 120;
        PlayerStatus["WARRIOR"]["AttackPower"].Increment = 12;
        PlayerStatus["WARRIOR"]["AttackSpeed"].Basis = 100;
        PlayerStatus["WARRIOR"]["AttackSpeed"].Increment = 0;
        PlayerStatus["WARRIOR"]["CriticalRating"].Basis = 220;
        PlayerStatus["WARRIOR"]["CriticalRating"].Increment = 6;
        PlayerStatus["WARRIOR"]["MaxHp"].Basis = 1200;
        PlayerStatus["WARRIOR"]["MaxHp"].Increment = 60;
        """);
    Files.writeString(
        formulaDir.resolve("UpdateStatus.lua"),
        """
        local hasFloatStatusList = { "AttackPower", "AttackSpeed", "CriticalRating", "CriticalDamageRate", "DamagePlusRate" }
        function CommonStatusInit(actor)
          actor:SetFloat("AttackSpeed", 100.0);
          actor:SetFloat("CriticalDamageRate", 1.5);
          actor:SetFloat("DamagePlusRate", 0.0);
        end
        function CalculatePlayerStatus(actor)
          actor:SetFloat("AttackSpeed", 100.0);
        end
        """);
  }

  private static void seedDatabase(Database db) throws Exception {
    for (String sql :
        List.of(
            "CREATE TABLE account(id INTEGER PRIMARY KEY,login TEXT UNIQUE NOT NULL)",
            "CREATE TABLE game_character(id INTEGER PRIMARY KEY,account_id INTEGER NOT NULL,"
                + "slot_index INTEGER DEFAULT 0,name TEXT UNIQUE NOT NULL,class_id INTEGER DEFAULT 1,"
                + "level INTEGER DEFAULT 60,gold INTEGER DEFAULT 10000000,delete_at TEXT)",
            "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "character_id INTEGER NOT NULL,tab INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
                + "item_id TEXT NOT NULL,stack_count INTEGER NOT NULL,equipped INTEGER DEFAULT 0,"
                + "expire_time TEXT DEFAULT '')",
            "CREATE TABLE p4_account_collection(account_id INTEGER NOT NULL,category TEXT NOT NULL,"
                + "collection_id TEXT NOT NULL,PRIMARY KEY(account_id,category,collection_id))",
            "CREATE TABLE p3_status_revision(character_id INTEGER PRIMARY KEY,revision INTEGER NOT NULL DEFAULT 0)",
            "CREATE TABLE character_quest_title(oid INTEGER PRIMARY KEY,character_id INTEGER,title_id TEXT,expire_time TEXT)",
            "CREATE TABLE quest_title_definition(title_id TEXT PRIMARY KEY,definition_xml TEXT)",
            "CREATE TABLE p4_selected_title(character_id INTEGER NOT NULL,slot INTEGER NOT NULL,oid INTEGER NOT NULL,PRIMARY KEY(character_id,slot))",
            "CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY,ClassType INTEGER,Id TEXT,BaseStatusId TEXT)",
            "CREATE TABLE DefaultStatusData(row_id INTEGER PRIMARY KEY,Key TEXT,StatusType TEXT,Range TEXT)",
            "CREATE TABLE character_quest_permanent_stat(character_id INTEGER,status_key TEXT,value INTEGER)",
            "CREATE TABLE account_vip(account_id INTEGER,membership_expire TEXT,vip_point INTEGER)",
            "CREATE TABLE vip_effect_status(status_key TEXT,status_value REAL,vip_step TEXT,step_level INTEGER)",
            "CREATE TABLE vip_level_rule(level INTEGER,min_point INTEGER,tier TEXT,sub INTEGER)",
            "CREATE TABLE stage_combat_power_setting(key TEXT PRIMARY KEY,value REAL)",
            "INSERT INTO stage_combat_power_setting VALUES('percent',100.0),('primary_step',20.0),"
                + "('primary_linear',0.0005),('primary_step_bonus',0.03),('attack_factor',1.0),"
                + "('critical_BaseProbability',1.0),('critical_DeltaPerValueDiff',1.0),"
                + "('critical_Min',0.0),('critical_Max',6.0)",
            "CREATE TABLE stage_combat_power_critical_requirement(level INTEGER PRIMARY KEY,required_rating REAL)",
            "INSERT INTO stage_combat_power_critical_requirement VALUES(60, 1800.0)",
            "INSERT INTO ClassInfo VALUES(1, 1, 'WARRIOR', '')",
            "INSERT INTO DefaultStatusData VALUES(1,'AttackPower','Float',''),"
                + "(2,'AttackSpeed','Float',''),(3,'CriticalRating','Float',''),"
                + "(4,'CriticalDamageRate','Float',''),(5,'DamagePlusRate','Float',''),"
                + "(6,'MaxHp','Int64','')",
            "INSERT INTO account VALUES(10, 'l013_tester')",
            "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
                + " VALUES(1, 10, 0, 'CrestHero', 1, 60, 10000000)",
            "INSERT INTO p4_account_collection VALUES(10,'CREST','Crest_Star1'),"
                + "(10,'CREST','Crest_Star2'),(10,'CREST','CrestGroup_Starter')",
            "INSERT INTO character_inventory(character_id,tab,slot_index,item_id,stack_count) VALUES"
                + "(1,3,1,'Material_Crest_NormalGrowth',200),"
                + "(1,3,2,'Material_Crest_AdvancedGrowth',200)")) {
      execSql(db, sql);
    }
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO p9_goods(owner,item,n) VALUES(1,'P9_Essence',500)");
    CollectionPassiveService.invalidateAll();
  }

  private static long revision(Database db, long characterId) throws Exception {
    return scalar(
        db,
        "SELECT coalesce((SELECT revision FROM p3_status_revision WHERE character_id="
            + characterId
            + "),0)");
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "expected scalar row: " + sql);
      return rs.getLong(1);
    }
  }
}
