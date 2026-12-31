// 【模块职责】验证 L011 0x4498 撞码消歧器、l011_soul_options 落库与 0x08E5/0xE61A/0xF460 线编解码往返。
// 【上游入口与下游输出】独立临时 SQLite 回归测试入口，不触碰生产库；全绿打印 PASS 摘要。
// 【线程模型与不变量】单线程按域断言；覆盖正反例、边界值、字节级兼容性与端到端投影。
// 【安全修改指南（供人类与轻量 AI 阅读）】运行前先执行 python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.expansion.l011.L011Opcode0x4498Disambiguator;
import org.jfzr.expansion.l011.L011SoulEquipSetStore;
import org.jfzr.expansion.l011.L011SoulOptionStore;
import org.jfzr.expansion.l011.L011SoulPassiveBonusEngine;
import org.jfzr.expansion.l011.L011SoulWireCodec;
import org.jfzr.feature.Phase9Endgame;
import org.jfzr.feature.Phase9GameplayRouter;
import org.jfzr.feature.Phase9WireSoulInventory;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.Phase9Wire;
import org.jfzr.protocol.RolePartialNativeCodec;

public final class L011SoulProtocolWireTest {
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void rejects(Action action, String msg) {
    try {
      action.run();
    } catch (IllegalArgumentException | IllegalStateException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l011-soul-wire-test-");
    try {
      testOpcode0x4498Disambiguation();
      testWireCodecRoundTripAndCompatibility();
      testOptionStoreAndEndToEndProjection(tmpDir);
      testMultiPageSlotOrderAndEmptyPageProjection(tmpDir);
      testResonanceAlignmentDefaultAndCatalog(tmpDir);
      testDualDdlOptionColumnCompatibility(tmpDir);
      System.out.println("PASS L011SoulProtocolWireTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void testOpcode0x4498Disambiguation() {
    // 1. 0x4498 with UseSoulStone(slot=1, count=2) -> USE_SOUL_STONE (0xD47C)
    byte[] soulStonePayload = L011Opcode0x4498Disambiguator.encodeUseSoulStonePayload(1, 2);
    check(soulStonePayload.length == 8, "UseSoulStone payload is exactly 8 bytes");
    Packet soulPacket0x4498 =
        L011Opcode0x4498Disambiguator.buildFramedPacket(0x4498, soulStonePayload);
    var soulRes = L011Opcode0x4498Disambiguator.classify(soulPacket0x4498);
    check(soulRes.isUseSoulStone(), "0x4498 UseSoulStone(1,2) classified as USE_SOUL_STONE");
    check(soulRes.responseOpcode() == 0xD47C, "0x4498 UseSoulStone response opcode is 0xD47C");
    check(
        soulRes.soulStone() != null
            && soulRes.soulStone().slot() == 1
            && soulRes.soulStone().count() == 2,
        "0x4498 UseSoulStone parsed slot=1, count=2");
    check(soulRes.marketRequest() == null, "UseSoulStone resolution has null marketRequest");

    // 2. 0x4498 with MarketSystem::RequestProductList (IISIIIIISIAB) -> MARKET_REQUEST_PRODUCT_LIST (0x004F)
    var marketShape =
        Phase9Wire.shapes().stream()
            .filter(s -> s.opcode() == 0x4498)
            .findFirst()
            .orElseThrow();
    Map<String, Float> optionFilter = new LinkedHashMap<>();
    optionFilter.put("AttackPower", 10.5f);
    var marketReq =
        new Phase9Wire.Request(
            marketShape,
            List.of(1, 2, "Soul_Fire", 0, 100, 1, 10, 0, "ALL", 1, optionFilter, 1));
    byte[] marketPayload = Phase9Wire.encode(marketReq);
    check(marketPayload.length >= 45, "RequestProductList payload length >= 45 bytes");
    Packet marketPacket = L011Opcode0x4498Disambiguator.buildFramedPacket(0x4498, marketPayload);
    var marketRes = L011Opcode0x4498Disambiguator.classify(marketPacket);
    check(
        marketRes.isMarketRequestProductList(),
        "0x4498 RequestProductList classified as MARKET_REQUEST_PRODUCT_LIST");
    check(marketRes.responseOpcode() == 0x004F, "RequestProductList response opcode is 0x004F");
    check(marketRes.soulStone() == null, "Market resolution has null soulStone");
    check(
        marketRes.marketRequest() != null
            && "Soul_Fire".equals(marketRes.marketRequest().text(2)),
        "RequestProductList fields preserved intact");

    // Also test minimal RequestProductList (empty strings + empty OptionList map)
    var minMarketReq =
        new Phase9Wire.Request(
            marketShape, List.of(0, 0, "", 0, 0, 0, 0, 0, "", 0, Map.of(), 0));
    byte[] minMarketPayload = Phase9Wire.encode(minMarketReq);
    check(minMarketPayload.length == 45, "Minimal RequestProductList payload is exactly 45 bytes");
    var minMarketRes =
        L011Opcode0x4498Disambiguator.classifyPayload(0x4498, minMarketPayload);
    check(
        minMarketRes.isMarketRequestProductList(),
        "Minimal 0x4498 RequestProductList classified as market");

    // 3. Backward compatibility: legacy 0x4496 UseSoulStone
    Packet legacy0x4496 =
        L011Opcode0x4498Disambiguator.buildFramedPacket(0x4496, soulStonePayload);
    var legacyRes = L011Opcode0x4498Disambiguator.classify(legacy0x4496);
    check(legacyRes.isUseSoulStone(), "Legacy 0x4496 remains classified as USE_SOUL_STONE");
    check(legacyRes.responseOpcode() == 0xD47C, "Legacy 0x4496 response opcode is 0xD47C");

    // 4. normalizeForRouter converts 0x4498 UseSoulStone to 0x4496, passes through market unchanged
    Packet normalizedSoul = L011Opcode0x4498Disambiguator.normalizeForRouter(soulPacket0x4498);
    check(normalizedSoul.opcode() == 0x4496, "normalizeForRouter rewrites 0x4498 soul to 0x4496");
    Phase9Wire.Request decodedLegacy = Phase9Wire.decode(normalizedSoul);
    check(
        decodedLegacy.i(0) == 1 && decodedLegacy.i(1) == 2,
        "Normalized 0x4496 packet passes Phase9Wire.decode with exact slot/count");
    Packet normalizedMarket = L011Opcode0x4498Disambiguator.normalizeForRouter(marketPacket);
    check(normalizedMarket == marketPacket, "normalizeForRouter passes through market 0x4498");

    // 5. Feature toggle rollback check (-Djfzr.l011.soul.enabled=false)
    String prevProp = System.getProperty(L011Opcode0x4498Disambiguator.ENABLED_PROPERTY);
    try {
      System.setProperty(L011Opcode0x4498Disambiguator.ENABLED_PROPERTY, "false");
      check(!L011Opcode0x4498Disambiguator.isEnabled(), "Toggle disables disambiguator");
      check(
          L011Opcode0x4498Disambiguator.normalizeForRouter(soulPacket0x4498) == soulPacket0x4498,
          "Disabled toggle leaves 0x4498 untouched");
    } finally {
      if (prevProp == null) {
        System.clearProperty(L011Opcode0x4498Disambiguator.ENABLED_PROPERTY);
      } else {
        System.setProperty(L011Opcode0x4498Disambiguator.ENABLED_PROPERTY, prevProp);
      }
    }

    // 6. Negative & boundary cases
    rejects(
        () -> L011Opcode0x4498Disambiguator.encodeUseSoulStonePayload(1, 0),
        "count=0 rejected");
    rejects(
        () -> L011Opcode0x4498Disambiguator.encodeUseSoulStonePayload(1, 21),
        "count=21 rejected");
    rejects(
        () -> L011Opcode0x4498Disambiguator.encodeUseSoulStonePayload(-1, 1),
        "negative slot rejected");
    byte[] badCountRaw = new byte[] {1, 0, 0, 0, 21, 0, 0, 0};
    rejects(
        () -> L011Opcode0x4498Disambiguator.classifyPayload(0x4498, badCountRaw),
        "0x4498 8-byte payload with count=21 rejected");
    rejects(
        () -> L011Opcode0x4498Disambiguator.classifyPayload(0x4498, new byte[16]),
        "0x4498 16-byte ambiguous payload rejected");
    rejects(
        () -> L011Opcode0x4498Disambiguator.classifyPayload(0x1234, soulStonePayload),
        "unsupported opcode rejected");
    byte[] corruptedBody = Arrays.copyOf(soulPacket0x4498.body(), soulPacket0x4498.bodyLength());
    corruptedBody[corruptedBody.length - 1] ^= 0xFF;
    rejects(
        () -> L011Opcode0x4498Disambiguator.classify(new Packet(0x4498, corruptedBody)),
        "corrupted CRC packet rejected");
  }

  private static void testWireCodecRoundTripAndCompatibility() {
    var opt1 = new L011SoulWireCodec.SoulOptionRecord("AttackPower", "ADD", 42.5f, 0.0f);
    var opt2 = new L011SoulWireCodec.SoulOptionRecord("CritRate", "RATE", 3.25f, 0.05f);
    var opt3 = new L011SoulWireCodec.SoulOptionRecord("CriticalDamage", "ADD", 15.0f, 0.0f);

    var soul1 =
        L011SoulWireCodec.SoulRecord.fromKind(
            "Soul_Fire", 9001L, 101L, 5, List.of(opt1, opt2), true, true);
    var soul2 =
        L011SoulWireCodec.SoulRecord.fromKind(
            "Soul_Ice", 9002L, 101L, 3, List.of(opt3), true, true);

    var set1 = new L011SoulWireCodec.SoulEquipSetRecord("SoulSet_Fire", 2, List.of(opt1, opt3));
    var set2 = new L011SoulWireCodec.SoulEquipSetRecord("SoulSet_Ice", 1, List.of(opt2));

    // 1. 0x08E5 ChangeSoulEquipSets round-trip
    byte[] changeBytes =
        L011SoulWireCodec.encodeChangeSoulEquipSets("HeroA", 77, List.of(set1, set2));
    var decodedChange = L011SoulWireCodec.decodeChangeSoulEquipSets(changeBytes);
    check("HeroA".equals(decodedChange.playerId()), "0x08E5 PlayerId exact round-trip");
    check(decodedChange.serial() == 77, "0x08E5 Serial exact round-trip");
    check(
        decodedChange.soulEquipSets().equals(List.of(set1, set2)),
        "0x08E5 non-empty SoulEquipSets exact round-trip");

    // 2. 0xE61A PartialListPlayersEquipSouls round-trip
    byte[] partialBytes =
        L011SoulWireCodec.encodePartialListPlayersEquipSouls(
            "alice", "HeroA", List.of(soul1, soul2), List.of(set1, set2));
    var decodedPartial = L011SoulWireCodec.decodePartialListPlayersEquipSouls(partialBytes);
    check("alice".equals(decodedPartial.accountId()), "0xE61A AccountId exact round-trip");
    check("HeroA".equals(decodedPartial.playerId()), "0xE61A PlayerId exact round-trip");
    check(
        decodedPartial.equipSouls().equals(List.of(soul1, soul2)),
        "0xE61A non-empty EquipSouls & IdentifiedOptions exact round-trip");
    check(
        decodedPartial.soulEquipSets().equals(List.of(set1, set2)),
        "0xE61A non-empty SoulEquipSets exact round-trip");
    check(
        decodedPartial.equipSouls().getFirst().soulHash() == ItemHash.of("Soul_Fire")
            && decodedPartial.equipSouls().getFirst().identifiedOptions().size() == 2,
        "0xE61A SoulRecord hash and IdentifiedOptions preserved");

    // 3. 0xF460 IdentifySoul reply round-trip
    Packet idReply = L011SoulWireCodec.encodeIdentifySoulReplyPacket(0, List.of(soul1));
    check(idReply.opcode() == 0xF460, "IdentifySoul reply opcode is 0xF460");
    var decodedIdReply = L011SoulWireCodec.decodeIdentifySoulReply(idReply.body());
    check(
        decodedIdReply.status() == 0 && decodedIdReply.identifiedSouls().equals(List.of(soul1)),
        "0xF460 IdentifySoul reply exact round-trip with IdentifiedOptions");

    // 4. Byte-for-byte compatibility of empty 0xE61A with RolePartialNativeCodec
    byte[] l011Empty =
        L011SoulWireCodec.encodePartialListPlayersEquipSouls("alice", "HeroA", List.of(), List.of());
    byte[] nativeEmpty =
        RolePartialNativeCodec.encode(
            58906,
            Map.of(
                "AccountId", "alice",
                "PlayerId", "HeroA",
                "EquipSouls", List.of(),
                "SoulEquipSets", List.of()));
    check(
        Arrays.equals(l011Empty, nativeEmpty),
        "Empty 0xE61A output matches RolePartialNativeCodec byte-for-byte");

    // 5. Reject trailing bytes on decode
    byte[] withTrailing = Arrays.copyOf(changeBytes, changeBytes.length + 1);
    rejects(
        () -> L011SoulWireCodec.decodeChangeSoulEquipSets(withTrailing),
        "0x08E5 decoder rejects trailing bytes");
  }

  private static void testOptionStoreAndEndToEndProjection(Path tmpDir) throws Exception {
    String dbPath = tmpDir.resolve("l011.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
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
              + " tab INTEGER DEFAULT 1, equipped INTEGER DEFAULT 0)");
      execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT)");
      execSql(
          db,
          "CREATE TABLE ItemInfo (row_id INTEGER PRIMARY KEY, Id TEXT, Grade TEXT,"
              + " UsableInfo_Params_key TEXT, UsableInfo_Params_value TEXT)");
      Phase9Endgame.install(db);
      L011SoulOptionStore.install(db);

      execSql(db, "INSERT INTO account VALUES (1,'alice')");
      execSql(db, "INSERT INTO game_character VALUES (101,1,'HeroA',60,50000)");
      execSql(
          db,
          "INSERT INTO SoulInfo VALUES"
              + " ('Soul_Fire','RARE'),('Soul_Ice','LEGEND'),('Soul_Wind','LOW')");
      execSql(
          db,
          "INSERT INTO ItemInfo(Id,Grade,UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
              + " ('Item_Soul_Fire','RARE','SoulId','Soul_Fire')");
      execSql(
          db,
          "INSERT INTO character_inventory(character_id,item_id,stack_count,slot_index,tab) VALUES"
              + " (101,'Item_Soul_Fire',5,21,1)");

      // 1. End-to-end 0x4498 UseSoulStone -> normalizeForRouter -> Phase9GameplayRouter -> 0xD47C
      Packet incoming0x4498 =
          L011Opcode0x4498Disambiguator.buildFramedPacket(
              0x4498, L011Opcode0x4498Disambiguator.encodeUseSoulStonePayload(21, 2));
      Packet normalized = L011Opcode0x4498Disambiguator.normalizeForRouter(incoming0x4498);
      var clock = Clock.fixed(Instant.ofEpochSecond(1_720_000_000L), ZoneOffset.UTC);
      var game = new Phase9Endgame(db, 101L, tmpDir.toString(), clock);
      Packet reply = Phase9GameplayRouter.dispatch(game, normalized, null, 77, 1L);
      check(reply != null && reply.opcode() == 0xD47C, "0x4498 soul stone yields 0xD47C reply");
      check(reply.body()[0] == 0, "0x4498 soul stone reply status=0");

      List<L011SoulOptionStore.PersistedSoul> minted = L011SoulOptionStore.loadAllSouls(db, 101L);
      check(minted.size() == 2, "0x4498 UseSoulStone(slot=21, count=2) persisted 2 souls");

      // 2. Grade-based 1-3 option rolling & idempotent persistence on 0x632F identification
      long oid1 = minted.get(0).oid();
      long oid2 = minted.get(1).oid();
      execSql(db, "UPDATE p9_souls SET identified=1 WHERE owner=101 AND oid=" + oid1);
      List<L011SoulOptionStore.SoulOption> rolled1 =
          L011SoulOptionStore.identifyAndPersistOptions(db, 101L, oid1, null, new Random(42L));
      check(
          rolled1.size() >= 2 && rolled1.size() <= 3,
          "RARE soul rolled 2-3 identified options from SoulInfo grade");
      List<L011SoulOptionStore.SoulOption> idempotent =
          L011SoulOptionStore.identifyAndPersistOptions(db, 101L, oid1, "LOW", new Random(99L));
      check(idempotent.equals(rolled1), "identifyAndPersistOptions is idempotent");

      List<L011SoulOptionStore.SoulOption> lowOpts =
          L011SoulOptionStore.rollOptionsForGrade("LOW", new Random(7L));
      List<L011SoulOptionStore.SoulOption> legendOpts =
          L011SoulOptionStore.rollOptionsForGrade("LEGEND", new Random(7L));
      check(lowOpts.size() == 1, "LOW grade rolls 1 option");
      check(legendOpts.size() == 3, "LEGEND grade rolls 3 options");

      // 3. Equip soul -> project 0xE61A & 0x08E5 from SQLite -> reverse decode & assert non-empty
      Phase9WireSoulInventory.equipSoul(db, 101L, oid1);

      Packet partialPacket =
          L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "alice", "HeroA", 101L);
      check(partialPacket.opcode() == 0xE61A, "Projected 0xE61A packet opcode");
      var decodedPartial =
          L011SoulWireCodec.decodePartialListPlayersEquipSouls(partialPacket.body());
      check(decodedPartial.equipSouls().size() == 1, "0xE61A projects 1 equipped soul");
      check(
          decodedPartial.equipSouls().getFirst().oid() == oid1
              && decodedPartial.equipSouls().getFirst().equipped()
              && !decodedPartial.equipSouls().getFirst().identifiedOptions().isEmpty(),
          "0xE61A projected soul carries real persisted IdentifiedOptions");
      check(
          decodedPartial.soulEquipSets().size() == 1
              && "Soul".equals(decodedPartial.soulEquipSets().getFirst().setId())
              && decodedPartial.soulEquipSets().getFirst().equipCount() == 1
              && decodedPartial.soulEquipSets().getFirst().bonusOptions().isEmpty(),
          "0xE61A legacy fallback projects unified setId=Soul, count=1, no resonance yet");

      Packet changePacket = L011SoulWireCodec.projectChangeSoulEquipSets(db, "HeroA", 77, 101L);
      check(changePacket.opcode() == 0x08E5, "Projected 0x08E5 packet opcode");
      var decodedChange = L011SoulWireCodec.decodeChangeSoulEquipSets(changePacket.body());
      check(
          "HeroA".equals(decodedChange.playerId())
              && decodedChange.serial() == 77
              && decodedChange.soulEquipSets().size() == 1
              && "Soul".equals(decodedChange.soulEquipSets().getFirst().setId()),
          "0x08E5 legacy fallback projected SoulEquipSets from SQLite");

      // 4. Cleanup check
      try (Connection conn = db.open()) {
        int removed = L011SoulOptionStore.deleteOptions(conn, 101L, oid1);
        check(removed == rolled1.size(), "deleteOptions removed persisted rows");
        check(
            L011SoulOptionStore.loadOptions(conn, 101L, oid1).isEmpty(),
            "options empty after delete");
        check(
            L011SoulOptionStore.loadOptions(conn, 101L, oid2).isEmpty(),
            "unidentified soul has no options");
      }
    }
  }

