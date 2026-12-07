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
  private static volatile String RES_ROOT = org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final Map<String, WarpGateTable.SectorInfo> CACHE = new HashMap<>();
  private static final java.util.Set<String> PARSED = new java.util.HashSet<>();
  private static final Pattern CHAPTER = Pattern.compile("^(Ep[0-9]{2})(Stage[0-9][0-9A-Z])$");
  private static final double GATE_RADIUS_FACTOR = Double.parseDouble(System.getProperty("jfzr.warpGateRadiusFactor", "0.0"));
  private static final double GATE_MARGIN = Double.parseDouble(System.getProperty("jfzr.warpGateMargin", "4.0"));
  private static final double DEFAULT_RADIUS = 1.5;

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear(); PARSED.clear();
    }
  }

  private WarpGateTable() {
  }

  public static synchronized WarpGateTable.SectorInfo sector(String var0, String var1) {
    String var2 = var0 + "/" + var1;
    WarpGateTable.SectorInfo var3 = CACHE.get(var2);
    if (var3 != null) {
      return var3;
    } else {
      WarpGateTable.SectorInfo var4 = parse(var0, var1);
      if (var4 != null) {
        CACHE.put(var2, var4);
      }

      return var4;
    }
  }

  public static float[] spawn(String var0, String var1, String var2) {
    WarpGateTable.SectorInfo var3 = sector(var0, var1);
    if (var3 == null) {
      return null;
    } else {
      double[] var4 = var3.gates.get(var2);
      if (var4 == null) {
        return null;
      } else {
        double[] var5 = var3.dirs.get(var2);
        double var6 = var5 == null ? 0.0 : var5[0];
        double var8 = var5 == null ? 0.0 : var5[1];
        Double var10 = var3.radius.get(var2);
        double var11 = (var10 == null ? 1.5 : var10) * GATE_RADIUS_FACTOR + GATE_MARGIN;
        double var13 = var4[0] + var6 * var11;
        double var15 = var4[1] + var8 * var11;
        return new float[]{(float)var13, (float)var3.centerY, (float)var15, (float)var6, (float)var8};
      }
    }
  }

  public static byte[] patchChangeSector(byte[] var0, int var1, float var2, float var3, float var4) {
    if (var0 != null && var0.length >= 8) {
      byte[] var5 = (byte[])var0.clone();
      int var6 = var5[0] & 255 | (var5[1] & 255) << 8;
      int var7 = 2 + var6 * 2 + 4;
      if (var7 + 20 > var5.length) {
        return var5;
      } else {
        writeU32(var5, var7, var1);
        writeF32(var5, var7 + 4, var2);
        writeF32(var5, var7 + 8, var3);
        writeF32(var5, var7 + 12, var4);
        return var5;
      }
    } else {
      return var0;
    }
  }

  private static void writeU32(byte[] var0, int var1, int var2) {
    var0[var1] = (byte)var2;
    var0[var1 + 1] = (byte)(var2 >>> 8);
    var0[var1 + 2] = (byte)(var2 >>> 16);
    var0[var1 + 3] = (byte)(var2 >>> 24);
  }

  private static void writeF32(byte[] var0, int var1, float var2) {
    writeU32(var0, var1, Float.floatToRawIntBits(var2));
  }

  private static SectorInfo parse(String stage, String sector) {
    var chapter=CHAPTER.matcher(stage);
    if (!chapter.matches() || PARSED.contains(stage)) return null;
    Path source=Path.of(RES_ROOT,"Common","Database","Stage",chapter.group(1),chapter.group(2)+".xml");
    if (!Files.isRegularFile(source)) return null;
    try {
      // Read each typed sector and gate as a subtree. The old text windows could borrow
      // the NEXT gate's direction when native vectors contained a space after the comma.
      var items=QuestRulesDao.document(source).getElementsByTagName("item");
      Map<String,SectorInfo> found=new HashMap<>();
      for (int i=0;i<items.getLength();i++) {
        Element row=(Element)items.item(i);
        if (!"Apple::Sdb::Sector".equals(row.getAttribute("type"))) continue;
        Element id=direct(row,"Id"), center=direct(row,"SectorCenterPosition"), gates=direct(row,"WarpGates");
        if (id==null) continue;
        SectorInfo info=new SectorInfo(center==null ? 0 : vector(center,3)[1]);
        for (Node node=gates==null?null:gates.getFirstChild();node!=null;node=node.getNextSibling()) {
          if (!(node instanceof Element gate) || !"item".equals(gate.getTagName())) continue;
          Element name=direct(gate,"Id"),position=direct(gate,"Position"),direction=direct(gate,"Direction"),radius=direct(gate,"Radius");
          if (name==null || position==null) continue;
          String key=name.getAttribute("value");
          info.gates.put(key,vector(position,2));
          if (direction!=null) {
            double[] d=vector(direction,3);
            info.dirs.put(key,new double[]{d[0],d[2]});
          }
          if (radius!=null) {
            double r=Double.parseDouble(radius.getAttribute("value").trim());
            if (!Double.isFinite(r) || r<0) throw new IllegalArgumentException("invalid gate radius");
            info.radius.put(key,r);
          }
        }
        found.put(stage+"/"+id.getAttribute("value"),info);
      }
      CACHE.putAll(found); PARSED.add(stage);
      return CACHE.get(stage+"/"+sector);
    } catch(Exception e) {
      log.warn("[warp] Cannot read configured stage {}: {}",stage,e.getMessage());return null;
    }
  }

  private static Element direct(Element parent,String tag) {
    for (Node n=parent.getFirstChild();n!=null;n=n.getNextSibling())
      if (n instanceof Element e && tag.equals(e.getTagName())) return e;
    return null;
  }

  private static double[] vector(Element e,int dimensions) {
    String v=e.getAttribute("value").trim();
    if (!v.startsWith("(") || !v.endsWith(")")) throw new IllegalArgumentException("invalid gate vector");
    String[] parts=v.substring(1,v.length()-1).split(",",-1);
    if (parts.length!=dimensions) throw new IllegalArgumentException("invalid gate vector length");
    double[] result=new double[dimensions];
    for(int i=0;i<dimensions;i++){
      result[i]=Double.parseDouble(parts[i].trim());
      if(!Double.isFinite(result[i]))throw new IllegalArgumentException("nonfinite gate coordinate");
    }
    return result;
  }

  public static final class SectorInfo {
    public final double centerY;
    public final Map<String, double[]> gates = new HashMap<>();
    public final Map<String, double[]> dirs = new HashMap<>();
    public final Map<String, Double> radius = new HashMap<>();

    SectorInfo(double var1) {
      this.centerY = var1;
    }
  }
}
