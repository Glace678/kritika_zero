// 【职责】核对普通库存动作、频道展示和纯数据编解码器扁平重构的完整字段与拒绝。
// 【输入输出】自造包体及全新SQLite频道目录，真实公开普通接口，输出可复核字节摘要。
// 【不变量】不执行登录、口令、授权或保护逻辑，不写库存或玩家库，不改模式。
// 【复核】原新两套生产类同一测试，普通字段/顺序与错误完全等价。
package org.jfzr.protocol;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.data.Database;

public final class OrdinaryDataCodecRegression {
  private OrdinaryDataCodecRegression() {}

  private static void require(boolean passed, String reason) {
    if (!passed) {
      throw new AssertionError(reason);
    }
  }

  private interface Attempt {
    void run() throws Exception;
  }

  private static void rejected(Attempt action) throws Exception {
    try {
      action.run();
      throw new AssertionError("Expected ordinary refusal");
    } catch (IllegalArgumentException | IllegalStateException | IndexOutOfBoundsException expected) {
      require(expected.getMessage() != null, "Missing refusal reason");
    }
  }

  private static void output(DataOutputStream out, byte[] bytes) throws Exception {
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] append(byte[] source, int extra) {
    return Arrays.copyOf(source, source.length + extra);
  }

  private static byte[] sort(int shuffle, List<InventoryActionCodec.Swap> swaps) {
    var writer = new PacketWriter().u32(3).u8(shuffle).u16(51319).u16(14652).u32(swaps.size());
    for (int index = 0; index < swaps.size(); index++) {
      var swap = swaps.get(index);
      writer.fieldTag("item_" + index).u16(45978).u16(swap.source()).u16(swap.target());
    }
    return writer.toByteArray();
  }

  private static void inventory(DataOutputStream out) throws Exception {
    var swaps = List.of(new InventoryActionCodec.Swap(1, 65535),
        new InventoryActionCodec.Swap(400, 0));
    for (var list : List.of(List.<InventoryActionCodec.Swap>of(), swaps)) {
      for (int shuffle : new int[]{0, 1}) {
        byte[] packet = sort(shuffle, list);
        var expected = new InventoryActionCodec.Sort(3, shuffle != 0, list);
        require(InventoryActionCodec.readSort(packet).equals(expected)
            && InventoryActionCodec.readSort(append(packet, 3)).equals(expected), "Exact sort order");
        output(out, InventoryActionCodec.sortResult(3, list, 0));
        rejected(() -> InventoryActionCodec.readSort(append(packet, 1)));
        rejected(() -> InventoryActionCodec.readSort(Arrays.copyOf(packet, 12)));
      }
    }
    rejected(() -> InventoryActionCodec.readSort(sort(2, swaps)));
    byte[] missing = sort(0, swaps);
    missing[5] = 0;
    rejected(() -> InventoryActionCodec.readSort(missing));
    byte[] wrongPair = sort(0, swaps);
    wrongPair[13] = 0;
    rejected(() -> InventoryActionCodec.readSort(wrongPair));
    var remove = new PacketWriter().bytes(RoleListBuilder.wstr("OwnedBag")).u16(23).u16(7).toByteArray();
    var expected = new InventoryActionCodec.Remove("OwnedBag", 23, 7);
    require(InventoryActionCodec.readRemove(remove).equals(expected)
        && InventoryActionCodec.readRemove(append(remove, 3)).equals(expected), "Exact removal fields");
    rejected(() -> InventoryActionCodec.readRemove(append(remove, 2)));
    byte[] invalid = remove.clone();
    invalid[invalid.length - 2] = 0;
    rejected(() -> InventoryActionCodec.readRemove(invalid));
    output(out, InventoryActionCodec.removeResult(1));
  }

