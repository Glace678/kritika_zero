// 【模块职责】按上行编号索引既有终局线格式。
// 【上游入口与下游输出】Phase9GameplayRouter → 既有逐字段读取器。
// 【线程模型与不变量】同一结构由有序清单和原始整型数组共享；运行时无编号装箱。
// 【安全修改指南（供人类与轻量 AI 阅读）】禁止改包长或字段顺序，回归全部终局兼容开关。
package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Compact C2S field dictionary transcribed from the owner's tier2 v2 layouts. Counts are bounded
 * before allocation; typed containers follow Phase8EconomyCodec. I=int32, L=int64, H=uint16,
 * B=flag, W=terminated wide, S=counted narrow.
 */
public final class Phase9Wire {
  private Phase9Wire() {}

  public record Shape(int opcode, String system, String name, String format, int response) {}

  private static final Map<Integer, Shape> INDEX = new LinkedHashMap<>();

  private static final Shape[] BY_OPCODE = new Shape[1 << 16];

  private static void add(int op, String system, String name, String format, int response) {
    Shape shape = new Shape(op, system, name, format, response);
    if (INDEX.put(op, shape) != null) {
      throw new IllegalStateException("duplicate P9 opcode");
    }
    BY_OPCODE[op] = shape;
  }

  static {
    add(0x544F, "Collection", "CardLevelUp", "WI", 0xEFE9);
    add(0xE292, "Collection", "ChangeAppearance", "B", 0x7E74);
    add(0x70F6, "Collection", "CheckAppearanceChangeSlotExpired", "", 0x3E7F);
    add(0x24FC, "Collection", "CombineSoul", "M", 0xE795);
    add(0x1CDC, "Collection", "DecisionAllCard", "I", 0xEBB3);
    add(0x9077, "Collection", "DecisionCard", "L", 0x59CC);
    add(0xF3B8, "Collection", "DisassembleAllCard", "I", 0x9E36);
    add(0x9510, "Collection", "DisassembleCard", "WI", 0x7D12);
    add(0x3913, "Collection", "DisassembleSoul", "O", 0xF340);
    add(0x2267, "Collection", "EnhanceCrestItem", "TW", 0x6AE5);
    add(0x0BA8, "Collection", "EnhanceSoul", "L", 0xE932);
    add(0x4C4B, "Collection", "EquipSoul", "L", 0x1AD1);
    add(0xAA10, "Collection", "GrowthCrest", "WII", 0x1AA4);
    add(0x70E6, "Collection", "GrowthResetCrest", "W", 0xAD16);
    add(0x632F, "Collection", "IdentifySoul", "OB", 0xF460);
    add(0x7151, "Collection", "MakeCard", "WI", 0x1DF1);
    add(0xB7E4, "Collection", "MakeCrestItem", "WIWI", 0x2F0B);
    add(0x135B, "Collection", "MakeRandomCard", "WI", 0x9888);
    add(0x12A6, "Collection", "MarkingItemCollection", "WB", 0x16D2);
    add(0xB5E2, "Collection", "RedrawCard", "L", 0xC5C5);
    add(0xE9F1, "Collection", "RegisterAppearanceChangeSlot", "WI", 0x73DA);
    add(0x31E4, "Collection", "RegisterAppearanceChangeSlotByUseItem", "I", 0xE5EA);
    add(0xE990, "Collection", "RegisterItemCollection", "WWWWII", 0x39E2);
    add(0x38E8, "Collection", "RequestNpcSummonCollectionReward", "BW", 0xCBDD);
    add(0x9D6A, "Collection", "UnequipSoul", "L", 0x1460);
    add(0x9631, "Collection", "UseAppearanceChangeItem", "I", 0xC085);
    add(0x4FBB, "Collection", "UseCardItem", "II", 0x6FF0);
    add(0x5B01, "Collection", "UseCrestItem", "I", 0x7B99);
    add(0x4496, "Collection", "UseSoulStone", "II", 0xD47C);
    add(0x402B, "Fishing", "CancelFishing", "", 0x4F35);
    add(0xCB98, "Fishing", "CancelPrepareFishing", "", 0x5D21);
    add(0x1893, "Fishing", "CatchingFish", "", 0x92AD);
    add(0x5A69, "Fishing", "PrepareFishing", "", 0x99D6);
    add(0x3C1B, "Fishing", "StartFishing", "XIB", 0x7899);
    add(0xD652, "Force", "ActiveCube", "IIB", 0x1306);
    add(0x1192, "Force", "ChangeForce", "II", 0xE3FD);
    add(0x389B, "Force", "EnhanceTolerance", "I", 0xAE3A);
    add(0xE6AA, "Force", "SaveForce", "I", 0x0000);
    add(0x1259, "Force", "UnlockForce", "I", 0xA342);
    add(0x3356, "Market", "BuyProduct", "LH", 0x5380);
    add(0x7373, "Market", "RegisterProduct", "SIILII", 0x2887);
    add(0xB1CA, "Market", "RequestBuyProductInfo", "L", 0x2FAA);
    add(0x3894, "Market", "RequestMyProductList", "", 0x930F);
    add(0x5D37, "Market", "RequestProductInfo", "II", 0x6D87);
    add(0x4498, "Market", "RequestProductList", "IISIIIIISIAB", 0x004F);
    add(0x9E6C, "Market", "UnregisterProduct", "L", 0xE8AD);
    add(0x54C1, "Petition", "CompletePetExplore", "IP", 0x9FD5);
    add(0xDF8A, "Petition", "DeletePetStorage", "LB", 0x911E);
    add(0xCCEF, "Petition", "ExplorePet", "IIB", 0x9FD5);
    add(0xC50F, "Petition", "RequestSendPetition", "WWI", 0x48CE);
    add(0xFCA0, "Plant", "GetCollectionReward", "I", 0xBBD2);
    add(0xB4D4, "Plant", "GiveFood", "FI", 0xAC03);
    add(0x4C03, "Plant", "RecieveReward", "I", 0x044B);
    add(0xC84E, "Plant", "Remove", "I", 0x4D7B);
    add(0xF077, "Plant", "Revive", "III", 0xB928);
    add(0x848B, "Plant", "SummonObject", "W", 0x9EDB);
    add(0x0C24, "Plant", "UnsummonObject", "I", 0x0000);
  }