  private static void testMultiPageSlotOrderAndEmptyPageProjection(Path tmpDir) throws Exception {
    String dbPath = tmpDir.resolve("l011-multipage.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT, SetId TEXT, SeriesKey TEXT)");
      Phase9Endgame.install(db);
      L011SoulEquipSetStore.ensureSchema(db);

      execSql(
          db,
          "INSERT INTO SoulInfo VALUES"
              + " ('Soul_Fire_A','RARE','SetFire','Series_A'),"
              + " ('Soul_Fire_B','RARE','SetFire','Series_B')");
      execSql(
          db,
          "INSERT INTO p9_souls(oid,owner,kind,lvl,identified,equipped) VALUES"
              + " (2001,101,'Soul_Fire_A',3,1,0),"
              + " (2002,101,'Soul_Fire_B',5,1,0)");

      // Activate page 1: slot 0 -> oid 2002, slot 2 -> oid 2001
      L011SoulEquipSetStore.switchActivePage(db, 101L, 1, 2);
      L011SoulEquipSetStore.equipSoul(db, 101L, 1, 0, 2002L, 2, 6);
      L011SoulEquipSetStore.equipSoul(db, 101L, 1, 2, 2001L, 2, 6);

      Packet partialP1 =
          L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "alice", "HeroA", 101L);
      var decodedP1 = L011SoulWireCodec.decodePartialListPlayersEquipSouls(partialP1.body());
      check(decodedP1.equipSouls().size() == 2, "Page 1 projects 2 equipped souls");
      check(
          decodedP1.equipSouls().get(0).oid() == 2002L
              && decodedP1.equipSouls().get(1).oid() == 2001L,
          "0xE61A EquipSouls ordered by equip_slot ASC [2002, 2001], not oid ASC");
      check(
          decodedP1.soulEquipSets().size() == 1
              && "SetFire".equals(decodedP1.soulEquipSets().getFirst().setId())
              && decodedP1.soulEquipSets().getFirst().equipCount() == 2,
          "Page 1 merges 2 SetFire souls into single SoulEquipSetRecord");

