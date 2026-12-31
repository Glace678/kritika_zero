// 【模块职责】端到端集成测试，验证 L012 单一事务内总路由、三轨账本与统一待定抽卡状态机全量通过 INV-01~INV-08。
// 【上下游】使用独立临时 SQLite 与合成 XML 覆盖 0x135B->0xB5E2->0x9077/0x1CDC->0x7151->0x9510/0xF3B8->0x544F->0x4FBB->0x034B。
// 【线程模型与不变量】固定 UTC 时钟与确定性种子；验证零跨级洗卡、零归零删行、零微秒截断、三轨一致与 PR994 前置拦截永久关闭。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.LoginProtocolMigration;
import org.jfzr.expansion.l012.L012AccountPointLedger;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointBalance;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointTrack;
import org.jfzr.expansion.l012.L012AutoBattleOwnershipGuard;
import org.jfzr.expansion.l012.L012CardDeckPresetService;
import org.jfzr.expansion.l012.L012CardDrawStateMachine;
import org.jfzr.expansion.l012.L012CardEconomyGuard;
import org.jfzr.expansion.l012.L012CardExpirationCodec;
import org.jfzr.expansion.l012.L012CardProtocolRouter;
import org.jfzr.expansion.l012.L012CardProtocolRouter_PR994;
import org.jfzr.expansion.l012.L012CardSyncAndCacheHook;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase9Wire;

public final class L012EndToEndClosureTest {
  private static final Clock FIXED_CLOCK =
      Clock.fixed(Instant.parse("2026-12-30T07:00:00Z"), ZoneOffset.UTC);

  private static int assertions;

