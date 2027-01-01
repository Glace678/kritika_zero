// 【模块职责】聚合角色外显部位、染色色值、快捷外观预设切换与城镇 AOI 不可变外观快照。
// 【上游入口与下游输出】读取 Phase3Gear、AvatarDyes、WearPreferences 与 WardrobeStatusBonuses，输出不可变外观与观察快照。
// 【线程模型与不变量】预设表按角色并发安全隔离，切换预设仅写入合法显隐偏好，不凭空造装备、不绕过染色扣点。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 CharacterAppearanceRegression 与 WardrobeCommitRegression。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.data.Database;
import org.jfzr.util.TextSanitizer;

/** Aggregates immutable character appearance views, quick presets, and AOI observer snapshots. */
public final class CharacterAppearanceService {
  public static final int MAX_PRESETS = 8;
  private static final String PRESET_TABLE = "p5_appearance_preset";
  private static final String CREATE_PRESET_TABLE_SQL =
      """
      CREATE TABLE IF NOT EXISTS p5_appearance_preset(
          character_id INTEGER NOT NULL REFERENCES game_character(id) ON DELETE CASCADE,
          preset_id INTEGER NOT NULL CHECK(preset_id BETWEEN 0 AND 7),
          name TEXT NOT NULL,
          avatar_visibility_spec TEXT NOT NULL,
          hidden_equipments_spec TEXT NOT NULL,
          PRIMARY KEY(character_id, preset_id))
      """;
  private static final int DYE_BATCH_SIZE = 200;

  public record RgbaColor(float r, float g, float b, float a) {
    public RgbaColor {
      if (!Float.isFinite(r) || !Float.isFinite(g) || !Float.isFinite(b) || !Float.isFinite(a)) {
        throw new IllegalArgumentException("Non-finite RGBA color component");
      }
    }

    public Map<String, Float> toWireMap() {
      return Map.of("R", r, "G", g, "B", b, "A", a);
    }
  }

  public record DisplayedPart(
      int tab,
      int slot,
      String equipPart,
      long instanceId,
      String itemId,
      String gradeId,
      int enhanceLevel,
      float durability,
      boolean visible,
      boolean broken,
      String petInfoId,
      String setId,
      Map<Integer, Integer> dyeChannels,
      List<RgbaColor> channelColors,
      String givenName) {
    public DisplayedPart(
        int tab,
        int slot,
        String equipPart,
        long instanceId,
        String itemId,
        String gradeId,
        int enhanceLevel,
        float durability,
        boolean visible,
        boolean broken,
        String petInfoId,
        String setId,
        Map<Integer, Integer> dyeChannels,
        List<RgbaColor> channelColors) {
      this(
          tab,
          slot,
          equipPart,
          instanceId,
          itemId,
          gradeId,
          enhanceLevel,
          durability,
          visible,
          broken,
          petInfoId,
          setId,
          dyeChannels,
          channelColors,
          "");
    }

    public DisplayedPart {
      equipPart = Objects.requireNonNull(equipPart, "equipPart");
      itemId = Objects.requireNonNull(itemId, "itemId");
      gradeId = Objects.toString(gradeId, "");
      petInfoId = Objects.toString(petInfoId, "");
      setId = Objects.toString(setId, "");
      dyeChannels = Map.copyOf(new TreeMap<>(dyeChannels));
      channelColors = List.copyOf(channelColors);
      givenName = Objects.toString(givenName, "");
    }

    public Map<String, Object> toRenderInfoEntry() {
      var value = new LinkedHashMap<String, Object>();
      value.put("ItemId", itemId);
      value.put("OptionId", "");
      value.put("EnhanceLevel", enhanceLevel);
      value.put("Durability", durability);
      value.put("IsVisible", visible ? 1 : 0);
      value.put("IsBroken", broken ? 1 : 0);
      value.put("GradeId", gradeId);
      value.put("GivenName", givenName);
      value.put("PetInfoId", petInfoId);
      value.put("PetExp", 0);
      value.put("ChannelColors", channelColors.stream().map(RgbaColor::toWireMap).toList());
      return Map.of("Key", Map.of("Tab", tab, "Slot", slot), "Value", Map.copyOf(value));
    }
  }

