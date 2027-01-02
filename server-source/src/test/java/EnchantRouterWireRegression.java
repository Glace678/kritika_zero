/* 【模块职责】回归验证 EconomyPacketRouter 的 0x9F50 附魔路由、CRC 帧校验、落库与 0x48DF/0xED8C/0x4BE3 回包。
 * 【上游入口与下游输出】创建独立临时 SQLite 库与 EmbeddedChannel，直连 EconomyPacketRouter 与 GameHandler 路由表。
 * 【线程模型与不变量】覆盖背包附魔、覆盖附魔、穿戴附魔、过期附魔珠/目标、跨角色隔离、耗尽重提交与畸形帧拒收。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 0x9F50/0x48DF 协议或 EnchantService 槽位解析后运行本回归。
 */

import io.netty.buffer.ByteBuf;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentActionMigration;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.RoleProtocolMigration;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.EnchantService;
import org.jfzr.game.GameContext;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.ActorInventoryNativeCodec;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.RolePartialNativeCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class EnchantRouterWireRegression {
  private static final int OP_ENCHANT = 0x9F50;
  private static final int OP_ENCHANT_RESULT = 0x48DF;
  private static final int OP_SET_ITEM = 0xED8C;
  private static final int OP_SET_EQUIPMENT_SLOTS = 0x4BE3;
  private static final int OP_EQUIP_LOCATIONS = 56648;
  private static final int OP_EQUIP_ITEMS = 48117;
  private static final int OP_ROLE_ETC = 16326;
  private static final int[] CRC_TABLE = buildCrcTable();

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    verifyProductionRouteOwnership();
    Path dir = Files.createTempDirectory("enchant-router-wire-reg-");
    Path dbPath = dir.resolve("test.db");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", Path.of("resource-minimal").toAbsolutePath().toString());
    Properties props = new Properties();
    props.setProperty("singleplayer.rebalance.enabled", "true");
    try (Database db = new Database(dbPath.toString(), SoloBalance.from(props))) {
      db.applySchema();
      EquipmentMigration.apply(db);
      EquipmentActionMigration.apply(db);
      seedDatabase(db);
      EnchantService.installDefaultDatabase(db);

      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        runWireScenarios(db, ctx);
      }
      testVanillaModeRealEnchant(dir);
      testCustomResourceRootXmlEnchant(dir);
      System.out.println("ALL 0x9F50 ENCHANT ROUTER WIRE REGRESSION CHECKS PASSED");
    } finally {
      EnchantService.clearDefaultDatabase();
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
      deleteRecursive(dir);
    }
  }

  private static void verifyProductionRouteOwnership() throws Exception {
    var m = GameHandler.class.getDeclaredMethod("buildRoutes");
    m.setAccessible(true);
    @SuppressWarnings("unchecked")
    var routes = (org.jfzr.gateway.UnifiedOpcodeDispatcher<GameHandler>) m.invoke(null);
    var vanillaTarget = routes.resolve(OP_ENCHANT, false, false);
    var soloTarget = routes.resolve(OP_ENCHANT, true, false);
    var endgameTarget = routes.resolve(OP_ENCHANT, true, true);
    check(
        vanillaTarget != null && "economy.order".equals(vanillaTarget.name()),
        "0x9F50 in VANILLA (solo=false) must route to economy.order, got: "
            + (vanillaTarget == null ? "null" : vanillaTarget.name()));
    check(
        soloTarget != null && "economy.order".equals(soloTarget.name()),
        "0x9F50 in SOLO must route to economy.order, got: " + (soloTarget == null ? "null" : soloTarget.name()));
    check(
        endgameTarget != null && "economy.order".equals(endgameTarget.name()),
        "0x9F50 in ENDGAME must route to economy.order, got: " + (endgameTarget == null ? "null" : endgameTarget.name()));
    System.out.println("PASS [1/10]: 0x9F50 routes to economy.order across VANILLA/SOLO/ENDGAME");
  }

  private static void runWireScenarios(Database db, GameContext ctx) throws Exception {
    var channelA = new EmbeddedChannel();
    var channelB = new EmbeddedChannel();
    try {
      Session sessionA = createSession(ctx, channelA, "ench_alice", 10L, 101);
      Session sessionB = createSession(ctx, channelB, "ench_bob", 11L, 102);

      testBagEnchantAndOverwrite(db, ctx, sessionA, channelA);
      testNonZeroEnchantSlotRejected(db, ctx, sessionA, channelA);
      testWornAvatarEnchant(db, ctx, sessionA, channelA);
      testWornEnchantAndExhaustedReplay(db, ctx, sessionA, channelA);
      testExpiredAndIncompatibleRejections(db, ctx, sessionA, channelA);
      testCrossCharacterIsolation(db, ctx, sessionB, channelB);
      testMalformedFramesRejected(db, ctx, sessionA, channelA);
    } finally {
      channelA.finishAndReleaseAll();
      channelB.finishAndReleaseAll();
    }
  }

  private static void testBagEnchantAndOverwrite(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    // Bag sword at (tab=0, slot=0, id=5001), Attack scroll at (tab=1, slot=0, id=5101, stack=3)
    Packet firstReq = nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 0, null));
    List<Packet> firstReplies = dispatchAndDrain(ctx, session, channel, firstReq);
    check(findEnchantResult(firstReplies) == 0, "bag first enchant must return 0x48DF Result=0");
    check(
        countOpcode(firstReplies, OP_SET_ITEM) == 2,
        "bag first enchant must emit 2 0xED8C frames (scroll + target)");
    check(
        countOpcode(firstReplies, OP_SET_EQUIPMENT_SLOTS) == 0,
        "bag first enchant must not emit 0x4BE3");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101") == 2,
        "scroll stack must decrement 3 -> 2");
    check("Enchant_Attack_Rare".equals(queryString(db,
        "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5001 AND slot_index=0")),
        "character_item_enchants must persist Enchant_Attack_Rare");
    check(hasEncodedBagEnchant(firstReplies, 0, 0, "Enchant_Attack_Rare"),
        "0xED8C target frame must carry Enchant_Attack_Rare");

    // Overwrite slot 0 on same bag sword with Crit scroll at (tab=1, slot=1, id=5102, stack=2)
    Packet replaceReq = nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 1, 0));
    List<Packet> replaceReplies = dispatchAndDrain(ctx, session, channel, replaceReq);
    check(findEnchantResult(replaceReplies) == 0, "bag overwrite enchant must return 0x48DF Result=0");
    check(countOpcode(replaceReplies, OP_SET_ITEM) == 2, "overwrite must emit 2 0xED8C frames");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5102") == 1,
        "crit scroll stack must decrement 2 -> 1");
    check("Enchant_Crit_High".equals(queryString(db,
        "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5001 AND slot_index=0")),
        "character_item_enchants must overwrite slot 0 with Enchant_Crit_High");
    check(hasEncodedBagEnchant(replaceReplies, 0, 0, "Enchant_Crit_High"),
        "0xED8C target frame must carry overwritten Enchant_Crit_High");
    System.out.println("PASS [2/10]: bag first enchant + overwrite replace + 0xED8C/0x48DF");
  }

  private static void testNonZeroEnchantSlotRejected(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101");
    long rowsBefore =
        queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=5001");
    check(rowsBefore == 1, "bag sword 5001 must have exactly 1 enchant row before slot=1 test");
    for (int badSlot = 1; badSlot <= 3; badSlot++) {
      List<Packet> replies =
          dispatchAndDrain(
              ctx, session, channel, nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 0, badSlot)));
      check(findEnchantResult(replies) == 1, "enchantSlot=" + badSlot + " must return 0x48DF Result=1");
      check(
          countOpcode(replies, OP_SET_ITEM) == 0 && countOpcode(replies, OP_SET_EQUIPMENT_SLOTS) == 0,
          "rejected enchantSlot=" + badSlot + " must not push 0xED8C or 0x4BE3");
    }
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101") == scrollBefore,
        "rejected non-zero enchantSlot must not consume scroll");
    check(
        queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=5001") == 1,
        "character_item_enchants must remain single-slot (1 row) on weapon 5001");
    System.out.println("PASS [3/10]: non-zero enchantSlot (1..3) rejected with 0x48DF Result=1 and zero mutation");
  }

  private static void testWornEnchantAndExhaustedReplay(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    // Worn MAIN_WEAPON at (tab=0, slot=0, id=5002), last Crit scroll at (tab=1, slot=1, id=5102, stack=1)
    Packet wornReq = nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, true, 1, 1, null));
    List<Packet> wornReplies = dispatchAndDrain(ctx, session, channel, wornReq);
    check(findEnchantResult(wornReplies) == 0, "worn enchant must return 0x48DF Result=0");
    check(countOpcode(wornReplies, OP_SET_ITEM) == 1, "worn enchant must emit 1 0xED8C for consumed scroll");
    check(countOpcode(wornReplies, OP_SET_EQUIPMENT_SLOTS) == 1, "worn enchant must emit 1 0x4BE3");
    check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=5102") == 0,
        "last scroll row must be deleted when stack hits 0");
    check("Enchant_Crit_High".equals(queryString(db,
        "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5002 AND slot_index=0")),
        "character_item_enchants must persist worn weapon enchant");
    check(hasEncodedWornEnchant(wornReplies, "Enchant_Crit_High"),
        "0x4BE3 frame must carry Enchant_Crit_High on worn weapon");

    // Replaying exhausted scroll slot must return non-zero 0x48DF and zero DB change
    long beforeEnchants = queryLong(db, "SELECT COUNT(*) FROM character_item_enchants");
    List<Packet> replayReplies = dispatchAndDrain(ctx, session, channel, wornReq);
    check(findEnchantResult(replayReplies) == 1, "exhausted scroll replay must return 0x48DF Result=1");
    check(countOpcode(replayReplies, OP_SET_ITEM) == 0 && countOpcode(replayReplies, OP_SET_EQUIPMENT_SLOTS) == 0,
        "rejected replay must not push 0xED8C or 0x4BE3");
    check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants") == beforeEnchants,
        "rejected replay must not mutate character_item_enchants");
    System.out.println("PASS [4/10]: worn enchant (0x4BE3 + empty scroll 0xED8C) & exhausted replay rejection");
  }

  private static void testWornAvatarEnchant(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5104");
    // 1. Worn AVATAR (tab=1, slot=0, id=5004) in p3_worn with ENCHANT_AVATAR scroll (tab=1, slot=3, id=5104)
    Packet avatarReq = nativePacket(OP_ENCHANT, buildEnchantPayload(1, 0, true, 1, 3, 0));
    List<Packet> replies = dispatchAndDrain(ctx, session, channel, avatarReq);
    check(findEnchantResult(replies) == 0, "worn avatar tab=1 enchant must return 0x48DF Result=0");
    check(countOpcode(replies, OP_SET_ITEM) == 1, "worn avatar tab=1 enchant must emit 1 0xED8C for scroll");
    check(countOpcode(replies, OP_SET_EQUIPMENT_SLOTS) == 0, "worn avatar tab=1 must not emit 0x4BE3");
    check(countOpcode(replies, OP_EQUIP_LOCATIONS) == 1, "worn avatar tab=1 must emit 56648 via WearSync");
    check(countOpcode(replies, OP_EQUIP_ITEMS) == 1, "worn avatar tab=1 must emit 48117 via WearSync");
    check(countOpcode(replies, OP_ROLE_ETC) == 1, "worn avatar tab=1 must emit 16326 via WearSync");
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5104") == scrollBefore - 1,
        "avatar enchant scroll stack must decrement by 1");
    check(
        "Enchant_Avatar_Wing".equals(queryString(db,
            "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5004 AND slot_index=0")),
        "character_item_enchants must persist worn avatar tab=1 enchant");
    check(
        hasEncodedWardrobeAvatarEnchant(
            replies, 1, 0, "Enchant_Avatar_Wing", (1L << 32) | 9004L, Map.of(0, 0x112233, 1, 0x445566)),
        "48117 frame must carry Enchant_Avatar_Wing, Serial, and DyePartColors on tab=1 slot=0");

    // 2. Worn AVATAR_LOOK (tab=2, slot=1, id=5005) in p3_worn with last scroll (tab=1, slot=5, id=5106, stack=1)
    Packet lookReq = nativePacket(OP_ENCHANT, buildEnchantPayload(2, 1, true, 1, 5, 0));
    List<Packet> lookReplies = dispatchAndDrain(ctx, session, channel, lookReq);
    check(findEnchantResult(lookReplies) == 0, "worn avatar_look tab=2 enchant must return 0x48DF Result=0");
    check(countOpcode(lookReplies, OP_SET_ITEM) == 1, "worn avatar_look tab=2 must emit 1 empty 0xED8C for scroll");
    check(countOpcode(lookReplies, OP_SET_EQUIPMENT_SLOTS) == 0, "worn avatar_look tab=2 must not emit 0x4BE3");
    check(countOpcode(lookReplies, OP_EQUIP_LOCATIONS) == 1, "worn avatar_look tab=2 must emit 56648 via WearSync");
    check(countOpcode(lookReplies, OP_EQUIP_ITEMS) == 1, "worn avatar_look tab=2 must emit 48117 via WearSync");
    check(countOpcode(lookReplies, OP_ROLE_ETC) == 1, "worn avatar_look tab=2 must emit 16326 via WearSync");
    check(queryLong(db, "SELECT COUNT(*) FROM character_inventory WHERE id=5106") == 0,
        "last avatar scroll 5106 must be deleted when stack hits 0");
    check(
        "Enchant_Avatar_Wing".equals(queryString(db,
            "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5005 AND slot_index=0")),
        "character_item_enchants must persist worn avatar_look tab=2 enchant");
    check(
        hasEncodedWardrobeAvatarEnchant(
            lookReplies, 2, 1, "Enchant_Avatar_Wing", (2L << 32) | 9005L, Map.of(0, 0xAABBCC)),
        "48117 frame must carry Enchant_Avatar_Wing, Serial, and DyePartColors on tab=2 slot=1");

    // 3. PET tab (tab=3, slot=0) and empty p3_worn slot (tab=1, slot=4) must be rejected without mutation or WearSync
    long scrollAfterValid = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5104");
    long enchantsBeforeReject = queryLong(db, "SELECT COUNT(*) FROM character_item_enchants");
    for (int[] invalidTarget : new int[][] {{3, 0}, {1, 4}}) {
      List<Packet> rejectReplies =
          dispatchAndDrain(
              ctx,
              session,
              channel,
              nativePacket(OP_ENCHANT, buildEnchantPayload(invalidTarget[0], invalidTarget[1], true, 1, 3, 0)));
      check(
          findEnchantResult(rejectReplies) == 1,
          "worn tab=" + invalidTarget[0] + " slot=" + invalidTarget[1] + " must return 0x48DF Result=1");
      check(
          countOpcode(rejectReplies, OP_SET_ITEM) == 0
              && countOpcode(rejectReplies, OP_SET_EQUIPMENT_SLOTS) == 0
              && countOpcode(rejectReplies, OP_EQUIP_LOCATIONS) == 0
              && countOpcode(rejectReplies, OP_EQUIP_ITEMS) == 0
              && countOpcode(rejectReplies, OP_ROLE_ETC) == 0,
          "rejected worn target tab=" + invalidTarget[0] + " must not emit inventory or WearSync frames");
    }
    check(
        queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5104") == scrollAfterValid,
        "rejected worn pet/empty-slot enchant must not consume scroll");
    check(
        queryLong(db, "SELECT COUNT(*) FROM character_item_enchants") == enchantsBeforeReject,
        "rejected worn pet/empty-slot enchant must not mutate character_item_enchants");
    System.out.println(
        "PASS [5/10]: worn p3_worn AVATAR/AVATAR_LOOK enchant + WearSync 48117/Serial/Dye + PET/empty-slot rejection");
  }

  private static void testExpiredAndIncompatibleRejections(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101");
    long expiredScrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5103");
    long avatarScrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5104");

    // Expired scroll (tab=1, slot=2, id=5103)
    List<Packet> expScrollReplies = dispatchAndDrain(
        ctx, session, channel, nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 2, 0)));
    check(findEnchantResult(expScrollReplies) == 1, "expired scroll must return 0x48DF Result=1");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5103") == expiredScrollBefore,
        "expired scroll must not be consumed");

    // Expired target sword (tab=0, slot=1, id=5003)
    List<Packet> expTargetReplies = dispatchAndDrain(
        ctx, session, channel, nativePacket(OP_ENCHANT, buildEnchantPayload(0, 1, false, 1, 0, 0)));
    check(findEnchantResult(expTargetReplies) == 1, "expired target must return 0x48DF Result=1");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101") == scrollBefore,
        "scroll must not be consumed when target is expired");
    check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE inventory_id=5003") == 0,
        "expired target must have zero enchants");

    // Incompatible avatar scroll (tab=1, slot=3, id=5104) on MAIN_WEAPON
    List<Packet> incompatReplies = dispatchAndDrain(
        ctx, session, channel, nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 3, 0)));
    check(findEnchantResult(incompatReplies) == 1, "incompatible avatar scroll must return 0x48DF Result=1");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5104") == avatarScrollBefore,
        "incompatible scroll must not be consumed");
    System.out.println("PASS [6/10]: expired scroll, expired target, and incompatible part rejections");
  }

  private static void testCrossCharacterIsolation(
      Database db, GameContext ctx, Session sessionB, EmbeddedChannel channelB) throws Exception {
    long aliceScrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101");
    // Bob (char 102) has no scroll at (tab=1, slot=0); must not access Alice's (char 101) items
    List<Packet> replies = dispatchAndDrain(
        ctx, sessionB, channelB, nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 0, 0)));
    check(findEnchantResult(replies) == 1, "cross-character enchant must return 0x48DF Result=1");
    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101") == aliceScrollBefore,
        "Alice's scroll must remain untouched");
    check(queryLong(db, "SELECT COUNT(*) FROM character_item_enchants WHERE character_id=102") == 0,
        "Bob must have zero enchant rows");
    System.out.println("PASS [7/10]: cross-character isolation enforced");
  }

  private static void testMalformedFramesRejected(
      Database db, GameContext ctx, Session session, EmbeddedChannel channel) throws Exception {
    long scrollBefore = queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101");

    // 1. Trailing redundant byte (15B payload + 3B trailer -> exceeds 14B max)
    byte[] valid14 = buildEnchantPayload(0, 0, false, 1, 0, 0);
    byte[] redundant15 = new byte[valid14.length + 1];
    System.arraycopy(valid14, 0, redundant15, 0, valid14.length);
    List<Packet> redundantReplies = dispatchAndDrain(ctx, session, channel, nativePacket(OP_ENCHANT, redundant15));
    check(findEnchantResult(redundantReplies) == 1, "redundant trailing byte must return 0x48DF Result=1");

    // 2. Corrupted CRC-16 checksum
    Packet good = nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 0, 0));
    byte[] badBody = good.body();
    badBody[badBody.length - 1] ^= 0xFF;
    List<Packet> badCrcReplies = dispatchAndDrain(ctx, session, channel, new Packet(OP_ENCHANT, badBody));
    check(findEnchantResult(badCrcReplies) == 1, "corrupted CRC must return 0x48DF Result=1");

    // 3. Invalid wornFlag = 2
    byte[] badWorn = buildEnchantPayload(0, 0, false, 1, 0, null);
    badWorn[6] = 2;
    List<Packet> badWornReplies = dispatchAndDrain(ctx, session, channel, nativePacket(OP_ENCHANT, badWorn));
    check(findEnchantResult(badWornReplies) == 1, "invalid wornFlag=2 must return 0x48DF Result=1");

    check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101") == scrollBefore,
        "malformed frames must not consume scroll");
    System.out.println("PASS [8/10]: malformed frames (redundant tail, bad CRC, invalid flag) rejected");
  }

  private static void testVanillaModeRealEnchant(Path dir) throws Exception {
    Path vanillaDbPath = dir.resolve("vanilla.db");
    try (Database db = new Database(vanillaDbPath.toString(), SoloBalance.VANILLA)) {
      check(!db.solo().enabled(), "vanilla DB must have solo=false");
      db.applySchema();
      EquipmentMigration.apply(db);
      EquipmentActionMigration.apply(db);
      seedDatabase(db);
      EnchantService.installDefaultDatabase(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var channel = new EmbeddedChannel();
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        Session session = createSession(ctx, channel, "ench_alice", 10L, 101);
        Packet req = nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 0, 0));
        List<Packet> replies = dispatchAndDrain(ctx, session, channel, req);
        check(findEnchantResult(replies) == 0, "vanilla mode 0x9F50 must return 0x48DF Result=0");
        check(countOpcode(replies, OP_SET_ITEM) == 2, "vanilla mode enchant must emit 2 0xED8C frames");
        check(queryLong(db, "SELECT stack_count FROM character_inventory WHERE id=5101") == 2,
            "vanilla mode enchant must decrement scroll stack 3 -> 2");
        check("Enchant_Attack_Rare".equals(queryString(db,
            "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5001 AND slot_index=0")),
            "vanilla mode enchant must persist row in character_item_enchants");
      } finally {
        channel.finishAndReleaseAll();
        EnchantService.clearDefaultDatabase();
      }
    }
    System.out.println("PASS [9/10]: vanilla mode (solo=false) 0x9F50 consumes scroll and persists enchant");
  }

  private static void testCustomResourceRootXmlEnchant(Path dir) throws Exception {
    Path xmlRoot = dir.resolve("custom-xml-res");
    Path itemDir = xmlRoot.resolve("Common/Database/Item");
    Files.createDirectories(itemDir);
    Files.writeString(
        xmlRoot.resolve("Common/Database/EnchantInfoList.xml"),
        "<allm><EnchantInfoList><item type=\"resource\" value=\"/Database/Item/EnchantInfo.xml\"/></EnchantInfoList></allm>",
        StandardCharsets.UTF_8);
    Files.writeString(
        itemDir.resolve("EnchantInfo.xml"),
        "<allm><EnchantInfo><item type=\"Apple::Sdb::EnchantInfo\"><Id value=\"XmlCustom_Attack\"/>"
            + "<Statuses><item type=\"Apple::IncreaseStatus\"><Id value=\"AttackPower\"/><IncreaseType value=\"ADD\"/><Value value=\"77\"/></item></Statuses>"
            + "<AvailableEquipPartInfos><item type=\"array\"><item type=\"wstring\" value=\"MAIN_WEAPON\"/></item></AvailableEquipPartInfos>"
            + "</item></EnchantInfo></allm>",
        StandardCharsets.UTF_8);

    Path xmlDbPath = dir.resolve("custom-xml.db");
    String prevRoot = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", xmlRoot.toAbsolutePath().toString());
    try (Database db = new Database(xmlDbPath.toString(), SoloBalance.VANILLA)) {
      db.applySchema();
      EquipmentMigration.apply(db);
      EquipmentActionMigration.apply(db);
      seedDatabase(db);
      try (Connection conn = db.open(); var st = conn.createStatement()) {
        st.execute(
            "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
                + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect,"
                + "UsableInfo_Params_key,UsableInfo_Params_value) VALUES"
                + "(6,'Orb_XmlCustom','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT','EnchantId','XmlCustom_Attack')");
        st.execute(
            "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
                + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
                + "(5105,101,4,4,9105,0,'Orb_XmlCustom',6,'RARE',0.0,2,0,1,0,'')");
      }
      EnchantService.installDefaultDatabase(db);
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      var channel = new EmbeddedChannel();
      try (GameContext ctx = ctor.newInstance(ServerConfig.load(), db)) {
        Session session = createSession(ctx, channel, "ench_alice", 10L, 101);
        Packet req = nativePacket(OP_ENCHANT, buildEnchantPayload(0, 0, false, 1, 4, 0));
        List<Packet> replies = dispatchAndDrain(ctx, session, channel, req);
        check(findEnchantResult(replies) == 0, "custom resourceRoot XML enchant must return 0x48DF Result=0");
        check("XmlCustom_Attack".equals(queryString(db,
            "SELECT enchant_id FROM character_item_enchants WHERE character_id=101 AND inventory_id=5001 AND slot_index=0")),
            "custom resourceRoot XML enchant must persist XmlCustom_Attack");
        check(queryLong(db, "SELECT CAST(stat_value AS INTEGER) FROM character_item_enchants WHERE inventory_id=5001 AND slot_index=0") == 77,
            "custom resourceRoot XML enchant must persist stat_value=77");
      } finally {
        channel.finishAndReleaseAll();
        EnchantService.clearDefaultDatabase();
      }
    } finally {
      if (prevRoot == null) {
        System.clearProperty("jfzr.resourceRoot");
      } else {
        System.setProperty("jfzr.resourceRoot", prevRoot);
      }
    }
    System.out.println("PASS [10/10]: custom resourceRoot propagates to EnchantService XML catalog");
  }

  private static Session createSession(
      GameContext ctx, EmbeddedChannel channel, String account, long accountId, int charId) {
    Session session = new Session("ench-wire-" + charId, channel, Stage.GAME);
    session.account(account);
    session.accountId(accountId);
    session.selectCharacter(ctx.characters().findById(charId));
    session.playerSerial(charId);
    session.villageEntry(true);
    session.combatPlayerHp(1000);
    return session;
  }

  private static byte[] buildEnchantPayload(
      int targetTab, int targetSlot, boolean worn, int scrollTab, int scrollSlot, Integer enchantSlot) {
    PacketWriter w =
        new PacketWriter()
            .u32(targetTab)
            .u16(targetSlot)
            .u8(worn ? 1 : 0)
            .u32(scrollTab)
            .u16(scrollSlot);
    if (enchantSlot != null) {
      w.u8(enchantSlot);
    }
    return w.toByteArray();
  }

  private static List<Packet> dispatchAndDrain(
      GameContext ctx, Session session, EmbeddedChannel channel, Packet uplink) {
    try (var scope = GameBatch.forSession(ctx, session)) {
      check(EconomyPacketRouter.tryHandle(ctx, session, uplink), "EconomyPacketRouter must handle 0x9F50");
    }
    var out = new ArrayList<Packet>();
    for (ByteBuf data = channel.readOutbound(); data != null; data = channel.readOutbound()) {
      try {
        int len = data.readUnsignedShortLE();
        data.readUnsignedShortLE();
        int op = data.readUnsignedShortLE();
        byte[] body = new byte[len - FrameCodec.HEADER_LEN];
        data.readBytes(body);
        out.add(new Packet(op, body));
      } finally {
        data.release();
      }
    }
    return out;
  }

  private static int findEnchantResult(List<Packet> packets) {
    for (Packet p : packets) {
      if (p.opcode() == OP_ENCHANT_RESULT) {
        return (int) new PacketReader(p.body()).u32();
      }
    }
    return -1;
  }

  private static long countOpcode(List<Packet> packets, int opcode) {
    return packets.stream().filter(p -> p.opcode() == opcode).count();
  }

  @SuppressWarnings("unchecked")
  private static boolean hasEncodedBagEnchant(
      List<Packet> packets, int tab, int slot, String expectedEnchantId) {
    for (Packet p : packets) {
      if (p.opcode() != OP_SET_ITEM) {
        continue;
      }
      Map<String, Object> decoded =
          ActorInventoryNativeCodec.decode(OP_SET_ITEM, p.body()).values();
      if (!Long.valueOf(tab).equals(decoded.get("TabIndex"))
          || !Long.valueOf(slot).equals(decoded.get("SlotIndex"))) {
        continue;
      }
      Map<String, Object> itemInfo = (Map<String, Object>) decoded.get("ItemInfo");
      if (itemInfo == null) {
        continue;
      }
      List<Map<String, Object>> enchants = (List<Map<String, Object>>) itemInfo.get("Enchants");
      if (enchants != null && containsEnchantId(enchants, expectedEnchantId)) {
        return true;
      }
    }
    return false;
  }

  @SuppressWarnings("unchecked")
  private static boolean hasEncodedWornEnchant(List<Packet> packets, String expectedEnchantId) {
    for (Packet p : packets) {
      if (p.opcode() != OP_SET_EQUIPMENT_SLOTS) {
        continue;
      }
      Map<String, Object> decoded =
          ActorInventoryNativeCodec.decode(OP_SET_EQUIPMENT_SLOTS, p.body()).values();
      List<Map<String, Object>> equipInfo = (List<Map<String, Object>>) decoded.get("EquipInfo");
      if (equipInfo == null) {
        continue;
      }
      for (Map<String, Object> entry : equipInfo) {
        Map<String, Object> item = (Map<String, Object>) entry.get("Value");
        if (item == null) {
          continue;
        }
        List<Map<String, Object>> enchants = (List<Map<String, Object>>) item.get("Enchants");
        if (enchants != null && containsEnchantId(enchants, expectedEnchantId)) {
          return true;
        }
      }
    }
    return false;
  }

  @SuppressWarnings("unchecked")
  private static boolean hasEncodedWardrobeAvatarEnchant(
      List<Packet> packets,
      int tab,
      int slot,
      String expectedEnchantId,
      long expectedSerial,
      Map<Integer, Integer> expectedDyes) {
    for (Packet p : packets) {
      if (p.opcode() != OP_EQUIP_ITEMS) {
        continue;
      }
      Map<String, Object> decoded =
          RolePartialNativeCodec.decode(OP_EQUIP_ITEMS, p.body()).values();
      List<Map<String, Object>> groups = (List<Map<String, Object>>) decoded.get("EquipItems");
      if (groups == null || tab >= groups.size()) {
        continue;
      }
      List<Map<String, Object>> entries =
          (List<Map<String, Object>>) groups.get(tab).get("Value");
      if (entries == null || slot >= entries.size()) {
        continue;
      }
      Map<String, Object> item = (Map<String, Object>) entries.get(slot).get("Item");
      if (item == null) {
        continue;
      }
      Object serial = item.get("Serial");
      if (!(serial instanceof Number num) || num.longValue() != expectedSerial) {
        continue;
      }
      List<Map<String, Object>> enchants = (List<Map<String, Object>>) item.get("Enchants");
      if (enchants == null || !containsEnchantId(enchants, expectedEnchantId)) {
        continue;
      }
      List<Map<String, Object>> dyes = (List<Map<String, Object>>) item.get("DyePartColors");
      if (dyes == null || dyes.size() != expectedDyes.size()) {
        continue;
      }
      boolean dyesMatch = true;
      for (Map<String, Object> entry : dyes) {
        int key = ((Number) entry.get("Key")).intValue();
        int val = ((Number) entry.get("Value")).intValue();
        if (!Integer.valueOf(val).equals(expectedDyes.get(key))) {
          dyesMatch = false;
          break;
        }
      }
      if (dyesMatch) {
        return true;
      }
    }
    return false;
  }

  @SuppressWarnings("unchecked")
  private static boolean containsEnchantId(List<Map<String, Object>> enchants, String expectedId) {
    for (Map<String, Object> entry : enchants) {
      Map<String, Object> val = (Map<String, Object>) entry.get("Value");
      if (val != null && expectedId.equals(val.get("Id"))) {
        return true;
      }
    }
    return false;
  }

  private static void seedDatabase(Database db) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement()) {
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_inventory", "expire_time")) {
        st.execute("ALTER TABLE character_inventory ADD COLUMN expire_time TEXT DEFAULT ''");
      }
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "revive_stone")) {
        st.execute("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER DEFAULT 0");
      }
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "revive_stone_daily")) {
        st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER DEFAULT 0");
      }
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "revive_stone_pccafe")) {
        st.execute("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER DEFAULT 0");
      }
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "game_character", "daily_time")) {
        st.execute("ALTER TABLE game_character ADD COLUMN daily_time TEXT DEFAULT ''");
      }
      if (!org.jfzr.economy.TradeModels.columnExists(conn, "character_progress", "tutorial_end_at")) {
        st.execute("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT DEFAULT ''");
      }
      st.execute("CREATE TABLE IF NOT EXISTS inventory_tab_map(code TEXT, tab_value INT, scope TEXT)");
      st.execute("DELETE FROM inventory_tab_map");
      st.execute(
          "INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('CONSUME_TAB',1,'ROLE'),('AVATAR_TAB',4,'AVATAR')");
      st.execute("DROP TABLE IF EXISTS ItemInfo");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER PRIMARY KEY, Id TEXT, InventoryTab TEXT, "
              + "MaxStackCount INT, Grade TEXT, EquipInfo_MaxDurability REAL, "
              + "EquipInfo_EquipPart TEXT, ItemLevel TEXT, UsableInfo_UseEffect TEXT, "
              + "src_file TEXT DEFAULT '', EquipInfo_Status_key TEXT, "
              + "EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT DEFAULT '', "
              + "EquipInfo_PetInfoId TEXT DEFAULT '', EquipInfo_EquipmentSetInfoId TEXT DEFAULT '', "
              + "UsableInfo_Params_key TEXT DEFAULT '', UsableInfo_Params_value TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS item_detail(equip_id INTEGER PRIMARY KEY, item_def_id TEXT, "
              + "name_key TEXT DEFAULT '', name_cn TEXT DEFAULT '', icon_path TEXT DEFAULT '', "
              + "mesh_path TEXT DEFAULT '', item_level INT DEFAULT 40, grade TEXT DEFAULT 'RARE', "
              + "equip_category TEXT DEFAULT '', equip_part TEXT DEFAULT 'MAIN_WEAPON', "
              + "drop_model_category TEXT DEFAULT '', attack_power REAL DEFAULT 100.0, "
              + "uid_lo INT DEFAULT 0, uid_mid INT DEFAULT 0, uid_hi INT DEFAULT 0, src_file TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS weapon_display_config(equip_id INTEGER PRIMARY KEY, panel_attack_power REAL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_level_status(level INT, status_key TEXT, factor REAL)");
      st.execute(
          "INSERT OR IGNORE INTO equipment_level_status(level,status_key,factor) VALUES(40,'AttackPower',1.0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS equipment_instance_status("
              + "instance_id INT, kind TEXT, status_key TEXT, value REAL, source TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ClassInfo(row_id INTEGER PRIMARY KEY, ClassType INT, Id TEXT, "
              + "BaseStatusId TEXT DEFAULT '', ActionListId TEXT DEFAULT '', "
              + "StageDefaultActionId TEXT DEFAULT '', VillageDefaultActionId TEXT DEFAULT '', "
              + "DefaultCustomizing_SelectedSkinColorIndex INT DEFAULT 0)");
      st.execute("INSERT OR IGNORE INTO ClassInfo(row_id,ClassType,Id,BaseStatusId) VALUES(1,1,'WARRIOR','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS Skill(row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "IsCatalapisSkill TEXT DEFAULT 'false', OwnerClassType TEXT DEFAULT '', "
              + "UsableClassTypeList TEXT DEFAULT '', SkillDetailInfo_MinLevelToLearn TEXT DEFAULT '1')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT NOT NULL, source TEXT NOT NULL)");
      st.execute(
          "INSERT OR IGNORE INTO guild_rule VALUES('novice_leave_level','15','test'),('novice_join_level','1','test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_novice_guild("
              + "character_id INTEGER PRIMARY KEY, state TEXT NOT NULL, updated_at INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
              + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
              + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES"
              + "(1,24,0,'GeneralInfo_CN.xml'),(1001,56,1,'GeneralInfo_CN.xml')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS fatigue_rule("
              + "id INTEGER PRIMARY KEY CHECK(id=1), base_max INTEGER NOT NULL, source TEXT NOT NULL)");
      st.execute("INSERT OR IGNORE INTO fatigue_rule VALUES(1,70,'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_fatigue_rule("
              + "vip_step TEXT NOT NULL, step_level INTEGER NOT NULL, bonus INTEGER NOT NULL, "
              + "source TEXT NOT NULL, PRIMARY KEY(vip_step,step_level))");
      st.execute(
          "INSERT OR IGNORE INTO vip_fatigue_rule VALUES"
              + "('NONE',0,0,'test'),('GOLD',1,20,'test'),('PLATINUM',1,30,'test')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_fatigue("
              + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL, "
              + "base_spent INTEGER NOT NULL DEFAULT 0, membership_spent INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_progression("
              + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_tutorial_state("
              + "character_id INTEGER NOT NULL, tutorial_id TEXT NOT NULL, PRIMARY KEY(character_id,tutorial_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS tutorial_progress_marker("
              + "tutorial_id TEXT PRIMARY KEY, enabled INTEGER NOT NULL DEFAULT 1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS ui_tutorial_notice_policy("
              + "tutorial_id TEXT PRIMARY KEY, suppress_notice INTEGER NOT NULL DEFAULT 0)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
              + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL, PRIMARY KEY(character_id,equip_part))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_equip_part_enum("
              + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS DefaultStatusData(row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_setting(key TEXT, value TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement(level INT, required_rating REAL)");
      st.execute("INSERT OR IGNORE INTO stage_combat_power_critical_requirement VALUES(40,100.0)");
      st.execute(
          "INSERT OR IGNORE INTO stage_combat_power_setting VALUES('percent','100'),('attack_factor','1'),"
              + "('primary_step','1'),('primary_step_bonus','0'),('primary_linear','0'),"
              + "('critical_BaseProbability','0'),('critical_DeltaPerValueDiff','0'),"
              + "('critical_Min','0'),('critical_Max','1')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_effect_status(status_key TEXT, status_value REAL, vip_step TEXT, step_level INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS vip_level_rule(level INT, min_point INT, tier TEXT, sub INT)");
      st.execute(
          "INSERT OR IGNORE INTO vip_level_rule VALUES(0,0,'NONE',0),(1,0,'GOLD',1),(15,0,'PLATINUM',1)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS account_vip(account_id INT, membership_expire INT, vip_point INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat(character_id INT, status_key TEXT, value INT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS character_quest_title(oid INTEGER PRIMARY KEY, character_id INT, title_id TEXT, expire_time TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS quest_title_definition(title_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p4_selected_title(character_id INT, slot INT, oid INT)");
      st.execute("INSERT INTO account(id,login,password_hash) VALUES(10,'ench_alice',''),(11,'ench_bob','')");
      st.execute(
          "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold) VALUES"
              + "(101,10,0,'AliceHero',1,40,10000),(102,11,0,'BobHero',1,40,10000)");
      st.execute(
          "INSERT OR IGNORE INTO character_progression(character_id,skill_points) VALUES(101,10),(102,10)");
      st.execute(
          "INSERT INTO ItemInfo(row_id,Id,InventoryTab,MaxStackCount,Grade,"
              + "EquipInfo_MaxDurability,EquipInfo_EquipPart,ItemLevel,UsableInfo_UseEffect) VALUES"
              + "(1,'Sword_Enchant_Test','EQUIPMENT_TAB',1,'RARE',100.0,'MAIN_WEAPON','40',''),"
              + "(2,'Enchant_Attack_Rare','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT'),"
              + "(3,'Enchant_Crit_High','CONSUME_TAB',10,'HIGH',0.0,'','40','ENCHANT'),"
              + "(4,'Enchant_Avatar_Wing','CONSUME_TAB',10,'RARE',0.0,'','40','ENCHANT_AVATAR'),"
              + "(5,'Avatar_Weapon_Test','AVATAR_TAB',1,'RARE',100.0,'AVATAR_WEAPON','40','')");
      st.execute(
          "CREATE TABLE IF NOT EXISTS EnchantInfo(row_id INTEGER PRIMARY KEY, Id TEXT, "
              + "AvailableEquipPartInfos TEXT, StatKey TEXT, IncreaseType TEXT, "
              + "StatValue TEXT, RelativeRate TEXT)");
      st.execute(
          "INSERT INTO EnchantInfo VALUES"
              + "(1,'Enchant_Attack_Rare','MAIN_WEAPON','AttackPower','ADD','50','0'),"
              + "(2,'Enchant_Crit_High','MAIN_WEAPON','Critical','ADD','30','0'),"
              + "(3,'Enchant_Avatar_Wing','AVATAR_WEAPON','AttackPower','ADD','20','0')");
      st.execute(
          "INSERT INTO item_detail(equip_id,item_def_id,item_level,grade,equip_part,attack_power) VALUES"
              + "(1,'Sword_Enchant_Test',40,'RARE','MAIN_WEAPON',120.0),"
              + "(5,'Avatar_Weapon_Test',40,'RARE','AVATAR_WEAPON',0.0)");
      var gearSchema =
          Class.forName("org.jfzr.feature.GearRevisionSchema")
              .getDeclaredMethod("schema", Connection.class);
      gearSchema.setAccessible(true);
      gearSchema.invoke(null, conn);
      var prefSchema =
          Class.forName("org.jfzr.feature.WearPreferences")
              .getDeclaredMethod("schema", Connection.class);
      prefSchema.setAccessible(true);
      prefSchema.invoke(null, conn);
      st.execute(
          "INSERT INTO character_inventory(id,character_id,slot_key,slot_index,item_serial,item_serial_hi,"
              + "item_id,item_row_id,grade,durability,stack_count,equipped,tab,enhance_level,expire_time) VALUES"
              + "(5001,101,0,0,9001,0,'Sword_Enchant_Test',1,'RARE',100.0,1,0,0,5,''),"
              + "(5002,101,0,-1,9002,1,'Sword_Enchant_Test',1,'RARE',100.0,1,1,0,7,''),"
              + "(5003,101,1,1,9003,0,'Sword_Enchant_Test',1,'RARE',100.0,1,0,0,0,'2020-01-01 00:00:00'),"
              + "(5004,101,0,-1,9004,1,'Avatar_Weapon_Test',5,'RARE',100.0,1,1,4,0,''),"
              + "(5005,101,0,-1,9005,2,'Avatar_Weapon_Test',5,'RARE',100.0,1,1,4,0,''),"
              + "(5101,101,0,0,9101,0,'Enchant_Attack_Rare',2,'RARE',0.0,3,0,1,0,''),"
              + "(5102,101,1,1,9102,0,'Enchant_Crit_High',3,'HIGH',0.0,2,0,1,0,''),"
              + "(5103,101,2,2,9103,0,'Enchant_Attack_Rare',2,'RARE',0.0,2,0,1,0,'2020-01-01 00:00:00'),"
              + "(5104,101,3,3,9104,0,'Enchant_Avatar_Wing',4,'RARE',0.0,3,0,1,0,''),"
              + "(5106,101,5,5,9106,0,'Enchant_Avatar_Wing',4,'RARE',0.0,1,0,1,0,''),"
              + "(6001,102,0,0,9201,0,'Sword_Enchant_Test',1,'RARE',100.0,1,0,0,0,'')");
      st.execute(
          "INSERT INTO character_equipment(character_id,slot,equip_id,instance_id) VALUES"
              + "(101,'MAIN_WEAPON',1,5002)");
      st.execute(
          "INSERT INTO p3_worn(character_id,tab,slot,instance,visible) VALUES"
              + "(101,1,0,5004,1),"
              + "(101,2,1,5005,1)");
      var guildTables =
          org.jfzr.data.GuildMigration.class.getDeclaredMethod("createGuildTables", java.sql.Statement.class);
      guildTables.setAccessible(true);
      guildTables.invoke(null, st);
      st.execute(
          "INSERT INTO p3_dye(instance,channel,color) VALUES"
              + "(5004,0," + 0x112233 + "),"
              + "(5004,1," + 0x445566 + "),"
              + "(5005,0," + 0xAABBCC + ")");
    }
    String resRoot = Path.of("resource-minimal").toAbsolutePath().toString();
    RoleProtocolMigration.apply(db, resRoot);
    attachDummyCatalog(db);
  }

  @SuppressWarnings("unchecked")
  private static void attachDummyCatalog(Database db) throws Exception {
    var catalogsField = org.jfzr.feature.SoloGuildProgress.class.getDeclaredField("CATALOGS");
    catalogsField.setAccessible(true);
    Map<Database, Object> catalogs = (Map<Database, Object>) catalogsField.get(null);
    Class<?> catalogClass = Class.forName("org.jfzr.feature.AppearanceCatalog");
    var ctor = catalogClass.getDeclaredConstructors()[0];
    ctor.setAccessible(true);
    Object[] args = new Object[ctor.getParameterCount()];
    Class<?>[] types = ctor.getParameterTypes();
    for (int i = 0; i < types.length; i++) {
      if (types[i] == int.class) {
        args[i] = 0;
      } else if (types[i] == String.class) {
        args[i] = "";
      } else if (types[i] == List.class) {
        args[i] = List.of();
      } else if (types[i] == java.util.Set.class) {
        args[i] = java.util.Set.of();
      } else if (types[i] == Map.class) {
        args[i] = Map.of();
      }
    }
    catalogs.put(db, ctor.newInstance(args));
  }

  private static Packet nativePacket(int opcode, byte[] payload) {
    byte[] body = new byte[payload.length + 3];
    System.arraycopy(payload, 0, body, 0, payload.length);
    body[payload.length] = 1;
    int total = FrameCodec.HEADER_LEN + body.length;
    int stream = FrameCodec.HASH_NETSTREAM;
    int crc =
        crcStep(
            crcStep(
                crcStep(
                    crcStep(crcStep(crcStep(0, total), total >>> 8), stream),
                    stream >>> 8),
                opcode),
            opcode >>> 8);
    for (int i = 0; i < body.length - 2; i++) {
      crc = crcStep(crc, body[i]);
    }
    body[body.length - 2] = (byte) ((crc >>> 8) & 0xFF);
    body[body.length - 1] = (byte) (crc & 0xFF);
    return new Packet(opcode, body);
  }

  private static int crcStep(int value, int input) {
    return ((value << 8) & 0xFFFF) ^ CRC_TABLE[(value >>> 8) ^ (input & 0xFF)];
  }

  private static int[] buildCrcTable() {
    int[] table = new int[256];
    for (int i = 0; i < table.length; i++) {
      int v = i << 8;
      for (int bit = 0; bit < 8; bit++) {
        v = ((v << 1) ^ ((v & 0x8000) != 0 ? 0x8005 : 0)) & 0xFFFF;
      }
      table[i] = v;
    }
    return table;
  }

  private static long queryLong(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getLong(1) : -1L;
    }
  }

  private static String queryString(Database db, String sql) throws Exception {
    try (Connection conn = db.open(); var st = conn.createStatement(); var rs = st.executeQuery(sql)) {
      return rs.next() ? rs.getString(1) : null;
    }
  }

  private static void deleteRecursive(Path root) throws Exception {
    if (root == null || !Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      walk.sorted(java.util.Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (Exception ignored) {
                  // best-effort temp cleanup
                }
              });
    }
  }
}
