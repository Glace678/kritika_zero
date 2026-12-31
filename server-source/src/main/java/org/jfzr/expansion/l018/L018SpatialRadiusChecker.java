/* 【模块职责】只读校验 0x1B6D 触发时的当前地图/扇区归属、LocationConditionInfo 区域以及 NPC 交互半径。
 * 【上游入口与下游输出】由 L018EventQuestActivationGuard 调用；只读查询 QuestSceneDao.locationsAt、StageInfo、Sector、FixedNpc 与 Session。
 * 【线程模型与不变量】无状态只读校验，不修改会话坐标或场景表；非有限坐标或缺失坐标一律拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.expansion.L018EventActivationGuardTest。
 */

package org.jfzr.expansion.l018;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l018.L018ActivationResult.ErrorCode;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;

final class L018SpatialRadiusChecker {
  private L018SpatialRadiusChecker() {}

  static L018ActivationResult checkSpatialAndNpc(
      Connection conn,
      Session session,
      QuestRulesDao.Rule rule,
      String eventTriggerKey,
      float maxNpcInteractRadius)
      throws SQLException {
    String currentStage = safeText(session.currentStage());
    if (currentStage.isEmpty()) {
      return L018ActivationResult.reject(
          ErrorCode.STAGE_MISMATCH, "session has no active stage or village");
    }
    float[] playerPos = validScenePosition(session);
    if (playerPos == null) {
      return L018ActivationResult.reject(
          ErrorCode.LOCATION_OUT_OF_RANGE, "missing or non-finite scene position");
    }
    String currentSector = resolveCurrentSector(session);
    String acceptNpc = safeText(rule.root().value("AcceptNpc"));
    L018ActivationResult stageCheck = checkAllowedStage(rule, currentStage, acceptNpc);
    if (stageCheck != null) {
      return stageCheck;
    }
    if (!acceptNpc.isEmpty()) {
      return checkNpcTriggeredQuest(
          conn,
          rule,
          playerPos,
          currentStage,
          currentSector,
          acceptNpc,
          eventTriggerKey,
          maxNpcInteractRadius);
    }
    return checkLocationTrigger(conn, playerPos, currentStage, currentSector, eventTriggerKey);
  }

  private static L018ActivationResult checkAllowedStage(
      QuestRulesDao.Rule rule, String currentStage, String acceptNpc) {
    Set<String> allowedStages = extractAllowedStages(rule);
    if (allowedStages.isEmpty()) {
      if (acceptNpc.isEmpty()) {
        return L018ActivationResult.reject(
            ErrorCode.STAGE_MISMATCH, "quest has no allowed StageIds configured: " + rule.id());
      }
      return null;
    }
    for (String stage : allowedStages) {
      if (stage.equalsIgnoreCase(currentStage)) {
        return null;
      }
    }
    return L018ActivationResult.reject(
        ErrorCode.STAGE_MISMATCH,
        "stage " + currentStage + " not allowed for quest " + rule.id());
  }

  private static L018ActivationResult checkNpcTriggeredQuest(
      Connection conn,
      QuestRulesDao.Rule rule,
      float[] playerPos,
      String currentStage,
      String currentSector,
      String acceptNpc,
      String eventTriggerKey,
      float maxNpcInteractRadius)
      throws SQLException {
    L018ActivationResult npcCheck =
        checkNpcInteractRadius(
            conn, rule, playerPos, currentStage, currentSector, acceptNpc, maxNpcInteractRadius);
    if (npcCheck != null) {
      return npcCheck;
    }
    if (isExplicitLocationBinding(conn, currentStage, currentSector, eventTriggerKey)) {
      List<String> matched = queryLocationsAt(conn, currentStage, currentSector, playerPos[0], playerPos[2]);
      if (!matched.contains(eventTriggerKey)) {
        return L018ActivationResult.reject(
            ErrorCode.LOCATION_OUT_OF_RANGE,
            "position outside bound event trigger " + eventTriggerKey);
      }
    }
    return null;
  }

  private static boolean isExplicitLocationBinding(
      Connection conn, String currentStage, String currentSector, String eventTriggerKey)
      throws SQLException {
    if (currentSector.isEmpty()
        || eventTriggerKey.isEmpty()
        || L018EventQuestActivationGuard.DEFAULT_EVENT_KEY.equals(eventTriggerKey)) {
      return false;
    }
    return hasLocationConditions(conn, currentStage, currentSector)
        && isConfiguredLocationEvent(conn, currentStage, currentSector, eventTriggerKey);
  }

