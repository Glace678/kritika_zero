// 【模块职责】保存村庄姿态、返回点和场景发布标志。
// 【上游入口与下游输出】Session 在选角、返城与展示期间更新本角色状态。
// 【线程模型与不变量】每一连接独立保存坐标与标志，不替代服务器位置判定。
// 【安全修改指南（供人类与轻量 AI 阅读）】恢复角色后核对朝向、返回点及发布次数。
// Village pose, return reports and scene publication flags.
// Updated on the owning game session event loop; field visibility semantics are unchanged.
package org.jfzr.session;

import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.protocol.RoleBusinessFrames;

final class SessionVillagePose {
  static final float MAX_SCENE_COORD = (float) VillageMotionFields.DEFAULT_MAX_WORLD_COORD;
  private volatile int playerSerial;
  private volatile float[] scenePosition;
  private volatile float[] sceneDirection;
  private volatile StageLicenseDao.ReturnPoint pendingVillageReturn;
  private volatile StageLicenseDao.ReturnPoint latestVillageReport;
  private volatile StageLicenseDao.ReturnPoint previousVillageReport;
  private volatile StageLicenseDao.ReturnPoint gateReturnPoint;
  private volatile StageLicenseDao.ReturnPoint gateTriggerReport;
  private volatile boolean villageGateEntered;
  private volatile RoleBusinessFrames.Scene sceneIdentity;
  private volatile boolean identityFrameSent;
  private volatile boolean enter151Pending;
  private volatile boolean villageEntry;
  private volatile long villageEnteredAtMillis;
  private volatile boolean villageASent;
  private volatile boolean villageCSent;
  private volatile boolean hasTownTravelStamp;
  private volatile long lastTownTravelNanos;
  private volatile boolean hasInvalidTownWarnStamp;
  private volatile long lastInvalidTownWarnNanos;

  StageLicenseDao.ReturnPoint pendingVillageReturn() {
    return this.pendingVillageReturn;
  }

  void pendingVillageReturn(StageLicenseDao.ReturnPoint inputPendingVillageReturn) {
    this.pendingVillageReturn = inputPendingVillageReturn;
  }

  boolean villageGateEntered() {
    return this.villageGateEntered;
  }

  StageLicenseDao.ReturnPoint gateReturnPoint() {
    return this.gateReturnPoint;
  }

  void recordVillagePosition(StageLicenseDao.ReturnPoint inputLatestVillageReport) {
    StageLicenseDao.ReturnPoint returnPoint = this.latestVillageReport;
    if (returnPoint != null
        && returnPoint.characterId() == inputLatestVillageReport.characterId()
        && returnPoint.village().equals(inputLatestVillageReport.village())
        && returnPoint.sector().equals(inputLatestVillageReport.sector())) {
      if (returnPoint.equals(inputLatestVillageReport)) {
        return;
      }

      this.previousVillageReport = returnPoint;
    } else {
      this.clearVillagePositionReports();
    }

    this.latestVillageReport = inputLatestVillageReport;
  }

  void captureVillageGateReturn() {
    if (!this.villageGateEntered || this.gateTriggerReport != this.latestVillageReport) {
      this.gateReturnPoint = this.previousVillageReport;
      this.gateTriggerReport = this.latestVillageReport;
      this.villageGateEntered = true;
    }
  }

  void clearVillagePositionReports() {
    this.latestVillageReport = null;
    this.previousVillageReport = null;
    this.gateReturnPoint = null;
    this.gateTriggerReport = null;
    this.villageGateEntered = false;
  }

  RoleBusinessFrames.Scene sceneIdentity() {
    return this.sceneIdentity;
  }

  void sceneIdentity(RoleBusinessFrames.Scene inputSceneIdentity) {
    this.sceneIdentity = inputSceneIdentity;
    this.clearVillagePositionReports();
    if (inputSceneIdentity != null) {
      this.scenePosition(
          new float[] {inputSceneIdentity.x(), inputSceneIdentity.y(), inputSceneIdentity.z()});
      this.sceneDirection(
          new float[] {inputSceneIdentity.dx(), inputSceneIdentity.dy(), inputSceneIdentity.dz()});
    }
  }