  private L012EndToEndClosureTest() {}

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l012-e2e-closure-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l012_e2e.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedSchema(db);
        testRouterUnificationAndPr994BypassDisabled();
        testInv01Inv02Inv03DrawIsoRedrawSameGradeAndMicros(db, resRoot.toString());
        testSingleCardPoolRejectsWithoutPointLossAndCap64(db, resRoot.toString());
        testInv04Inv05ThreeTrackMakeAndCrossCharConsistency(db, resRoot.toString());
        testInv06DisassembleAndUpgradeBaseRetention(db, resRoot.toString());
        testInv07DeckPresetAndAutoBattleOwnership(db, resRoot.toString());
        testInv08PostCommitCacheInvalidationAndUseCardItem(db, resRoot.toString());
      }
      System.out.println("PASS L012EndToEndClosureTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testRouterUnificationAndPr994BypassDisabled() {
    int[] expectedOps = {
      0x135B, 0xB5E2, 0x9077, 0x1CDC, 0x7151, 0x9510, 0xF3B8, 0x544F, 0x4FBB
    };
    for (int op : expectedOps) {
      check(
          L012CardProtocolRouter.supports(op),
          "统一总路由必须承接操作码 0x" + Integer.toHexString(op));
    }
    check(!L012CardProtocolRouter_PR994.isEnabled(), "PR994 前置路由开关必须永久关闭");
    check(
        !L012CardProtocolRouter_PR994.tryHandle(null, null, null, null),
        "PR994 tryHandle 必须恒返回 false，严禁绕过 Phase9GameplayRouter 安全门");
  }

  private static void testInv01Inv02Inv03DrawIsoRedrawSameGradeAndMicros(
      Database db, String resRoot) throws Exception {
    // 非法品级（空串 / ANY / 未知品级）必须直接拒单，不得回退全池
    Packet blankGrade = dispatch(db, 101L, 0x135B, resRoot, "", 1);
    Packet anyGrade = dispatch(db, 101L, 0x135B, resRoot, "ANY", 1);
    check(readStatus(blankGrade) == 1, "INV-01: 空品级 0x135B 必须拒单");
    check(readStatus(anyGrade) == 1, "INV-01: ANY 非法品级 0x135B 必须拒单");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 0,
        "拒单不得写入待定池");

    // 0x135B 抽 4 张 LOW（消耗 4*3=12 普通积分，200 -> 188），写入带 24h ISO 过期时间
    Packet drawReply = dispatchWithRng(db, 101L, 0x135B, resRoot, new Random(42L), "LOW", 4);
    check(drawReply.opcode() == 0x9888 && readStatus(drawReply) == 0, "0x135B LOW 4连抽成功");
    long expectedMicros = L012CardExpirationCodec.toAppleMicroseconds("2026-12-31T07:00:00");
    check(expectedMicros > 1_000_000_000L, "Apple::DateTime 微秒值非截断年份");

    // 验证 POC-2B 修复：0x9888 回包微秒时间戳精确等于 expectedMicros 且三轨积分真实反映
    long[] parsedDraw = parseReplyMicrosAndPoints(drawReply, true, true);
    check(parsedDraw[0] == expectedMicros, "POC-2B: 0x9888 回包微秒时间戳精确无截断");
    check(parsedDraw[1] == 188 && parsedDraw[2] == 50 && parsedDraw[3] == 20,
        "0x9888 回包三轨积分精确为 NORMAL=188, GOLD=50, MYTH=20");

    // POC-2A & POC-2C: 对 4 张带非空 ISO 过期时间的 LOW 卡连续执行 20 次 0xB5E2 重抽（每张 5 次）
    List<L012CardDrawStateMachine.PendingCard> pending =
        L012CardDrawStateMachine.listActivePendingCards(db, null, 101L, FIXED_CLOCK);
    check(pending.size() == 4, "待定池包含 4 张活跃卡");
    int crossGradeHits = 0;
    Random rng = new Random(999L);
    for (var card : pending) {
      for (int i = 0; i < 5; i++) {
        Packet redrawReply = dispatchWithRng(db, 101L, 0xB5E2, resRoot, rng, card.oidCard());
        check(
            redrawReply.opcode() == 0xC5C5 && readStatus(redrawReply) == 0,
            "POC-2A: 带 ISO 过期时间的待定卡可由统一路由执行 0xB5E2 重抽");
        long redrawMicros = parseRedrawReplyFirstMicros(redrawReply);
        check(redrawMicros == expectedMicros, "0xC5C5 回包微秒时间戳精确匹配");
        String grade = resolvePendingGrade(db, 1L, card.oidCard());
        if (!"LOW".equals(grade)) {
          crossGradeHits++;
        }
      }
    }
    check(crossGradeHits == 0, "INV-03/POC-2C: LOW 卡 20/20 次重抽严格保持 LOW（0 跨级洗卡）");
    check(
        L012AccountPointLedger.readBalance(db, 1L).normalPoint() == 168,
        "20 次 LOW 重抽扣除 20 普通积分 (188 -> 168)");

    // 0x9077 单张定卡 + 0x1CDC 批量定卡（LOW=0）
    long firstOid = pending.getFirst().oidCard();
    Packet decOne = dispatch(db, 101L, 0x9077, resRoot, firstOid);
    check(decOne.opcode() == 0x59CC && readStatus(decOne) == 0, "0x9077 单张定卡成功");
    Packet decRest = dispatch(db, 101L, 0x1CDC, resRoot, 0);
    check(decRest.opcode() == 0xEBB3 && readStatus(decRest) == 0, "0x1CDC 批量定卡成功");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1") == 0,
        "定卡后待定池清空");
    check(
        scalar(db, "SELECT coalesce(sum(count),0) FROM account_login_card WHERE account_id=1") == 4,
        "4 张 LOW 卡全部入库 account_login_card");
  }

  private static void testSingleCardPoolRejectsWithoutPointLossAndCap64(
      Database db, String resRoot) throws Exception {
    // 1) 单卡池（LEGENDARY 仅配置 1 张卡）0xB5E2 必须拒单且不扣积分
    Packet drawLeg = dispatch(db, 101L, 0x135B, resRoot, "LEGENDARY", 1);
    check(readStatus(drawLeg) == 0, "LEGENDARY 单抽成功");
    long legOid = scalar(db, "SELECT max(oid_card) FROM account_login_redraw_card WHERE account_id=1");
    int goldBefore = L012AccountPointLedger.readBalance(db, 1L).goldPoint();
    Packet singlePoolRedraw = dispatch(db, 101L, 0xB5E2, resRoot, legOid);
    check(readStatus(singlePoolRedraw) == 1, "单卡池 0xB5E2 必须拒单");
    check(
        L012AccountPointLedger.readBalance(db, 1L).goldPoint() == goldBefore,
        "单卡池拒单绝不空耗黄金积分");
    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");

    // 2) 活跃待定池上限 64 张 + 过期行自动清理
    int lowHash = Math.toIntExact(OpcodeHash.hash("Card_Low_01"));
    execSql(
        db,
        "INSERT INTO account_login_redraw_card(account_id,oid_card,card_hash,expiration_time,redraw_count)"
            + " VALUES(1, 9001, " + lowHash + ", '2026-12-29T00:00:00', 0)");
    L012AccountPointLedger.adjust(db, 1L, PointTrack.NORMAL, 300);
    Packet draw50 = dispatch(db, 101L, 0x135B, resRoot, "LOW", 50);
    check(readStatus(draw50) == 0, "清理过期行后 50 连抽成功");
    check(
        scalar(db, "SELECT count(*) FROM account_login_redraw_card WHERE account_id=1 AND oid_card=9001")
            == 0,
        "0x135B 自动清理已过期待定行");
    Packet draw15Overflow = dispatch(db, 101L, 0x135B, resRoot, "LOW", 15);
    check(readStatus(draw15Overflow) == 1, "活跃待定池超过 64 张上限 (50+15=65) 必须拒单");
    Packet draw14Ok = dispatch(db, 101L, 0x135B, resRoot, "LOW", 14);
    check(readStatus(draw14Ok) == 0, "活跃待定池恰好 64 张 (50+14=64) 放行");
    execSql(db, "DELETE FROM account_login_redraw_card WHERE account_id=1");
  }

  private static void testInv04Inv05ThreeTrackMakeAndCrossCharConsistency(
      Database db, String resRoot) throws Exception {
    // 账号 2 只有普通积分 30，无黄金/神话积分 -> 0x7151 造神话卡必拒单
    Packet rejectMyth = dispatch(db, 201L, 0x7151, resRoot, "Card_Myth_01", 1);
    check(rejectMyth.opcode() == 0x1DF1 && readStatus(rejectMyth) == 1, "INV-04: 普通积分不可造神话卡");

    // 账号 1 用神话积分造 2 张神话卡（消耗 6 神话积分，20 -> 14）
    Packet okMyth = dispatch(db, 101L, 0x7151, resRoot, "Card_Myth_01", 2);
    check(okMyth.opcode() == 0x1DF1 && readStatus(okMyth) == 0, "INV-04: 神话积分造神话卡成功");
    long[] parsed = parseReplyMicrosAndPoints(okMyth, true, false);
    PointBalance charB = L012AccountPointLedger.readBalanceForCharacter(db, 102L);
    check(
        parsed[1] == charB.normalPoint()
            && parsed[2] == charB.goldPoint()
            && parsed[3] == 14
            && charB.mythPoint() == 14,
        "INV-05: 0x1DF1 回包三轨积分与同账号角色 B 及 account_login_profile 完全一致");
  }

  private static void testInv06DisassembleAndUpgradeBaseRetention(Database db, String resRoot)
      throws Exception {
    // 未装配已升星底卡（count=1, level=3, win_count=9）禁止 0x9510 删行（总路由与 EconomyGuard 双重校验）
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card(account_id,card_id,count,level,win_count)"
            + " VALUES(1,'Card_Myth_02',1,3,9)");
    Packet rejectBase = dispatch(db, 101L, 0x9510, resRoot, "Card_Myth_02", 1);
    check(rejectBase.opcode() == 0x7D12 && readStatus(rejectBase) == 1, "INV-06: 0x9510 禁止删未装配底卡");

    boolean economyGuardRejected = false;
    try {
      L012CardEconomyGuard.defaultGuard().disassembleCard(db, 1L, "Card_Myth_02", 1);
    } catch (IllegalStateException expected) {
      economyGuardRejected = true;
    }
    check(economyGuardRejected, "INV-06: L012CardCatalog.decrementOwnedCard 同样禁止归零删行");
    check(
        scalar(db, "SELECT level FROM account_login_card WHERE account_id=1 AND card_id='Card_Myth_02'")
            == 3,
        "INV-06: 底卡星级与行完整保留");

    // 0x9510 分解多余神话卡（2 -> 1）入账神话轨道 +1，0xF3B8 批量分解保留 count=1，0x544F 升星
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card(account_id,card_id,count,level)"
            + " VALUES(1,'Card_Rare_01',3,0)");
    int mythBefore = L012AccountPointLedger.readBalance(db, 1L).mythPoint();
    Packet disMyth = dispatch(db, 101L, 0x9510, resRoot, "Card_Myth_01", 1);
    check(readStatus(disMyth) == 0, "0x9510 分解多余神话卡成功");
    check(
        L012AccountPointLedger.readBalance(db, 1L).mythPoint() == mythBefore + 1,
        "0x9510 分解神话卡精准入账神话轨道 +1");

    Packet levelUp = dispatch(db, 101L, 0x544F, resRoot, "Card_Rare_01", 1);
    check(levelUp.opcode() == 0xEFE9 && readStatus(levelUp) == 0, "0x544F 升星成功 (count 3->2, level 0->1)");
    int goldBefore = L012AccountPointLedger.readBalance(db, 1L).goldPoint();
    Packet disAllRare = dispatch(db, 101L, 0xF3B8, resRoot, 3);
    check(disAllRare.opcode() == 0x9E36 && readStatus(disAllRare) == 0, "0xF3B8 批量分解 RARE 成功");
    check(
        scalar(db, "SELECT count FROM account_login_card WHERE account_id=1 AND card_id='Card_Rare_01'")
            == 1,
        "0xF3B8 保留底卡 count=1");
    check(
        L012AccountPointLedger.readBalance(db, 1L).goldPoint() == goldBefore + 1,
        "0xF3B8 批量分解 RARE 精准入账黄金轨道 +1");
  }

  private static void testInv07DeckPresetAndAutoBattleOwnership(Database db, String resRoot)
      throws Exception {
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "Card_Rare_01", resRoot, 1000L);
    boolean unownedRejected = false;
    try {
      L012CardDeckPresetService.equipSlot(db, 2L, 0, 0, "Card_Rare_01", resRoot, 1000L);
    } catch (IllegalArgumentException expected) {
      unownedRejected = true;
    }
    check(unownedRejected, "INV-07: 未持有卡牌不可装备进预设卡组");

    try (Connection conn = db.open()) {
      L012AutoBattleOwnershipGuard.verifySelectionAllowed(conn, 1L, "Card_Rare_01", true);
      boolean autoRejected = false;
      try {
        L012AutoBattleOwnershipGuard.verifySelectionAllowed(conn, 2L, "Card_Rare_01", true);
      } catch (IllegalArgumentException expected) {
        autoRejected = true;
      }
      check(autoRejected, "INV-07: 0x034B 自动对战选牌拒绝未持有卡牌");
    }
  }

  private static void testInv08PostCommitCacheInvalidationAndUseCardItem(
      Database db, String resRoot) throws Exception {
    CollectionPassiveService.invalidateAll();
    CollectionPassiveService.bonuses(db, resRoot, 101L);
    long missesBefore = CollectionPassiveService.cacheMisses();
    AtomicInteger syncCount = new AtomicInteger();
    L012CardSyncAndCacheHook hook =
        L012CardSyncAndCacheHook.of(
            CollectionPassiveService::invalidateAccount,
            (ctx, session) -> syncCount.incrementAndGet());

    // 通过统一总路由执行 0x4FBB UseCardItem（永久道具映射 Item_Pack_Rare -> Card_Rare_02）
    Packet useOk =
        L012CardProtocolRouter.dispatchPacket(
            db, null, 101L, wirePacket(0x4FBB, 10, 1), resRoot, FIXED_CLOCK, null, hook, null, null);
    check(useOk.opcode() == 0x6FF0 && readStatus(useOk) == 0, "0x4FBB 通过统一总路由成功发卡");
    check(syncCount.get() == 1, "INV-08: 0x4FBB 提交后触发状态同步钩子");
    CollectionPassiveService.bonuses(db, resRoot, 101L);
    check(
        CollectionPassiveService.cacheMisses() == missesBefore + 1,
        "INV-08: 提交后被动属性缓存已失效并重算");

    // 过期道具通过统一总路由 0x4FBB 拒单，不触发同步钩子
    Packet useExpired =
        L012CardProtocolRouter.dispatchPacket(
            db, null, 101L, wirePacket(0x4FBB, 11, 1), resRoot, FIXED_CLOCK, null, hook, null, null);
    check(readStatus(useExpired) == 1 && syncCount.get() == 1, "0x4FBB 过期道具拒单且不触发同步钩子");
  }

  private static Packet dispatch(
      Database db, long charId, int op, String resRoot, Object... fields) throws Exception {
    return dispatchWithRng(db, charId, op, resRoot, new Random(1234L), fields);
  }

  private static Packet dispatchWithRng(
      Database db, long charId, int op, String resRoot, Random rng, Object... fields)
      throws Exception {
    return L012CardProtocolRouter.dispatchPacket(
        db,
        null,
        charId,
        wirePacket(op, fields),
        resRoot,
        FIXED_CLOCK,
        rng,
        L012CardSyncAndCacheHook.defaultHook(),
        null,
        null);
  }

  private static long[] parseReplyMicrosAndPoints(
      Packet packet, boolean hasRedrawArray, boolean expectNonEmptyRedraw) {
    ByteBuffer buf = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    buf.getInt(); // status
    buf.getShort(); // Cards tag
    buf.getShort(); // MAP_TAG
    int cardCount = buf.getInt();
    for (int i = 0; i < cardCount; i++) {
      int wideLen = buf.getShort() & 0xFFFF;
      buf.position(buf.position() + wideLen * 2);
      buf.getShort();
      buf.getShort();
      buf.getInt();
      buf.getInt();
    }
    long firstMicros = 0L;
    if (hasRedrawArray) {
      buf.getShort();
      buf.getShort();
      int redrawCount = buf.getInt();
      if (expectNonEmptyRedraw) {
        check(redrawCount > 0, "redraw array non-empty");
      }
      for (int i = 0; i < redrawCount; i++) {
        buf.getShort();
        buf.getShort();
        buf.getLong();
        buf.getInt();
        buf.getShort();
        buf.getShort();
        long micros = buf.getLong();
        if (i == 0) {
          firstMicros = micros;
        }
        buf.getInt();
      }
    }
    int normal = buf.getInt();
    int gold = buf.getInt();
    int myth = buf.getInt();
    check(buf.remaining() == 0, "card reply fully consumed");
    return new long[] {firstMicros, normal, gold, myth};
  }

  private static long parseRedrawReplyFirstMicros(Packet packet) {
    ByteBuffer buf = ByteBuffer.wrap(packet.body()).order(ByteOrder.LITTLE_ENDIAN);
    buf.getInt(); // status
    buf.getShort(); // Cards tag
    buf.getShort(); // ARRAY_TAG
    int count = buf.getInt();
    check(count > 0, "0xC5C5 redraw array non-empty");
    buf.getShort(); // item_0
    buf.getShort(); // Apple::RedrawCardCollectionCardInfo
    buf.getLong(); // oid
    buf.getInt(); // hash
    buf.getShort(); // ExpirationTime
    buf.getShort(); // Apple::DateTime
    return buf.getLong();
  }

  private static String resolvePendingGrade(Database db, long accountId, long oidCard)
      throws Exception {
    long hash =
        scalar(
            db,
            "SELECT card_hash FROM account_login_redraw_card WHERE account_id="
                + accountId + " AND oid_card=" + oidCard);
    try (Connection conn = db.open();
        var ps = conn.prepareStatement("SELECT Id, Grade FROM RandomCardInfo");
        var rs = ps.executeQuery()) {
      while (rs.next()) {
        if (OpcodeHash.hash(rs.getString(1)) == hash) {
          return rs.getString(2);
        }
      }
    }
    throw new AssertionError("Unknown card_hash: " + hash);
  }

  private static Path prepareResources(Path root) throws Exception {
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Rare_01"/>
            <RewardStatus><item><key value="AttackPower"/><value value="15.0"/></item></RewardStatus>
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
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    execSql(
        db,
        "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
            + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
    LoginProtocolMigration.apply(db, "local-world");
    Phase9Endgame.install(db);
    execSql(db, "INSERT INTO account VALUES (1,'alice'),(2,'bob')");
    execSql(
        db,
        "INSERT INTO game_character VALUES"
            + " (101,1,'AliceMain',60,50000),(102,1,'AliceAlt',60,50000),"
            + " (201,2,'BobMain',60,50000)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo(Id,Grade) VALUES"
            + " ('Card_Low_01','LOW'),('Card_Low_02','LOW'),('Card_Low_03','LOW'),"
            + " ('Card_Rare_01','RARE'),('Card_Rare_02','RARE'),"
            + " ('Card_Leg_Only','LEGENDARY'),"
            + " ('Card_Myth_01','MYTH'),('Card_Myth_02','MYTH')");
    execSql(
        db,
        "INSERT INTO ItemInfo(row_id,Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
            + " (1,'Item_Pack_Rare','RARE','CardId','Card_Rare_02')");
    execSql(
        db,
        "INSERT INTO character_inventory(id,character_id,item_id,stack_count,slot_index,tab,equipped,expire_time)"
            + " VALUES"
            + " (1,101,'Item_Pack_Rare',2,10,1,0,NULL),"
            + " (2,101,'Item_Pack_Rare',1,11,1,0,'2026-12-29T00:00:00Z')");
    L012AccountPointLedger.adjust(db, 1L, PointTrack.NORMAL, 200);
    L012AccountPointLedger.adjust(db, 1L, PointTrack.GOLD, 50);
    L012AccountPointLedger.adjust(db, 1L, PointTrack.MYTH, 20);
    L012AccountPointLedger.adjust(db, 2L, PointTrack.NORMAL, 30);
  }

  private static long readStatus(Packet packet) {
    return new PacketReader(packet.body()).u32();
  }

  private static Packet wirePacket(int op, Object... fields) {
    var shape =
        Phase9Wire.shapes().stream().filter(s -> s.opcode() == op).findFirst().orElseThrow();
    byte[] payload = Phase9Wire.encode(new Phase9Wire.Request(shape, List.of(fields)));
    byte[] current = Arrays.copyOf(payload, payload.length + 3);
    int crc = 0;
    var header =
        new PacketWriter()
            .u16(FrameCodec.HEADER_LEN + current.length)
            .u16(FrameCodec.HASH_NETSTREAM)
            .u16(op);
    for (byte v : header.bytes(payload).u8(0).toByteArray()) {
      crc ^= (v & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = ((crc << 1) ^ ((crc & 32768) != 0 ? 0x8005 : 0)) & 65535;
      }
    }
    current[current.length - 2] = (byte) (crc >>> 8);
    current[current.length - 1] = (byte) crc;
    return new Packet(op, current);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }
}