  private static Set<String> extractAllowedStages(QuestRulesDao.Rule rule) {
    Set<String> stages = new LinkedHashSet<>();
    for (String entry : rule.root().child("StageIds").strings()) {
      addPipeSeparated(stages, entry);
    }
    addPipeSeparated(stages, rule.root().value("StageIds"));
    return stages;
  }

  private static void addPipeSeparated(Set<String> target, String raw) {
    if (raw == null || raw.isBlank()) {
      return;
    }
    for (String token : raw.split("\\|")) {
      String trimmed = token.trim();
      if (!trimmed.isEmpty()) {
        target.add(trimmed);
      }
    }
  }

  private static L018ActivationResult checkLocationTrigger(
      Connection conn,
      float[] pos,
      String currentStage,
      String currentSector,
      String eventTriggerKey)
      throws SQLException {
    if (currentSector.isEmpty()) {
      return L018ActivationResult.reject(
          ErrorCode.LOCATION_OUT_OF_RANGE, "missing current sector for location trigger");
    }
    if (!hasLocationConditions(conn, currentStage, currentSector)) {
      return L018ActivationResult.reject(
          ErrorCode.LOCATION_OUT_OF_RANGE,
          "no ENTER_LOCATION trigger configured in " + currentStage + "/" + currentSector);
    }
    List<String> matched = queryLocationsAt(conn, currentStage, currentSector, pos[0], pos[2]);
    if (matched.isEmpty()) {
      return L018ActivationResult.reject(
          ErrorCode.LOCATION_OUT_OF_RANGE,
          "position outside ENTER_LOCATION trigger in " + currentStage + "/" + currentSector);
    }
    boolean hasExplicitKey =
        !eventTriggerKey.isEmpty()
            && !L018EventQuestActivationGuard.DEFAULT_EVENT_KEY.equals(eventTriggerKey);
    if (hasExplicitKey && !matched.contains(eventTriggerKey)) {
      return L018ActivationResult.reject(
          ErrorCode.LOCATION_OUT_OF_RANGE,
          "position outside event trigger " + eventTriggerKey);
    }
    return null;
  }

  private static L018ActivationResult checkNpcInteractRadius(
      Connection conn,
      QuestRulesDao.Rule rule,
      float[] playerPos,
      String currentStage,
      String currentSector,
      String npcId,
      float maxRadius)
      throws SQLException {
    List<double[]> npcPositions = findNpcPositions(conn, rule, currentStage, currentSector, npcId);
    if (npcPositions.isEmpty()) {
      return L018ActivationResult.reject(
          ErrorCode.NPC_NOT_IN_SCENE,
          "NPC " + npcId + " not present in " + currentStage + "/" + currentSector);
    }
    double minDistance = Double.POSITIVE_INFINITY;
    for (double[] npcPos : npcPositions) {
      double distance = computeDistance(playerPos, npcPos);
      if (distance < minDistance) {
        minDistance = distance;
      }
    }
    if (!Double.isFinite(minDistance) || minDistance > maxRadius) {
      return L018ActivationResult.reject(
          ErrorCode.NPC_OUT_OF_RANGE,
          "NPC " + npcId + " distance " + minDistance + " exceeds " + maxRadius);
    }
    return null;
  }

  private static List<double[]> findNpcPositions(
      Connection conn, QuestRulesDao.Rule rule, String stage, String sector, String npcId)
      throws SQLException {
    List<double[]> positions = new ArrayList<>();
    if (TradeModels.tableExists(conn, "StageInfo") && TradeModels.tableExists(conn, "Sector")) {
      collectSceneTableNpcs(conn, stage, sector, npcId, positions);
    }
    collectCreateNpcInfoPositions(rule, stage, sector, npcId, positions);
    return positions;
  }

