// 【模块职责】验证 L012 卡牌状态同步操作码集合、被动缓存失效空安全钩子与 0x4FBB 过期/映射守卫。
// 【上游入口与下游输出】独立临时 SQLite 与合成 XML 回归入口，不触碰生产库；全绿打印 PASS 摘要。
// 【线程模型与不变量】单线程隔离验证；失败路径严禁扣道具、发卡、失效缓存或误推状态同步。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 L012 钩子或 0x4FBB 规则后须先构建 server.jar 再运行本测试。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l012.L012CardSyncAndCacheHook;
import org.jfzr.expansion.l012.L012UseCardItemHandler;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9WireCardCollection;
import org.jfzr.feature.WriteTxn;

public final class L012SyncAndUseCardItemTest {
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private static void check(boolean ok, String message) {
    if (!ok) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static void rejectsIllegalArgument(Action action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + message + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + message);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing scalar row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l012-sync-card-test-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l012.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testInv08StatusSyncOpcodeSetCompleteness();
        testNullSafeOfflineHookBehavior();
        testPassiveCacheInvalidationAfterStarUpgradeAndDecision(db, resRoot.toString());
        testUseCardItemExpirationGuardAndItemInfoMapping(db, resRoot.toString());
        testUseCardItemInTxnAndPipeDelimitedParams(db, resRoot.toString());
      }
      System.out.println("PASS L012SyncAndUseCardItemTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testInv08StatusSyncOpcodeSetCompleteness() {
    Set<Integer> expected =
        Set.of(0x544F, 0x9510, 0xF3B8, 0x1CDC, 0x9077, 0x135B, 0x7151, 0x4FBB);
    Set<Integer> actual = L012CardSyncAndCacheHook.L012_CARD_STATUS_SYNC_OPCODES;
    check(actual.equals(expected), "INV-08 卡牌状态同步操作码集合必须完整覆盖全部 8 项操作码");
    for (int opcode : expected) {
      check(
          L012CardSyncAndCacheHook.requiresStatusSync(opcode),
          "requiresStatusSync 必须对 0x" + Integer.toHexString(opcode) + " 返回 true");
    }
    check(!L012CardSyncAndCacheHook.requiresStatusSync(0xB5E2), "重抽操作码 0xB5E2 不属于状态同步集合");
    check(!L012CardSyncAndCacheHook.requiresStatusSync(0x9999), "未知操作码不属于状态同步集合");
    boolean immutable = false;
    try {
      actual.add(0x1111);
    } catch (UnsupportedOperationException expectedEx) {
      immutable = true;
    }
    check(immutable, "L012_CARD_STATUS_SYNC_OPCODES 必须为不可变集合");
  }

  private static void testNullSafeOfflineHookBehavior() {
    L012CardSyncAndCacheHook noopHook = L012CardSyncAndCacheHook.of(null, null);
    check(!noopHook.invalidateAccount(1L), "未注入被动缓存服务时 invalidateAccount 安全 no-op");
    var outcome = noopHook.onCardWriteCommitted(1L, 0x544F, true, null, null);
    check(
        !outcome.cacheInvalidated() && !outcome.statusSyncTriggered(),
        "离线无回调环境执行 onCardWriteCommitted 不抛 NPE");

    var defaultOffline =
        L012CardSyncAndCacheHook.afterCommit(1L, 0x544F, true, null, null);
    check(
        defaultOffline.cacheInvalidated() && !defaultOffline.statusSyncTriggered(),
        "默认钩子在离线无会话时仍失效被动缓存且安全跳过状态推送");
  }