  public static Collection<Shape> shapes() {
    return List.copyOf(INDEX.values());
  }

  public static boolean supports(int op) {
    return op >= 0 && op < BY_OPCODE.length && BY_OPCODE[op] != null;
  }

  public record Trace(int tab, int slot, int count) {}

  public record Request(Shape shape, List<Object> fields) {
    public int i(int n) {
      return (Integer) fields.get(n);
    }

    public long oid(int n) {
      return (Long) fields.get(n);
    }

    public String text(int n) {
      return (String) fields.get(n);
    }

    @SuppressWarnings("unchecked")
    public <T> List<T> list(int n) {
      return (List<T>) fields.get(n);
    }

    @SuppressWarnings("unchecked")
    public <K, V> Map<K, V> map(int n) {
      return (Map<K, V>) fields.get(n);
    }
  }

  private static void valid(boolean b) {
    if (!b) {
      throw new IllegalArgumentException("invalid Tier2 wire field");
    }
  }

  public static Request decode(Packet packet) {
    return parse(packet.opcode(), NativeRequestEnvelope.payload(packet, 0, 16384));
  }

  public static Shape resolveSpec(int op, byte[] body) {
    if (!supports(op)) {
      return null;
    }
    if (op == 0x4498 && body != null && body.length == 8) {
      return BY_OPCODE[0x4496];
    }
    return BY_OPCODE[op];
  }

  public static Request parse(int op, byte[] bytes) {
    valid(bytes != null && bytes.length <= 16384);
    Shape shape = resolveSpec(op, bytes);
    valid(shape != null);
    var packetReader = new PacketReader(bytes);
    var fields = new ArrayList<Object>();
    try {
      for (char c : shape.format.toCharArray()) {
        switch (c) {
          case 'I' -> fields.add((int) packetReader.u32());
          case 'L' -> fields.add(packetReader.u64());
          case 'H' -> fields.add(packetReader.u16());
          case 'B' -> {
            int b = packetReader.u8();
            valid(b <= 1);
            fields.add(b);
          }
          case 'W' -> fields.add(QuestCodec.readString(packetReader));
          case 'S' -> {
            int n = packetReader.u16();
            valid(n <= 1024 && n <= packetReader.remaining());
            var currentText = new String(packetReader.bytes(n), StandardCharsets.UTF_8);
            valid(currentText.indexOf(0) < 0 && !currentText.contains("\ufffd"));
            fields.add(currentText);
          }
          default -> fields.add(container(packetReader, c));
        }
      }
    } catch (IndexOutOfBoundsException indexOutOfBoundsException) {
      throw new IllegalArgumentException("truncated Tier2 packet", indexOutOfBoundsException);
    }
    valid(packetReader.remaining() == 0);
    return new Request(shape, List.copyOf(fields));
  }

  private static String tag(char c) {
    return switch (c) {
      case 'O', 'M' -> "OidSouls";
      case 'T' -> "TraceInfos";
      case 'F' -> "FoodItemInfos";
      case 'A' -> "OptionList";
      case 'P' -> "Slots";
      case 'X' -> "BaitSlotIndex";
      default -> throw new IllegalArgumentException();
    };
  }

  private static int containerType(char c) {
    return "MAP".indexOf(c) >= 0 ? Phase8EconomyCodec.MAP_TAG : Phase8EconomyCodec.ARRAY_TAG;
  }

  private static String traceType(char c) {
    return "Apple::Protocol::ToServer::"
        + (c == 'T'
            ? "CollectionSystem::EnhanceCrestItem::TraceInfo"
            : "PlantSystem::GiveFood::FoodItemInfo");
  }