  float[] scenePosition() {
    float[] positionCopy = this.scenePosition;
    return positionCopy == null ? null : (float[]) positionCopy.clone();
  }

  void scenePosition(float[] coordinates) {
    this.scenePosition = sceneVector(coordinates);
  }

  float[] sceneDirection() {
    float[] directionCopy = this.sceneDirection;
    return directionCopy == null ? null : (float[]) directionCopy.clone();
  }

  void sceneDirection(float[] direction) {
    this.sceneDirection = sceneVector(direction);
  }

  private static float[] sceneVector(float[] components) {
    if (components == null) {
      return null;
    }
    if (components.length != 3) {
      throw new IllegalArgumentException("Scene vector requires three coordinates");
    }
    for (float component : components) {
      if (!Float.isFinite(component)) {
        throw new IllegalArgumentException("Nonfinite scene coordinate");
      }
      if (Math.abs(component) > MAX_SCENE_COORD) {
        throw new IllegalArgumentException("Scene coordinate out of world bounds");
      }
    }
    return components.clone();
  }

  int playerSerial() {
    return this.playerSerial;
  }

  void playerSerial(int inputPlayerSerial) {
    this.playerSerial = inputPlayerSerial;
  }

  boolean enter151Pending() {
    return this.enter151Pending;
  }

  void enter151Pending(boolean inputEnter151Pending) {
    this.enter151Pending = inputEnter151Pending;
  }

  boolean villageEntry() {
    return this.villageEntry;
  }

  void villageEntry(boolean inputVillageEntry) {
    boolean wasInVillage = this.villageEntry;
    this.villageEntry = inputVillageEntry;
    if (inputVillageEntry) {
      if (!wasInVillage || this.villageEnteredAtMillis <= 0L) {
        this.villageEnteredAtMillis = System.currentTimeMillis();
      }
    } else {
      this.villageEnteredAtMillis = 0L;
    }
  }

  long villageEnteredAtMillis() {
    return this.villageEnteredAtMillis;
  }

  void villageEnteredAtMillis(long inputVillageEnteredAtMillis) {
    this.villageEnteredAtMillis = Math.max(0L, inputVillageEnteredAtMillis);
  }

  boolean villageASent() {
    return this.villageASent;
  }

  void villageASent(boolean inputVillageASent) {
    this.villageASent = inputVillageASent;
  }

  boolean villageCSent() {
    return this.villageCSent;
  }

  void villageCSent(boolean inputVillageCSent) {
    this.villageCSent = inputVillageCSent;
  }

  boolean identityFrameSent() {
    return this.identityFrameSent;
  }

  void identityFrameSent(boolean inputIdentityFrameSent) {
    this.identityFrameSent = inputIdentityFrameSent;
  }

  void resetForCharacterSwitch() {
    this.playerSerial = 0;
    this.sceneIdentity = null;
    this.scenePosition = null;
    this.sceneDirection = null;
    this.identityFrameSent = false;
    this.enter151Pending = false;
    this.villageEntry = false;
    this.villageEnteredAtMillis = 0L;
    this.villageASent = false;
    this.villageCSent = false;
    this.pendingVillageReturn = null;
    this.clearTownTravelState();
    this.clearVillagePositionReports();
  }

  boolean hasTownTravelStamp() {
    return this.hasTownTravelStamp;
  }

  long lastTownTravelNanos() {
    return this.lastTownTravelNanos;
  }

  void recordTownTravelNanos(long nowNanos) {
    this.lastTownTravelNanos = nowNanos;
    this.hasTownTravelStamp = true;
  }

  boolean shouldLogInvalidTownTravel(long nowNanos, long minIntervalNanos) {
    if (this.hasInvalidTownWarnStamp) {
      long elapsed = nowNanos - this.lastInvalidTownWarnNanos;
      if (elapsed >= 0L && elapsed < minIntervalNanos) {
        return false;
      }
    }
    this.lastInvalidTownWarnNanos = nowNanos;
    this.hasInvalidTownWarnStamp = true;
    return true;
  }

  void clearTownTravelState() {
    this.hasTownTravelStamp = false;
    this.lastTownTravelNanos = 0L;
    this.hasInvalidTownWarnStamp = false;
    this.lastInvalidTownWarnNanos = 0L;
  }
}