  private static void testPassiveCacheInvalidationAfterStarUpgradeAndDecision(
      Database db, String root) throws Exception {
    CollectionPassiveService.invalidateAll();
    Phase9WireCardCollection.collectCards(db, 1L, "Card_Alpha", 4, root);
    Phase9WireCardCollection.equipDeckSlot(db, 1L, 0, "Card_Alpha", root, 1000L);

    Map<String, Double> initial = CollectionPassiveService.bonuses(db, root, 101L);
    check(Double.valueOf(12.0).equals(initial.get("AttackPower")), "初始卡组静态被动 AttackPower=12.0");
    long hitsBefore = CollectionPassiveService.cacheHits();
    CollectionPassiveService.bonuses(db, root, 101L);
    check(CollectionPassiveService.cacheHits() == hitsBefore + 1, "二次读取命中被动属性缓存");

    AtomicInteger statusSyncCount = new AtomicInteger();
    L012CardSyncAndCacheHook hook =
        L012CardSyncAndCacheHook.of(
            CollectionPassiveService::invalidateAccount,
            (ctx, session) -> statusSyncCount.incrementAndGet());

    // 1. 失败写路径不得失效缓存或触发状态同步
    long missesBeforeFail = CollectionPassiveService.cacheMisses();
    var failedOutcome = hook.onCardWriteCommitted(1L, 0x544F, false, null, null);
    check(
        !failedOutcome.cacheInvalidated()
            && !failedOutcome.statusSyncTriggered()
            && statusSyncCount.get() == 0,
        "失败写路径不得触发缓存失效与状态同步");
    CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeFail,
        "失败写路径后缓存仍保持命中");

