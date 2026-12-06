package org.jfzr.protocol;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class OpcodeRegistry {
  private static final Logger log = LoggerFactory.getLogger(OpcodeRegistry.class);
  private final Map<Integer, String> byId = new TreeMap<>();
  private final Map<String, Integer> byName = new HashMap<>();
  private final Set<String> unverified = new HashSet<>();

  public OpcodeRegistry() {
  }

  public static OpcodeRegistry load() {
    OpcodeRegistry var0 = new OpcodeRegistry();

    try {
      OpcodeRegistry var15;
      try (InputStream var1 = OpcodeRegistry.class.getResourceAsStream("/opcodes.csv")) {
        if (var1 != null) {
          String var3;
          try (BufferedReader var2 = new BufferedReader(new InputStreamReader(var1, StandardCharsets.UTF_8))) {
            while ((var3 = var2.readLine()) != null) {
              String var4 = var3.trim();
              if (!var4.isEmpty() && !var4.startsWith("#")) {
                String[] var5 = var4.split(",", -1);
                if (var5.length >= 2) {
                  String var6 = var5[0].trim();
                  String var7 = var5[1].trim();
                  String var8 = var5.length > 3 ? var5[3].trim() : "unverified";
                  if (!var7.isEmpty()) {
                    if (!var6.isEmpty() && !var6.equalsIgnoreCase("TBD")) {
                      int var9 = Integer.decode(var6);
                      var0.byId.put(var9, var7);
                      var0.byName.put(var7, var9);
                    } else {
                      var0.byName.putIfAbsent(var7, -1);
                    }

                    if (!"verified".equalsIgnoreCase(var8) && !"formula-verified".equalsIgnoreCase(var8)) {
                      var0.unverified.add(var7);
                    }
                  }
                }
              }
            }
          }

          log.info(
            "opcode \u8868\u8f7d\u5165: \u5df2\u5b9a\u53f7 {} \u6761, \u4ec5\u540d\u79f0 {} \u6761 (\u5747\u672a\u9a8c\u8bc1)",
            var0.byId.size(),
            var0.byName.size() - var0.byId.size()
          );
          return var0;
        }

        log.warn("classpath \u4e0a\u627e\u4e0d\u5230 opcodes.csv\uff0copcode \u8868\u4e3a\u7a7a");
        var15 = var0;
      }

      return var15;
    } catch (Exception var14) {
      log.error("\u8f7d\u5165 opcodes.csv \u5931\u8d25", var14);
      return var0;
    }
  }

  public String nameOf(int var1) {
    return this.byId.get(var1);
  }

  public int opcodeOf(String var1) {
    return this.byName.getOrDefault(var1, -1);
  }

  public boolean isVerified(String var1) {
    return !this.unverified.contains(var1) && this.byName.containsKey(var1) && this.byName.get(var1) >= 0;
  }

  public Map<Integer, String> all() {
    return Collections.unmodifiableMap(this.byId);
  }

  public int size() {
    return this.byName.size();
  }

  public boolean contains(int var1) {
    return this.byId.containsKey(var1);
  }
}
