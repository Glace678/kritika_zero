import java.nio.*;
import java.nio.charset.StandardCharsets;

/** Independent local reader; no server codecs, protocol constants or opcode hash imports. */
final class Phase9BinaryVerifier {
  private final ByteBuffer b;

  private Phase9BinaryVerifier(byte[] data) {
    b = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
  }

  private static void ok(boolean v) {
    if (!v) {
      throw new AssertionError("invalid reply");
    }
  }

  private int i() {
    return b.getInt();
  }

  private long l() {
    return b.getLong();
  }

  private float f() {
    float v = b.getFloat();
    ok(Float.isFinite(v));
    return v;
  }

  private int flag() {
    int n = b.get() & 255;
    ok(n <= 1);
    return n;
  }

  private int h() {
    return b.getShort() & 65535;
  }

  private String wide() {
    int n = h();
    ok(n > 0 && n < 512);
    var buffer = new byte[(n - 1) * 2];
    b.get(buffer);
    ok(h() == 0);
    return new String(buffer, StandardCharsets.UTF_16LE);
  }

  private void tag(String tagKey) {
    long v = 0;
    for (int n = 0; n < tagKey.length(); n++) {
      v = (v * 31 + tagKey.charAt(n) % 31) % 64_000_000;
    }

    int found = h();
    if (found != (v & 65535)) {
      throw new AssertionError(tagKey + " expected " + (v & 65535) + " got " + found);
    }
  }

  private void object(String objectKey, String type) {
    tag(objectKey);
    tag("Apple::" + type);
  }

  private int count(String key, boolean map) {
    tag(key);
    ok(h() == (map ? 52878 : 14652));
    int size = i();
    ok(size >= 0 && size <= 256);
    return size;
  }

  private void date(String key) {
    object(key, "DateTime");
    l();
  }

  private void cards() {
    int n = count("Cards", true);
    ok(n > 0);
    for (int j = 0; j < n; j++) {
      ok(!wide().isEmpty());
      tag("item_second_" + j);
      tag("pair");
      ok(i() >= 0 && i() >= 0);
    }
  }

  private void redraw(String name) {
    int n = count(name, false);
    for (int j = 0; j < n; j++) {
      object("item_" + j, "RedrawCardCollectionCardInfo");
      ok(l() > 0);
      i();
      date("ExpirationTime");
      ok(i() >= 0);
    }
  }

  private void soul(String key) {
    object(key, "Soul");
    ok(i() != 0 && l() > 0 && l() == 1);
    ok(i() >= 0);
    ok(count("IdentifiedOptions", false) == 0);
    flag();
    flag();
  }

  private void souls(String name) {
    int n = count(name, false);
    ok(n > 0);
    for (int j = 0; j < n; j++) {
      soul("item_" + j);
    }
  }

  private void products() {
    date("CurrentServerDate");
    int n = count("Products", false);
    ok(n > 0);
    for (int j = 0; j < n; j++) {
      object("item_" + j, "MarketProductInfo");
      ok(l() != 0);
      ok(!wide().isEmpty());
      wide();
      String name = wide();
      i();
      i();
      ok(name.equals(wide()) && i() > 0);
      b.getFloat();
      i();
      i();
      wide();
      wide();
      wide();
      ok(count("EnchantIds", true) == 0);
      wide();
      flag();
      flag();
      flag();
      flag();
      flag();
      date("ExpirationTime");
      ok(l() > 0);
      date("ExpireDate");
      wide();
      wide();
      wide();
      ok(count("DyePartColors", true) == 0);
      i();
      ok(count("TalismanStatus", true) == 0);
      object("StarEngraveInfo", "Item::StarEngraveData");
      i();
      ok(count("Pieces", true) == 0);
    }
  }

  private void cubes() {
    int n = count("Infos", false);
    ok(n > 0 && n <= 5);
    for (int j = 0; j < n; j++) {
      object("item_" + j, "PowerOfChaosInfo");
      i();
      int m = count("Status", false);
      for (int k = 0; k < m; k++) {
        object("item_" + k, "CubeStatusInfo");
        i();
        wide();
        ok(Float.isFinite(b.getFloat()));
      }
    }
    int changed = i();
    ok(changed >= 0 && changed < n);
  }

  private void changes(String key) {
    int n = count(key, true);
    for (int j = 0; j < n; j++) {
      wide();
      ok(Float.isFinite(b.getFloat()));
    }
  }

  private void parse(int op) {
    if (op == 0x70F6) {
      flag();
      return;
    }
    if (op == 0x38E8) {
      wide();
    }

    if (op == 0xB1CA) {
      ok(l() != 0);
    }

    if (op == 0xCCEF || op == 0x54C1) {
      ok(i() == (op == 0xCCEF ? 0 : 1));
    }

    ok(i() == 0);
    if (!parseSouls(op) && !parseCards(op) && !parseProgression(op) && !parseTransactions(op)) {
      throw new AssertionError("missing decoder");
    }
  }

