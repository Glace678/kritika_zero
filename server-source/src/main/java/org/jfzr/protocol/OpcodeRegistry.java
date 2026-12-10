package org.jfzr.protocol;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.IOException;
import java.util.LinkedHashSet;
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

/**
 * Reporting distinguishes distinct numbers from catalog names; a formula match is not native wire certification.
 * The source CSV's historical counts do not describe the bundled edition (1,614 names, 1,596 numbers).
 */
public final class OpcodeRegistry {
  private static final Logger log = LoggerFactory.getLogger(OpcodeRegistry.class);
  private final Map<Integer, String> byId = new TreeMap<>();
  private final Map<Integer, Set<String>> aliases = new HashMap<>();
  private final Map<String, Integer> byName = new HashMap<>();
  private final Set<String> unverified = new HashSet<>();

  public OpcodeRegistry() {
  }

  public static OpcodeRegistry load() {
    InputStream source = OpcodeRegistry.class.getResourceAsStream("/opcodes.csv");
    if (source == null) throw new IllegalStateException("Missing bundled opcode catalog");
    try (BufferedReader rows = new BufferedReader(new InputStreamReader(source, StandardCharsets.UTF_8))) {
      return parse(rows);
    } catch (IOException e) {
      throw new IllegalStateException("Cannot load bundled opcode catalog", e);
    }
  }

  public static OpcodeRegistry parse(BufferedReader rows) throws IOException {
    OpcodeRegistry result = new OpcodeRegistry();
    String row;
    int line = 0;
    while ((row = rows.readLine()) != null) {
      line++;
      row = row.trim();
      if (row.isEmpty() || row.startsWith("#")) continue;
      String[] fields = row.split(",", 5);
      if (fields.length < 2 || fields[1].trim().isEmpty()) throw new IOException("Missing name at line " + line);
      String name = fields[1].trim();
      String text = fields[0].trim();
      if (text.isEmpty() || text.equalsIgnoreCase("TBD")) {
        result.byName.putIfAbsent(name, -1);
      } else {
        int id;
        try { id = Integer.decode(text); }
        catch (NumberFormatException e) { throw new IOException("Invalid catalog number at line " + line, e); }
        if (id < 0 || id > 65535) throw new IOException("Catalog number out of range at line " + line);
        Integer prev = result.byName.put(name, id);
        if (prev != null && prev >= 0 && prev != id) throw new IOException("Inconsistent catalog name at line " + line);
        result.aliases.computeIfAbsent(id, k -> new LinkedHashSet<>()).add(name);
        result.byId.put(id, name); // historical display label only; does not select a protocol variant
      }
      String status = fields.length > 3 ? fields[3].trim() : "";
      if (!"verified".equalsIgnoreCase(status) && !"formula-verified".equalsIgnoreCase(status)) result.unverified.add(name);
    }
    if (result.byId.isEmpty()) throw new IOException("No numbered entries in catalog");
    log.info("Opcode catalog: {} names, {} distinct numeric identifiers", result.byName.size(), result.byId.size());
    return result;
  }

  /** Every catalog name for this numeric code; no claim about external client behavior. */
  public Set<String> namesOf(int id) {
    return Collections.unmodifiableSet(aliases.getOrDefault(id, Set.of()));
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
