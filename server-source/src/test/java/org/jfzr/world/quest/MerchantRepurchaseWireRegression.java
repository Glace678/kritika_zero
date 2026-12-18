// 【模块职责】验证商人正常买回保留装备实例、面板字节和持久状态，不测试分解赎回。
// 【上游入口与下游输出】真实村庄数据登记商人，经 GameHandler 出售、公布预览并买回。
// 【线程模型与不变量】仅使用校验后的零玩家目录副本；本实验在单线程顺序提交。
// 【安全修改指南】不要把物品投影中的空词条、空宝石误报为完整装备快照。
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestNormalPrerequisiteRegression.*;

import io.netty.channel.embedded.EmbeddedChannel;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.jfzr.economy.BuyBackService;
import org.jfzr.feature.FeatureDb;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.handler.GameHandler;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;
import org.jfzr.util.SlotKey;

public final class MerchantRepurchaseWireRegression {
  private static final String ITEM = "EQ_BlueSpring_75_01_Sword_00";
  private static final String VENDOR = "Ep01VillageMerchant_Tanguri";
  private static final String ACCOUNT = "hot63-sale-proof";
  private static final String ROLE = "SaleProof";

  public static void main(String[] args) throws Exception {
    configure(args);
    long owner;
    Snapshot initial;
    try (var game = openInitial()) {
      need(game.database().solo().enabled(), "normal local merchant mode");
      owner = role(game);
      install(game, owner);
      initial = inspect(game, owner);
      exercise(game, owner, initial);
    }
    try (var game = openContext()) {
      var result = inspect(game, owner);
      need(result.same(initial) && stats(game, owner) == 3, "reopened snapshot");
      System.out.printf("persistent=true wallet=%d grade=LEGENDARY plus=13 byteCount=%d "
          + "sha256=%s instance=%d persistedStatusRows=3%n",
          result.wallet, result.wire.length, hash(result.wire), result.instance);
    }
  }

  record Snapshot(long instance, long wallet, byte[] wire) {
    boolean same(Snapshot other) {
      return instance == other.instance && wallet == other.wallet && Arrays.equals(wire, other.wire);
    }
  }

  private static long role(GameContext game) throws Exception {
    var account = game.accounts().findOrCreate(ACCOUNT, "");
    try (var connection = game.database().open();
        var sql = connection.createStatement();
        var row = sql.executeQuery("SELECT ClassType FROM ClassInfo WHERE Id='F_WARRIOR' LIMIT 1")) {
      need(row.next(), "missing original profession");
      return game.characters().create(account.id(), 0, ROLE, row.getInt(1)).id();
    }
  }

  private static void install(GameContext game, long owner) throws Exception {
    try (var c = game.database().open();
        var t = c.createStatement()) {
      need(t.executeUpdate("UPDATE game_character SET gold=50000 WHERE id=" + owner) == 1, "wallet");
      need(t.executeUpdate("""
          INSERT INTO character_inventory(character_id,item_row_id,item_id,slot_key,slot_index,item_serial,
              tab,stack_count,grade,durability,enhance_level)
          SELECT %d,row_id,Id,%d,5,1255,0,1,Grade,63.5,13 FROM ItemInfo
          WHERE Id='%s' AND Grade='LEGENDARY' AND InventoryTab='EQUIPMENT_TAB'
          """.formatted(owner, SlotKey.of(5), ITEM)) == 1, "unique synthetic legendary equipment");
      need(t.executeUpdate("""
          INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source)
          SELECT id,'STATUS','AttackPower',19,'IDENTIFY' FROM character_inventory
            WHERE character_id=%1$d AND item_id='%2$s'
          UNION ALL SELECT id,'STATUS','CriticalRating',71,'IDENTIFY' FROM character_inventory
            WHERE character_id=%1$d AND item_id='%2$s'
          UNION ALL SELECT id,'ENHANCE','AttackPower',83,'ENHANCE' FROM character_inventory
            WHERE character_id=%1$d AND item_id='%2$s'
          """.formatted(owner, ITEM)) == 3, "attributes");
    }
  }

  private static long stats(GameContext game, long owner) throws Exception {
    try (var c = game.database().open();
        var t = c.createStatement();
        var row = t.executeQuery("SELECT count(*) FROM equipment_instance_status s "
            + "JOIN character_inventory i ON i.id=s.instance_id"
            + " WHERE i.character_id=" + owner + " AND i.item_id='" + ITEM + "'")) {
      need(row.next(), "status count");
      return row.getLong(1);
    }
  }

  private static Snapshot inspect(GameContext game, long owner) throws Exception {
    InventoryItemBusiness.bind(game.database(), game.equipment());
    var entry = new FeatureDb(game.database()).inventory(owner).stream()
        .filter(x -> x.itemId().equals(ITEM)).findFirst().orElseThrow();
    try (var c = game.database().open();
        var t = c.createStatement();
        var row = t.executeQuery("SELECT gold FROM game_character WHERE id=" + owner)) {
      need(row.next(), "wallet");
      var wire = NativeItemCodec.encode(InventoryItemBusiness.inventory(c, entry, 1));
      var values = NativeItemCodec.decode(wire).values();
      need(((Number) values.get("EnhanceLevel")).intValue() == 13, "enhance projection");
      expectOrderedStatus(values);
      expectStat(values, "Status", "AttackPower", 19);
      expectStat(values, "Status", "CriticalRating", 71);
      expectStat(values, "EnhanceFactors", "AttackPower", 83);
      need(List.of().equals(values.get("IdentifiedOptions")), "no nested identified-option proof");
      need("".equals(values.get("PrimaryJewelId")) && "".equals(values.get("SecondaryJewelId")),
          "fixture has no persisted gems");
      return new Snapshot(entry.id(), row.getLong(1), wire);
    }
  }

