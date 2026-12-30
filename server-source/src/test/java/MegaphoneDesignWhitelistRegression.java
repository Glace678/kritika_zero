/* 【模块职责】INV-11 喇叭样式白名单与普通聊天样式剥离对抗回归测试。
 * 【上游入口与下游输出】构造真实 SQLite 背包与 GameHandler.megaphoneVerifier，调用 ChatSync 验证扣费、广播与审计。
 * 【线程模型与不变量】在独立临时数据库与 EmbeddedChannel 上单线程串行执行，测试结束后清理临时目录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】运行前先构建 server.jar，再编译并运行本类校验非白名单样式零扣费、零广播。
 */

import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.ChatSync.Channel;
import org.jfzr.economy.ChatSync.ChatRequest;
import org.jfzr.economy.ChatSync.Status;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.InventoryItemBusiness;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.session.Stage;

public final class MegaphoneDesignWhitelistRegression {
  private static void check(boolean cond, String msg) {
    if (!cond) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  private static Session makeSession(SessionManager sm, int charId, String name) {
    EmbeddedChannel ch = new EmbeddedChannel();
    Session s = new Session("s-" + charId, ch, Stage.GAME);
    s.account(name);
    s.characterId(charId);
    s.playerSerial(1000 + charId);
    s.villageEntry(true);
    s.currentStage("TownA");
    s.combatSector("S1");
    s.identityFrameSent(true);
    s.villageASent(true);
    s.sceneIdentity(new RoleBusinessFrames.Scene(1000 + charId, 1, 1, "town", 0f, 0f, 0f, 0f, 0f,
        1f, 1f, 1f, 1f, charId, false, true));
    sm.add(s);
    return s;
  }

  private static void drain(Session... sessions) {
    for (Session s : sessions) {
      ((EmbeddedChannel) s.channel()).runPendingTasks();
    }
  }

  private static void initDb(Database db) throws Exception {
    ChatSync.ensureSchema(db);
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE, password_hash TEXT,"
              + " publisher TEXT, banned INTEGER DEFAULT 0, cash_point INTEGER DEFAULT 0)");
      st.execute(
          "CREATE TABLE game_character(id INTEGER PRIMARY KEY, account_id INTEGER,"
              + " slot_index INTEGER, name TEXT, class_id INTEGER, level INTEGER, exp INTEGER,"
              + " gold INTEGER, dia INTEGER, part_head INTEGER, part_upper INTEGER,"
              + " part_lower INTEGER, part_hand INTEGER, part_foot INTEGER, part_face INTEGER,"
              + " part_eye INTEGER, color_head INTEGER, color_upper INTEGER, color_lower INTEGER,"
              + " color_hand INTEGER, color_foot INTEGER, color_face INTEGER, color_eye INTEGER)");
      st.execute("CREATE TABLE guild_member(guild_id INTEGER, character_id INTEGER)");
      st.execute("CREATE TABLE inventory_tab_map(tab_value INTEGER, code TEXT, scope TEXT)");
      st.execute(
          "CREATE TABLE InventoryExtendLevelInfo(ExpandLevel INTEGER, SlotSize INTEGER,"
              + " CashInventoryNumber INTEGER, src_file TEXT)");
      st.execute(
          "CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,"
              + " paid_expand_level INTEGER, updated_at TEXT)");
      st.execute(
          "CREATE TABLE ItemInfo(row_id INTEGER, Id TEXT, InventoryTab TEXT,"
              + " UsableInfo_UseEffect TEXT, Grade TEXT, EquipInfo_MaxDurability REAL,"
              + " EquipInfo_EquipPart TEXT, ItemLevel TEXT, src_file TEXT,"
              + " EquipInfo_Status_key TEXT, EquipInfo_Status_value TEXT)");
      st.execute("CREATE TABLE item_detail(equip_id INTEGER, attack_power REAL)");
      st.execute(
          "CREATE TABLE consumable_item_definition(item_id TEXT PRIMARY KEY, definition_xml TEXT)");
      st.execute(
          "CREATE TABLE character_inventory(id INTEGER PRIMARY KEY, character_id INTEGER,"
              + " tab INTEGER, slot_index INTEGER, item_row_id INTEGER, item_id TEXT,"
              + " stack_count INTEGER, option_choice TEXT, equipped INTEGER DEFAULT 0,"
              + " grade TEXT DEFAULT 'NORMAL', durability REAL DEFAULT 0,"
              + " enhance_level INTEGER DEFAULT 0, expire_time TEXT DEFAULT '')");
      st.execute(
          "CREATE TABLE character_item_use_event(event_id TEXT, character_id INTEGER,"
              + " item_id TEXT, inventory_id INTEGER, effect TEXT, result_detail TEXT)");
      st.execute(
          "CREATE TABLE equipment_instance_status(instance_id INTEGER, kind TEXT,"
              + " status_key TEXT, value REAL)");
      st.executeUpdate("INSERT INTO account(id,login,password_hash,publisher) VALUES(1,'Alice','h','t')");
      st.executeUpdate("INSERT INTO account(id,login,password_hash,publisher) VALUES(2,'Bob','h','t')");
      st.executeUpdate(
          "INSERT INTO game_character VALUES(1,1,0,'Alice',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
      st.executeUpdate(
          "INSERT INTO game_character VALUES(2,2,0,'Bob',1,20,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0,0)");
      st.executeUpdate("INSERT INTO inventory_tab_map VALUES(1,'CONSUME_TAB','ROLE')");
      st.executeUpdate(
          "INSERT INTO InventoryExtendLevelInfo VALUES(1,48,0,'GeneralInfo_CN.xml')");
      st.executeUpdate(
          "INSERT INTO ItemInfo VALUES(101,'ITEM_MEGAPHONE_STD','CONSUME_TAB','USE_MEGAPHONE',"
              + "'NORMAL',0,'NONE','1','','','')");
      st.executeUpdate(
          "INSERT INTO consumable_item_definition VALUES('ITEM_MEGAPHONE_STD',"
              + "'<item><UsableInfo><UseEffect value=\"USE_MEGAPHONE\"/>"
              + "<CanUseInVillage value=\"true\"/><CooldownCategory value=\"NONE\"/>"
              + "</UsableInfo></item>')");
      // Bob 持有 5 个普通喇叭 ITEM_MEGAPHONE_STD
      st.executeUpdate(
          "INSERT INTO character_inventory(id,character_id,tab,slot_index,item_row_id,item_id,"
              + "stack_count,option_choice,equipped) VALUES(2001,2,1,0,101,'ITEM_MEGAPHONE_STD',5,'',0)");
    }
    InventoryItemBusiness.bind(db, new EquipmentDao(db, ""));
  }