  public record ObserverSnapshot(
      long characterId,
      String actorId,
      long revision,
      List<DisplayedPart> renderParts,
      Map<Integer, Boolean> hiddenEquipments) {
    public ObserverSnapshot {
      actorId = Objects.toString(actorId, "");
      renderParts = List.copyOf(renderParts);
      hiddenEquipments = Map.copyOf(new TreeMap<>(hiddenEquipments));
    }

    public List<Map<String, Object>> toMinimumEquipRenderInfos() {
      return renderParts.stream().map(DisplayedPart::toRenderInfoEntry).toList();
    }
  }

  public record AppearanceSnapshot(
      long characterId,
      String actorId,
      long revision,
      List<DisplayedPart> displayedParts,
      Map<Integer, Map<Integer, Boolean>> avatarVisibility,
      Map<Integer, Boolean> hiddenEquipments,
      WardrobeStatusBonuses.BonusBreakdown wardrobeBonuses) {
    public AppearanceSnapshot {
      actorId = Objects.toString(actorId, "");
      displayedParts = List.copyOf(displayedParts);
      avatarVisibility = immutableNestedMap(avatarVisibility);
      hiddenEquipments = Map.copyOf(new TreeMap<>(hiddenEquipments));
      wardrobeBonuses = Objects.requireNonNull(wardrobeBonuses, "wardrobeBonuses");
    }

    public ObserverSnapshot toObserverSnapshot() {
      return new ObserverSnapshot(characterId, actorId, revision, displayedParts, hiddenEquipments);
    }
  }

  public record AppearancePreset(
      int presetId,
      String name,
      Map<Integer, Map<Integer, Boolean>> avatarVisibility,
      Map<Integer, Boolean> hiddenEquipments,
      List<DisplayedPart> capturedParts) {
    public AppearancePreset {
      if (presetId < 0 || presetId >= MAX_PRESETS) {
        throw new IllegalArgumentException("Invalid appearance preset id: " + presetId);
      }
      if (name == null
          || TextSanitizer.hasDisallowedCodePoint(name)
          || name.isBlank()
          || name.length() > 32) {
        throw new IllegalArgumentException("Invalid appearance preset name");
      }
      avatarVisibility = immutableNestedMap(avatarVisibility);
      hiddenEquipments = Map.copyOf(new TreeMap<>(hiddenEquipments));
      capturedParts = List.copyOf(capturedParts);
    }
  }

  public AppearanceSnapshot snapshot(Database db, long characterId) {
    return snapshot(db, characterId, null);
  }

