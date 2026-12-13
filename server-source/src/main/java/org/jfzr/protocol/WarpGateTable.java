package org.jfzr.protocol;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.jfzr.data.dao.QuestRulesDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WarpGateTable {
  private static final Logger log = LoggerFactory.getLogger(WarpGateTable.class);
  private static volatile String RES_ROOT =
      org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final Map<String, WarpGateTable.SectorInfo> CACHE = new HashMap<>();
  private static final java.util.Set<String> PARSED = new java.util.HashSet<>();
  private static final Pattern CHAPTER = Pattern.compile("^(Ep[0-9]{2})(Stage[0-9][0-9A-Z])$");
  private static final double GATE_RADIUS_FACTOR =
      Double.parseDouble(System.getProperty("jfzr.warpGateRadiusFactor", "0.0"));
  private static final double GATE_MARGIN =
      Double.parseDouble(System.getProperty("jfzr.warpGateMargin", "4.0"));
  private static final double DEFAULT_RADIUS = 1.5;

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear();
      PARSED.clear();
    }
  }

  private WarpGateTable() {}

  public static synchronized WarpGateTable.SectorInfo sector(
      String sectorKey, String inputCenterY) {
    String currentText = sectorKey + "/" + inputCenterY;
    WarpGateTable.SectorInfo sectorInfo = CACHE.get(currentText);
    if (sectorInfo != null) {
      return sectorInfo;
    } else {
      WarpGateTable.SectorInfo currentSectorInfo = parse(sectorKey, inputCenterY);
      if (currentSectorInfo != null) {
        CACHE.put(currentText, currentSectorInfo);
      }

      return currentSectorInfo;
    }
  }

  public static float[] spawn(String spawnKey, String inputCenterY, String inputSpawnKey) {
    WarpGateTable.SectorInfo sectorInfo = sector(spawnKey, inputCenterY);
    if (sectorInfo == null) {
      return null;
    } else {
      double[] amounts = sectorInfo.gates.get(inputSpawnKey);
      if (amounts == null) {
        return null;
      } else {
        double[] currentAmounts = sectorInfo.dirs.get(inputSpawnKey);
        double amount = currentAmounts == null ? 0.0 : currentAmounts[0];
        double currentAmount = currentAmounts == null ? 0.0 : currentAmounts[1];
        Double doubleValue = sectorInfo.radius.get(inputSpawnKey);
        double localAmount =
            (doubleValue == null ? 1.5 : doubleValue) * GATE_RADIUS_FACTOR + GATE_MARGIN;
        double amount2 = amounts[0] + amount * localAmount;
        double amount3 = amounts[1] + currentAmount * localAmount;
        return new float[] {
          (float) amount2,
          (float) sectorInfo.centerY,
          (float) amount3,
          (float) amount,
          (float) currentAmount
        };
      }
    }
  }

  public static byte[] patchChangeSector(
      byte[] payload, int inputCenterY, float amount, float inputAmount, float localAmount) {
    if (payload != null && payload.length >= 8) {
      byte[] clone = (byte[]) payload.clone();
      int number = clone[0] & 255 | (clone[1] & 255) << 8;
      int currentNumber = 2 + number * 2 + 4;
      if (currentNumber + 20 > clone.length) {
        return clone;
      } else {
        writeU32(clone, currentNumber, inputCenterY);
        writeF32(clone, currentNumber + 4, amount);
        writeF32(clone, currentNumber + 8, inputAmount);
        writeF32(clone, currentNumber + 12, localAmount);
        return clone;
      }
    } else {
      return payload;
    }
  }

  private static void writeU32(byte[] payload, int inputCenterY, int offset) {
    payload[inputCenterY] = (byte) offset;
    payload[inputCenterY + 1] = (byte) (offset >>> 8);
    payload[inputCenterY + 2] = (byte) (offset >>> 16);
    payload[inputCenterY + 3] = (byte) (offset >>> 24);
  }

  private static void writeF32(byte[] payload, int inputCenterY, float amount) {
    writeU32(payload, inputCenterY, Float.floatToRawIntBits(amount));
  }

  private static SectorInfo parse(String stage, String sector) {
    var chapter = CHAPTER.matcher(stage);
    if (!chapter.matches() || PARSED.contains(stage)) {
      return null;
    }

    Path source =
        Path.of(
            RES_ROOT, "Common", "Database", "Stage", chapter.group(1), chapter.group(2) + ".xml");
    if (!Files.isRegularFile(source)) {
      return null;
    }

    try {
      // Read each typed sector and gate as a subtree. The old text windows could borrow
      // the NEXT gate's direction when native vectors contained a space after the comma.
      var items = QuestRulesDao.document(source).getElementsByTagName("item");
      Map<String, SectorInfo> found = new HashMap<>();
      for (int i = 0; i < items.getLength(); i++) {
        Element row = (Element) items.item(i);
        if (!"Apple::Sdb::Sector".equals(row.getAttribute("type"))) {
          continue;
        }

        Element id = direct(row, "Id"),
            center = direct(row, "SectorCenterPosition"),
            gates = direct(row, "WarpGates");
        if (id == null) {
          continue;
        }

        SectorInfo info = new SectorInfo(center == null ? 0 : vector(center, 3)[1]);
        readConfiguredGates(gates, info);
        found.put(stage + "/" + id.getAttribute("value"), info);
      }
      CACHE.putAll(found);
      PARSED.add(stage);
      return CACHE.get(stage + "/" + sector);
    } catch (Exception failure) {
      log.warn("[warp] Cannot read configured stage {}: {}", stage, failure.getMessage());
      return null;
    }
  }

  private static void readConfiguredGates(Element gates, SectorInfo info) {
    for (Node node = gates == null ? null : gates.getFirstChild();
        node != null;
        node = node.getNextSibling()) {
      if (!(node instanceof Element gate) || !"item".equals(gate.getTagName())) {
        continue;
      }

      Element name = direct(gate, "Id"),
          position = direct(gate, "Position"),
          direction = direct(gate, "Direction"),
          radius = direct(gate, "Radius");
      if (name == null || position == null) {
        continue;
      }

      String key = name.getAttribute("value");
      info.gates.put(key, vector(position, 2));
      if (direction != null) {
        double[] amounts = vector(direction, 3);
        info.dirs.put(key, new double[] {amounts[0], amounts[2]});
      }
      if (radius != null) {
        double r = Double.parseDouble(radius.getAttribute("value").trim());
        if (!Double.isFinite(r) || r < 0) {
          throw new IllegalArgumentException("invalid gate radius");
        }

        info.radius.put(key, r);
      }
    }
  }

  private static Element direct(Element parent, String tag) {
    for (Node currentNode = parent.getFirstChild();
        currentNode != null;
        currentNode = currentNode.getNextSibling()) {
      if (currentNode instanceof Element element && tag.equals(element.getTagName())) {
        return element;
      }
    }

    return null;
  }

  private static double[] vector(Element element, int dimensions) {
    String currentText = element.getAttribute("value").trim();
    if (!currentText.startsWith("(") || !currentText.endsWith(")")) {
      throw new IllegalArgumentException("invalid gate vector");
    }

    String[] parts = currentText.substring(1, currentText.length() - 1).split(",", -1);
    if (parts.length != dimensions) {
      throw new IllegalArgumentException("invalid gate vector length");
    }

    double[] result = new double[dimensions];
    for (int i = 0; i < dimensions; i++) {
      result[i] = Double.parseDouble(parts[i].trim());
      if (!Double.isFinite(result[i])) {
        throw new IllegalArgumentException("nonfinite gate coordinate");
      }
    }
    return result;
  }

  public static final class SectorInfo {
    public final double centerY;
    public final Map<String, double[]> gates = new HashMap<>();
    public final Map<String, double[]> dirs = new HashMap<>();
    public final Map<String, Double> radius = new HashMap<>();

    SectorInfo(double inputCenterY) {
      this.centerY = inputCenterY;
    }
  }
}
