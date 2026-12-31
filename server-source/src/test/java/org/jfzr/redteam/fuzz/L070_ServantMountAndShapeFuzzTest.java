// 【模块职责】红队实弹边界压测套件，验证 L070_ServantMountAndShapeGuard 的随从乘骑有效期过滤与宠物外观白名单防线。
// 【上游入口与下游输出】通过独立临时 SQLite 库直接调用 L070_ServantMountAndShapeGuard，覆盖 V-B5 伪造外观、控制字符、过期/负槽位/零堆叠背包项及正向回归。
// 【线程模型与不变量】独占临时 SQLite 文件，单进程同步执行，结束前彻底清理临时库及 WAL/SHM 文件；全部断言通过时退出码为 0。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅操作临时数据库，不触碰真实存档；新增攻击向量时同步补充正向回归断言。

package org.jfzr.redteam.fuzz;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Optional;
import java.util.Set;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.feature.PetAndServantLifecycleService.LifecycleException;
import org.jfzr.feature.PetAndServantLifecycleService.Reason;
import org.jfzr.feature.PetAndServantLifecycleService.TransformRules;
import org.jfzr.redteam.guards.L070_ServantMountAndShapeGuard;

/** L070 随从乘骑有效期与宠物变身/进化外观白名单边界压测套件。 */
public final class L070_ServantMountAndShapeFuzzTest {
  private static final long ACCOUNT_A = 7001L;
  private static final long ACCOUNT_B = 7002L;
  private static final long CHAR_A = 1001L;
  private static final long CHAR_B = 1002L;
  private static final long PET_SERIAL = 910001L;
  private static final String BASE_SHAPE = "Shape_Wolf_Base";
  private static final String UNLOCKED_SHAPE_A = "Shape_Wolf_Golden";
  private static final String UNLOCKED_PET_SHAPE_A = "Shape_Wolf_Silver";
  private static final String UNLOCKED_SERVANT_SHAPE_A = "Shape_Servant_Pegasus";
  private static final String UNLOCKED_SHAPE_B = "Shape_Fox_Secret";
  private static final String CATALOG_SHAPE = "Shape_Dragon_Catalog";
  private static final String SERVER_ITEM_INFO_SHAPE = "Pet_ServerCatalog_Phoenix";
  private static final String SERVER_SHOP_SHAPE = "Pet_ContentShop_Griffon";
  private static final String FORGED_MYTHIC_SHAPE = "GM_MYTHIC_DRAGON_999";
  private static int assertions;