    // 2. 卡牌升星（0x544F）提交后触发被动缓存失效与状态同步
    Phase9WireCardCollection.upgradeCardStar(db, 1L, "Card_Alpha", 1, root);
    long missesBeforeUpgrade = CollectionPassiveService.cacheMisses();
    var upgradeOutcome = hook.onCardWriteCommitted(1L, 0x544F, true, null, null);
    check(
        upgradeOutcome.cacheInvalidated()
            && upgradeOutcome.statusSyncTriggered()
            && statusSyncCount.get() == 1,
        "0x544F 卡牌升星后必须失效被动缓存并触发状态同步");
    CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeUpgrade + 1,
        "0x544F 后再次读取被动属性必须发生缓存未命中（已失效重算）");

    // 3. 定卡（0x1CDC 与 0x9077）提交后触发被动缓存失效与状态同步
    for (int decisionOp : List.of(0x1CDC, 0x9077)) {
      long hitsWarm = CollectionPassiveService.cacheHits();
      CollectionPassiveService.bonuses(db, root, 101L);
      check(CollectionPassiveService.cacheHits() == hitsWarm + 1, "定卡前缓存已预热命中");
      long missesBeforeDecision = CollectionPassiveService.cacheMisses();
      int syncBefore = statusSyncCount.get();
      var decisionOutcome = hook.onCardWriteCommitted(1L, decisionOp, true, null, null);
      check(
          decisionOutcome.cacheInvalidated()
              && decisionOutcome.statusSyncTriggered()
              && statusSyncCount.get() == syncBefore + 1,
          "定卡 0x" + Integer.toHexString(decisionOp) + " 必须失效被动缓存并触发状态同步");
      CollectionPassiveService.bonuses(db, root, 101L);
      check(
          CollectionPassiveService.cacheMisses() == missesBeforeDecision + 1,
          "定卡 0x" + Integer.toHexString(decisionOp) + " 后再次读取被动属性发生缓存失效重算");
    }
  }

  private static void testUseCardItemExpirationGuardAndItemInfoMapping(Database db, String root)
      throws Exception {
    Instant fixedNow = Instant.parse("2026-06-15T12:00:00Z");
    Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
    AtomicInteger syncCalls = new AtomicInteger();
    L012CardSyncAndCacheHook hook =
        L012CardSyncAndCacheHook.of(
            CollectionPassiveService::invalidateAccount,
            (ctx, session) -> syncCalls.incrementAndGet());
    L012UseCardItemHandler handler = new L012UseCardItemHandler(hook, fixedClock);

    // 准备 ItemInfo 参数映射与背包测试样本
    execSql(
        db,
        "INSERT INTO ItemInfo(row_id,Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + " (1,'Item_Pack_Alpha','LOW','CardId','Card_Alpha'),"
            + " (2,'Item_Pack_Beta','RARE','RandomCardId','Card_Beta'),"
            + " (3,'Item_Pack_Broken','LOW','CardId','Card_NotInRandomInfo')");
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,item_id,stack_count,slot_index,tab,"
            + "equipped,expire_time) VALUES"
            + " (201,101,'Item_Pack_Alpha',2,10,1,0,'2026-06-15 11:59:59'),"
            + " (202,101,'Item_Pack_Alpha',2,11,1,0,'2026-06-15T12:00:00Z'),"
            + " (203,101,'Item_Pack_Alpha',3,12,1,0,NULL),"
            + " (204,101,'Item_Pack_Beta',1,13,1,0,''),"
            + " (205,101,'Card_Alpha',2,14,1,0,'2026-06-15 12:00:01'),"
            + " (206,101,'Card_Bogus_NotInWhitelist',2,15,1,0,NULL),"
            + " (207,101,'Item_Pack_Broken',2,16,1,0,NULL),"
            + " (208,101,'Item_Pack_Alpha',1,17,1,1,NULL),"
            + " (209,101,'Item_Pack_Alpha',1,18,1,0,'not-a-timestamp')");

    long alphaBefore =
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'");

    // 1. 已过期（expire_time < nowUtc）原子拒单，不扣道具、不发卡、不触发同步
    rejectsIllegalArgument(
        () -> handler.useCardItem(db, 1L, 101L, 10, 1, null, null),
        "0x4FBB 过期道具 (< nowUtc) 必须拒单");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=201") == 2,
        "过期拒单后背包数量不变");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'")
            == alphaBefore,
        "过期拒单后不发卡");
    check(syncCalls.get() == 0, "过期拒单后不触发状态同步");

    // 2. 临界过期（expire_time == nowUtc）原子拒单
    rejectsIllegalArgument(
        () -> handler.useCardItem(db, 1L, 101L, 11, 1, null, null),
        "0x4FBB 边界过期道具 (== nowUtc) 必须拒单");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=202") == 2,
        "边界过期拒单后背包数量不变");
    check(syncCalls.get() == 0, "边界过期拒单后不触发状态同步");

    // 3. 永久道具（expire_time IS NULL）+ ItemInfo CardId 映射成功，并失效被动缓存
    CollectionPassiveService.bonuses(db, root, 101L);
    long missesBeforeUse = CollectionPassiveService.cacheMisses();
    var resAlpha = handler.useCardItem(db, 1L, 101L, 12, 2, null, null);
    check(
        "Item_Pack_Alpha".equals(resAlpha.itemId())
            && "Card_Alpha".equals(resAlpha.resolvedCardId())
            && resAlpha.count() == 2
            && resAlpha.syncOutcome().cacheInvalidated()
            && resAlpha.syncOutcome().statusSyncTriggered(),
        "0x4FBB 通过 ItemInfo.UsableInfo_Params_key='CardId' 映射为 Card_Alpha 并触发后置同步");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=203") == 1,
        "0x4FBB 部分消耗后剩余 stack_count=1");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Alpha'")
            == alphaBefore + 2,
        "0x4FBB 映射后 Card_Alpha 数量增加 2");
    CollectionPassiveService.bonuses(db, root, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBeforeUse + 1,
        "0x4FBB 成功后被动属性缓存已失效");

    // 4. 永久道具（expire_time = ''）+ ItemInfo RandomCardId 映射成功且整组删除
    var resBeta = handler.useCardItem(db, 1L, 101L, 13, 1, null, null);
    check(
        "Card_Beta".equals(resBeta.resolvedCardId()) && syncCalls.get() == 2,
        "0x4FBB 空字符串 expire_time 永久放行并映射 RandomCardId -> Card_Beta");
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE id=204") == 0,
        "0x4FBB 耗尽堆叠后删除背包行");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Beta'")
            == 1,
        "0x4FBB 成功入库 Card_Beta");

    // 5. 未过期道具（expire_time > nowUtc）且无 ItemInfo 映射 -> 命中 RandomCardInfo 白名单回退
    var resFallback = handler.useCardItem(db, 1L, 101L, 14, 1, null, null);
    check(
        "Card_Alpha".equals(resFallback.resolvedCardId()) && syncCalls.get() == 3,
        "0x4FBB 无 ItemInfo 映射但 item_id 在 RandomCardInfo 白名单内时正常回退");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=205") == 1,
        "白名单回退正常扣减背包");

    // 6. 无映射且不在 RandomCardInfo 白名单 -> 原子拒单
    rejectsIllegalArgument(
        () -> handler.useCardItem(db, 1L, 101L, 15, 1, null, null),
        "0x4FBB 未映射且不在 RandomCardInfo 白名单的道具必须拒单");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=206") == 2,
        "非白名单拒单后背包数量不变");

    // 7. ItemInfo 映射到不存在于 RandomCardInfo 的卡 ID -> 原子拒单
    rejectsIllegalArgument(
        () -> handler.useCardItem(db, 1L, 101L, 16, 1, null, null),
        "0x4FBB 映射目标不在 RandomCardInfo 时必须拒单");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=207") == 2,
        "非法映射拒单后背包数量不变");

    // 8. 穿戴中道具与非法时间戳 -> 原子拒单
    rejectsIllegalArgument(
        () -> handler.useCardItem(db, 1L, 101L, 17, 1, null, null),
        "0x4FBB 穿戴中道具必须拒单");
    rejectsIllegalArgument(
        () -> handler.useCardItem(db, 1L, 101L, 18, 1, null, null),
        "0x4FBB 非法 expire_time 格式必须按 fail-closed 拒单");
    check(syncCalls.get() == 3, "所有拒单路径均未误触发状态同步");
  }

  private static void testUseCardItemInTxnAndPipeDelimitedParams(Database db, String root)
      throws Exception {
    Instant fixedNow = Instant.parse("2026-06-15T12:00:00Z");
    Clock fixedClock = Clock.fixed(fixedNow, ZoneOffset.UTC);
    AtomicInteger syncCalls = new AtomicInteger();
    L012CardSyncAndCacheHook hook =
        L012CardSyncAndCacheHook.of(
            CollectionPassiveService::invalidateAccount,
            (ctx, session) -> syncCalls.incrementAndGet());
    L012UseCardItemHandler handler = new L012UseCardItemHandler(hook, fixedClock);

    execSql(db, "INSERT INTO RandomCardInfo VALUES ('Card_Rare_01','RARE')");
    execSql(
        db,
        "INSERT INTO ItemInfo(row_id,Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + " (10,'Item_CardPack_Pipe','RARE','Type|CardId|Count','Card|Card_Rare_01|1'),"
            + " (11,'Item_CardPack_Mismatch','RARE','Type||CardId|Extra','Card||Card_Beta'),"
            + " (12,'Item_CardPack_PipeBad','RARE','Type|CardId|Count','Card|Card_Unknown|1')");
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,item_id,stack_count,slot_index,tab,"
            + "equipped,expire_time) VALUES"
            + " (301,101,'Item_CardPack_Pipe',2,30,1,0,NULL),"
            + " (302,101,'Item_CardPack_Mismatch',1,31,1,0,'2026-06-15 12:00:01'),"
            + " (303,101,'Item_CardPack_PipeBad',1,32,1,0,NULL),"
            + " (304,101,'Item_CardPack_Pipe',1,33,1,0,NULL),"
            + " (305,101,'Item_CardPack_Pipe',1,33,2,0,NULL)");

    // 1. 外层已持有 WriteTxn 时调用 useCardItemInTxn：毫秒级成功无 SQLITE_BUSY，且管道符多参数正确发卡
    execSql(
        db,
        "UPDATE p9_card_deck_summary SET stat_value=-1 WHERE account_id=1 AND stat_key='AttackPower'");
    long startNanos = System.nanoTime();
    L012UseCardItemHandler.UseCardResult pipeResult;
    try (Connection outerConn = db.open();
        WriteTxn outerTx = new WriteTxn(outerConn)) {
      pipeResult = handler.useCardItemInTxn(outerConn, 1L, 101L, 30, 1, 1, root);
      check(
          syncCalls.get() == 0
              && !pipeResult.syncOutcome().cacheInvalidated()
              && !pipeResult.syncOutcome().statusSyncTriggered(),
          "useCardItemInTxn 事务提交前不得提前触发 syncHook");
      outerTx.commit();
    }
    long elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L;
    check(elapsedMs < 2000L, "外层持锁调用 useCardItemInTxn 必须毫秒级返回无 SQLITE_BUSY, elapsedMs=" + elapsedMs);
    check(
        "Item_CardPack_Pipe".equals(pipeResult.itemId())
            && "Card_Rare_01".equals(pipeResult.resolvedCardId())
            && pipeResult.count() == 1,
        "管道符多参数卡包 Type|CardId|Count -> Card|Card_Rare_01|1 必须解析为 Card_Rare_01");
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=301") == 1,
        "useCardItemInTxn 正确扣减背包堆叠");
    check(
        scalar(
                db,
                "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rare_01'")
            == 1,
        "useCardItemInTxn 正确向 account_login_card 发放 Card_Rare_01");
    check(
        scalar(
                db,
                "SELECT CAST(stat_value AS INTEGER) FROM p9_card_deck_summary"
                    + " WHERE account_id=1 AND stat_key='AttackPower'")
            == 12,
        "mintCard 成功后若账号已存在卡组摘要则同步刷新 p9_card_deck_summary");

    // 2. 外层事务提交后在路由层回调 hook
    var afterCommitOutcome =
        hook.onCardWriteCommitted(
            1L, L012UseCardItemHandler.OPCODE_USE_CARD_ITEM, true, null, null);
    check(
        afterCommitOutcome.cacheInvalidated()
            && afterCommitOutcome.statusSyncTriggered()
            && syncCalls.get() == 1,
        "外层提交后回调 syncHook 正常失效缓存并触发状态同步");

    // 3. 管道符拆分数组长度不一致且含空段 -> 取 Math.min 并忽略空值，正确解析 Card_Beta
    long betaBefore =
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Beta'");
    try (Connection outerConn = db.open();
        WriteTxn outerTx = new WriteTxn(outerConn)) {
      var mismatchRes = handler.useCardItemInTxn(outerConn, 1L, 101L, 31, 1, 1, root);
      check("Card_Beta".equals(mismatchRes.resolvedCardId()), "管道符长度不一致与空段应正确解析为 Card_Beta");
      outerTx.commit();
    }
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE id=302") == 0,
        "耗尽堆叠后删除背包行");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Beta'")
            == betaBefore + 1,
        "长度不一致管道符卡包正确发卡");

    // 4. 管道符多参数中 CardId 不在 RandomCardInfo 白名单 -> 原子拒单
    try (Connection outerConn = db.open();
        WriteTxn outerTx = new WriteTxn(outerConn)) {
      rejectsIllegalArgument(
          () -> handler.useCardItemInTxn(outerConn, 1L, 101L, 32, 1, 1, root),
          "管道符多参数映射目标不在 RandomCardInfo 白名单时必须拒单");
      outerTx.commit();
    }
    check(
        scalar(db, "SELECT stack_count FROM character_inventory WHERE id=303") == 1,
        "非法管道符映射拒单后背包数量不变");

    // 5. 同一背包格跨页签存在重复 slot_index（tab < 0 未限定页签）-> 歧义拒单
    try (Connection outerConn = db.open();
        WriteTxn outerTx = new WriteTxn(outerConn)) {
      rejectsIllegalArgument(
          () -> handler.useCardItemInTxn(outerConn, 1L, 101L, 33, -1, 1, root),
          "同一 slot_index 跨页签存在重复记录时必须歧义拒单");
      outerTx.commit();
    }
    check(
        scalar(db, "SELECT count(*) FROM character_inventory WHERE id IN (304,305)") == 2,
        "跨页签歧义拒单后两个槽位均保持原样");
  }

  private static Path prepareResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Alpha"/>
            <RewardStatus><item><key value="AttackPower"/><value value="12.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Beta"/>
            <RewardStatus><item><key value="CritRate"/><value value="3.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static void seedSchema(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60,"
            + " gold INTEGER NOT NULL DEFAULT 50000)");
    execSql(
        db,
        "CREATE TABLE character_inventory (id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + " character_id INTEGER NOT NULL, item_id TEXT NOT NULL,"
            + " stack_count INTEGER NOT NULL DEFAULT 1, slot_index INTEGER DEFAULT 0,"
            + " tab INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0, expire_time TEXT)");
    execSql(
        db,
        "CREATE TABLE p4_account_collection (account_id INTEGER NOT NULL,"
            + " category TEXT NOT NULL, collection_id TEXT NOT NULL,"
            + " PRIMARY KEY(account_id,category,collection_id))");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    execSql(
        db,
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
    execSql(db, "INSERT INTO RandomCardInfo VALUES ('Card_Alpha','LOW'),('Card_Beta','RARE')");
  }
}