  private static void setupChannels(Database db) throws Exception {
    try (var connection = db.open(); var sql = connection.createStatement()) {
      sql.execute("CREATE TABLE ChannelProperty(row_id INTEGER,Id TEXT,LevelRanges TEXT,RegionIds TEXT,"
          + "XpFactor TEXT,SwitchingVillageId TEXT,EnterLevel TEXT)");
      sql.execute("INSERT INTO ChannelProperty VALUES"
          + "(2,'OwnedA','(1,12)|(15,35)','R1|R2','1.25','OwnedVillage','15'),"
          + "(3,'OwnedA','BAD','BAD','9','Bad','99'),"
          + "(4,'OwnedB','','','0.75','OtherVillage',NULL)");
      sql.execute("CREATE TABLE login_channel(number INTEGER,id TEXT,title TEXT,enabled INTEGER,"
          + "capacity INTEGER,min_pvp_point INTEGER,max_pvp_point INTEGER,property_id TEXT,"
          + "crowded_low INTEGER,crowded_high INTEGER)");
      sql.execute("INSERT INTO login_channel VALUES"
          + "(2,'Two','Two',1,100,3,7,'OwnedA',15,30),"
          + "(1,'One','One',1,80,0,5,'OwnedA',5,20),"
          + "(3,'Three','Three',0,60,0,1,'OwnedB',2,10)");
    }
  }

  private static void lobby(Path file, DataOutputStream out) throws Exception {
    require(!Files.exists(file), "Fresh synthetic static channel catalogue");
    try (var db = new Database(file.toString())) {
      setupChannels(db);
      var property = LobbyChannelViews.channelProperty(db, "OwnedA");
      require(property.equals(new LoginProtocolCodec.ChannelProperty("OwnedA",
          List.of(new LoginProtocolCodec.Int2(1, 12), new LoginProtocolCodec.Int2(15, 35)),
          List.of("R1", "R2"), 1.25f, "OwnedVillage", 15)), "First static source and order");
      require(LobbyChannelViews.parseLevelRanges(" (1,2)|| (-3, 4) | ").equals(
          List.of(new LoginProtocolCodec.Int2(1, 2), new LoginProtocolCodec.Int2(-3, 4))),
          "Existing delimiter and signed values");
      rejected(() -> LobbyChannelViews.parseLevelRanges("(1,2,3)"));
      rejected(() -> LobbyChannelViews.channelProperty(db, "Absent"));
      var count = new AtomicInteger();
      Packet list = LobbyChannelViews.channelList(db, () -> {
        count.incrementAndGet();
        return 17;
      });
      require(list.opcode() == 32267 && count.get() == 1, "One real channel snapshot");
      output(out, list.body());
      try (var connection = db.open(); var sql = connection.createStatement()) {
        sql.execute("DELETE FROM login_channel");
      }
      rejected(() -> LobbyChannelViews.channelList(db, () -> 17));
    }
  }

  private static Object scalarValue(String type, boolean high) {
    return switch (type) {
      case "wstring" -> high ? "自有普通数据" : "";
      case "bool" -> high;
      case "u8" -> high ? 255L : 0L;
      case "i8" -> high ? 127L : -128L;
      case "u16" -> high ? 65535L : 0L;
      case "i16" -> high ? 32767L : -32768L;
      case "u32" -> high ? 4294967295L : 0L;
      case "i32" -> high ? 2147483647L : -2147483648L;
      case "i64", "u64", "date_time" -> high ? 1234567890123L : 0L;
      case "f32" -> high ? 3.25f : -0.0f;
      case "f64" -> high ? 17.125 : -0.0;
      case "vec2f" -> List.of(1.25f, -7.5f);
      case "vec3f" -> List.of(1.25f, -7.5f, 19.75f);
      default -> throw new AssertionError("Unexpected declared ordinary scalar type: " + type);
    };
  }

  private static boolean ordinaryScalar(String name) {
    return List.of("StageSystem::", "QuestSystem::", "GuildSystem::", "DailyTodoSystem::",
        "EventSystem::", "PartySystem::", "RankSystem::", "BuffSystem::", "StatusSystem::",
        "TutorialSystem::", "ActorSystem::", "ShopSystem::RepairResult")
        .stream().anyMatch(name::contains);
  }