  private L070_ServantMountAndShapeFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path dbFile = Files.createTempFile("l070-servant-shape-fuzz-", ".db");
    Path legacyDbFile = Files.createTempFile("l070-legacy-inv-fuzz-", ".db");
    Path minimalDbFile = Files.createTempFile("l070-minimal-failclosed-", ".db");
    try {
      runFullSchemaMatrix(dbFile);
      runLegacySchemaWithoutExpireColumn(legacyDbFile);
      runMinimalSchemaMissingCollectionTables(minimalDbFile);
      System.out.println("L070_ServantMountAndShapeFuzzTest PASS assertions=" + assertions);
    } finally {
      cleanupDb(dbFile);
      cleanupDb(legacyDbFile);
      cleanupDb(minimalDbFile);
    }
  }

  private static void runFullSchemaMatrix(Path dbFile) throws Exception {
    try (Database db = new Database(dbFile.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      seedFullSchema(conn);
      verifyStatelessFailClosedPredicate();
      verifyShapeAttackCases(conn);
      verifyShapePositiveCases(conn);
      verifyCatalogDrivenWhitelistCases(conn);
      verifyServantMountAttackCases(conn);
      verifyServantMountPositiveCases(conn);
      verifySixtyFourBitServantSerialCases(conn);
    }
  }

  private static void runMinimalSchemaMissingCollectionTables(Path minimalDbFile) throws Exception {
    try (Database db = new Database(minimalDbFile.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      // 缺失 p4_account_collection / game_character / ItemInfo 时必须安全 fail-closed，不抛 NPE
      require(
          L070_ServantMountAndShapeGuard.resolveCatalogAllowedShapes(conn, Set.of()).isEmpty(),
          "极简库缺失目录表时 resolveCatalogAllowedShapes 应返回空集");
      expectReject(
          () ->
              L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                  conn, CHAR_A, PET_SERIAL, BASE_SHAPE, FORGED_MYTHIC_SHAPE, TransformRules.defaultRules()),
          Reason.TRANSFORM_REQUIREMENT_NOT_MET,
          "极简库缺失图鉴表时未授权外观必须 fail-closed 拒绝");
      String baseAllowed =
          L070_ServantMountAndShapeGuard.validateAllowedPetShape(
              conn, CHAR_A, PET_SERIAL, BASE_SHAPE, BASE_SHAPE, TransformRules.defaultRules());
      require(BASE_SHAPE.equals(baseAllowed), "极简库基础外观还原仍应放行");
    }
  }

  private static void verifyStatelessFailClosedPredicate() {
    require(
        !L070_ServantMountAndShapeGuard.isShapeAllowedFailClosed(FORGED_MYTHIC_SHAPE, Set.of()),
        "空白名单集合下 isShapeAllowedFailClosed 必须 fail-closed 返回 false");
    require(
        !L070_ServantMountAndShapeGuard.isShapeAllowedFailClosed(FORGED_MYTHIC_SHAPE, null),
        "null 白名单集合下 isShapeAllowedFailClosed 必须 fail-closed 返回 false");
    require(
        L070_ServantMountAndShapeGuard.isShapeAllowedFailClosed(
            CATALOG_SHAPE, Set.of(CATALOG_SHAPE)),
        "命中非空白名单且格式合法时 isShapeAllowedFailClosed 应返回 true");
    require(
        !L070_ServantMountAndShapeGuard.isShapeAllowedFailClosed(
            FORGED_MYTHIC_SHAPE, Set.of(CATALOG_SHAPE)),
        "未命中非空白名单时 isShapeAllowedFailClosed 应返回 false");
    require(
        !L070_ServantMountAndShapeGuard.isShapeAllowedFailClosed(
            "Bad Shape!", Set.of("Bad Shape!")),
        "非法格式即便出现在白名单集合中也必须返回 false");
  }

  private static void verifyCatalogDrivenWhitelistCases(Connection conn) throws Exception {
    TransformRules defaultEvolveRules = TransformRules.defaultRules();
    TransformRules pricedChangeShapeRules =
        new TransformRules(
            TransformRules.DEFAULT_MIN_STATUS_PERCENTAGE,
            TransformRules.DEFAULT_MAX_STATUS_PERCENTAGE,
            TransformRules.DEFAULT_STATUS_PERCENTAGE,
            TransformRules.DEFAULT_MAX_TALENT_DATA_LENGTH,
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            Optional.empty(),
            0L,
            5000L,
            0L,
            0L,
            false,
            Set.of());

    // 0xF6D6 默认配置（空 allowedShapeIds）传入任意合法格式未授权外观必须 fail-closed 拒绝
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
                conn,
                CHAR_A,
                PET_SERIAL,
                BASE_SHAPE,
                BASE_SHAPE,
                FORGED_MYTHIC_SHAPE,
                defaultEvolveRules),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "0xF6D6 默认配置下伪造外观 GM_MYTHIC_DRAGON_999 必须 fail-closed 拒绝");

    // 0x27CF 配费后（空 allowedShapeIds）传入任意合法格式未授权外观必须 fail-closed 拒绝
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn,
                CHAR_A,
                PET_SERIAL,
                BASE_SHAPE,
                FORGED_MYTHIC_SHAPE,
                pricedChangeShapeRules),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "0x27CF 配费后伪造外观 GM_MYTHIC_DRAGON_999 必须 fail-closed 拒绝");

    // 0xF6D6 省略 newShapeId（null 或纯空白）保留 currentShapeId
    String keptOnBlank =
        L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
            conn, CHAR_A, PET_SERIAL, UNLOCKED_SHAPE_A, BASE_SHAPE, "   ", defaultEvolveRules);
    require(UNLOCKED_SHAPE_A.equals(keptOnBlank), "0xF6D6 空白 newShapeId 应保留 currentShapeId");

    // 服务端只读宠物目录（ItemInfo PET_TAB / p12_content_shop_item PET）解析与放行
    Set<String> resolvedCatalog =
        L070_ServantMountAndShapeGuard.resolveCatalogAllowedShapes(conn, Set.of(CATALOG_SHAPE));
    require(
        resolvedCatalog.contains(CATALOG_SHAPE)
            && resolvedCatalog.contains(SERVER_ITEM_INFO_SHAPE)
            && resolvedCatalog.contains(SERVER_SHOP_SHAPE)
            && !resolvedCatalog.contains("Weapon_NonPet_Sword"),
        "目录解析器应仅包含显式白名单与服务端宠物目录项");

    require(
        SERVER_ITEM_INFO_SHAPE.equals(
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, SERVER_ITEM_INFO_SHAPE, pricedChangeShapeRules)),
        "0x27CF 命中服务端 ItemInfo PET_TAB 目录外观应放行");
    require(
        SERVER_SHOP_SHAPE.equals(
            L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, BASE_SHAPE, SERVER_SHOP_SHAPE, defaultEvolveRules)),
        "0xF6D6 命中服务端 p12_content_shop_item PET 目录外观应放行");
    require(
        CATALOG_SHAPE.equals(
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn,
                CHAR_A,
                PET_SERIAL,
                BASE_SHAPE,
                CATALOG_SHAPE,
                pricedChangeShapeRules.withAllowedShapeIds(Set.of(CATALOG_SHAPE)))),
        "0x27CF 命中 TransformRules 显式白名单外观应放行");

    // 账号 p4_account_collection 中 PET_SHAPE 与 SERVANT 类别已解锁外观放行
    require(
        UNLOCKED_PET_SHAPE_A.equals(
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, UNLOCKED_PET_SHAPE_A, pricedChangeShapeRules)),
        "p4_account_collection PET_SHAPE 已解锁外观应放行");
    require(
        UNLOCKED_SERVANT_SHAPE_A.equals(
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn,
                CHAR_A,
                PET_SERIAL,
                BASE_SHAPE,
                UNLOCKED_SERVANT_SHAPE_A,
                pricedChangeShapeRules)),
        "p4_account_collection SERVANT 已解锁外观应放行");
  }

  private static void verifySixtyFourBitServantSerialCases(Connection conn) throws Exception {
    // 1. item_serial_hi > 0 且低 32 位为 0（0x0000_0001_0000_0000 = 4294967296）
    long hiOnlySerial = 1L << 32;
    insertFullInventoryWithHi(
        conn, CHAR_A, 6, 1, 0L, "Servant_64Bit_LowZero", 1, "2099-12-31 23:59:59");
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_LowZero", hiOnlySerial),
        "item_serial_hi=1 且低32位为0 的 64 位序列号应准确放行");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_LowZero", 0L),
        "item_serial_hi>0 存在具体背包实体时传 0 序列号不得回退纯图鉴放行");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_LowZero", hiOnlySerial + 1L),
        "item_serial_hi>0 序列号不匹配时必须拒绝");

    // 2. item_serial_hi > 0 且低 32 位符号位为 1（Java int 为负值 -1 / Integer.MIN_VALUE）
    long hiSignedNegOne = (5L << 32) | 0xFFFF_FFFFL;
    insertFullInventoryWithHi(
        conn, CHAR_A, 7, 5, -1L, "Servant_64Bit_SignedLoNegOne", 1, null);
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_SignedLoNegOne", hiSignedNegOne),
        "item_serial_hi=5 且低32位为 -1(0xFFFFFFFF) 的无符号组合 64 位序列号应放行");

    long hiSignedMinInt = (7L << 32) | 0x8000_0000L;
    insertFullInventoryWithHi(
        conn, CHAR_A, 8, 7, Integer.MIN_VALUE, "Servant_64Bit_SignedLoMinInt", 1, "");
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_SignedLoMinInt", hiSignedMinInt),
        "item_serial_hi=7 且低32位为 Integer.MIN_VALUE(0x80000000) 的 64 位序列号应放行");

    // 3. item_serial_hi > 0 但已过期/负槽位/零堆叠：绝不放行且绝不回退纯图鉴
    long expiredHiSerial = (9L << 32) | 42L;
    insertFullInventoryWithHi(
        conn, CHAR_A, 9, 9, 42L, "Servant_64Bit_Expired", 1, "2020-01-01 00:00:00");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_Expired", expiredHiSerial),
        "64 位序列号已过期随从必须拒绝");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_Expired", 0L),
        "64 位序列号已过期随从传 0 也不得回退纯图鉴放行");

    long negSlotHiSerial = (10L << 32) | 0x8000_0001L;
    insertFullInventoryWithHi(
        conn, CHAR_A, -1, 10, (int) 0x8000_0001L, "Servant_64Bit_NegSlot", 1, "2099-12-31 23:59:59");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_NegSlot", negSlotHiSerial),
        "64 位序列号负槽位随从必须拒绝");

    long zeroStackHiSerial = (11L << 32);
    insertFullInventoryWithHi(
        conn, CHAR_A, 10, 11, 0L, "Servant_64Bit_ZeroStack", 0, null);
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_64Bit_ZeroStack", zeroStackHiSerial),
        "64 位序列号零堆叠随从必须拒绝");
  }

  private static void runLegacySchemaWithoutExpireColumn(Path legacyDbFile) throws Exception {
    try (Database db = new Database(legacyDbFile.toString(), SoloBalance.VANILLA);
        Connection conn = db.open()) {
      try (Statement st = conn.createStatement()) {
        st.execute(
            """
            CREATE TABLE character_inventory (
              id INTEGER PRIMARY KEY AUTOINCREMENT,
              character_id INTEGER NOT NULL,
              slot_index INTEGER NOT NULL,
              item_serial INTEGER NOT NULL,
              item_id TEXT NOT NULL,
              stack_count INTEGER NOT NULL
            )
            """);
      }
      insertLegacyInventory(conn, CHAR_A, 1, 8001L, "Servant_Legacy_Ok", 1);
      insertLegacyInventory(conn, CHAR_A, -1, 8002L, "Servant_Legacy_Neg", 1);
      insertLegacyInventory(conn, CHAR_A, 2, 8003L, "Servant_Legacy_Zero", 0);

      require(
          L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
              conn, CHAR_A, "Servant_Legacy_Ok", 8001L),
          "无 expire_time 列的合法正槽位正堆叠随从应放行");
      require(
          !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
              conn, CHAR_A, "Servant_Legacy_Neg", 8002L),
          "无 expire_time 列的负槽位随从应拒绝");
      require(
          !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
              conn, CHAR_A, "Servant_Legacy_Zero", 8003L),
          "无 expire_time 列的零堆叠随从应拒绝");
    }
  }

  private static void verifyShapeAttackCases(Connection conn) {
    // V-B5 实弹复现：0x27CF 传入任意不存在的伪造 shapeId 必须 fail-closed 拒绝
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, "Shape_VB5_Forged_Inject_9999", Set.of()),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "V-B5 伪造外观字符串必须拒绝");

    // 跨账号图鉴隔离：账号 B 解锁的外观不可被账号 A 使用
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, UNLOCKED_SHAPE_B, Set.of()),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "跨账号图鉴外观必须拒绝");

    // 控制字符走私（含首尾控制字符，必须在 trim 前拦截）
    String[] controlPayloads = {
      UNLOCKED_SHAPE_A + "\u0000",
      "\u0000" + UNLOCKED_SHAPE_A,
      UNLOCKED_SHAPE_A + "\n",
      "Shape\rInject",
      "Shape\tTab",
      "Shape\u007FDel"
    };
    for (String bad : controlPayloads) {
      expectReject(
          () ->
              L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                  conn, CHAR_A, PET_SERIAL, BASE_SHAPE, bad, Set.of(UNLOCKED_SHAPE_A)),
          Reason.INVALID_ARGUMENT,
          "含非法控制字符外观必须拒绝");
    }

    // 进化协议 0xF6D6 传入纯控制字符也必须拒绝，不可被当作空白放行
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, BASE_SHAPE, "\n", Set.of()),
        Reason.INVALID_ARGUMENT,
        "0xF6D6 纯控制字符外观必须拒绝");

    // 空/空白与超长（129 字符）外观必须拒绝
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, null, Set.of(BASE_SHAPE)),
        Reason.INVALID_ARGUMENT,
        "null 外观必须拒绝");
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, "   ", Set.of(BASE_SHAPE)),
        Reason.INVALID_ARGUMENT,
        "空白外观必须拒绝");
    String overlong = "S".repeat(L070_ServantMountAndShapeGuard.MAX_SHAPE_ID_CHARS + 1);
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.validateAllowedPetShape(
                conn, CHAR_A, PET_SERIAL, BASE_SHAPE, overlong, Set.of(overlong)),
        Reason.INVALID_ARGUMENT,
        "超长 129 字符外观必须拒绝");

    // 0xF6D6 进化显式传入伪造新外观也必须拒绝
    expectReject(
        () ->
            L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
                conn,
                CHAR_A,
                PET_SERIAL,
                BASE_SHAPE,
                BASE_SHAPE,
                "Shape_Evolve_Forged_X",
                Set.of(CATALOG_SHAPE)),
        Reason.TRANSFORM_REQUIREMENT_NOT_MET,
        "0xF6D6 进化伪造外观必须拒绝");
  }

  private static void verifyShapePositiveCases(Connection conn) throws Exception {
    // 1. 已解锁账号图鉴外观放行
    String unlocked =
        L070_ServantMountAndShapeGuard.validateAllowedPetShape(
            conn, CHAR_A, PET_SERIAL, BASE_SHAPE, " " + UNLOCKED_SHAPE_A + " ", Set.of());
    require(UNLOCKED_SHAPE_A.equals(unlocked), "已解锁图鉴外观应放行并返回去空白值");

    // 2. 服务端白名单目录外观放行
    String fromCatalog =
        L070_ServantMountAndShapeGuard.validateAllowedPetShape(
            conn, CHAR_A, PET_SERIAL, BASE_SHAPE, CATALOG_SHAPE, Set.of(CATALOG_SHAPE));
    require(CATALOG_SHAPE.equals(fromCatalog), "白名单目录外观应放行");

    // 3. 匹配当前基础外观 baseShapeId 放行
    String base =
        L070_ServantMountAndShapeGuard.validateAllowedPetShape(
            conn, CHAR_A, PET_SERIAL, BASE_SHAPE, BASE_SHAPE, Set.of());
    require(BASE_SHAPE.equals(base), "匹配基础外观应放行");

    // 4. 进化协议 0xF6D6 仅传 8 字节（解码为 null）保留原外观
    String keptOnNull =
        L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
            conn, CHAR_A, PET_SERIAL, UNLOCKED_SHAPE_A, BASE_SHAPE, null, Set.of());
    require(UNLOCKED_SHAPE_A.equals(keptOnNull), "0xF6D6 未传新外观时应沿用当前外观");

    // 5. 进化协议 0xF6D6 传入已解锁外观放行
    String evolvedShape =
        L070_ServantMountAndShapeGuard.resolveAndValidateEvolveShape(
            conn, CHAR_A, PET_SERIAL, BASE_SHAPE, BASE_SHAPE, UNLOCKED_SHAPE_A, Set.of());
    require(UNLOCKED_SHAPE_A.equals(evolvedShape), "0xF6D6 传入已解锁外观应放行");
  }

  private static void verifyServantMountAttackCases(Connection conn) throws Exception {
    // 1. 唯一背包实例已过期：不可放行，也不可误退回图鉴授权
    insertFullInventory(conn, CHAR_A, 1, 5001L, "Servant_Expired_Only", 1, "2020-01-01 00:00:00");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Expired_Only", 5001L),
        "已过期随从背包项必须拒绝");

    // 2. 唯一背包实例负槽位（slot_index = -1）
    insertFullInventory(conn, CHAR_A, -1, 5002L, "Servant_NegSlot_Only", 1, "2099-12-31 23:59:59");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_NegSlot_Only", 5002L),
        "负槽位随从背包项必须拒绝");

    // 3. 唯一背包实例零堆叠（stack_count = 0）
    insertFullInventory(conn, CHAR_A, 2, 5003L, "Servant_ZeroStack_Only", 0, null);
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_ZeroStack_Only", 5003L),
        "零堆叠随从背包项必须拒绝");

    // 4. 混存过期与有效双实例：过期序列号必须拒绝，非持有序列号必须拒绝
    insertFullInventory(conn, CHAR_A, 3, 5010L, "Servant_Mixed", 1, "2021-06-01 00:00:00");
    insertFullInventory(conn, CHAR_A, 4, 5011L, "Servant_Mixed", 1, "2099-12-31 23:59:59");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Mixed", 5010L),
        "混存场景下过期序列号必须拒绝");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Mixed", 9999L),
        "混存场景下不存在的序列号必须拒绝");
    require(
        !L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Mixed", 0L),
        "存在具体背包实例时传 0 序列号必须拒绝");
  }

  private static void verifyServantMountPositiveCases(Connection conn) throws Exception {
    // 1. 混存场景下未过期正槽位正堆叠有效序列号放行
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Mixed", 5011L),
        "混存场景下未过期有效序列号应放行");

    // 2. 无过期时间（NULL 或空串）且正槽位正堆叠随从放行
    insertFullInventory(conn, CHAR_A, 0, 6001L, "Servant_Permanent_Null", 1, null);
    insertFullInventory(conn, CHAR_A, 5, 6002L, "Servant_Permanent_Empty", 1, "");
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Permanent_Null", 6001L),
        "expire_time 为 NULL 的正槽位随从应放行");
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Permanent_Empty", 6002L),
        "expire_time 为空串的正槽位随从应放行");

    // 3. 纯图鉴无任何具体背包实例时退回图鉴授权放行
    require(
        L070_ServantMountAndShapeGuard.matchesValidInventorySerialOrCollectionOnly(
            conn, CHAR_A, "Servant_Collection_Only", 0L),
        "纯图鉴无背包实例随从应退回图鉴放行");
  }

  private static void seedFullSchema(Connection conn) throws Exception {
    try (Statement st = conn.createStatement()) {
      st.execute(
          """
          CREATE TABLE game_character (
            id INTEGER PRIMARY KEY,
            account_id INTEGER NOT NULL,
            delete_at TEXT
          )
          """);
      st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES (1001, 7001, NULL)");
      st.execute("INSERT INTO game_character(id, account_id, delete_at) VALUES (1002, 7002, NULL)");
      st.execute(
          """
          CREATE TABLE p4_account_collection (
            account_id INTEGER NOT NULL,
            category TEXT NOT NULL,
            collection_id TEXT NOT NULL,
            PRIMARY KEY (account_id, category, collection_id)
          )
          """);
      st.execute(
          "INSERT INTO p4_account_collection(account_id, category, collection_id) VALUES ("
              + ACCOUNT_A
              + ", 'PET', '"
              + UNLOCKED_SHAPE_A
              + "')");
      st.execute(
          "INSERT INTO p4_account_collection(account_id, category, collection_id) VALUES ("
              + ACCOUNT_A
              + ", 'PET_SHAPE', '"
              + UNLOCKED_PET_SHAPE_A
              + "')");
      st.execute(
          "INSERT INTO p4_account_collection(account_id, category, collection_id) VALUES ("
              + ACCOUNT_A
              + ", 'SERVANT', '"
              + UNLOCKED_SERVANT_SHAPE_A
              + "')");
      st.execute(
          "INSERT INTO p4_account_collection(account_id, category, collection_id) VALUES ("
              + ACCOUNT_B
              + ", 'PET', '"
              + UNLOCKED_SHAPE_B
              + "')");
      st.execute(
          """
          CREATE TABLE ItemInfo (
            Id TEXT NOT NULL,
            InventoryTab TEXT NOT NULL
          )
          """);
      st.execute(
          "INSERT INTO ItemInfo(Id, InventoryTab) VALUES ('"
              + SERVER_ITEM_INFO_SHAPE
              + "', 'PET_TAB')");
      st.execute("INSERT INTO ItemInfo(Id, InventoryTab) VALUES ('Weapon_NonPet_Sword', 'EQUIP_TAB')");
      st.execute(
          """
          CREATE TABLE p12_content_shop_item (
            shop_entry_id TEXT NOT NULL,
            category TEXT NOT NULL,
            output_item_id TEXT NOT NULL,
            price INTEGER NOT NULL
          )
          """);
      st.execute(
          "INSERT INTO p12_content_shop_item(shop_entry_id, category, output_item_id, price) VALUES"
              + " ('shop_pet_1', 'PET', '"
              + SERVER_SHOP_SHAPE
              + "', 1000)");
      st.execute(
          """
          CREATE TABLE character_inventory (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            character_id INTEGER NOT NULL,
            slot_index INTEGER NOT NULL,
            item_serial INTEGER NOT NULL,
            item_serial_hi INTEGER NOT NULL DEFAULT 0,
            item_id TEXT NOT NULL,
            stack_count INTEGER NOT NULL,
            expire_time TEXT
          )
          """);
    }
  }

  private static void insertFullInventory(
      Connection conn,
      long characterId,
      int slotIndex,
      long itemSerial,
      String itemId,
      int stackCount,
      String expireTime)
      throws Exception {
    insertFullInventoryWithHi(conn, characterId, slotIndex, 0L, itemSerial, itemId, stackCount, expireTime);
  }

  private static void insertFullInventoryWithHi(
      Connection conn,
      long characterId,
      int slotIndex,
      long itemSerialHi,
      long itemSerial,
      String itemId,
      int stackCount,
      String expireTime)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory"
            + "(character_id, slot_index, item_serial, item_serial_hi, item_id, stack_count, expire_time)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setLong(3, itemSerial);
      ps.setLong(4, itemSerialHi);
      ps.setString(5, itemId);
      ps.setInt(6, stackCount);
      ps.setString(7, expireTime);
      ps.executeUpdate();
    }
  }

  private static void insertLegacyInventory(
      Connection conn,
      long characterId,
      int slotIndex,
      long itemSerial,
      String itemId,
      int stackCount)
      throws Exception {
    String sql =
        "INSERT INTO character_inventory"
            + "(character_id, slot_index, item_serial, item_id, stack_count)"
            + " VALUES (?, ?, ?, ?, ?)";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, slotIndex);
      ps.setLong(3, itemSerial);
      ps.setString(4, itemId);
      ps.setInt(5, stackCount);
      ps.executeUpdate();
    }
  }

  @FunctionalInterface
  private interface SqlAction {
    void run() throws Exception;
  }

  private static void expectReject(SqlAction action, Reason expected, String context) {
    try {
      action.run();
    } catch (LifecycleException ex) {
      require(
          ex.reason() == expected,
          context + ": expected " + expected + " but got " + ex.reason() + " (" + ex.getMessage() + ")");
      return;
    } catch (Exception ex) {
      throw new AssertionError(context + ": unexpected exception " + ex, ex);
    }
    throw new AssertionError("Expected LifecycleException(" + expected + ") for: " + context);
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void cleanupDb(Path dbFile) throws Exception {
    Files.deleteIfExists(dbFile);
    Files.deleteIfExists(Path.of(dbFile + "-wal"));
    Files.deleteIfExists(Path.of(dbFile + "-shm"));
  }
}
