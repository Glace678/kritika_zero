// Inventory restore, equipment revisions and published status projections.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import java.util.LinkedHashMap;
import java.util.Map;
import org.jfzr.data.dao.EquipmentSnapshot;

final class SessionEquipmentView {
  private int pendingInventoryRestore;
  private volatile boolean playerSelected;
  private EquipmentSnapshot equipmentSnapshot;
  private String equipmentPublishedRevision;
  private String actorStatusPublishedRevision;
  private Map<String, Double> actorStatusValues = Map.of();
  private boolean equipmentWatchStarted;
  private final Map<Long, String> equipmentListRevisions = new LinkedHashMap<>();

  int pendingInventoryRestore() {
    return this.pendingInventoryRestore;
  }

  void pendingInventoryRestore(int inputPendingInventoryRestore) {
    this.pendingInventoryRestore = inputPendingInventoryRestore;
  }

  boolean playerSelected() {
    return this.playerSelected;
  }

  EquipmentSnapshot equipmentSnapshot() {
    return this.equipmentSnapshot;
  }

  void equipmentSnapshot(EquipmentSnapshot inputEquipmentSnapshot) {
    this.equipmentSnapshot = inputEquipmentSnapshot;
  }

  String equipmentPublishedRevision() {
    return this.equipmentPublishedRevision;
  }

  void equipmentPublishedRevision(String inputEquipmentPublishedRevision) {
    this.equipmentPublishedRevision = inputEquipmentPublishedRevision;
  }

  String actorStatusPublishedRevision() {
    return this.actorStatusPublishedRevision;
  }

  void actorStatusPublishedRevision(String inputActorStatusPublishedRevision) {
    this.actorStatusPublishedRevision = inputActorStatusPublishedRevision;
  }

  Map<String, Double> actorStatusValues() {
    return this.actorStatusValues;
  }

  void actorStatusValues(Map<String, Double> statusValues) {
    this.actorStatusValues = Map.copyOf(statusValues);
  }

  boolean equipmentWatchStarted() {
    return this.equipmentWatchStarted;
  }

  Map<Long, String> equipmentListRevisions() {
    return this.equipmentListRevisions;
  }

  void equipmentWatchStarted(boolean inputEquipmentWatchStarted) {
    this.equipmentWatchStarted = inputEquipmentWatchStarted;
  }

  void playerSelected(boolean inputPlayerSelected) {
    this.playerSelected = inputPlayerSelected;
  }
}