  private static void expectOrderedStatus(Map<String, Object> value) {
    var keys = new java.util.ArrayList<String>();
    for (Object item : (List<?>) value.get("Status")) {
      if (item instanceof Map<?, ?> stat && stat.get("Key") instanceof String key) {
        keys.add(key);
      }
    }
    need(keys.size() >= 2 && keys.equals(keys.stream().sorted().toList()),
        "Apple::Item.Status must use a stable key order before encoding");
  }

  private static void expectStat(Map<String, Object> value, String field, String key, float wanted) {
    List<?> stats = (List<?>) value.get(field);
    for (Object item : stats) {
      if (item instanceof Map<?, ?> stat && key.equals(stat.get("Key"))) {
        need(((Number) stat.get("Value")).floatValue() == wanted, "projected stat " + key);
        return;
      }
    }
    throw new AssertionError("stat missing: " + key);
  }

  private static void exercise(GameContext game, long owner, Snapshot before) throws Exception {
    var ch = new EmbeddedChannel();
    try {
      var role = game.characters().findByLoginAndName(ACCOUNT, ROLE);
      var s = new Session("sale-proof", ch, Stage.GAME);
      s.account(ACCOUNT);
      s.accountId(role.accountId());
      s.selectCharacter(role);
      s.playerSerial(Math.toIntExact(owner));
      s.currentStage("Ep01Village01");
      s.combatSector("Sector01");
      s.villageEntry(true);
      s.combatPlayerHp(100);
      for (var p : new StageBusinessFrames(game).fixedNpcs(s)) {
        game.sendPacket(s, p);
      }
      need(VENDOR.equals(s.visibleNpc(ItemHash.of(VENDOR))), "native town NPC from original village");
      drain(ch);
      var h = new GameHandler(game);
      h.onPacket(s, new Packet(0xBE87,
          new PacketWriter().u32(ItemHash.of(VENDOR)).u32(0).u32(5).u32(1).toByteArray()));
      var frames = drain(ch);
      need(frames.stream().noneMatch(p -> p.opcode() == 3695), "ordinary sale should succeed");
      var menu = frames.stream().filter(p -> p.opcode() == 0x1561).findFirst().orElseThrow();
      long price = inspectMenu(menu, before.wire);
      need(new BuyBackService(game.database()).list(owner, VENDOR).size() == 1, "sale receipt");
      need(stats(game, owner) == 0, "sold equipment stats removed from bag");
      h.onPacket(s, new Packet(0xBF00, new PacketWriter().u32(0).u32(0).toByteArray()));
      var reply = drain(ch);
      need(reply.stream().anyMatch(p -> p.opcode() == 0xBF00 && Arrays.equals(p.body(), new byte[8])),
          "ordinary native buy-back acknowledgment");
      verifyRestoredInventoryFrame(reply, before.wire);
      need(inspect(game, owner).same(before) && stats(game, owner) == 3, "round trip differs");
      System.out.printf("frames=BE87/1561/BF00 soldFee=%d committedBytesIdentical=true%n", price);
    } finally {
      ch.finishAndReleaseAll();
    }
  }

  private static void verifyRestoredInventoryFrame(List<Packet> frames, byte[] expected) {
    for (Packet frame : frames) {
      if (frame.opcode() != 0xED8C) {
        continue;
      }
      var fields = ActorInventoryNativeCodec.decode(0xED8C, frame.body()).values();
      Object item = fields.get("ItemInfo");
      if (item instanceof Map<?, ?> values) {
        var encoded = new java.util.LinkedHashMap<String, Object>();
        values.forEach((key, value) -> encoded.put((String) key, value));
        if (Arrays.equals(NativeItemCodec.encode(encoded), expected)) {
          return;
        }
      }
    }
    throw new AssertionError("restored inventory item absent from native published frames");
  }

  private static long inspectMenu(Packet menu, byte[] original) {
    var read = new PacketReader(menu.body());
    need(ACCOUNT.equals(QuestCodec.readString(read)) && ROLE.equals(QuestCodec.readString(read)), "menu owner");
    need(read.u16() == OpcodeHash.hash16("RebuyItems") && read.u16() == 14652 && read.u32() == 1, "menu");
    need(read.u16() == OpcodeHash.hash16("item_0")
        && read.u16() == OpcodeHash.hash16("Apple::PlayerInfo::RebuyInfo")
        && read.u16() == OpcodeHash.hash16("Item"), "menu identity");
    int start = read.position();
    var preview = NativeItemCodec.decodePrefix(menu.body(), start);
    need(Arrays.equals(original, Arrays.copyOfRange(menu.body(), start, preview.end())), "sale preview bytes");
    return new PacketReader(menu.body(), preview.end()).u32();
  }

  private static String hash(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }
}