  public AppearanceSnapshot snapshot(Database db, long characterId, String actorIdOverride) {
    validateCharacter(db, characterId);
    var catalog = resolveCatalog(db);
    try (Connection connection = db.open()) {
      connection.setAutoCommit(false);
      Throwable primary = null;
      try {
        String characterName = requireActiveCharacterName(connection, characterId);
        String resolvedActorId = actorIdOverride != null ? actorIdOverride : characterName;
        var worn = readWorn(connection, characterId);
        var instanceIds = worn.stream().map(Phase3Gear.Worn::instance).toList();
        var palettes = readPalettes(connection, instanceIds);
        var givenNames = P12TownConvenienceService.loadEquipGivenNames(connection, characterId);
        var parts = buildDisplayedParts(worn, palettes, givenNames, catalog);
        var visibility = readAvatarVisibility(connection, characterId, worn);
        var hidden = readHiddenEquipments(connection, characterId);
        long revision = readRevision(connection, characterId);
        var bonuses = WardrobeStatusBonuses.breakdown(connection, worn);
        return new AppearanceSnapshot(
            characterId, resolvedActorId, revision, parts, visibility, hidden, bonuses);
      } catch (Throwable failure) {
        primary = failure;
        throw failure;
      } finally {
        rollbackReadOnly(connection, primary);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read character appearance snapshot", failure);
    }
  }

  public ObserverSnapshot observerSnapshot(Database db, long characterId, String actorId) {
    return snapshot(db, characterId, actorId).toObserverSnapshot();
  }

  public AppearancePreset savePreset(Database db, long characterId, int presetId, String name) {
    validateCharacter(db, characterId);
    validatePresetId(presetId);
    String normalizedName = normalizePresetName(name);
    var catalog = resolveCatalog(db);
    try (var conn = db.open();
        var txn = new WriteTxn(conn)) {
      requireActiveCharacterName(conn, characterId);
      var worn = readWorn(conn, characterId);
      var instanceIds = worn.stream().map(Phase3Gear.Worn::instance).toList();
      var palettes = readPalettes(conn, instanceIds);
      var givenNames = P12TownConvenienceService.loadEquipGivenNames(conn, characterId);
      var parts = buildDisplayedParts(worn, palettes, givenNames, catalog);
      var visibility = readAvatarVisibility(conn, characterId, worn);
      var hidden = readHiddenEquipments(conn, characterId);
      var preset = new AppearancePreset(presetId, normalizedName, visibility, hidden, parts);
      ensurePresetTable(conn);
      upsertPreset(conn, characterId, preset);
      txn.commit();
      return preset;
    } catch (SQLException failure) {
      throw new IllegalStateException("Save appearance preset", failure);
    }
  }

  public AppearanceSnapshot applyPreset(Database db, long characterId, int presetId) {
    validateCharacter(db, characterId);
    validatePresetId(presetId);
    try (var conn = db.open();
        var txn = new WriteTxn(conn)) {
      requireActiveCharacter(conn, characterId);
      var preset = readPreset(conn, characterId, presetId);
      if (preset == null) {
        throw new IllegalArgumentException("Appearance preset not found: " + presetId);
      }
      overwriteAvatarVisibility(conn, characterId, preset.avatarVisibility());
      overwriteHiddenEquipments(conn, characterId, preset.hiddenEquipments());
      txn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Apply appearance preset", failure);
    }
    return snapshot(db, characterId);
  }

  public List<AppearancePreset> listPresets(Database db, long characterId) {
    validateCharacter(db, characterId);
    boolean readOnlySnapshot = db.isReadOnlySnapshot();
    try (var conn = db.open()) {
      if (!readOnlySnapshot) {
        conn.setAutoCommit(false);
      }
      Throwable primary = null;
      try {
        requireActiveCharacter(conn, characterId);
        if (!hasTable(conn, PRESET_TABLE)) {
          return List.of();
        }
        return readPresets(conn, characterId);
      } catch (Throwable failure) {
        primary = failure;
        throw failure;
      } finally {
        if (!readOnlySnapshot) {
          rollbackReadOnly(conn, primary);
        }
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("List appearance presets", failure);
    }
  }

  public boolean deletePreset(Database db, long characterId, int presetId) {
    validateCharacter(db, characterId);
    validatePresetId(presetId);
    try (var conn = db.open();
        var txn = new WriteTxn(conn)) {
      requireActiveCharacter(conn, characterId);
      if (!hasTable(conn, PRESET_TABLE)) {
        txn.commit();
        return false;
      }
      int deleted;
      try (var ps =
          conn.prepareStatement(
              "DELETE FROM p5_appearance_preset WHERE character_id=? AND preset_id=?")) {
        ps.setLong(1, characterId);
        ps.setInt(2, presetId);
        deleted = ps.executeUpdate();
      }
      txn.commit();
      return deleted > 0;
    } catch (SQLException failure) {
      throw new IllegalStateException("Delete appearance preset", failure);
    }
  }

  public void clearPresets(Database db, long characterId) {
    validateCharacter(db, characterId);
    try (var conn = db.open();
        var txn = new WriteTxn(conn)) {
      requireActiveCharacter(conn, characterId);
      if (!hasTable(conn, PRESET_TABLE)) {
        txn.commit();
        return;
      }
      try (var ps =
          conn.prepareStatement("DELETE FROM p5_appearance_preset WHERE character_id=?")) {
        ps.setLong(1, characterId);
        ps.executeUpdate();
      }
      txn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Clear appearance presets", failure);
    }
  }

  private static List<AppearancePreset> readPresets(Connection conn, long characterId)
      throws SQLException {
    var result = new ArrayList<AppearancePreset>();
    try (var ps =
        conn.prepareStatement(
            "SELECT preset_id,name,avatar_visibility_spec,hidden_equipments_spec"
                + " FROM p5_appearance_preset WHERE character_id=? ORDER BY preset_id")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          result.add(
              new AppearancePreset(
                  rows.getInt(1),
                  rows.getString(2),
                  decodeAvatarVisibility(rows.getString(3)),
                  decodeHiddenEquipments(rows.getString(4)),
                  List.of()));
        }
      }
    }
    return List.copyOf(result);
  }