  private boolean parseSouls(int op) {
    switch (op) {
      case 0x24FC -> {
        ok(count("AddSouls", true) == 1);
        i();
        soul("item_second_0");
        souls("DeleteSouls");
      }
      case 0x3913 -> {
        souls("DeleteSouls");
        ok(i() > 0);
      }
      case 0x4496 -> souls("AddSouls");
      case 0x632F -> souls("IdentifiedSouls");
      case 0x4C4B, 0x9D6A -> soul("Soul");
      case 0x0BA8 -> {
        soul("Soul");
        ok(i() >= 0);
      }
      case 0x5B01, 0xB7E4, 0x70E6 -> ok(!wide().isEmpty());
      case 0x2267 -> {
        wide();
        ok(i() >= 1);
      }
      case 0xAA10 -> {
        wide();
        i();
        int m = i();
        ok(count("DetailGrowthRate", false) == m);
        while (m-- > 0) {
          i();
        }
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private boolean parseCards(int op) {
    switch (op) {
      case 0x544F -> cards();
      case 0x4FBB -> {
        cards();
        redraw("RedrawCardCollectionCards");
      }
      case 0xB5E2 -> redraw("Cards");
      case 0x9077 -> {
        l();
        cards();
      }
      case 0x1CDC -> {
        i();
        cards();
      }
      case 0x9510, 0xF3B8 -> {
        cards();
        i();
        i();
        i();
      }
      case 0x7151, 0x135B -> {
        cards();
        redraw("RedrawCardCollectionCards");
        i();
        i();
        i();
      }
      case 0xE292 -> {
        i();
        flag();
        i();
        wide();
        date("ExpireTime");
        date("CoolDownEndTime");
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private boolean parseProgression(int op) {
    switch (op) {
      case 0xE9F1 -> {
        i();
        wide();
        date("CoolDownEndTime");
      }
      case 0x31E4 -> {
        i();
        wide();
        date("ExpireTime");
        date("CoolDownEndTime");
      }
      case 0x9631 -> {
        i();
        wide();
      }
      case 0x12A6, 0x4C03 -> {
        flag();
        i();
      }
      case 0xE990, 0x389B -> {
        i();
        i();
      }
      case 0x848B -> ok(i() > 0);
      case 0x1259, 0xC84E, 0x5A69, 0xFCA0 -> i();
      case 0xD652 -> cubes();
      case 0x1192 -> {
        i();
        object("NewForce", "Force");
        changes("IncreaseStatuses");
        changes("TempIncreaseStatuses");
        flag();
      }
      case 0xCCEF, 0x54C1 -> {
        object("Info", "PetExplorationInfo");
        l();
        i();
        int tier = i();
        ok(op != 0xCCEF || tier > 0);
        date("CompleteTime");
        flag();
        ok(count("Rewards", false) == 0 && count("SpecialRewards", false) == 0);
      }
      case 0xDF8A -> {
        flag();
        ok(l() > 0);
      }
      case 0xC50F -> ok(b.getFloat() == 60);
      default -> {
        return false;
      }
    }
    return true;
  }

  private boolean parseTransactions(int op) {
    switch (op) {
      case 0x38E8, 0x402B, 0xCB98, 0xF077, 0x9E6C -> {}
      case 0xB4D4 -> {
        flag();
        flag();
      }
      case 0x3C1B -> {
        ok(f() >= 1.0f);
        ok(f() >= 0.0f);
        wide();
        ok(f() >= 0.0f);
        ok(f() >= 0.0f);
        ok(i() >= 0);
        ok(i() >= 0);
        flag();
      }
      case 0x1893 -> {
        ok(i() >= 0);
        ok(!wide().isEmpty());
        ok(flag() == 0);
        ok(f() >= 0.0f);
      }
      case 0x3356 -> date("BlockExpiration");
      case 0x7373 -> {
        date("BlockExpiration");
        i();
      }
      case 0x3894 -> products();
      case 0x4498 -> {
        ok(i() > 0);
        products();
      }
      case 0x5D37 -> {
        object("Product", "ProductStatistics");
        ok(b.getDouble() > 0 && i() > 0 && l() > 0 && b.getDouble() == 0 && l() == 0);
      }
      case 0xB1CA -> {
        object("Product", "BuyProductStatistics");
        ok(l() > 0 && i() > 0 && b.getDouble() > 0 && i() > 0 && b.getDouble() == 0 && l() == 0);
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  static boolean verify(int op, byte[] data) {
    var check = new Phase9BinaryVerifier(data);
    try {
      check.parse(op);
      return !check.b.hasRemaining();
    } catch (Throwable bad) {
      throw new AssertionError(
          String.format("reply to 0x%04X @%d / %d", op, check.b.position(), data.length), bad);
    }
  }
}