      // Switch to empty page 0; even if p9_souls has a stale equipped=1 row, active empty page stays empty
      L011SoulEquipSetStore.switchActivePage(db, 101L, 0, 2);
      execSql(db, "UPDATE p9_souls SET equipped=1 WHERE owner=101 AND oid=2001");
      Packet partialP0 =
          L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "alice", "HeroA", 101L);
      var decodedP0 = L011SoulWireCodec.decodePartialListPlayersEquipSouls(partialP0.body());
      check(decodedP0.equipSouls().isEmpty(), "Empty active page 0 projects empty EquipSouls");
      check(decodedP0.soulEquipSets().isEmpty(), "Empty active page 0 projects empty SoulEquipSets");

      Packet changeP0 = L011SoulWireCodec.projectChangeSoulEquipSets(db, "HeroA", 88, 101L);
      var decodedChangeP0 = L011SoulWireCodec.decodeChangeSoulEquipSets(changeP0.body());
      check(
          decodedChangeP0.soulEquipSets().isEmpty(),
          "0x08E5 projects empty SoulEquipSets on empty active page");
    }
  }

  private static void testResonanceAlignmentDefaultAndCatalog(Path tmpDir) throws Exception {
    String dbPath = tmpDir.resolve("l011-resonance.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT, SetId TEXT, SeriesKey TEXT)");
      Phase9Endgame.install(db);
      L011SoulEquipSetStore.ensureSchema(db);

      String[] kinds = {
        "Soul_Fire_A", "Soul_Fire_B", "Soul_Fire_C", "Soul_Fire_D", "Soul_Fire_E", "Soul_Fire_F"
      };
      for (int i = 0; i < kinds.length; i++) {
        long oid = 3001L + i;
        execSql(
            db,
            "INSERT INTO SoulInfo VALUES ('"
                + kinds[i]
                + "','LEGEND','SetFire','Series_"
                + i
                + "')");
        execSql(
            db,
            "INSERT INTO p9_souls(oid,owner,kind,lvl,identified,equipped) VALUES ("
                + oid
                + ",101,'"
                + kinds[i]
                + "',2,1,0)");
      }

      // 1) Default resonance table path: equip 1 -> 2 -> 4 -> 6
      int[] checkpoints = {1, 2, 4, 6};
      int equippedSoFar = 0;
      for (int target : checkpoints) {
        while (equippedSoFar < target) {
          L011SoulEquipSetStore.equipSoul(
              db, 101L, 0, equippedSoFar, 3001L + equippedSoFar, 2, 6);
          equippedSoFar++;
        }
        assertResonanceMatchesEngine(db, "SetFire", target, "default");
      }

      // 2) Custom SoulCategorySetList catalog table path
      execSql(
          db,
          "CREATE TABLE SoulCategorySetList("
              + "SetId TEXT, PieceCount INTEGER, StatKey TEXT, StatValue REAL)");
      execSql(
          db,
          "INSERT INTO SoulCategorySetList VALUES"
              + " ('SetFire',2,'AttackPower',150.0),"
              + " ('SetFire',2,'DamagePlusRate',0.03),"
              + " ('SetFire',4,'CriticalDamageRate',0.07),"
              + " ('SetFire',6,'AttackPower',500.0)");
      assertResonanceMatchesEngine(db, "SetFire", 6, "catalog");

      // 3) In-memory single-arg deriveEquipSets fallback overload
      List<L011SoulOptionStore.PersistedSoul> inMemorySouls =
          List.of(
              new L011SoulOptionStore.PersistedSoul(
                  3001L, 101L, "Soul_Fire_A", 1, true, true, List.of()),
              new L011SoulOptionStore.PersistedSoul(
                  3002L, 101L, "Soul_Fire_B", 1, true, true, List.of()));
      List<L011SoulWireCodec.SoulEquipSetRecord> fallbackSets =
          L011SoulWireCodec.deriveEquipSets(inMemorySouls);
      check(
          fallbackSets.size() == 1
              && "Soul_Fire".equals(fallbackSets.getFirst().setId())
              && fallbackSets.getFirst().equipCount() == 2,
          "Single-arg deriveEquipSets groups by prefix Soul_Fire with count=2");
      assertBonusMapMatches(
          fallbackSets.getFirst().bonusOptions(),
          L011SoulPassiveBonusEngine.defaultResonanceTierBonus(2),
          "Single-arg deriveEquipSets default 2-piece resonance");
    }
  }

  private static void assertResonanceMatchesEngine(
      Database db, String expectedSetId, int expectedCount, String mode) throws Exception {
    var breakdown = L011SoulPassiveBonusEngine.computeBreakdown(db, 101L);
    Packet partial =
        L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "alice", "HeroA", 101L);
    var decodedPartial = L011SoulWireCodec.decodePartialListPlayersEquipSouls(partial.body());
    Packet change = L011SoulWireCodec.projectChangeSoulEquipSets(db, "HeroA", 99, 101L);
    var decodedChange = L011SoulWireCodec.decodeChangeSoulEquipSets(change.body());

    check(
        decodedPartial.equipSouls().size() == expectedCount,
        mode + " count=" + expectedCount + " 0xE61A equipSouls size");
    check(
        decodedPartial.soulEquipSets().size() == 1 && decodedChange.soulEquipSets().size() == 1,
        mode + " count=" + expectedCount + " single merged SetFire record");
    var partialSet = decodedPartial.soulEquipSets().getFirst();
    var changeSet = decodedChange.soulEquipSets().getFirst();
    check(
        expectedSetId.equals(partialSet.setId())
            && partialSet.equipCount() == expectedCount
            && partialSet.equals(changeSet),
        mode + " count=" + expectedCount + " 0xE61A and 0x08E5 SoulEquipSetRecord identical");
    assertBonusMapMatches(
        partialSet.bonusOptions(),
        breakdown.resonanceBonuses(),
        mode + " count=" + expectedCount + " resonance alignment");
  }

  private static void assertBonusMapMatches(
      List<L011SoulWireCodec.SoulOptionRecord> actualOptions,
      Map<String, Double> expectedStats,
      String label) {
    Map<String, Float> actual = new LinkedHashMap<>();
    for (L011SoulWireCodec.SoulOptionRecord opt : actualOptions) {
      actual.merge(opt.statKey(), opt.value(), Float::sum);
    }
    check(actual.size() == expectedStats.size(), label + " stat count matches");
    for (Map.Entry<String, Double> entry : expectedStats.entrySet()) {
      Float got = actual.get(entry.getKey());
      float expected = entry.getValue().floatValue();
      check(
          got != null && Math.abs(got - expected) <= 1e-5f,
          label + " stat " + entry.getKey() + " expected=" + expected + " got=" + got);
    }
  }

  private static void testDualDdlOptionColumnCompatibility(Path tmpDir) throws Exception {
    String dbPath = tmpDir.resolve("l011-dual-ddl.db").toString();
    try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
      execSql(db, "CREATE TABLE SoulInfo (Id TEXT, Grade TEXT, SetId TEXT, SeriesKey TEXT)");
      Phase9Endgame.install(db);
      // Run L011SoulEquipSetStore.ensureSchema FIRST -> creates option_index + active columns
      L011SoulEquipSetStore.ensureSchema(db);
      execSql(db, "INSERT INTO SoulInfo VALUES ('Soul_Fire_A','RARE','SetFire','Series_A')");
      execSql(
          db,
          "INSERT INTO p9_souls(oid,owner,kind,lvl,identified,equipped) VALUES"
              + " (4001,101,'Soul_Fire_A',4,1,0)");
      L011SoulEquipSetStore.upsertSoulOption(db, 101L, 4001L, 0, "AttackPower", 55.5, true);
      L011SoulEquipSetStore.upsertSoulOption(db, 101L, 4001L, 1, "Defense", 99.0, false);
      L011SoulEquipSetStore.equipSoul(db, 101L, 0, 0, 4001L, 2, 6);

      Packet partial =
          L011SoulWireCodec.projectPartialListPlayersEquipSouls(db, "alice", "HeroA", 101L);
      var decoded = L011SoulWireCodec.decodePartialListPlayersEquipSouls(partial.body());
      check(decoded.equipSouls().size() == 1, "Dual-DDL projection returns 1 equipped soul");
      List<L011SoulWireCodec.SoulOptionRecord> opts =
          decoded.equipSouls().getFirst().identifiedOptions();
      check(
          opts.size() == 1
              && "AttackPower".equals(opts.getFirst().statKey())
              && Math.abs(opts.getFirst().value() - 55.5f) <= 1e-5f,
          "Dual-DDL projection reads option_index and filters active=1 only");
    }
  }
}
