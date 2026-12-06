package org.jfzr.data;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.EventConfigurationCodec;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

public final class LoginConfigurationSource {
  public static final Map<Integer, String> FILES = Map.of(
    4, "EventInfo.xml", 6, "PeriodEventInfo.xml", 8, "EventNoticeInfo.xml", 10, "PopStageInfo.xml", 11, "NpcRenderInfo.xml"
  );

  private LoginConfigurationSource() {
  }

  public static LoginConfigurationSource.Source read(String var0, int var1) throws Exception {
    String var2 = FILES.get(var1);
    if (var2 == null) {
      throw new IllegalArgumentException("Unknown login XML index");
    } else {
      Path var3 = Path.of(var0).resolve("Common/Database").resolve(var2).toAbsolutePath().normalize();
      byte[] var4 = Files.readAllBytes(var3);
      String var5;
      if (var4.length >= 2 && var4[0] == -1 && var4[1] == -2) {
        var5 = new String(var4, 2, var4.length - 2, StandardCharsets.UTF_16LE);
      } else if (var4.length >= 2 && var4[0] == -2 && var4[1] == -1) {
        var5 = new String(var4, 2, var4.length - 2, StandardCharsets.UTF_16BE);
      } else {
        var5 = new String(var4, StandardCharsets.UTF_8).replaceFirst("^\\uFEFF", "");
      }

      LoginConfigurationSource.Repair var6 = repairAttributes(var5);
      DocumentBuilderFactory var7 = DocumentBuilderFactory.newInstance();
      var7.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      var7.setAttribute("http://javax.xml.XMLConstants/property/accessExternalDTD", "");
      var7.setAttribute("http://javax.xml.XMLConstants/property/accessExternalSchema", "");
      Document var8 = var7.newDocumentBuilder().parse(new InputSource(new StringReader(var6.text())));
      ArrayList var9 = new ArrayList();

      for (Element var11 : children(var8.getDocumentElement())) {
        for (Element var13 : children(var11)) {
          if (var13.getTagName().equals("item")) {
            var9.add(var13);
          }
        }
      }

      if (var9.isEmpty()) {
        throw new IllegalStateException("Resource contains no login configuration records: " + var3);
      } else {
        return new LoginConfigurationSource.Source(
          var1, var3.toString(), HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(var4)), var6.attributes(), List.copyOf(var9)
        );
      }
    }
  }

  private static LoginConfigurationSource.Repair repairAttributes(String var0) {
    StringBuilder var1 = new StringBuilder(var0.length());
    boolean var2 = false;
    char var3 = 0;
    int var4 = 0;
    boolean var5 = false;

    for (int var6 = 0; var6 < var0.length(); var6++) {
      if (var3 == 0 && var0.startsWith("<!--", var6)) {
        int var10 = var0.indexOf("-->", var6 + 4);
        if (var10 < 0) {
          throw new IllegalArgumentException("Unclosed resource comment");
        }

        var1.append(var0, var6, var10 + 3);
        var6 = var10 + 2;
      } else {
        char var7 = var0.charAt(var6);
        if (var3 != 0) {
          if (var7 == var3) {
            var3 = 0;
            if (var5) {
              var4++;
            }

            var5 = false;
            var1.append(var7);
          } else if (var7 == '<') {
            var1.append("&lt;");
            var5 = true;
          } else if (var7 == '&') {
            int var8 = var0.indexOf(59, var6 + 1);
            String var9 = var8 > var6 && var8 - var6 <= 12 ? var0.substring(var6, var8 + 1) : "";
            if (var9.matches("&(?:amp|lt|gt|quot|apos|#[0-9]+|#x[0-9a-fA-F]+);")) {
              var1.append(var7);
            } else {
              var1.append("&amp;");
              var5 = true;
            }
          } else {
            var1.append(var7);
          }
        } else {
          if (var7 == '<') {
            var2 = true;
          } else if (var7 == '>') {
            var2 = false;
          } else if (var2 && (var7 == '"' || var7 == '\'')) {
            var3 = var7;
          }

          var1.append(var7);
        }
      }
    }

    if (var3 != 0) {
      throw new IllegalArgumentException("Unclosed resource attribute");
    } else {
      return new LoginConfigurationSource.Repair(var1.toString(), var4);
    }
  }

  private static List<Element> children(Element var0) {
    ArrayList var1 = new ArrayList();

    for (Node var3 = var0.getFirstChild(); var3 != null; var3 = var3.getNextSibling()) {
      if (var3 instanceof Element var2) {
        var1.add(var2);
      }
    }

    return var1;
  }

  public static void main(String[] var0) throws Exception {
    String var1 = var0.length == 0 ? "../Resource" : var0[0];

    for (int var3 : List.of(4, 6, 8, 10, 11)) {
      LoginConfigurationSource.Source var4 = read(var1, var3);
      TreeMap var5 = new TreeMap();

      for (Element var7 : var4.records()) {
        EventConfigurationCodec.configurationFromXml(
          var3,
          var7,
          (var1x, var2) -> {
            var5.put(var1x, var2);
            return switch (var2) {
              case "string" -> "";
              case "bool" -> false;
              case "int2" -> List.of(0L, 0L);
              case "float", "double" -> 0.0;
              default -> 0L;
            };
          }
        );
      }

      System.out.println("INDEX=" + var3 + " records=" + var4.records().size() + " repaired=" + var4.repairedAttributes());
      var5.forEach((var0x, var1x) -> System.out.println(var0x + "\t" + var1x));
    }
  }

  private static record Repair(String text, int attributes) {
  }

  public static record Source(int index, String file, String sha256, int repairedAttributes, List<Element> records) {
  }
}