  private static void scalar(DataOutputStream out) throws Exception {
    int count = 0;
    for (var schema : NativeScalarCodec.schemas().values()) {
      if (!ordinaryScalar(schema.nativeClass())) {
        continue;
      }
      count++;
      for (boolean high : new boolean[]{false, true}) {
        var values = new LinkedHashMap<String, Object>();
        for (var field : schema.fields()) {
          values.put(field.name(), scalarValue(field.type(), high));
        }
        Packet packet = NativeScalarCodec.encode(schema.opcode(), values);
        var decoded = NativeScalarCodec.decode(packet);
        require(Arrays.equals(packet.body(), NativeScalarCodec.encode(schema.opcode(), decoded).body()),
            "Exact ordinary scalar readback");
        out.writeInt(schema.opcode());
        output(out, packet.body());
        rejected(() -> NativeScalarCodec.decode(new Packet(packet.opcode(), append(packet.body(), 1))));
        if (packet.body().length > 0) {
          rejected(() -> NativeScalarCodec.decode(new Packet(packet.opcode(),
              Arrays.copyOf(packet.body(), packet.body().length - 1))));
        }
      }
    }
    require(count >= 20, "Ordinary registered scalar coverage");
    System.out.println("ORDINARY_SCALAR_LAYOUTS " + count);
  }

  private static Map<String, Object> richStructured(int opcode) {
    return switch (opcode) {
      case 39432 -> Map.of("SectorId", "OwnedSector", "TimeStamp", 12345L, "ActorSerial", 43L,
          "Position", Map.of("x", 1.25f, "y", -7.5f, "z", 9.75f), "StageHashByParallelMaze", 31L);
      case 54262 -> Map.of("PlayerId", "Owned", "EnabledSectorIds",
          List.of(Map.of("Value", "First"), Map.of("Value", "Second")));
      case 15742 -> Map.of("QuestsOnNoticeList", List.of(Map.of("Value", "QuestOne")));
      case 8730 -> Map.of("ActorSerial", 21L, "StatusBundle",
          List.of(Map.of("Key", 3L, "Value", 91.125), Map.of("Key", 9L, "Value", -0.125)));
      case 25271 -> Map.of("PlayerId", "Owned", "InventoryTab",
          List.of(Map.of("Key", 1L, "Value", 2.25f)), "EquipTab", List.of());
      case 36990 -> Map.of("StageHash", 123L, "Difficulty", 1L, "Type", 3L, "IsRemoved", 0L);
      case 7263 -> Map.of("Miscs", List.of(Map.of("Key", "Outer", "Value",
          List.of(Map.of("Key", "Inner", "Value", -7L)))));
      default -> NativeStructuredCodec.absentState(opcode);
    };
  }

  private static void structuredOne(int opcode, Map<String, Object> values, DataOutputStream out)
      throws Exception {
    byte[] packet = NativeStructuredCodec.encode(opcode, values);
    var decoded = NativeStructuredCodec.decode(opcode, packet);
    require(Arrays.equals(packet, NativeStructuredCodec.encode(opcode, decoded.values())),
        "Exact ordinary structured readback");
    out.writeInt(opcode);
    output(out, packet);
    rejected(() -> NativeStructuredCodec.decode(opcode, append(packet, 1)));
    if (packet.length > 0) {
      rejected(() -> NativeStructuredCodec.decode(opcode, Arrays.copyOf(packet, packet.length - 1)));
    }
  }

  private static void structured(DataOutputStream out) throws Exception {
    int[] opcodes = {39432, 54262, 15742, 8730, 25271, 36990, 7263, 55338, 2300, 11111, 12378,
        5389, 47998, 53314, 25570, 59621, 20597, 55983};
    for (int opcode : opcodes) {
      require(NativeStructuredCodec.opcodes().contains(opcode), "Registered ordinary schema");
      structuredOne(opcode, NativeStructuredCodec.absentState(opcode), out);
      structuredOne(opcode, richStructured(opcode), out);
    }
    rejected(() -> NativeStructuredCodec.absentState(-1));
    rejected(() -> NativeStructuredCodec.encode(39432, Map.of()));
    System.out.println("ORDINARY_STRUCTURED_LAYOUTS " + opcodes.length);
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]).toAbsolutePath().normalize();
    require(file.getFileName().toString().equals("owned-channel-fixture.sqlite"), "Owned file name");
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
      inventory(out);
      lobby(file, out);
      scalar(out);
      structured(out);
    }
    System.out.println("ORDINARY_DATA_CODECS_SHA " + HexFormat.of().formatHex(digest.digest()));
  }
}
