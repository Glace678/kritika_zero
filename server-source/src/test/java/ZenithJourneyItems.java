// 【模块职责】在本服回环测试中独立解析任务实际下发的背包变化，区分实例主键和物品内部序号。
// 【上游入口与下游输出】标准输入逐行读取 0xED8C 合成角色回包，输出精确字段，供 Python 与 SQLite 逐项比对。
// 【线程模型与不变量】单线程，严格限制帧数量和长度，解码必须消费完整载荷并可逐字节重编码。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改字段时同步修改 zenith_native_journey 的库存投影，不允许忽略任何额外回包。
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.jfzr.protocol.ActorInventoryNativeCodec;

public final class ZenithJourneyItems {
  private static final int ACQUIRED = 0xED8C;

  private ZenithJourneyItems() {}

  public static void main(String[] args) throws Exception {
    try (var lines = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII))) {
      int count = 0;
      String line;
      while ((line = lines.readLine()) != null) {
        if (++count > 32 || line.isBlank() || line.length() > 131058) {
          throw new IllegalArgumentException("Unexpected inventory frame in local fixture");
        }
        decode(HexFormat.of().parseHex(line));
      }
    }
  }

  private static long number(Map<?, ?> fields, String key) {
    return ((Number) fields.get(key)).longValue();
  }

  private static void decode(byte[] bytes) {
    var fields = ActorInventoryNativeCodec.decode(ACQUIRED, bytes).values();
    var item = (Map<?, ?>) fields.get("ItemInfo");
    if (number(fields, "ChangeReason") != 1) {
      throw new IllegalArgumentException("Not a quest acquisition");
    }
    if (!Arrays.equals(bytes, ActorInventoryNativeCodec.encode(ACQUIRED, fields))) {
      throw new IllegalArgumentException("Inventory record did not round trip");
    }
    System.out.printf("%d %d %d %d %d %d%n", number(item, "Serial"), number(item, "ItemHash"),
        number(item, "StackCount"), number(fields, "DeltaStackCount"),
        number(fields, "TabIndex"), number(fields, "SlotIndex"));
  }
}