  private static void validateCharacter(Database db, long characterId) {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid character appearance query");
    }
  }

  private static void validatePresetId(int presetId) {
    if (presetId < 0 || presetId >= MAX_PRESETS) {
      throw new IllegalArgumentException("Appearance preset id out of range: " + presetId);
    }
  }

  private static String normalizePresetName(String name) {
    if (name == null || TextSanitizer.hasDisallowedCodePoint(name)) {
      throw new IllegalArgumentException("Invalid appearance preset name");
    }
    String trimmed = name.trim();
    if (trimmed.isEmpty() || trimmed.length() > 32) {
      throw new IllegalArgumentException("Invalid appearance preset name");
    }
    return trimmed;
  }

  private static void ensurePresetTable(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(CREATE_PRESET_TABLE_SQL);
    }
  }

  private static void requireActiveCharacter(Connection conn, long characterId)
      throws SQLException {
    try (var ps =
        conn.prepareStatement("SELECT 1 FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Active character not found: " + characterId);
        }
      }
    }
  }

  private static void upsertPreset(Connection conn, long characterId, AppearancePreset preset)
      throws SQLException {
    try (var ps =
        conn.prepareStatement(
            "INSERT INTO p5_appearance_preset"
                + "(character_id,preset_id,name,avatar_visibility_spec,hidden_equipments_spec)"
                + " VALUES(?,?,?,?,?)"
                + " ON CONFLICT(character_id,preset_id) DO UPDATE SET"
                + " name=excluded.name,"
                + " avatar_visibility_spec=excluded.avatar_visibility_spec,"
                + " hidden_equipments_spec=excluded.hidden_equipments_spec")) {
      ps.setLong(1, characterId);
      ps.setInt(2, preset.presetId());
      ps.setString(3, preset.name());
      ps.setString(4, encodeAvatarVisibility(preset.avatarVisibility()));
      ps.setString(5, encodeHiddenEquipments(preset.hiddenEquipments()));
      ps.executeUpdate();
    }
  }

  private static AppearancePreset readPreset(Connection conn, long characterId, int presetId)
      throws SQLException {
    if (!hasTable(conn, PRESET_TABLE)) {
      return null;
    }
    try (var ps =
        conn.prepareStatement(
            "SELECT name,avatar_visibility_spec,hidden_equipments_spec"
                + " FROM p5_appearance_preset WHERE character_id=? AND preset_id=?")) {
      ps.setLong(1, characterId);
      ps.setInt(2, presetId);
      try (var rows = ps.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        return new AppearancePreset(
            presetId,
            rows.getString(1),
            decodeAvatarVisibility(rows.getString(2)),
            decodeHiddenEquipments(rows.getString(3)),
            List.of());
      }
    }
  }

  private static void overwriteAvatarVisibility(
      Connection conn, long characterId, Map<Integer, Map<Integer, Boolean>> visibility)
      throws SQLException {
    try (var del =
            conn.prepareStatement("DELETE FROM p4_avatar_visibility WHERE character_id=?");
        var reset =
            conn.prepareStatement(
                "UPDATE p3_worn SET visible=1 WHERE character_id=? AND tab IN (1, 2)")) {
      del.setLong(1, characterId);
      del.executeUpdate();
      reset.setLong(1, characterId);
      reset.executeUpdate();
    }
    if (visibility.isEmpty()) {
      return;
    }
    try (var save =
            conn.prepareStatement(
                "INSERT INTO p4_avatar_visibility(character_id,tab,slot,visible) VALUES(?,?,?,?)");
        var wear =
            conn.prepareStatement(
                "UPDATE p3_worn SET visible=? WHERE character_id=? AND tab=? AND slot=?")) {
      for (var group : visibility.entrySet()) {
        int tab = group.getKey();
        for (var entry : group.getValue().entrySet()) {
          int slot = entry.getKey();
          validateAvatarSlot(tab, slot);
          int visible = Boolean.TRUE.equals(entry.getValue()) ? 1 : 0;
          save.setLong(1, characterId);
          save.setInt(2, tab);
          save.setInt(3, slot);
          save.setInt(4, visible);
          save.executeUpdate();
          wear.setInt(1, visible);
          wear.setLong(2, characterId);
          wear.setInt(3, tab);
          wear.setInt(4, slot);
          wear.executeUpdate();
        }
      }
    }
  }

  private static void overwriteHiddenEquipments(
      Connection conn, long characterId, Map<Integer, Boolean> hidden) throws SQLException {
    try (var del = conn.prepareStatement("DELETE FROM p4_hidden_equipment WHERE character_id=?")) {
      del.setLong(1, characterId);
      del.executeUpdate();
    }
    if (hidden.isEmpty()) {
      return;
    }
    try (var save =
        conn.prepareStatement(
            "INSERT INTO p4_hidden_equipment(character_id,selector,hidden) VALUES(?,?,?)")) {
      for (var entry : hidden.entrySet()) {
        int selector = entry.getKey();
        validateHiddenSelector(selector);
        save.setLong(1, characterId);
        save.setInt(2, selector);
        save.setInt(3, Boolean.TRUE.equals(entry.getValue()) ? 1 : 0);
        save.executeUpdate();
      }
    }
  }

  private static String encodeAvatarVisibility(Map<Integer, Map<Integer, Boolean>> visibility) {
    if (visibility.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder();
    for (var group : new TreeMap<>(visibility).entrySet()) {
      int tab = group.getKey();
      for (var entry : new TreeMap<>(group.getValue()).entrySet()) {
        int slot = entry.getKey();
        validateAvatarSlot(tab, slot);
        sb.append(tab)
            .append(':')
            .append(slot)
            .append('=')
            .append(Boolean.TRUE.equals(entry.getValue()) ? '1' : '0')
            .append(';');
      }
    }
    return sb.toString();
  }

  private static Map<Integer, Map<Integer, Boolean>> decodeAvatarVisibility(String spec) {
    if (spec == null || spec.isEmpty()) {
      return Map.of();
    }
    var result = new TreeMap<Integer, Map<Integer, Boolean>>();
    for (String token : spec.split(";")) {
      if (token.isEmpty()) {
        continue;
      }
      int colon = token.indexOf(':');
      int eq = token.indexOf('=');
      if (colon <= 0 || eq <= colon + 1 || eq >= token.length() - 1) {
        throw new IllegalStateException("Corrupt avatar visibility spec: " + token);
      }
      int tab = parseStrictInt(token.substring(0, colon), token);
      int slot = parseStrictInt(token.substring(colon + 1, eq), token);
      validateAvatarSlot(tab, slot);
      boolean visible = parseBinaryFlag(token.substring(eq + 1), token);
      result.computeIfAbsent(tab, ignored -> new TreeMap<>()).put(slot, visible);
    }
    return immutableNestedMap(result);
  }

  private static String encodeHiddenEquipments(Map<Integer, Boolean> hidden) {
    if (hidden.isEmpty()) {
      return "";
    }
    var sb = new StringBuilder();
    for (var entry : new TreeMap<>(hidden).entrySet()) {
      int selector = entry.getKey();
      validateHiddenSelector(selector);
      sb.append(selector)
          .append('=')
          .append(Boolean.TRUE.equals(entry.getValue()) ? '1' : '0')
          .append(';');
    }
    return sb.toString();
  }

  private static Map<Integer, Boolean> decodeHiddenEquipments(String spec) {
    if (spec == null || spec.isEmpty()) {
      return Map.of();
    }
    var result = new TreeMap<Integer, Boolean>();
    for (String token : spec.split(";")) {
      if (token.isEmpty()) {
        continue;
      }
      int eq = token.indexOf('=');
      if (eq <= 0 || eq >= token.length() - 1) {
        throw new IllegalStateException("Corrupt hidden equipment spec: " + token);
      }
      int selector = parseStrictInt(token.substring(0, eq), token);
      validateHiddenSelector(selector);
      result.put(selector, parseBinaryFlag(token.substring(eq + 1), token));
    }
    return Map.copyOf(result);
  }

  private static void validateAvatarSlot(int tab, int slot) {
    if ((tab != 1 && tab != 2) || slot < 0 || slot > 14) {
      throw new IllegalArgumentException("Invalid avatar visibility slot: " + tab + ":" + slot);
    }
  }

  private static void validateHiddenSelector(int selector) {
    if (selector < 0 || selector > 31) {
      throw new IllegalArgumentException("Invalid hidden equipment selector: " + selector);
    }
  }

  private static int parseStrictInt(String raw, String token) {
    try {
      return Integer.parseInt(raw);
    } catch (NumberFormatException failure) {
      throw new IllegalStateException("Corrupt appearance preset token: " + token, failure);
    }
  }

  private static boolean parseBinaryFlag(String raw, String token) {
    if ("1".equals(raw)) {
      return true;
    }
    if ("0".equals(raw)) {
      return false;
    }
    throw new IllegalStateException("Corrupt appearance preset flag: " + token);
  }

  private static AppearanceCatalog resolveCatalog(Database db) {
    var catalog = SoloGuildProgress.catalog(db);
    return catalog != null ? catalog : AppearanceCatalog.fallback();
  }

  private static List<DisplayedPart> buildDisplayedParts(
      List<Phase3Gear.Worn> worn,
      Map<Long, Map<Integer, Integer>> palettes,
      Map<Long, String> givenNames,
      AppearanceCatalog catalog) {
    var result = new ArrayList<DisplayedPart>(worn.size());
    for (var item : worn) {
      if (!AppearanceCatalog.isValidWearSlot(item.tab(), item.slot())) {
        continue;
      }
      var channels = palettes.getOrDefault(item.instance(), Map.of());
      var rgbaColors = resolveChannelColors(channels, catalog);
      String givenName = givenNames.getOrDefault(item.serial(), "");
      result.add(
          new DisplayedPart(
              item.tab(),
              item.slot(),
              AppearanceCatalog.partForSlot(item.tab(), item.slot()),
              item.instance(),
              item.id(),
              item.grade(),
              item.enhance(),
              item.durability(),
              item.visible(),
              item.durability() <= 0.0f,
              item.pet(),
              item.set(),
              channels,
              rgbaColors,
              givenName));
    }
    result.sort(
        Comparator.comparingInt(DisplayedPart::tab).thenComparingInt(DisplayedPart::slot));
    return List.copyOf(result);
  }

  private static List<RgbaColor> resolveChannelColors(
      Map<Integer, Integer> channels, AppearanceCatalog catalog) {
    if (channels.isEmpty()) {
      return List.of();
    }
    int maxChannel =
        channels.keySet().stream()
            .filter(AppearanceCatalog::isValidChannel)
            .mapToInt(Integer::intValue)
            .max()
            .orElse(-1);
    if (maxChannel < 0) {
      return List.of();
    }
    var colors = new ArrayList<RgbaColor>(maxChannel + 1);
    for (int ch = 0; ch <= maxChannel; ch++) {
      int colorIndex = channels.getOrDefault(ch, 0);
      List<Float> rgba = catalog.resolveColor(colorIndex);
      colors.add(new RgbaColor(rgba.get(0), rgba.get(1), rgba.get(2), rgba.get(3)));
    }
    return List.copyOf(colors);
  }

  private static void rollbackReadOnly(Connection connection, Throwable primary)
      throws SQLException {
    try {
      if (!connection.getAutoCommit()) {
        connection.rollback();
      }
    } catch (SQLException rollbackErr) {
      if (primary != null) {
        primary.addSuppressed(rollbackErr);
      } else {
        throw rollbackErr;
      }
    }
  }

  private static String requireActiveCharacterName(Connection connection, long characterId)
      throws SQLException {
    try (var ps =
        connection.prepareStatement(
            "SELECT name FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown or deleted character: " + characterId);
        }
        return Objects.toString(rows.getString(1), "");
      }
    }
  }

  private static List<Phase3Gear.Worn> readWorn(Connection connection, long characterId)
      throws SQLException {
    var wornList = new ArrayList<Phase3Gear.Worn>();
    String expireCondition = WardrobeStatusBonuses.activeExpireCondition(connection, "v");
    String sql =
        """
        SELECT f.tab,f.slot,v.id,i.row_id,i.Id,v.grade,v.durability,v.item_serial,
               v.item_serial_hi,v.enhance_level,coalesce(p.visible,f.visible),
               coalesce(i.EquipInfo_PetInfoId,''),coalesce(i.EquipInfo_EquipmentSetInfoId,''),
               i.EquipInfo_Status_key,i.EquipInfo_Status_value
        FROM p3_worn f
        JOIN character_inventory v
          ON v.id=f.instance AND v.character_id=f.character_id AND v.equipped=1
        JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        LEFT JOIN p4_avatar_visibility p
          ON p.character_id=f.character_id AND p.tab=f.tab AND p.slot=f.slot
        WHERE f.character_id=?
        """
            + expireCondition
            + "\nORDER BY f.tab,f.slot\n";
    try (var ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          long serial = (rows.getLong(8) & 0xffffffffL) | (rows.getLong(9) << 32);
          wornList.add(
              new Phase3Gear.Worn(
                  rows.getInt(1), rows.getInt(2), rows.getLong(3), rows.getLong(4),
                  rows.getString(5), rows.getString(6), rows.getFloat(7), serial,
                  rows.getInt(10), rows.getInt(11) != 0, rows.getString(12),
                  rows.getString(13), rows.getString(14), rows.getString(15)));
        }
      }
    }
    return List.copyOf(wornList);
  }

  private static Map<Long, Map<Integer, Integer>> readPalettes(
      Connection connection, List<Long> instanceIds) throws SQLException {
    var ids = new ArrayList<>(new LinkedHashSet<>(instanceIds));
    if (ids.isEmpty()) {
      return Map.of();
    }
    var result = new HashMap<Long, Map<Integer, Integer>>();
    for (int start = 0; start < ids.size(); start += DYE_BATCH_SIZE) {
      readPaletteBatch(connection, ids, start, result);
    }
    return result;
  }

  private static void readPaletteBatch(
      Connection connection,
      List<Long> ids,
      int start,
      Map<Long, Map<Integer, Integer>> result)
      throws SQLException {
    int count = Math.min(DYE_BATCH_SIZE, ids.size() - start);
    String marks = String.join(",", Collections.nCopies(count, "?"));
    String sql =
        "SELECT instance,channel,color FROM p3_dye WHERE instance IN ("
            + marks
            + ") ORDER BY instance,channel";
    try (var ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < count; i++) {
        ps.setLong(i + 1, ids.get(start + i));
      }
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          result
              .computeIfAbsent(rows.getLong(1), ignored -> new TreeMap<>())
              .put(rows.getInt(2), rows.getInt(3));
        }
      }
    }
  }

  private static Map<Integer, Map<Integer, Boolean>> readAvatarVisibility(
      Connection connection, long characterId, List<Phase3Gear.Worn> worn) throws SQLException {
    var byTab = new TreeMap<Integer, Map<Integer, Boolean>>();
    try (var ps =
        connection.prepareStatement(
            "SELECT tab,slot,visible FROM p4_avatar_visibility WHERE character_id=? ORDER BY tab,slot")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          byTab
              .computeIfAbsent(rows.getInt(1), ignored -> new TreeMap<>())
              .put(rows.getInt(2), rows.getInt(3) != 0);
        }
      }
    }
    for (var item : worn) {
      if (item.tab() == 1 || item.tab() == 2) {
        byTab
            .computeIfAbsent(item.tab(), ignored -> new TreeMap<>())
            .putIfAbsent(item.slot(), item.visible());
      }
    }
    return immutableNestedMap(byTab);
  }

  private static Map<Integer, Boolean> readHiddenEquipments(
      Connection connection, long characterId) throws SQLException {
    var result = new TreeMap<Integer, Boolean>();
    try (var ps =
        connection.prepareStatement(
            "SELECT selector,hidden FROM p4_hidden_equipment WHERE character_id=? ORDER BY selector")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        while (rows.next()) {
          result.put(rows.getInt(1), rows.getInt(2) != 0);
        }
      }
    }
    return Map.copyOf(result);
  }

  private static long readRevision(Connection connection, long characterId) throws SQLException {
    if (!hasTable(connection, "p3_status_revision")) {
      return 0L;
    }
    try (var ps =
        connection.prepareStatement("SELECT revision FROM p3_status_revision WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (var rows = ps.executeQuery()) {
        return rows.next() ? rows.getLong(1) : 0L;
      }
    }
  }

  private static boolean hasTable(Connection connection, String tableName) throws SQLException {
    try (var ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (var rows = ps.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static Map<Integer, Map<Integer, Boolean>> immutableNestedMap(
      Map<Integer, Map<Integer, Boolean>> source) {
    var outer = new TreeMap<Integer, Map<Integer, Boolean>>();
    for (var entry : source.entrySet()) {
      outer.put(entry.getKey(), Map.copyOf(new TreeMap<>(entry.getValue())));
    }
    return Map.copyOf(outer);
  }
}