  private static void collectSceneTableNpcs(
      Connection conn, String stage, String sector, String npcId, List<double[]> positions)
      throws SQLException {
    if (TradeModels.tableExists(conn, "FixedNpc")) {
      queryDirectFixedNpcs(conn, stage, sector, npcId, positions);
      if (TradeModels.tableExists(conn, "FixedNpcByQuest")) {
        queryQuestFixedNpcs(conn, stage, sector, npcId, positions);
      }
    }
    if (TradeModels.tableExists(conn, "PopInfo")) {
      queryPopInfoNpcs(conn, stage, sector, npcId, positions);
      if (hasAdditionalPopTables(conn)) {
        queryAdditionalPopInfoNpcs(conn, stage, sector, npcId, positions);
      }
    }
  }

  private static boolean hasAdditionalPopTables(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "PopGroupInfo")
        && TradeModels.tableExists(conn, "AdditionalNpcPopInfo")
        && TradeModels.tableExists(conn, "AdditionalNpcPopInfosType");
  }

  private static void queryDirectFixedNpcs(
      Connection conn, String stage, String sector, String npcId, List<double[]> out)
      throws SQLException {
    String sql =
        "SELECT f.Position FROM FixedNpc f "
            + "JOIN Sector s ON f._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=s.row_id "
            + "JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id "
            + "WHERE t.Id=? AND (?='' OR s.Id=?) AND f.Id=?";
    collectVectors(conn, sql, stage, sector, npcId, out);
  }

  private static void queryQuestFixedNpcs(
      Connection conn, String stage, String sector, String npcId, List<double[]> out)
      throws SQLException {
    String sql =
        "SELECT f.Position FROM FixedNpcByQuest q "
            + "JOIN FixedNpc f ON f._parent_table='FixedNpcByQuest' AND CAST(f._parent_row_id AS INTEGER)=q.row_id "
            + "JOIN Sector s ON q._parent_table='Sector' AND CAST(q._parent_row_id AS INTEGER)=s.row_id "
            + "JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id "
            + "WHERE t.Id=? AND (?='' OR s.Id=?) AND f.Id=? AND LOWER(COALESCE(q.Visible,'true'))='true'";
    collectVectors(conn, sql, stage, sector, npcId, out);
  }

  private static void queryPopInfoNpcs(
      Connection conn, String stage, String sector, String npcId, List<double[]> out)
      throws SQLException {
    String sql =
        "SELECT p.Position FROM PopInfo p "
            + "JOIN Sector s ON p._parent_table='Sector' AND CAST(p._parent_row_id AS INTEGER)=s.row_id "
            + "JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id "
            + "WHERE t.Id=? AND (?='' OR s.Id=?) AND p.NpcId=?";
    collectVectors(conn, sql, stage, sector, npcId, out);
  }

  private static void queryAdditionalPopInfoNpcs(
      Connection conn, String stage, String sector, String npcId, List<double[]> out)
      throws SQLException {
    String sql =
        "SELECT p.Position FROM PopInfo p "
            + "JOIN PopGroupInfo g ON p._parent_table='PopGroupInfo' AND CAST(p._parent_row_id AS INTEGER)=g.row_id "
            + "JOIN AdditionalNpcPopInfo i ON g._parent_table='AdditionalNpcPopInfo' AND CAST(g._parent_row_id AS INTEGER)=i.row_id "
            + "JOIN AdditionalNpcPopInfosType at ON i._parent_table='AdditionalNpcPopInfosType' AND CAST(i._parent_row_id AS INTEGER)=at.row_id "
            + "JOIN Sector s ON at._parent_table='Sector' AND CAST(at._parent_row_id AS INTEGER)=s.row_id "
            + "JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id "
            + "WHERE t.Id=? AND (?='' OR s.Id=?) AND p.NpcId=?";
    collectVectors(conn, sql, stage, sector, npcId, out);
  }

  private static void collectCreateNpcInfoPositions(
      QuestRulesDao.Rule rule, String stage, String sector, String npcId, List<double[]> out) {
    for (QuestRulesDao.Value entry : rule.root().child("CreateNpcInfos").children()) {
      QuestRulesDao.Value sectorInfo = entry.child("SectorInfo");
      if (!matchesStageAndSector(sectorInfo, stage, sector)) {
        continue;
      }
      collectCreateNpcGroup(entry.child("CreateNpcs"), npcId, out);
      collectCreateNpcGroup(entry.child("CreateMiscs"), npcId, out);
    }
  }

  private static boolean matchesStageAndSector(
      QuestRulesDao.Value sectorInfo, String stage, String sector) {
    String entryStage = safeText(sectorInfo.value("StageId"));
    if (!entryStage.equalsIgnoreCase(stage)) {
      return false;
    }
    if (sector.isEmpty()) {
      return true;
    }
    String entrySector = safeText(sectorInfo.value("SectorId"));
    return entrySector.equalsIgnoreCase(sector);
  }

  private static void collectCreateNpcGroup(
      QuestRulesDao.Value group, String npcId, List<double[]> out) {
    for (QuestRulesDao.Value item : group.children()) {
      if (!npcId.equals(safeText(item.value("NpcId")))) {
        continue;
      }
      double[] vec = SdbSectorReader.parseVec(item.value("Position"));
      if (isValidVector(vec)) {
        out.add(vec);
      }
    }
  }

  private static void collectVectors(
      Connection conn, String sql, String stage, String sector, String npcId, List<double[]> out)
      throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setString(2, sector);
      ps.setString(3, sector);
      ps.setString(4, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          double[] vec = SdbSectorReader.parseVec(rs.getString(1));
          if (isValidVector(vec)) {
            out.add(vec);
          }
        }
      }
    }
  }

  private static boolean hasLocationConditions(Connection conn, String stage, String sector)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "LocationConditionInfo")
        || !TradeModels.tableExists(conn, "SectorSpecificEventInfo")
        || !TradeModels.tableExists(conn, "Sector")
        || !TradeModels.tableExists(conn, "StageInfo")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM LocationConditionInfo l "
            + "JOIN SectorSpecificEventInfo e ON l._parent_table='SectorSpecificEventInfo' "
            + "AND CAST(l._parent_row_id AS INTEGER)=e.row_id "
            + "JOIN Sector s ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id "
            + "JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id "
            + "WHERE t.Id=? AND s.Id=? AND e.Condition_SpecificConditionType='ENTER_LOCATION' "
            + "AND CAST(l.UserCount AS INTEGER)=1 LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setString(2, sector);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static boolean isConfiguredLocationEvent(
      Connection conn, String stage, String sector, String eventId) throws SQLException {
    String sql =
        "SELECT 1 FROM SectorSpecificEventInfo e "
            + "JOIN Sector s ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id "
            + "JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id "
            + "WHERE t.Id=? AND s.Id=? AND e.Id=? "
            + "AND e.Condition_SpecificConditionType='ENTER_LOCATION' LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, stage);
      ps.setString(2, sector);
      ps.setString(3, eventId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static List<String> queryLocationsAt(
      Connection conn, String stage, String sector, double x, double z) throws SQLException {
    try {
      return QuestSceneDao.locationsAt(conn, stage, sector, x, z);
    } catch (SQLException sqlEx) {
      throw sqlEx;
    } catch (Exception failure) {
      throw new SQLException("QuestSceneDao.locationsAt failed", failure);
    }
  }

  private static double computeDistance(float[] playerPos, double[] npcPos) {
    if (npcPos.length == 2) {
      return Math.hypot(playerPos[0] - npcPos[0], playerPos[2] - npcPos[1]);
    }
    double dx = playerPos[0] - npcPos[0];
    double dy = playerPos[1] - npcPos[1];
    double dz = playerPos[2] - npcPos[2];
    return Math.sqrt(dx * dx + dy * dy + dz * dz);
  }

  private static float[] validScenePosition(Session session) {
    float[] pos = session.scenePosition();
    if (pos == null || pos.length < 3) {
      return null;
    }
    for (int i = 0; i < 3; i++) {
      if (!Float.isFinite(pos[i])) {
        return null;
      }
    }
    return pos;
  }

  private static boolean isValidVector(double[] vec) {
    if (vec == null || (vec.length != 2 && vec.length != 3)) {
      return false;
    }
    for (double component : vec) {
      if (!Double.isFinite(component)) {
        return false;
      }
    }
    return true;
  }

  private static String resolveCurrentSector(Session session) {
    String combatSector = safeText(session.combatSector());
    if (!combatSector.isEmpty()) {
      return combatSector;
    }
    return safeText(session.entrySector());
  }

  private static String safeText(String raw) {
    return raw == null ? "" : raw.trim();
  }
}
