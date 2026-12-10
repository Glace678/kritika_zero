package org.jfzr.data.sdb;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.Map.Entry;
import java.util.stream.Stream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamReader;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SdbImporter {
  private static final Logger log = LoggerFactory.getLogger(SdbImporter.class);
  private static final int MAX_INCLUDE_DEPTH = 8;
  private static final int RECORD_DEPTH = 3;
  private final Database db;
  private final Map<String, LinkedHashSet<String>> schema = new LinkedHashMap<>();
  private final Map<String, Integer> rowCount = new LinkedHashMap<>();
  private final Map<String, String> sourceOf = new LinkedHashMap<>();
  private final Map<String, Map<String, String>> fieldNames = new HashMap<>();
  private final Map<String, Set<String>> occupiedColumns = new HashMap<>();
  private final Map<String, String> canonicalTables = new HashMap<>();
  private final Set<String> createdTables = new LinkedHashSet<>();
  private final Deque<SdbImporter.Deferred> deferred = new ArrayDeque<>();

  public SdbImporter(Database var1) {
    this.db = var1;
  }

  public List<SdbImporter.TableResult> importAll(Path var1) {
    if (!Files.isDirectory(var1)) {
      throw new IllegalArgumentException("\u4e0d\u662f\u76ee\u5f55: " + var1.toAbsolutePath());
    } else {
      var1 = var1.toAbsolutePath().normalize();
      schema.clear(); sourceOf.clear(); rowCount.clear(); createdTables.clear(); canonicalTables.clear(); fieldNames.clear(); occupiedColumns.clear(); deferred.clear();
      ArrayList var2 = new ArrayList();

      try (Stream<Path> var3 = Files.walk(var1)) {
        var3.filter(var0 -> Files.isRegularFile(var0))
          .filter(var0 -> var0.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".xml"))
          .sorted()
          .forEach(var2::add);
      } catch (Exception var10) {
        throw new IllegalStateException("\u679a\u4e3e\u76ee\u5f55\u5931\u8d25: " + var1, var10);
      }

      log.info("\u53d1\u73b0 {} \u4e2a XML \u6587\u4ef6", var2.size());
      LinkedHashSet var12 = new LinkedHashSet();

      for (Path var5 : (java.lang.Iterable<Path>)(java.lang.Iterable<?>)(var2)) {
        try {
          this.parseFile(var5, var1, 0, var12);
        } catch (Exception var8) {
          throw new IllegalStateException("SDB import stopped at " + var1.relativize(var5), var8);
        }
      }

      ArrayList<SdbImporter.TableResult> var13 = new ArrayList<>();

      for (Entry var6 : this.schema.entrySet()) {
        var13.add(
          new SdbImporter.TableResult(
            (String)var6.getKey(),
            this.sourceOf.getOrDefault(var6.getKey(), "?"),
            this.rowCount.getOrDefault(var6.getKey(), 0),
            ((LinkedHashSet)var6.getValue()).size()
          )
        );
      }

      var13.sort((var0, var1x) -> Integer.compare(var1x.rows(), var0.rows()));
      return var13;
    }
  }

  private void parseFile(Path var1, Path var2, int var3, Set<Path> var4) throws Exception {
    Path var5 = var1.toAbsolutePath().normalize();
    if (var3 <= 8 && var4.add(var5)) {
      if (Files.exists(var5)) {
        byte[] var6 = Files.readAllBytes(var5);
        String var7 = var2.relativize(var5).toString().replace('\\', '/');
        XMLInputFactory var8 = XMLInputFactory.newInstance();
        var8.setProperty("javax.xml.stream.isCoalescing", Boolean.TRUE);
        var8.setProperty("javax.xml.stream.supportDTD", Boolean.FALSE);
        var8.setProperty("javax.xml.stream.isSupportingExternalEntities", Boolean.FALSE);
        int var9 = 0;

        try (
          ByteArrayInputStream var10 = new ByteArrayInputStream(var6);
          Connection var11 = this.db.open();
        ) {
          var11.setAutoCommit(false);
          String digest = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(var6));
          try (Statement state = var11.createStatement()) {
            state.execute("CREATE TABLE IF NOT EXISTS sdb_source_field_map ("
                + "table_name TEXT COLLATE NOCASE NOT NULL, raw_path TEXT NOT NULL, column_name TEXT COLLATE NOCASE NOT NULL,"
                + " PRIMARY KEY(table_name,raw_path), UNIQUE(table_name,column_name))");
            state.execute("CREATE TABLE IF NOT EXISTS sdb_source_import_state "
                + "(source_file TEXT PRIMARY KEY, sha256 TEXT NOT NULL)");
          }
          try (PreparedStatement state = var11.prepareStatement("SELECT sha256 FROM sdb_source_import_state WHERE source_file=?")) {
            state.setString(1, var7);
            try (ResultSet rs = state.executeQuery()) {
              if (rs.next()) {
                if (!digest.equals(rs.getString(1))) {
                  throw new IllegalStateException("Changed catalog: rebuild a separate catalog; existing row IDs are preserved.");
                }
                var11.commit();
                return;
              }
            }
          }
          LinkedHashMap var12 = new LinkedHashMap();
          HashMap<String, Integer> var13 = new HashMap<>();
          ArrayDeque var14 = new ArrayDeque();
          ArrayList var15 = new ArrayList();
          String var16 = null;
          int var17 = -1;
          XMLStreamReader var18;
          if (var6.length >= 2 && ((var6[0] == (byte)0xff && var6[1] == (byte)0xfe)
              || (var6[0] == (byte)0xfe && var6[1] == (byte)0xff))) {
            var decoder = java.nio.charset.StandardCharsets.UTF_16.newDecoder();
            var18 = var8.createXMLStreamReader(new java.io.InputStreamReader(var10, decoder));
          } else {
            var18 = var8.createXMLStreamReader(var10);
          }
          int var19 = 0;

          final class Rec {
            final SdbImporter.Row row;
            final int depth;
            final Deque<String> fieldPath;
            final String parentType;
            final Rec parent;
            final int ordinal;
            final Map<String, Integer> childCounts;
            long rowId;

            Rec(SdbImporter.Row nullx, int nullxx, Deque<String> nullxxx, String nullxxxx, Rec nullxxxxx, int nullxxxxxx) {
              super();
              Objects.requireNonNull(SdbImporter.this);
              this.childCounts = new HashMap<>();
              this.row = nullx;
              this.depth = nullxx;
              this.fieldPath = nullxxx;
              this.parentType = nullxxxx;
              this.parent = nullxxxxx;
              this.ordinal = nullxxxxxx;
            }
          }

          try {
            while (var18.hasNext()) {
              int var20 = var18.next();
              if (var20 == 1) {
                var19++;
                String var21 = var18.getLocalName();
                String var22 = attr(var18, "type");
                String var23 = attr(var18, "value");
                if ("item".equals(var21)) {
                  if (var22 != null && var22.contains("::")) {
                    String var24 = var14.isEmpty() ? "" : ((Rec)var14.peek()).row.type;
                    Rec var25 = var14.isEmpty() ? null : (Rec)var14.peek();
                    int var26 = var25 == null ? var13.getOrDefault(var22, 0) : var25.childCounts.merge(var22, 1, Integer::sum) - 1;
                    if (var25 == null) {
                      var13.merge(var22, 1, Integer::sum);
                    }

                    Rec var27 = new Rec(new SdbImporter.Row(var22), var19, new ArrayDeque<>(), var24, var25, var26);
                    var14.push(var27);
                    var15.add(var27);
                  } else if (var14.isEmpty() && "resource".equals(var22) && var23 != null) {
                    var16 = var23;
                    var17 = var19;
                  } else if (!var14.isEmpty()) {
                    ((Rec)var14.peek()).row.append(pathKey(((Rec)var14.peek()).fieldPath), var23);
                  }
                } else if (!var14.isEmpty() && var19 > ((Rec)var14.peek()).depth) {
                  Deque var49 = ((Rec)var14.peek()).fieldPath;
                  if (var23 != null) {
                    String var50 = var49.isEmpty() ? "" : pathKey(var49) + "/";
                    ((Rec)var14.peek()).row.put(var50 + var21, var23);
                    var49.push("\u0000skip:" + var21);
                  } else {
                    var49.push(var21);
                  }
                }
              } else if (var20 == 2) {
                String var46 = var18.getLocalName();
                if (!var14.isEmpty() && var19 > ((Rec)var14.peek()).depth) {
                  Deque var47 = ((Rec)var14.peek()).fieldPath;
                  if (!var47.isEmpty() && ((String)var47.peek()).startsWith("\u0000skip:") && ((String)var47.peek()).endsWith(":" + var46)) {
                    var47.pop();
                  } else if (!"item".equals(var46) && !var47.isEmpty() && ((String)var47.peek()).equals(var46)) {
                    var47.pop();
                  }
                }

                if ("item".equals(var46)) {
                  if (!var14.isEmpty() && ((Rec)var14.peek()).depth == var19) {
                    var14.pop();
                  } else if (var14.isEmpty() && var16 != null && var17 == var19) {
                    Path var48 = resolveInclude(var2, var16);
                    var16 = null;
                    var17 = -1;
                    if (var48 != null) {
                      this.deferred.push(new SdbImporter.Deferred(var48, var3 + 1));
                    }
                  }
                }

                var19--;
              }
            }
            for (Rec rec : (java.lang.Iterable<Rec>)(java.lang.Iterable<?>)(var15)) {
              long parent = rec.parent == null ? 0L : rec.parent.rowId;
              rec.rowId = this.writeRow(var11, var12, rec.row, var7, rec.parentType, parent, rec.ordinal);
              var9++;
            }
            try (PreparedStatement stamp = var11.prepareStatement("INSERT INTO sdb_source_import_state VALUES(?,?)")) {
              stamp.setString(1, var7); stamp.setString(2, digest); stamp.executeUpdate();
            }
          } catch (Exception e) {
            try { var11.rollback(); } catch (Exception rollbackEx) { e.addSuppressed(rollbackEx); }
            throw e;
          } finally {
            try { var18.close(); } catch (Exception ignored) {}
            for (Object statement : var12.values()) {
              try { ((PreparedStatement) statement).close(); } catch (Exception ignored) {}
            }
          }

          var11.commit();
        }
      }
    }
  }

  private static String pathKey(Deque<String> var0) {
    if (var0.isEmpty()) {
      return "array";
    } else {
      ArrayList var1 = new ArrayList(var0);
      Collections.reverse(var1);
      return String.join("/", var1);
    }
  }

  private static String attr(XMLStreamReader var0, String var1) {
    for (int var2 = 0; var2 < var0.getAttributeCount(); var2++) {
      if (var1.equals(var0.getAttributeLocalName(var2))) {
        return var0.getAttributeValue(var2);
      }
    }

    return null;
  }

  private static Path resolveInclude(Path var0, String var1) {
    String var2 = var1.startsWith("/Database/") ? var1.substring("/Database/".length()) : (var1.startsWith("/") ? var1.substring(1) : var1);
    Path var3 = var0.resolve(var2).normalize();
    return Files.exists(var3) ? var3 : null;
  }

  static String tableNameOf(String var0, String var1) {
    String var2 = var0 != null && !var0.isBlank() ? var0 : var1;
    int var3 = var2.lastIndexOf("::");
    if (var3 >= 0) {
      var2 = var2.substring(var3 + 2);
    }

    String var4 = colName(var2);
    return var4.isEmpty() ? "unknown" : var4;
  }

  static String colName(String var0) {
    StringBuilder var1 = new StringBuilder(var0.length());

    for (char var5 : var0.toCharArray()) {
      var1.append(!Character.isLetterOrDigit(var5) && var5 != '_' ? '_' : var5);
    }

    if (var1.length() == 0) {
      var1.append('_');
    }

    if (Character.isDigit(var1.charAt(0))) {
      var1.insert(0, '_');
    }

    return var1.toString();
  }

  private static String asciiKey(String name) {
    StringBuilder key = new StringBuilder(name.length());
    for (int i = 0; i < name.length(); i++) {
      char ch = name.charAt(i);
      key.append(ch >= 'A' && ch <= 'Z' ? (char)(ch + ('a' - 'A')) : ch);
    }
    return key.toString();
  }

  private String columnFor(Connection c, String table, String raw, Set<String> schema) throws SQLException {
    Map<String, String> names = fieldNames.get(table);
    if (names == null) {
      names = new HashMap<>();
      Set<String> occupied = new java.util.HashSet<>();
      for (String col : schema) occupied.add(asciiKey(col));
      try (var q = c.prepareStatement("SELECT raw_path,column_name FROM sdb_source_field_map WHERE table_name=?")) {
        q.setString(1, table);
        try (var rows = q.executeQuery()) {
          while (rows.next()) {
            names.put(rows.getString(1), rows.getString(2));
            occupied.add(asciiKey(rows.getString(2)));
          }
        }
      }
      fieldNames.put(table, names);
      occupiedColumns.put(table, occupied);
    }
    if (names.containsKey(raw)) return names.get(raw);
    String base = colName(raw.replace('/', '_'));
    if (Set.of("row_id","src_file","_parent_type","_parent_row_id","_ordinal").contains(asciiKey(base))) base = "f_" + base;
    String candidate = base;
    Set<String> occupied = occupiedColumns.get(table);
    // A pre-existing catalog column may be adopted only by its exact spelling.
    if (occupied.contains(asciiKey(candidate)) && (!schema.contains(candidate) || names.containsValue(candidate))) {
      int suffix = 2;
      do { candidate = base + "_" + suffix++; } while (occupied.contains(asciiKey(candidate)));
    }
    try (var save = c.prepareStatement("INSERT INTO sdb_source_field_map VALUES(?,?,?)")) {
      save.setString(1, table); save.setString(2, raw); save.setString(3, candidate); save.executeUpdate();
    }
    occupied.add(asciiKey(candidate));
    names.put(raw, candidate);
    return candidate;
  }

  private long writeRow(Connection var1, Map<String, PreparedStatement> var2, SdbImporter.Row var3, String var4, String var5, long var6, int var8) throws SQLException {
    String proposed = tableNameOf(var3.type, "record");
    // SQLite treats ASCII case variants as one physical table. All state for
    // both spellings must therefore share one key, including the source stamp check.
    String var9 = canonicalTables.computeIfAbsent(asciiKey(proposed), ignored -> proposed);
    LinkedHashSet var10 = this.schema.computeIfAbsent(var9, var0 -> new LinkedHashSet<>());
    this.sourceOf.putIfAbsent(var9, var4);

    for (String var14 : new String[]{"_parent_type", "_parent_row_id", "_ordinal"}) {
      var10.add(var14);
    }

    boolean var28 = this.createdTables.add(var9);
    if (var28) {
      try (Statement probe = var1.createStatement(); ResultSet columns = probe.executeQuery("PRAGMA table_info(" + quote(var9) + ")")) {
        while (columns.next()) var10.add(columns.getString("name"));
      }
    }
    ArrayList var29 = new ArrayList();
    LinkedHashMap var30 = new LinkedHashMap();

    for (String var15 : var3.cols.keySet()) {
      String var16 = columnFor(var1, var9, var15, var10);
      var30.put(var15, var16);
      if (var10.add(var16)) {
        var29.add(var16);
      }
    }

    try (Statement var32 = var1.createStatement()) {
      if (var28 && !var10.contains("row_id")) {
        StringBuilder var34 = new StringBuilder("CREATE TABLE IF NOT EXISTS " + quote(var9) + " (row_id INTEGER PRIMARY KEY AUTOINCREMENT, src_file TEXT");

        for (String var41 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var10)) {
          var34.append(", ").append(quote(var41)).append(" TEXT");
        }

        var34.append(')');
        var32.execute(var34.toString());
      } else {
        for (String var38 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var29)) {
          var32.execute("ALTER TABLE " + quote(var9) + " ADD COLUMN " + quote(var38) + " TEXT");
        }
      }
    }

    String legacyKey = var9 + "|legacy-file-check|" + var4;
    if (!var2.containsKey(legacyKey)) {
      PreparedStatement prior = var1.prepareStatement("SELECT 1 FROM " + quote(var9) + " WHERE src_file=? LIMIT 1");
      var2.put(legacyKey, prior);
      prior.setString(1, var4);
      try (ResultSet rows = prior.executeQuery()) {
        if (rows.next()) throw new SQLException("Catalog contains rows for this source without an import stamp; rebuild separately");
      }
    }

    ArrayList<String> var33 = new ArrayList<>();
    ArrayList var36 = new ArrayList();
    var33.add("src_file");
    var36.add(var4);
    var33.add("_parent_type");
    var36.add(var5);
    var33.add("_parent_row_id");
    var36.add(String.valueOf(var6));
    var33.add("_ordinal");
    var36.add(String.valueOf(var8));

    for (Entry var42 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var30.entrySet())) {
      var33.add((String)var42.getValue());
      var36.add(var3.cols.get(var42.getKey()));
    }

    String var40 = "INSERT INTO "
      + quote(var9)
      + " ("
      + String.join(",", var33.stream().map(SdbImporter::quote).toList())
      + ") VALUES ("
      + String.join(",", Collections.nCopies(var33.size(), "?"))
      + ")";
    PreparedStatement var43 = (PreparedStatement)var2.get(var9 + "|" + String.join(",", var33));
    if (var43 == null) {
      var43 = var1.prepareStatement(var40);
      var2.put(var9 + "|" + String.join(",", var33), var43);
    }

    for (int var44 = 0; var44 < var36.size(); var44++) {
      var43.setString(var44 + 1, (String)var36.get(var44));
    }

    var43.executeUpdate();
    this.rowCount.merge(var9, 1, Integer::sum);

    long var20;
    try (
      Statement var45 = var1.createStatement();
      ResultSet var19 = var45.executeQuery("SELECT last_insert_rowid()");
    ) {
      var20 = var19.next() ? var19.getLong(1) : 0L;
    }

    return var20;
  }

  private static String quote(String var0) {
    return "\"" + var0.replace("\"", "\"\"") + "\"";
  }

  private static String sha256(byte[] var0) throws Exception {
    MessageDigest var1 = MessageDigest.getInstance("SHA-256");
    byte[] var2 = var1.digest(var0);
    StringBuilder var3 = new StringBuilder(var2.length * 2);

    for (byte var7 : var2) {
      var3.append(String.format("%02x", var7));
    }

    return var3.toString();
  }

  public Set<String> tables() {
    return new TreeSet<>(this.schema.keySet());
  }

  private static record Deferred(Path path, int depth) {
  }

  private static final class Row {
    final String type;
    final LinkedHashMap<String, String> cols = new LinkedHashMap<>();

    Row(String var1) {
      this.type = var1;
    }

    void put(String var1, String var2) {
      if (var2 != null) {
        this.cols.putIfAbsent(var1, var2);
      }
    }

    void append(String var1, String var2) {
      if (var2 != null) {
        this.cols.merge(var1, var2, (var0, var1x) -> var0 + "|" + var1x);
      }
    }
  }

  public static record TableResult(String table, String sourceFile, int rows, int columns) {
  }
}