  private static int queryStackCount(Database db, long invId) throws Exception {
    try (Connection conn = db.open();
        PreparedStatement ps =
            conn.prepareStatement("SELECT stack_count FROM character_inventory WHERE id=?")) {
      ps.setLong(1, invId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static String readWString(PacketReader r) {
    int count = r.u16();
    byte[] raw = r.bytes(count * 2);
    return new String(raw, 0, raw.length - 2, StandardCharsets.UTF_16LE);
  }

  private static String decodeBroadcastPremiumType(Packet pkt) {
    PacketReader r = new PacketReader(pkt.body());
    readWString(r);
    readWString(r);
    readWString(r);
    return readWString(r);
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("jfzr-inv11-megaphone-");
    Path dbPath = tmpDir.resolve("inv11.db");
    try (Database db = new Database(dbPath.toString())) {
      initDb(db);
      SessionManager sm = new SessionManager();
      Session alice = makeSession(sm, 1, "Alice");
      Session bob = makeSession(sm, 2, "Bob");

      List<Packet> slotUpdates = new ArrayList<>();
      List<Packet> worldPackets = new ArrayList<>();
      ChatSync.MegaphoneItemVerifier realVerifier =
          GameHandler.megaphoneVerifier(db, (p, pk) -> slotUpdates.add(pk));

      // 1. INV-11 伪造横幅、HTML 注入、BiDi 控制符与超长样式均在扣费前拦截
      List<String> forgedDesigns = List.of(
          "SYSTEM_GM_BANNER",
          "PREMIUM_GOLD",
          "gold",
          "<font size='99'>",
          "\u202Estandard",
          "standard\u200B",
          "standard\n",
          "x".repeat(ChatSync.MAX_RAW_LENGTH + 1));
      for (String design : forgedDesigns) {
        Packet pkt = ChatSync.encodeUseMegaphone(1, 0, "forged banner probe", design);
        var res = ChatSync.handleUseMegaphone(db, sm, bob, pkt, realVerifier,
            (p, pk) -> worldPackets.add(pk));
        drain(alice, bob);
        check(res.status() == Status.INVALID_TEXT && res.delivered() == 0,
            "forged design must return INVALID_TEXT: " + design);
      }
      check(queryStackCount(db, 2001) == 5, "forged designs must not debit ITEM_MEGAPHONE_STD");
      check(slotUpdates.isEmpty() && worldPackets.isEmpty(),
          "forged designs must emit zero 60812 and zero 0x4E4A packets");
      check(ChatSync.recentHistory(db, Channel.MEGAPHONE, 10).isEmpty(),
          "forged designs must write zero megaphone audit rows");

      // 2. 合法白名单样式（含大小写/空白归一化与空串）正常扣费并广播
      Packet stdPkt = ChatSync.encodeUseMegaphone(1, 0, "legit standard", " Standard ");
      var ok1 = ChatSync.handleUseMegaphone(db, sm, bob, stdPkt, realVerifier,
          (p, pk) -> worldPackets.add(pk));
      Packet emptyPkt = ChatSync.encodeUseMegaphone(1, 0, "legit empty", "");
      var ok2 = ChatSync.handleUseMegaphone(db, sm, bob, emptyPkt, realVerifier,
          (p, pk) -> worldPackets.add(pk));
      drain(alice, bob);
      check(ok1.status() == Status.OK && ok2.status() == Status.OK,
          "whitelisted designs must succeed without quota loss from prior INVALID_TEXT");
      check(queryStackCount(db, 2001) == 3, "2 valid megaphones must debit stack 5 -> 3");
      check(slotUpdates.size() == 2 && worldPackets.size() == 4,
          "2 valid megaphones must emit 2 slot updates and 4 world broadcasts");
      check("standard".equals(decodeBroadcastPremiumType(worldPackets.get(0))),
          "first 0x4E4A must carry normalized 'standard'");
      check("".equals(decodeBroadcastPremiumType(worldPackets.get(2))),
          "second 0x4E4A must carry empty design ''");

      var history = ChatSync.recentHistory(db, Channel.MEGAPHONE, 10);
      check(history.size() == 2
          && "".equals(history.get(0).designType())
          && "standard".equals(history.get(1).designType()),
          "audit rows must match normalized megaphone designs");

      // 3. 普通频道路由：合法样式剥离为空串，非法样式直接拒绝
      List<String> normalDesigns = new ArrayList<>();
      ChatSync.ChannelDelivery sink = (p, ch, sender, txt, d) -> normalDesigns.add(d);
      var normalOk = ChatSync.sendChat(
          db, sm, alice, new ChatRequest(Channel.GLOBAL, "", "hello world", "STANDARD"), sink);
      drain(alice, bob);
      check(normalOk.status() == Status.OK && normalDesigns.size() == 2
          && normalDesigns.stream().allMatch(""::equals),
          "normal channel must strip designType to empty string");

      normalDesigns.clear();
      var normalRej = ChatSync.sendChat(
          db, sm, alice, new ChatRequest(Channel.VILLAGE, "", "spoof", "SYSTEM_GM_BANNER"), sink);
      drain(alice, bob);
      check(normalRej.status() == Status.INVALID_TEXT && normalDesigns.isEmpty(),
          "normal channel must reject forged designType");

      System.out.println("PASS: MegaphoneDesignWhitelistRegression (INV-11 whitelist + zero-debit + normal-channel strip)");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(tmpDir);
    }
  }
}
