// 【模块职责】从登记的中国区原表读取召出距离、退场距离、冷却以及可展示的精确植物 ID。
// 【上下游】仅接受有权的 Resource 目录和两份独立原字节摘要；供既有家园显示路径读取。
// 【不变量】目录不拥有玩家、植物或钱；没有原表时不凭估值宣布冷却与场景距离。
// 【修改指南】原表的 Plnat 拼写不纠正；不能从显示距离、收藏或复活价格推断所有权。
package org.jfzr.feature;

import static org.jfzr.feature.StockLifeXml.*;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;
import org.w3c.dom.Element;

public final class StockGardenDisplayRules {
  public static final String DIGESTS = "kritika.phase18.plantDisplayDigests";

  public record Rules(
      Set<String> ids,
      long summonCooldownMs,
      double summonDistance,
      double hideDistance,
      int freeSlots,
      int premiumSlots) {
    public boolean beyondDisplayRange(double distance) {
      if (!Double.isFinite(distance) || distance < 0) {
        throw new IllegalArgumentException("finite nonnegative scene distance required");
      }
      return distance > hideDistance;
    }
  }

  private record Cache(Path root, String digests, Rules rules) {}

  private static Cache current;

  private StockGardenDisplayRules() {}

  static synchronized Rules selected(String root) {
    String hashes = System.getProperty(DIGESTS, "");
    if (hashes.isEmpty()) {
      return null;
    }
    Path base = Path.of(root).toAbsolutePath().normalize();
    if (current != null && current.root().equals(base) && current.digests().equals(hashes)) {
      return current.rules();
    }
    String[] pair = hashes.split(":", -1);
    if (pair.length != 2) {
      throw new IllegalArgumentException("use registry:plant SHA-256 digests");
    }
    try {
      Rules rules = load(base, pair[0], pair[1]);
      current = new Cache(base, hashes, rules);
      return rules;
    } catch (Exception e) {
      throw new IllegalArgumentException("explicit original plant table unavailable", e);
    }
  }

  private static BigDecimal number(Element e, String k) {
    String raw = field(e, k).strip();
    if (raw.endsWith("f")) {
      raw = raw.substring(0, raw.length() - 1);
    }
    return new BigDecimal(raw);
  }

  public static Rules load(Path resources, String registrySha, String tableSha) throws Exception {
    Path db = resources.resolve("Common/Database");
    Element reg = child(child(read(db, REG, registrySha), "DatabaseList"), "PlantInfoPath");
    if (!"resource".equals(reg.getAttribute("type"))
        || !"/Database/PlantInfo_CN.xml".equals(reg.getAttribute("value"))) {
      throw new IllegalArgumentException("no canonical registered CN plant table");
    }
    Element p = child(read(db, PLANT, tableSha), "PlantInfo");
    Set<String> ids = new LinkedHashSet<>();
    for (Element row : children(child(p, "Objects"), "item")) {
      if (!ids.add(field(row, "Id"))) {
        throw new IllegalArgumentException("duplicate stock plant");
      }
    }
    long ms = number(p, "SummonCoolTimeSeconds").movePointRight(3).longValueExact();
    double near = number(p, "DistanceFromPlayerToSummonedObject").doubleValue();
    double far = number(p, "DistanceToUnsummonObject").doubleValue();
    if (ids.isEmpty() || ms < 0 || !Double.isFinite(far) || !(near >= 0 && far >= near)) {
      throw new IllegalArgumentException("invalid stock scene distances or time");
    }
    return new Rules(
        Set.copyOf(ids),
        ms,
        near,
        far,
        number(p, "FreeSlotMaxCount").intValueExact(),
        number(p, "PremiumSlotMaxCount").intValueExact());
  }
}
