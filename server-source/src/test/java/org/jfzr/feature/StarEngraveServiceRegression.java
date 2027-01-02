/* 【模块职责】验证星纹刻印碎片(0x1BF1)、星纹升级(0xD7DA)、独立 DDL 提交与重登查询闭环。
 * 【上游入口与下游输出】独立临时库驱动 StarEngraveService、StarEngraveRuleCatalog 与 P12WaveRouter，输出断言结果。
 * 【线程模型与不变量】每个用例隔离 SQLite 临时目录并在 finally 恢复测试钩子与清理文件，绝不污染仓库状态。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增星纹规则或异常分支时同步补充正反回归用例并执行 java -ea 验证。
 */

package org.jfzr.feature;

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12StockSaveBridge.InventorySlotSync;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12ItemWireHelper;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class StarEngraveServiceRegression {
  private static final int CHAR_A = 1001;
  private static final int CHAR_B = 1002;
  private static final long GEAR_A_ID = 50001L;
  private static final long GEAR_B_ID = 50002L;
  private static final String MAT_PIECE = "TEST_STAR_PIECE_MAT";
  private static final String MAT_LEVELUP = "TEST_STAR_UP_MAT";

  private static int assertions;

  private StarEngraveServiceRegression() {}

  public static void main(String[] args) throws Exception {
    try {
      verifyMissingConfigFailClosedAndDdlPersistence();
      verifyXmlLoadingAndMalformedFailClosed();
      verifyPieceMissSuccessLevelUpAndRelogin();
      verifyRejectionsAndAtomicRollback();
      verifyIsolatedDbSafeFallback();
      verifyInventorySlotSyncAndWire60812();
      verifyExpiredMaterialsAndMixedStacks();
      verifyTargetEquipmentAndExpiryGuards();
      verifyCircuitBreakerSessionMismatchAndZeroGoldUnknownChar();
      verifyItemSerial64NormalizationAndAmbiguityReject();
      verifyInlineLevelAndExplicitStatusBonuses();
      System.out.println("{\"starEngraveAssertions\":" + assertions + ",\"status\":\"PASS\"}");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
    }
  }

  private static void check(boolean condition, String label) {
    assertions++;
    if (!condition) {
      throw new AssertionError("StarEngrave regression failed: " + label);
    }
  }

  private static Session makeSession(int characterId, String account) {
    Session session = new Session("star-test-" + characterId, null, null);
    session.characterId(characterId);
    session.account(account);
    return session;
  }

  private static StarEngraveRuleCatalog.RuleSet sampleRuleSet() {
    StarEngraveRuleCatalog.PieceRule level0Piece =
        new StarEngraveRuleCatalog.PieceRule(
            2,
            1000L,
            List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 2)),
            0.50,
            0.25,
            3);
    StarEngraveRuleCatalog.LevelUpRule level0Up =
        new StarEngraveRuleCatalog.LevelUpRule(
            2500L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_LEVELUP, 3)));
    StarEngraveRuleCatalog.LevelRule level0 =
        new StarEngraveRuleCatalog.LevelRule(0, level0Piece, level0Up);
    return new StarEngraveRuleCatalog.RuleSet(1, Map.of(0, level0));
  }

  private static void seedStockTables(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "gold INTEGER NOT NULL DEFAULT 0,"
              + "dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY,"
              + "character_id INTEGER NOT NULL,"
              + "slot_index INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
              + "(1001, 10000, 0, datetime('now')),"
              + "(1002, 10000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO character_inventory (id, character_id, slot_index, item_id, stack_count, equipped) VALUES "
              + "(50001, 1001, -1, 'TEST_WEAPON_A', 1, 1),"
              + "(50002, 1002, -1, 'TEST_WEAPON_B', 1, 1),"
              + "(60001, 1001, 0, 'TEST_STAR_PIECE_MAT', 4, 0),"
              + "(60002, 1001, 1, 'TEST_STAR_PIECE_MAT', 3, 0),"
              + "(60003, 1001, 2, 'TEST_STAR_UP_MAT', 5, 0)");
    }
  }

  private static void verifyMissingConfigFailClosedAndDdlPersistence() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-failclosed-");
    Path dbFile = dir.resolve("star.db");
    String prevProp = System.getProperty("jfzr.resource.root");
    System.setProperty("jfzr.resource.root", dir.toString());
    StarEngraveRuleCatalog.clearTestOverride();
    try (Database db = new Database(dbFile.toString())) {
      seedStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_A, "TesterA");

      Map<String, Object> pieceOverrides = new LinkedHashMap<>();
      Packet piecePkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0));
      StarEngraveService.makePiece(dao, CHAR_A, session, piecePkt, pieceOverrides);
      check(Integer.valueOf(1).equals(pieceOverrides.get("Result")), "missing xml 0x1BF1 Result=1");
      check(
          Boolean.FALSE.equals(pieceOverrides.get("IsMakeSuccess")),
          "missing xml 0x1BF1 IsMakeSuccess=false");
      check(
          !pieceOverrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "missing xml 0x1BF1 no gold sync");

      Map<String, Object> upOverrides = new LinkedHashMap<>();
      Packet upPkt =
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID));
      StarEngraveService.levelUp(dao, CHAR_A, session, upPkt, upOverrides);
      check(Integer.valueOf(1).equals(upOverrides.get("Result")), "missing xml 0xD7DA Result=1");
      check(
          !upOverrides.containsKey(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY),
          "missing xml 0xD7DA no gold sync");

      check(queryGold(db, CHAR_A) == 10000L, "missing xml gold unchanged");
      check(queryMaterialCount(db, CHAR_A, MAT_PIECE) == 7, "missing xml piece mat unchanged");
      check(queryMaterialCount(db, CHAR_A, MAT_LEVELUP) == 5, "missing xml up mat unchanged");
      try (Connection conn = db.open()) {
        check(
            TradeModels.tableExists(conn, "p12_item_star_engrave"),
            "independent DDL p12_item_star_engrave survives BusinessRejectionException rollback");
        check(
            TradeModels.tableExists(conn, "p12_item_star_engrave_pieces"),
            "independent DDL p12_item_star_engrave_pieces survives rollback");
        check(countRows(conn, "p12_item_star_engrave") == 0, "star table zero dirty rows");
        check(countRows(conn, "p12_item_star_engrave_pieces") == 0, "pieces table zero dirty rows");
      }
    } finally {
      restoreResourceProp(prevProp);
      deleteTree(dir);
    }
  }

  private static void verifyXmlLoadingAndMalformedFailClosed() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-xml-");
    String prevProp = System.getProperty("jfzr.resource.root");
    StarEngraveRuleCatalog.clearTestOverride();
    try {
      Path xmlDir = dir.resolve("Common/Database/Item");
      Files.createDirectories(xmlDir);
      Path xmlFile = xmlDir.resolve("StarEngraveInfo.xml");
      String validXml =
          """
          <allm version="(0,0)">
            <StarEngraveInfo>
              <MaxLevel value="2" />
              <Level>
                <StarLevel value="0" />
                <RequiredPieces value="3" />
                <PieceGoldCost value="500" />
                <BaseSuccessRate value="0.4" />
                <PityIncrement value="0.3" />
                <GuaranteedAttempt value="3" />
                <PieceMaterials>
                  <Material ItemId="MAT_XML_A" Count="2" />
                </PieceMaterials>
                <LevelUpGoldCost value="1200" />
                <LevelUpMaterials>
                  <Material ItemId="MAT_XML_B" Count="1" />
                </LevelUpMaterials>
              </Level>
            </StarEngraveInfo>
          </allm>
          """;
      Files.writeString(xmlFile, validXml, StandardCharsets.UTF_8);
      System.setProperty("jfzr.resource.root", dir.toString());

      Optional<StarEngraveRuleCatalog.RuleSet> loaded = StarEngraveRuleCatalog.current();
      check(loaded.isPresent(), "UTF-8 StarEngraveInfo.xml loaded");
      check(loaded.get().maxLevel() == 2, "xml maxLevel=2");
      StarEngraveRuleCatalog.LevelRule r0 = loaded.get().ruleForLevel(0).orElseThrow();
      check(r0.pieceRule().requiredPieces() == 3, "xml requiredPieces=3");
      check(Math.abs(r0.pieceRule().successRateForAttempt(0) - 0.4) < 1e-6, "pity attempt 0");
      check(Math.abs(r0.pieceRule().successRateForAttempt(1) - 0.7) < 1e-6, "pity attempt 1");
      check(Math.abs(r0.pieceRule().successRateForAttempt(2) - 1.0) < 1e-6, "pity guaranteed attempt 3");

      Path utf16File = dir.resolve("StarEngraveInfo_utf16.xml");
      Files.writeString(utf16File, validXml, StandardCharsets.UTF_16LE);
      byte[] raw = Files.readAllBytes(utf16File);
      byte[] withBom = new byte[raw.length + 2];
      withBom[0] = (byte) 0xFF;
      withBom[1] = (byte) 0xFE;
      System.arraycopy(raw, 0, withBom, 2, raw.length);
      Files.write(utf16File, withBom);
      check(StarEngraveRuleCatalog.loadFromXml(utf16File).isPresent(), "UTF-16LE BOM xml loaded");

      Path badFile = dir.resolve("bad.xml");
      Files.writeString(badFile, "<allm><StarEngraveInfo></StarEngraveInfo></allm>", StandardCharsets.UTF_8);
      check(StarEngraveRuleCatalog.loadFromXml(badFile).isEmpty(), "empty xml fails closed");
      check(
          StarEngraveRuleCatalog.loadFromXml(dir.resolve("missing.xml")).isEmpty(),
          "missing xml fails closed");
    } finally {
      restoreResourceProp(prevProp);
      deleteTree(dir);
    }
  }

  private static void verifyPieceMissSuccessLevelUpAndRelogin() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-flow-");
    Path dbFile = dir.resolve("star-flow.db");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    try (Database db = new Database(dbFile.toString())) {
      seedStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_A, "TesterA");

      // 1) Probability miss on slot 0: roll=0.90 >= 0.50 -> Result=0, IsMakeSuccess=false, cost consumed
      StarEngraveService.setRandomRollSupplierForTest(() -> 0.90);
      Map<String, Object> missOverrides = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          session,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          missOverrides);
      check(Integer.valueOf(0).equals(missOverrides.get("Result")), "miss Result=0");
      check(Boolean.FALSE.equals(missOverrides.get("IsMakeSuccess")), "miss IsMakeSuccess=false");
      check(
          Boolean.TRUE.equals(missOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "miss sets STOCK_GOLD_SYNC_KEY");
      check(queryGold(db, CHAR_A) == 9000L, "miss deducted 1000 gold");
      check(queryMaterialCount(db, CHAR_A, MAT_PIECE) == 5, "miss deducted 2 piece mats");

      P12ItemWireHelper.StarEngraveData afterMiss =
          StarEngraveService.loadStarEngraveData(dao, CHAR_A, GEAR_A_ID);
      check(afterMiss.level() == 0, "after miss level=0");
      check(afterMiss.pieces().containsKey(0), "after miss slot 0 present");
      check(!afterMiss.pieces().get(0).active(), "after miss slot 0 active=false");
      check(afterMiss.pieces().get(0).attemptCount() == 1, "after miss slot 0 attemptCount=1");

      // 2) Probability hit on slot 0 (with pity rate 0.75, roll=0.60 succeeds)
      StarEngraveService.setRandomRollSupplierForTest(() -> 0.60);
      Map<String, Object> hit0 = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          session,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          hit0);
      check(Integer.valueOf(0).equals(hit0.get("Result")), "hit0 Result=0");
      check(Boolean.TRUE.equals(hit0.get("IsMakeSuccess")), "hit0 IsMakeSuccess=true");
      check(queryGold(db, CHAR_A) == 8000L, "hit0 deducted 1000 gold");
      check(queryMaterialCount(db, CHAR_A, MAT_PIECE) == 3, "hit0 deducted 2 piece mats (stack deleted)");

      // 3) Wire dispatch end-to-end for slot 1 via P12WaveRouter (0x1BF1 -> 0xD393)
      StarEngraveService.setRandomRollSupplierForTest(() -> 0.10);
      List<Packet> emitted = new ArrayList<>();
      boolean handled =
          P12WaveRouter.dispatch(
              db,
              session,
              new Packet(
                  P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
                  StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 1)),
              emitted::add);
      check(handled && emitted.size() == 1, "0x1BF1 dispatched via P12WaveRouter");
      Map<String, Object> decPiece =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE),
              emitted.get(0).body());
      check(((Number) decPiece.get("Result")).intValue() == 0, "0xD393 Result=0");
      check(Boolean.TRUE.equals(decPiece.get("IsMakeSuccess")), "0xD393 IsMakeSuccess=true");
      check(queryGold(db, CHAR_A) == 7000L, "hit1 deducted 1000 gold");
      check(queryMaterialCount(db, CHAR_A, MAT_PIECE) == 1, "hit1 deducted 2 piece mats");

      // 4) LevelUp via StarEngraveService (checks STOCK_GOLD_SYNC_KEY)
      Map<String, Object> upOverrides = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao,
          CHAR_A,
          session,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          upOverrides);
      check(Integer.valueOf(0).equals(upOverrides.get("Result")), "levelUp Result=0");
      check(
          Boolean.TRUE.equals(upOverrides.get(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY)),
          "levelUp sets STOCK_GOLD_SYNC_KEY");
      check(queryGold(db, CHAR_A) == 4500L, "levelUp deducted 2500 gold");
      check(queryMaterialCount(db, CHAR_A, MAT_LEVELUP) == 2, "levelUp deducted 3 up mats");

      // 5) Simulate relogin with brand-new P12WaveStateDao instance
      P12WaveRouter.shutdownBatchEngine(db);
      P12WaveStateDao reloginDao = new P12WaveStateDao(db);
      P12ItemWireHelper.StarEngraveData reloginData =
          StarEngraveService.loadStarEngraveData(reloginDao, CHAR_A, GEAR_A_ID);
      check(reloginData.level() == 1, "relogin level=1");
      check(reloginData.pieces().isEmpty(), "relogin pieces reset after levelUp");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static void verifyRejectionsAndAtomicRollback() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-reject-");
    Path dbFile = dir.resolve("star-reject.db");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dbFile.toString())) {
      seedStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session sessionA = makeSession(CHAR_A, "TesterA");

      // A) LevelUp before pieces complete -> Result=1
      Map<String, Object> earlyUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          earlyUp);
      check(Integer.valueOf(1).equals(earlyUp.get("Result")), "incomplete pieces levelUp rejected");
      check(queryGold(db, CHAR_A) == 10000L, "incomplete levelUp gold unchanged");

      // B) Out-of-bounds piece slot (negative and >= requiredPieces)
      Map<String, Object> oobHigh = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 2)),
          oobHigh);
      check(Integer.valueOf(1).equals(oobHigh.get("Result")), "oob slot=2 rejected");
      check(Boolean.FALSE.equals(oobHigh.get("IsMakeSuccess")), "oob slot=2 IsMakeSuccess=false");

      Map<String, Object> oobNeg = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, -1)),
          oobNeg);
      check(Integer.valueOf(1).equals(oobNeg.get("Result")), "oob slot=-1 rejected");

      // C) Non-owned gear (CHAR_A tries to engrave CHAR_B's gear)
      Map<String, Object> foreignGear = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_B_ID, 0)),
          foreignGear);
      check(Integer.valueOf(1).equals(foreignGear.get("Result")), "foreign gear rejected");

      // D) Activate slot 0, then duplicate-activate slot 0 -> rejected
      Map<String, Object> act0 = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          act0);
      check(Integer.valueOf(0).equals(act0.get("Result")), "slot 0 activated");
      long goldAfter0 = queryGold(db, CHAR_A);
      int matAfter0 = queryMaterialCount(db, CHAR_A, MAT_PIECE);

      Map<String, Object> dup0 = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          dup0);
      check(Integer.valueOf(1).equals(dup0.get("Result")), "duplicate active slot 0 rejected");
      check(queryGold(db, CHAR_A) == goldAfter0, "duplicate slot gold unchanged");
      check(queryMaterialCount(db, CHAR_A, MAT_PIECE) == matAfter0, "duplicate slot mat unchanged");

      // E) Insufficient gold rollback (materials must NOT be consumed)
      setGold(db, CHAR_A, 500L);
      Map<String, Object> lowGold = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 1)),
          lowGold);
      check(Integer.valueOf(1).equals(lowGold.get("Result")), "insufficient gold rejected");
      check(queryGold(db, CHAR_A) == 500L, "insufficient gold balance unchanged");
      check(
          queryMaterialCount(db, CHAR_A, MAT_PIECE) == matAfter0,
          "insufficient gold rolled back material deduction");

      // F) Insufficient materials across multi-stack rollback (first stack must NOT be consumed)
      setGold(db, CHAR_A, 10000L);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute("DELETE FROM character_inventory WHERE character_id = 1001 AND item_id = 'TEST_STAR_PIECE_MAT'");
        st.execute(
            "INSERT INTO character_inventory (id, character_id, slot_index, item_id, stack_count, equipped) VALUES "
                + "(60010, 1001, 5, 'TEST_STAR_PIECE_MAT', 1, 0)");
      }
      Map<String, Object> lowMat = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 1)),
          lowMat);
      check(Integer.valueOf(1).equals(lowMat.get("Result")), "insufficient material rejected");
      check(queryGold(db, CHAR_A) == 10000L, "insufficient material gold unchanged");
      check(
          queryMaterialCount(db, CHAR_A, MAT_PIECE) == 1,
          "insufficient material rolled back partial stack deduction");

      // G) Complete level 0 -> level 1 (maxLevel=1), then verify max-level makePiece & levelUp rejected
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "UPDATE character_inventory SET stack_count = 5 WHERE id = 60010");
      }
      Map<String, Object> act1 = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 1)),
          act1);
      check(Integer.valueOf(0).equals(act1.get("Result")), "slot 1 activated");
      Map<String, Object> upToMax = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          upToMax);
      check(Integer.valueOf(0).equals(upToMax.get("Result")), "leveled up to maxLevel=1");

      long goldAtMax = queryGold(db, CHAR_A);
      Map<String, Object> maxPiece = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          maxPiece);
      check(Integer.valueOf(1).equals(maxPiece.get("Result")), "max level makePiece rejected");
      Map<String, Object> maxUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao,
          CHAR_A,
          sessionA,
          new Packet(
              P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          maxUp);
      check(Integer.valueOf(1).equals(maxUp.get("Result")), "max level levelUp rejected");
      check(queryGold(db, CHAR_A) == goldAtMax, "max level rejections did not touch gold");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static void verifyIsolatedDbSafeFallback() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-isolated-");
    Path dbFile = dir.resolve("isolated.db");
    try (Database db = new Database(dbFile.toString())) {
      Session session = makeSession(CHAR_A, "Isolated");
      List<Packet> replies = new ArrayList<>();
      P12WaveRouter.dispatch(
          db,
          session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE, new byte[0]),
          replies::add);
      P12WaveRouter.dispatch(
          db,
          session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP, new byte[0]),
          replies::add);
      check(replies.size() == 2, "isolated db emitted both S2C replies");
      Map<String, Object> decPiece =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE),
              replies.get(0).body());
      Map<String, Object> decUp =
          P12BinaryWireCodec.decodeReply(
              P12BinaryWireCodec.route(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP),
              replies.get(1).body());
      check(decPiece != null && ((Number) decPiece.get("Result")).intValue() == 1, "isolated 0xD393 valid");
      check(Boolean.FALSE.equals(decPiece.get("IsMakeSuccess")), "isolated 0xD393 IsMakeSuccess=false");
      check(decUp != null && ((Number) decUp.get("Result")).intValue() == 1, "isolated 0x6409 valid");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      deleteTree(dir);
    }
  }

  private static void verifyInventorySlotSyncAndWire60812() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-sync60812-");
    Path dbFile = dir.resolve("star-sync.db");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    EmbeddedChannel channel = new EmbeddedChannel();
    try (Database db = new Database(dbFile.toString());
        GameContext ctx = openGameContext(dbFile, db)) {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE game_character("
            + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL DEFAULT 1, slot_index INTEGER NOT NULL DEFAULT 0, "
            + "name TEXT DEFAULT 'StarSyncHero', class_id INTEGER NOT NULL DEFAULT 1, level INTEGER NOT NULL DEFAULT 60, "
            + "exp INTEGER NOT NULL DEFAULT 0, gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
            + "part_head INTEGER DEFAULT 0, part_upper INTEGER DEFAULT 0, part_lower INTEGER DEFAULT 0, "
            + "part_hand INTEGER DEFAULT 0, part_foot INTEGER DEFAULT 0, part_face INTEGER DEFAULT 0, part_eye INTEGER DEFAULT 0, "
            + "color_head INTEGER DEFAULT 0, color_upper INTEGER DEFAULT 0, color_lower INTEGER DEFAULT 0, "
            + "color_hand INTEGER DEFAULT 0, color_foot INTEGER DEFAULT 0, color_face INTEGER DEFAULT 0, color_eye INTEGER DEFAULT 0, "
            + "updated_at TEXT)");
        st.execute("CREATE TABLE character_inventory("
            + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, slot_index INTEGER NOT NULL, "
            + "tab INTEGER NOT NULL DEFAULT 0, item_row_id INTEGER DEFAULT 0, item_id TEXT NOT NULL, "
            + "grade TEXT DEFAULT 'RARE', durability REAL DEFAULT 100.0, enhance_level INTEGER NOT NULL DEFAULT 0, "
            + "expire_time TEXT, stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL DEFAULT 0, option_choice TEXT)");
        st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
            + "row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, ItemLevel INTEGER, EquipInfo_EquipPart TEXT, "
            + "src_file TEXT, EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT, EquipInfo_MaxDurability TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, Id, InventoryTab, ItemLevel, EquipInfo_EquipPart) "
            + "VALUES (1, 'TEST_WEAPON_A', 'EQUIPMENT_TAB', 60, 'WEAPON')");
        st.execute("CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, attack_power REAL)");
        st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
            + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL, "
            + "value REAL NOT NULL, source TEXT NOT NULL)");
        st.execute("INSERT INTO game_character(id, gold, dia, updated_at) VALUES (1001, 20000, 0, datetime('now'))");
        st.execute("INSERT INTO character_inventory(id, character_id, slot_index, tab, item_row_id, item_id, stack_count, equipped) VALUES "
            + "(50001, 1001, -1, 0, 1, 'TEST_WEAPON_A', 1, 1),"
            + "(60001, 1001, 0, 1, 2, 'TEST_STAR_PIECE_MAT', 1, 0),"
            + "(60002, 1001, 1, 1, 2, 'TEST_STAR_PIECE_MAT', 3, 0),"
            + "(60003, 1001, 2, 1, 3, 'TEST_STAR_UP_MAT', 3, 0)");
      }
      Session online = new Session("star-online-1001", channel, Stage.GAME);
      online.characterId(CHAR_A);
      online.account("StarSyncHero");
      online.villageEntry(true);
      online.combatPlayerHp(100.0);
      ctx.sessions().claimAccountOwnership(online);

      // 1. 0x1BF1 piece 0 spans 2 stacks: slot 0 (1->deleted) and slot 1 (3->2)
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, signed(
          P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
          StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0))),
          "online 0x1BF1 cross-slot tryHandle succeeds");
      List<Packet> piece0Frames = drainPackets(channel);
      check(piece0Frames.stream().anyMatch(p -> p.opcode() == 9317), "online 0x1BF1 emits gold sync 9317");
      List<Packet> piece0Inv = piece0Frames.stream().filter(p -> p.opcode() == 60812).toList();
      check(piece0Inv.size() == 2, "online 0x1BF1 cross-slot emits 2 60812 frames");
      assertSlotSync60812(piece0Inv.get(0), 1, 0, 0);
      assertSlotSync60812(piece0Inv.get(1), 1, 1, 2);

      // 2. 0x1BF1 piece 1 depletes slot 1 (2->deleted)
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Map<String, Object> piece1Overrides = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, CHAR_A, online, signed(
          P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
          StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 1)), piece1Overrides);
      check(Integer.valueOf(0).equals(piece1Overrides.get("Result")), "piece 1 succeeds");
      check(List.of(new InventorySlotSync(1, 1, 0))
          .equals(piece1Overrides.get(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY)),
          "piece 1 writes exact STOCK_INVENTORY_SYNC_KEY");

      // 3. 0xD7DA levelUp depletes slot 2 (3->deleted) via P12WaveRouter.tryHandle
      drainPackets(channel);
      check(P12WaveRouter.tryHandle(ctx, online, signed(
          P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
          StarEngraveService.encodeLevelUpRequest(GEAR_A_ID))),
          "online 0xD7DA tryHandle succeeds");
      List<Packet> lvlInv = drainPackets(channel).stream().filter(p -> p.opcode() == 60812).toList();
      check(lvlInv.size() == 1, "online 0xD7DA emits 1 60812 empty frame");
      assertSlotSync60812(lvlInv.get(0), 1, 2, 0);

      // 4. Failure rollback emits no STOCK_INVENTORY_SYNC_KEY and zero 60812 frames
      Map<String, Object> failOverrides = new LinkedHashMap<>();
      StarEngraveService.makePiece(dao, CHAR_A, online, signed(
          P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
          StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)), failOverrides);
      check(Integer.valueOf(1).equals(failOverrides.get("Result")), "failed 0x1BF1 returns Result=1");
      check(!failOverrides.containsKey(P12StockSaveBridge.STOCK_INVENTORY_SYNC_KEY),
          "failed 0x1BF1 omits STOCK_INVENTORY_SYNC_KEY");
      drainPackets(channel);
      P12WaveRouter.tryHandle(ctx, online, signed(
          P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
          StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)));
      check(drainPackets(channel).stream().noneMatch(p -> p.opcode() == 60812),
          "failed 0xD7DA emits zero 60812 frames");
      P12WaveRouter.shutdownBatchEngine(db);
    } finally {
      channel.finishAndReleaseAll();
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static void seedFullStockSchema(Database db) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE game_character ("
              + "id INTEGER PRIMARY KEY,"
              + "gold INTEGER NOT NULL DEFAULT 0,"
              + "dia INTEGER NOT NULL DEFAULT 0,"
              + "updated_at TEXT)");
      st.execute(
          "CREATE TABLE character_inventory ("
              + "id INTEGER PRIMARY KEY,"
              + "character_id INTEGER NOT NULL,"
              + "tab INTEGER NOT NULL DEFAULT 0,"
              + "slot_index INTEGER NOT NULL,"
              + "item_id TEXT NOT NULL,"
              + "stack_count INTEGER NOT NULL,"
              + "equipped INTEGER NOT NULL DEFAULT 0,"
              + "expire_time TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo ("
              + "Id TEXT PRIMARY KEY,"
              + "InventoryTab TEXT,"
              + "EquipInfo_EquipPart TEXT)");
      st.execute(
          "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
              + "(1001, 20000, 0, datetime('now'))");
      st.execute(
          "INSERT INTO ItemInfo (Id, InventoryTab, EquipInfo_EquipPart) VALUES "
              + "('TEST_WEAPON_A', 'EQUIPMENT_TAB', 'WEAPON'),"
              + "('TEST_POTION_A', 'CONSUMABLE_TAB', ''),"
              + "('TEST_STAR_PIECE_MAT', 'MATERIAL_TAB', ''),"
              + "('TEST_STAR_UP_MAT', 'MATERIAL_TAB', '')");
    }
  }

  private static void verifyExpiredMaterialsAndMixedStacks() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-expired-mat-");
    Path dbFile = dir.resolve("star-expired-mat.db");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dbFile.toString())) {
      seedFullStockSchema(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
                + "(50001, 1001, 0, 0, 'TEST_WEAPON_A', 1, 0, NULL),"
                + "(61001, 1001, 2, 0, 'TEST_STAR_PIECE_MAT', 5, 0, datetime('now', '-1 hour')),"
                + "(61002, 1001, 2, 1, 'TEST_STAR_UP_MAT', 5, 0, datetime('now', '-1 hour'))");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_A, "TesterA");

      Map<String, Object> expiredPiece = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          expiredPiece);
      check(Integer.valueOf(1).equals(expiredPiece.get("Result")), "expired piece mat rejected");
      check(Boolean.FALSE.equals(expiredPiece.get("IsMakeSuccess")), "expired piece mat IsMakeSuccess=false");
      check(queryGold(db, CHAR_A) == 20000L, "expired piece mat gold unchanged");
      check(queryRowStack(db, 61001L) == 5, "expired piece mat stack untouched");

      // Add unexpired piece material stack alongside expired stack -> consumes only unexpired stack.
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
                + "(61003, 1001, 2, 2, 'TEST_STAR_PIECE_MAT', 4, 0, datetime('now', '+1 day'))");
      }
      for (int slot = 0; slot < 2; slot++) {
        Map<String, Object> ok = new LinkedHashMap<>();
        StarEngraveService.makePiece(
            dao, CHAR_A, session,
            new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
                StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, slot)),
            ok);
        check(Integer.valueOf(0).equals(ok.get("Result")), "mixed stack makePiece slot " + slot + " succeeds");
      }
      check(queryRowStack(db, 61001L) == 5, "expired piece mat still untouched after mixed consumption");
      check(queryRowStack(db, 61003L) == 0, "unexpired piece mat consumed cleanly");

      // LevelUp with only expired levelUp material -> rejected & untouched.
      long goldBeforeUp = queryGold(db, CHAR_A);
      Map<String, Object> expiredUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          expiredUp);
      check(Integer.valueOf(1).equals(expiredUp.get("Result")), "expired levelUp mat rejected");
      check(queryGold(db, CHAR_A) == goldBeforeUp, "expired levelUp mat gold unchanged");
      check(queryRowStack(db, 61002L) == 5, "expired levelUp mat stack untouched");

      // Add unexpired levelUp mat alongside expired stack -> succeeds and leaves expired untouched.
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
                + "(61004, 1001, 2, 3, 'TEST_STAR_UP_MAT', 4, 0, datetime('now', '+1 day'))");
      }
      Map<String, Object> validUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          validUp);
      check(Integer.valueOf(0).equals(validUp.get("Result")), "mixed stack levelUp succeeds");
      check(queryRowStack(db, 61002L) == 5, "expired levelUp mat untouched after mixed levelUp");
      check(queryRowStack(db, 61004L) == 1, "unexpired levelUp mat deducted by 3");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static Packet signed(int opcode, byte[] body) {
    byte[] wire = Arrays.copyOf(body, body.length + 3);
    byte[] frame = new PacketWriter().u16(FrameCodec.HEADER_LEN + wire.length)
        .u16(FrameCodec.HASH_NETSTREAM).u16(opcode).bytes(body).u8(0).toByteArray();
    int crc = 0;
    for (byte part : frame) {
      crc ^= (part & 255) << 8;
      for (int i = 0; i < 8; i++) {
        crc = (crc << 1 ^ ((crc & 32768) == 0 ? 0 : 0x8005)) & 65535;
      }
    }
    wire[wire.length - 2] = (byte) (crc >>> 8);
    wire[wire.length - 1] = (byte) crc;
    return new Packet(opcode, wire);
  }

  private static GameContext openGameContext(Path dbPath, Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE IF NOT EXISTS character_quest("
          + "character_id INTEGER, quest_id TEXT, on_notice INTEGER NOT NULL DEFAULT 0, notice_order INTEGER)");
    }
    String prevDb = System.getProperty("jfzr.db.path");
    System.setProperty("jfzr.db.path", dbPath.toString());
    try {
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(ServerConfig.load(), db);
    } finally {
      if (prevDb == null) {
        System.clearProperty("jfzr.db.path");
      } else {
        System.setProperty("jfzr.db.path", prevDb);
      }
    }
  }

  private static void verifyTargetEquipmentAndExpiryGuards() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-target-guard-");
    Path dbFile = dir.resolve("star-target-guard.db");
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dbFile.toString())) {
      seedFullStockSchema(db);
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, expire_time) VALUES "
                + "(51001, 1001, 0, 0, 'TEST_WEAPON_A', 1, 0, datetime('now', '-1 hour')),"
                + "(51002, 1001, 0, 1, 'TEST_WEAPON_A', 3, 0, NULL),"
                + "(51003, 1001, 1, 2, 'TEST_WEAPON_A', 1, 0, NULL),"
                + "(51004, 1001, 0, 3, 'TEST_POTION_A', 1, 0, NULL),"
                + "(51005, 1001, 0, 4, 'TEST_WEAPON_A', 1, 0, datetime('now', '+1 day')),"
                + "(61010, 1001, 2, 0, 'TEST_STAR_PIECE_MAT', 10, 0, NULL)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_A, "TesterA");
      long[] invalidTargets = {51001L, 51002L, 51003L, 51004L};
      String[] labels = {
        "expired equipment target",
        "stack_count>1 target",
        "non-equipment tab target",
        "non-equipment ItemInfo target"
      };
      for (int i = 0; i < invalidTargets.length; i++) {
        Map<String, Object> out = new LinkedHashMap<>();
        StarEngraveService.makePiece(
            dao, CHAR_A, session,
            new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
                StarEngraveService.encodeMakePieceRequest(invalidTargets[i], 0)),
            out);
        check(Integer.valueOf(1).equals(out.get("Result")), labels[i] + " rejected");
      }
      check(queryGold(db, CHAR_A) == 20000L, "invalid targets left gold untouched");
      check(queryRowStack(db, 61010L) == 10, "invalid targets left materials untouched");
      try (Connection conn = db.open()) {
        check(countRows(conn, "p12_item_star_engrave") == 0, "invalid targets wrote 0 star rows");
        check(countRows(conn, "p12_item_star_engrave_pieces") == 0, "invalid targets wrote 0 piece rows");
      }

      // Valid unexpired single equipment succeeds.
      Map<String, Object> validOut = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(51005L, 0)),
          validOut);
      check(Integer.valueOf(0).equals(validOut.get("Result")), "valid unexpired equipment succeeds");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static void verifyCircuitBreakerSessionMismatchAndZeroGoldUnknownChar() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-guards-");
    Path dbFile = dir.resolve("star-guards.db");
    String prevStockSync = System.getProperty(P12StockSaveBridge.STOCK_SYNC_FLAG);
    StarEngraveRuleCatalog.setTestOverride(sampleRuleSet());
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dbFile.toString())) {
      seedStockTables(db);
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session sessionA = makeSession(CHAR_A, "TesterA");
      Session sessionB = makeSession(CHAR_B, "TesterB");

      // 1) Circuit breaker disabled: rejects early without creating DDL tables.
      System.setProperty(P12StockSaveBridge.STOCK_SYNC_FLAG, "false");
      Map<String, Object> cbPiece = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, sessionA,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          cbPiece);
      check(Integer.valueOf(1).equals(cbPiece.get("Result")), "circuit breaker makePiece Result=1");
      check(Boolean.FALSE.equals(cbPiece.get("IsMakeSuccess")), "circuit breaker makePiece IsMakeSuccess=false");
      Map<String, Object> cbUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_A, sessionA,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          cbUp);
      check(Integer.valueOf(1).equals(cbUp.get("Result")), "circuit breaker levelUp Result=1");
      try (Connection conn = db.open()) {
        check(!TradeModels.tableExists(conn, "p12_item_star_engrave"), "circuit breaker skipped DDL");
      }
      restoreSystemProp(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);

      // 2) Session character mismatch: sessionB calling with characterId=CHAR_A rejected.
      Map<String, Object> mismatchPiece = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, sessionB,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(GEAR_A_ID, 0)),
          mismatchPiece);
      check(Integer.valueOf(1).equals(mismatchPiece.get("Result")), "session mismatch makePiece rejected");
      Map<String, Object> mismatchUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_A, sessionB,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(GEAR_A_ID)),
          mismatchUp);
      check(Integer.valueOf(1).equals(mismatchUp.get("Result")), "session mismatch levelUp rejected");

      // 3) Zero-gold rule with unknown characterId (not in game_character) rejected by hasStockCharacter.
      StarEngraveRuleCatalog.PieceRule freePiece =
          new StarEngraveRuleCatalog.PieceRule(
              1, 0L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 1)), 1.0, 0.0, 1);
      StarEngraveRuleCatalog.LevelUpRule freeUp =
          new StarEngraveRuleCatalog.LevelUpRule(0L, List.of());
      StarEngraveRuleCatalog.setTestOverride(
          new StarEngraveRuleCatalog.RuleSet(
              1, Map.of(0, new StarEngraveRuleCatalog.LevelRule(0, freePiece, freeUp))));
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory (id, character_id, slot_index, item_id, stack_count, equipped) VALUES "
                + "(59999, 9999, -1, 'TEST_WEAPON_GHOST', 1, 1),"
                + "(69999, 9999, 0, 'TEST_STAR_PIECE_MAT', 5, 0)");
      }
      Session ghostSession = makeSession(9999, "Ghost");
      Map<String, Object> ghostPiece = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, 9999, ghostSession,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(59999L, 0)),
          ghostPiece);
      check(Integer.valueOf(1).equals(ghostPiece.get("Result")), "zero-gold unknown character makePiece rejected");
      check(queryRowStack(db, 69999L) == 5, "zero-gold unknown character material untouched");
    } finally {
      restoreSystemProp(P12StockSaveBridge.STOCK_SYNC_FLAG, prevStockSync);
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static void verifyItemSerial64NormalizationAndAmbiguityReject() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-serial64-");
    Path dbFile = dir.resolve("star-serial64.db");
    StarEngraveRuleCatalog.PieceRule pieceRule =
        new StarEngraveRuleCatalog.PieceRule(
            1, 1000L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_PIECE, 2)), 1.0, 0.0, 1);
    StarEngraveRuleCatalog.LevelUpRule upRule =
        new StarEngraveRuleCatalog.LevelUpRule(
            2000L, List.of(new StarEngraveRuleCatalog.MaterialCost(MAT_LEVELUP, 2)));
    StarEngraveRuleCatalog.RuleSet twoLevelRules =
        new StarEngraveRuleCatalog.RuleSet(
            2,
            Map.of(
                0, new StarEngraveRuleCatalog.LevelRule(0, pieceRule, upRule),
                1, new StarEngraveRuleCatalog.LevelRule(1, pieceRule, upRule)));
    StarEngraveRuleCatalog.setTestOverride(twoLevelRules);
    StarEngraveService.setRandomRollSupplierForTest(() -> 0.0);
    try (Database db = new Database(dbFile.toString())) {
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE game_character ("
                + "id INTEGER PRIMARY KEY, gold INTEGER NOT NULL DEFAULT 0, "
                + "dia INTEGER NOT NULL DEFAULT 0, updated_at TEXT)");
        st.execute(
            "CREATE TABLE character_inventory ("
                + "id INTEGER PRIMARY KEY, character_id INTEGER NOT NULL, "
                + "tab INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL, "
                + "item_id TEXT NOT NULL, stack_count INTEGER NOT NULL, "
                + "equipped INTEGER NOT NULL DEFAULT 0, "
                + "item_serial INTEGER NOT NULL DEFAULT 0, "
                + "item_serial_hi INTEGER NOT NULL DEFAULT 0)");
        st.execute(
            "CREATE TABLE ItemInfo ("
                + "Id TEXT PRIMARY KEY, InventoryTab TEXT, EquipInfo_EquipPart TEXT)");
        st.execute(
            "INSERT INTO ItemInfo (Id, InventoryTab, EquipInfo_EquipPart) VALUES "
                + "('TEST_WEAPON_A', 'EQUIPMENT_TAB', 'WEAPON'),"
                + "('TEST_STAR_PIECE_MAT', 'MATERIAL_TAB', ''),"
                + "('TEST_STAR_UP_MAT', 'MATERIAL_TAB', '')");
        st.execute(
            "INSERT INTO game_character (id, gold, dia, updated_at) VALUES "
                + "(1001, 20000, 0, datetime('now'))");
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, item_serial, item_serial_hi) VALUES "
                + "(10, 1001, 0, -1, 'TEST_WEAPON_A', 1, 1, 50001, 1),"
                + "(62001, 1001, 2, 0, 'TEST_STAR_PIECE_MAT', 10, 0, 0, 0),"
                + "(62002, 1001, 2, 1, 'TEST_STAR_UP_MAT', 10, 0, 0, 0)");
      }
      P12WaveStateDao dao = new P12WaveStateDao(db);
      Session session = makeSession(CHAR_A, "TesterA");
      long wireSerial64 = (1L << 32) | 50001L;

      // Case 1: 64-bit item_serial resolves and normalizes to canonical item_row_id=10
      Map<String, Object> pieceOut = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(wireSerial64, 0)),
          pieceOut);
      check(Integer.valueOf(0).equals(pieceOut.get("Result")), "64-bit serial 0x1BF1 Result=0");
      check(Boolean.TRUE.equals(pieceOut.get("IsMakeSuccess")), "64-bit serial 0x1BF1 IsMakeSuccess=true");

      Map<String, Object> upOut = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(wireSerial64)),
          upOut);
      check(Integer.valueOf(0).equals(upOut.get("Result")), "64-bit serial 0xD7DA Result=0");

      try (Connection conn = db.open();
          PreparedStatement ps = conn.prepareStatement(
              "SELECT item_row_id, star_level FROM p12_item_star_engrave WHERE character_id = ?")) {
        ps.setInt(1, CHAR_A);
        try (ResultSet rs = ps.executeQuery()) {
          check(rs.next(), "64-bit serial persisted row in p12_item_star_engrave");
          check(rs.getLong(1) == 10L, "64-bit serial normalized to canonical item_row_id=10");
          check(rs.getInt(2) == 1, "64-bit serial leveled up to star_level=1");
          check(!rs.next(), "64-bit serial wrote exactly one authoritative row");
        }
      }
      P12ItemWireHelper.StarEngraveData loaded = StarEngraveService.loadStarEngraveData(dao, CHAR_A, 10L);
      check(loaded.level() == 1, "loadStarEngraveData by canonical id=10 returns level=1");

      // Case 2a: Legacy u64=10 (canonical row id) remains compatible on the same item
      Map<String, Object> legacyPieceOut = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(10L, 0)),
          legacyPieceOut);
      check(Integer.valueOf(0).equals(legacyPieceOut.get("Result")), "legacy id=10 0x1BF1 Result=0");

      // Case 2b: Ambiguity collision (row id=50001 and another row with item_serial=50001) fails closed
      try (Connection conn = db.open();
          Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO character_inventory "
                + "(id, character_id, tab, slot_index, item_id, stack_count, equipped, item_serial, item_serial_hi) VALUES "
                + "(50001, 1001, 0, 1, 'TEST_WEAPON_A', 1, 0, 99999, 0),"
                + "(20, 1001, 0, 2, 'TEST_WEAPON_A', 1, 0, 50001, 0)");
      }
      long goldBeforeAmbig = queryGold(db, CHAR_A);
      int pieceMatBeforeAmbig = queryMaterialCount(db, CHAR_A, MAT_PIECE);
      int upMatBeforeAmbig = queryMaterialCount(db, CHAR_A, MAT_LEVELUP);

      Map<String, Object> ambigPiece = new LinkedHashMap<>();
      StarEngraveService.makePiece(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_PIECE,
              StarEngraveService.encodeMakePieceRequest(50001L, 0)),
          ambigPiece);
      check(Integer.valueOf(1).equals(ambigPiece.get("Result")), "ambiguous key 0x1BF1 Result=1");
      check(Boolean.FALSE.equals(ambigPiece.get("IsMakeSuccess")), "ambiguous key 0x1BF1 IsMakeSuccess=false");

      Map<String, Object> ambigUp = new LinkedHashMap<>();
      StarEngraveService.levelUp(
          dao, CHAR_A, session,
          new Packet(P12InventoryTransformService.OP_STAR_ENGRAVE_LEVELUP,
              StarEngraveService.encodeLevelUpRequest(50001L)),
          ambigUp);
      check(Integer.valueOf(1).equals(ambigUp.get("Result")), "ambiguous key 0xD7DA Result=1");
      check(queryGold(db, CHAR_A) == goldBeforeAmbig, "ambiguous key did not deduct gold");
      check(queryMaterialCount(db, CHAR_A, MAT_PIECE) == pieceMatBeforeAmbig, "ambiguous key did not deduct piece mat");
      check(queryMaterialCount(db, CHAR_A, MAT_LEVELUP) == upMatBeforeAmbig, "ambiguous key did not deduct up mat");
    } finally {
      StarEngraveRuleCatalog.clearTestOverride();
      StarEngraveService.resetRandomRollSupplierForTest();
      deleteTree(dir);
    }
  }

  private static void verifyInlineLevelAndExplicitStatusBonuses() throws Exception {
    Path dir = Files.createTempDirectory("jfzr-star-bonuses-");
    StarEngraveRuleCatalog.clearTestOverride();
    try {
      // Case 3: Inline <Status> inside <Level StarLevel="k"> maps to target star level k + 1
      Path inlineXmlFile = dir.resolve("StarEngraveInfo_inline.xml");
      String inlineXml =
          """
          <allm version="(0,0)">
            <StarEngraveInfo>
              <MaxLevel value="2" />
              <Level StarLevel="0" RequiredPieces="1" PieceGoldCost="100" BaseSuccessRate="1.0" LevelUpGoldCost="200">
                <Status Key="AttackPower" Value="100" />
              </Level>
              <Level StarLevel="1" RequiredPieces="1" PieceGoldCost="200" BaseSuccessRate="1.0" LevelUpGoldCost="400">
                <Status Key="AttackPower" Value="250" />
              </Level>
            </StarEngraveInfo>
          </allm>
          """;
      Files.writeString(inlineXmlFile, inlineXml, StandardCharsets.UTF_8);
      StarEngraveRuleCatalog.RuleSet inlineSet =
          StarEngraveRuleCatalog.loadFromXml(inlineXmlFile).orElseThrow();
      check(inlineSet.statusBonusesForLevel(0).isEmpty(), "inline bonus level 0 is empty");
      check(
          Math.abs(inlineSet.statusBonusesForLevel(1).getOrDefault("AttackPower", -1f) - 100.0f) < 1e-4f,
          "inline bonus level 1 has AttackPower=100.0");
      check(
          Math.abs(inlineSet.statusBonusesForLevel(2).getOrDefault("AttackPower", -1f) - 250.0f) < 1e-4f,
          "inline bonus level 2 (maxLevel) has AttackPower=250.0");

      // Case 4: Explicit <StatusBonuses> overrides inline mapping for specified star levels
      Path overrideXmlFile = dir.resolve("StarEngraveInfo_override.xml");
      String overrideXml =
          """
          <allm version="(0,0)">
            <StarEngraveInfo>
              <MaxLevel value="2" />
              <Level StarLevel="0" RequiredPieces="1" PieceGoldCost="100" BaseSuccessRate="1.0" LevelUpGoldCost="200">
                <Status Key="AttackPower" Value="100" />
              </Level>
              <Level StarLevel="1" RequiredPieces="1" PieceGoldCost="200" BaseSuccessRate="1.0" LevelUpGoldCost="400">
                <Status Key="AttackPower" Value="250" />
              </Level>
              <StatusBonuses>
                <Entry StarLevel="1">
                  <Status Key="AttackPower" Value="150" />
                </Entry>
                <Entry StarLevel="2">
                  <Status Key="AttackPower" Value="400" />
                </Entry>
              </StatusBonuses>
            </StarEngraveInfo>
          </allm>
          """;
      Files.writeString(overrideXmlFile, overrideXml, StandardCharsets.UTF_8);
      StarEngraveRuleCatalog.RuleSet overrideSet =
          StarEngraveRuleCatalog.loadFromXml(overrideXmlFile).orElseThrow();
      check(overrideSet.statusBonusesForLevel(0).isEmpty(), "override bonus level 0 is empty");
      check(
          Math.abs(overrideSet.statusBonusesForLevel(1).getOrDefault("AttackPower", -1f) - 150.0f) < 1e-4f,
          "explicit StatusBonuses overrides level 1 AttackPower=150.0");
      check(
          Math.abs(overrideSet.statusBonusesForLevel(2).getOrDefault("AttackPower", -1f) - 400.0f) < 1e-4f,
          "explicit StatusBonuses overrides level 2 AttackPower=400.0");
    } finally {
      deleteTree(dir);
    }
  }

  private static int queryRowStack(Database db, long rowId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id = ?")) {
      ps.setLong(1, rowId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static List<Packet> drainPackets(EmbeddedChannel ch) {
    ch.runPendingTasks();
    List<Packet> out = new ArrayList<>();
    Object msg;
    while ((msg = ch.readOutbound()) != null) {
      if (msg instanceof ByteBuf buf) {
        try {
          byte[] raw = new byte[buf.readableBytes()];
          buf.readBytes(raw);
          int pos = 0;
          while (pos + FrameCodec.HEADER_LEN <= raw.length) {
            int len = (raw[pos] & 0xFF) | ((raw[pos + 1] & 0xFF) << 8);
            int op = (raw[pos + 4] & 0xFF) | ((raw[pos + 5] & 0xFF) << 8);
            out.add(new Packet(op, Arrays.copyOfRange(raw, pos + FrameCodec.HEADER_LEN, pos + len)));
            pos += len;
          }
        } finally {
          buf.release();
        }
      }
    }
    return out;
  }

  @SuppressWarnings("unchecked")
  private static void assertSlotSync60812(Packet packet, int expectedTab, int expectedSlot, int expectedStack) {
    Map<String, Object> decoded = ActorInventoryNativeCodec.decode(60812, packet.body()).values();
    check(((Number) decoded.get("TabIndex")).intValue() == expectedTab, "60812 TabIndex=" + expectedTab);
    check(((Number) decoded.get("SlotIndex")).intValue() == expectedSlot, "60812 SlotIndex=" + expectedSlot);
    Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
    if (expectedStack == 0) {
      check(((Number) itemInfo.get("ItemHash")).longValue() == 0L, "60812 empty slot ItemHash=0");
    } else {
      check(((Number) itemInfo.get("StackCount")).intValue() == expectedStack, "60812 StackCount=" + expectedStack);
    }
  }

  private static void restoreSystemProp(String key, String prev) {
    if (prev == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, prev);
    }
  }

  private static long queryGold(Database db, int characterId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : -1L;
      }
    }
  }

  private static void setGold(Database db, int characterId, long gold) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps = conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, gold);
      ps.setInt(2, characterId);
      ps.executeUpdate();
    }
  }

  private static int queryMaterialCount(Database db, int characterId, String itemId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement(
                "SELECT COALESCE(SUM(stack_count), 0) FROM character_inventory "
                    + "WHERE character_id = ? AND item_id = ? AND equipped = 0")) {
      ps.setInt(1, characterId);
      ps.setString(2, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countRows(Connection conn, String table) throws Exception {
    try (Statement st = conn.createStatement();
        ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + table)) {
      return rs.next() ? rs.getInt(1) : 0;
    }
  }

  private static void restoreResourceProp(String prevProp) {
    if (prevProp == null) {
      System.clearProperty("jfzr.resource.root");
    } else {
      System.setProperty("jfzr.resource.root", prevProp);
    }
  }

  private static void deleteTree(Path dir) throws Exception {
    if (!Files.exists(dir)) {
      return;
    }
    try (var stream = Files.walk(dir)) {
      List<Path> paths = stream.sorted((a, b) -> b.compareTo(a)).toList();
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }
}