  private static int count(PacketReader packetReader, String name, int type) {
    valid(packetReader.u16() == OpcodeHash.hash16(name) && packetReader.u16() == type);
    long n = packetReader.u32();
    valid(n <= 64);
    return (int) n;
  }

  private static List<Long> ids(PacketReader packetReader, int n) {
    var set = new LinkedHashSet<Long>();
    for (int i = 0; i < n; i++) {
      long v = packetReader.u64();
      valid(v > 0 && set.add(v));
    }
    return List.copyOf(set);
  }

  private static Object container(PacketReader packetReader, char c) {
    int n = count(packetReader, tag(c), containerType(c));
    if (c == 'O') {
      return ids(packetReader, n);
    }

    if (c == 'X') {
      var slots = new LinkedHashSet<Integer>();
      for (int i = 0; i < n; i++) {
        int s = (int) packetReader.u32();
        valid(s >= 0 && slots.add(s));
      }
      return List.copyOf(slots);
    }
    if (c == 'F' || c == 'T') {
      var items = new ArrayList<Trace>();
      for (int i = 0; i < n; i++) {
        valid(
            packetReader.u16() == OpcodeHash.hash16("item_" + i)
                && packetReader.u16() == OpcodeHash.hash16(traceType(c)));
        var trace =
            new Trace((int) packetReader.u32(), (int) packetReader.u32(), (int) packetReader.u32());
        valid(trace.tab >= 0 && trace.slot >= 0 && trace.count > 0 && trace.count <= 9999);
        items.add(trace);
      }
      return List.copyOf(items);
    }
    var map = new LinkedHashMap<Object, Object>();
    for (int i = 0; i < n; i++) {
      if (c == 'A') {
        String string = QuestCodec.readString(packetReader);
        float v = Float.intBitsToFloat((int) packetReader.u32());
        valid(Float.isFinite(v) && map.put(string, v) == null);
      } else {
        int k = (int) packetReader.u32();
        Object value =
            c == 'P'
                ? (int) packetReader.u32()
                : ids(
                    packetReader,
                    count(packetReader, "item_second_" + i, Phase8EconomyCodec.ARRAY_TAG));
        valid(map.put(k, value) == null);
      }
    }
    return Collections.unmodifiableMap(map);
  }

  public static PacketWriter wide(PacketWriter out, String wideKey) {
    valid(wideKey.length() < 512 && wideKey.indexOf(0) < 0);
    return out.u16(wideKey.length() + 1).bytes(wideKey.getBytes(StandardCharsets.UTF_16LE)).u16(0);
  }

  public static byte[] encode(Request req) {
    var packetWriter = new PacketWriter();
    int i = 0;
    for (char c : req.shape.format.toCharArray()) {
      switch (c) {
        case 'I' -> packetWriter.u32(req.i(i));
        case 'H' -> packetWriter.u16(req.i(i));
        case 'B' -> packetWriter.u8(req.i(i));
        case 'L' -> packetWriter.u64(req.oid(i));
        case 'W' -> wide(packetWriter, req.text(i));
        case 'S' -> packetWriter.lenPrefixedUtf8(req.text(i));
        default -> writeContainer(packetWriter, c, req, i);
      }
      i++;
    }
    byte[] buf = packetWriter.toByteArray();
    valid(parse(req.shape.opcode, buf).equals(req));
    return buf;
  }

  private static void writeContainer(PacketWriter packetWriter, char c, Request req, int i) {
    packetWriter.fieldTag(tag(c)).u16(containerType(c));
    if ("MAP".indexOf(c) >= 0) {
      var pairs = req.map(i);
      packetWriter.u32(pairs.size());
      int index = 0;
      for (var entry : pairs.entrySet()) {
        if (c == 'A') {
          wide(packetWriter, (String) entry.getKey()).f32((Float) entry.getValue());
          continue;
        }
        packetWriter.u32((Integer) entry.getKey());
        if (c == 'P') {
          packetWriter.u32((Integer) entry.getValue());
        } else {
          List<?> entries = (List<?>) entry.getValue();
          packetWriter
              .fieldTag("item_second_" + index++)
              .u16(Phase8EconomyCodec.ARRAY_TAG)
              .u32(entries.size());
          for (Object id : entries) {
            packetWriter.u64((Long) id);
          }
        }
      }
    } else {
      var list = req.list(i);
      packetWriter.u32(list.size());
      int j = 0;
      for (Object obj : list) {
        if (c == 'X') {
          packetWriter.u32((Integer) obj);
        } else if (c == 'O') {
          packetWriter.u64((Long) obj);
        } else {
          Trace trace = (Trace) obj;
          packetWriter
              .fieldTag("item_" + j++)
              .fieldTag(traceType(c))
              .u32(trace.tab)
              .u32(trace.slot)
              .u32(trace.count);
        }
      }
    }
  }
}
