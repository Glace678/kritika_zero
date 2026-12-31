// 【模块职责】组织场景角色的姿态与进度展示字段。
// 【上游入口与下游输出】场景业务帧输入已确认角色，返回当前场景视图。
// 【线程模型与不变量】只读本次快照，不驱动移动或进度提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】对照初始和更新视图，不改变数值公式。
// Ordinary pose and progression fields for scene actors.
package org.jfzr.protocol;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.AwakeningProgressionDao;
import org.jfzr.feature.VehicleValidationService;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.protocol.RoleBusinessFrames.Snapshot;
import org.jfzr.protocol.RoleBusinessFrames.Scene;

final class RoleSceneProjection {
  private final GameContext ctx;
  private final RolePanelValues panels;

  RoleSceneProjection(GameContext ctx, RolePanelValues panels) {
    this.ctx = ctx;
    this.panels = panels;
  }

  RoleBusinessFrames.Scene scene(Session clientSession, float[] floatArray) {
    if (clientSession == null
        || clientSession.characterId() <= 0
        || floatArray == null
        || floatArray.length != 3) {
      throw new IllegalArgumentException("Missing scene character/position");
    }
    int sceneSerial = this.ctx.sessions().sceneSerial(clientSession);
    Map<String, String> lookup = sceneRules();
    float[] currentFloatArray =
        new float[] {
          Float.parseFloat(rule(lookup, "scale_x")),
          Float.parseFloat(rule(lookup, "scale_y")),
          Float.parseFloat(rule(lookup, "scale_z"))
        };

    currentFloatArray = sceneClassScale(clientSession, currentFloatArray);
    return new RoleBusinessFrames.Scene(
        sceneSerial,
        Integer.parseUnsignedInt(rule(lookup, "object_type")),
        Integer.parseUnsignedInt(rule(lookup, "collision_group")),
        rule(lookup, "team"),
        floatArray[0],
        floatArray[1],
        floatArray[2],
        Float.parseFloat(rule(lookup, "direction_x")),
        Float.parseFloat(rule(lookup, "direction_y")),
        Float.parseFloat(rule(lookup, "direction_z")),
        currentFloatArray[0],
        currentFloatArray[1],
        currentFloatArray[2],
        ThreadLocalRandom.current().nextInt(),
        true,
        clientSession.villageEntry());
  }

  private Map<String, String> sceneRules() {
    Map<String, String> lookup = new HashMap<>();

    try (Connection connection = this.ctx.database().open();
        Statement statement = connection.createStatement();
        ResultSet rows =
            statement.executeQuery("SELECT key,value FROM role_protocol_scene_rule"); ) {
      while (rows.next()) {
        lookup.put(rows.getString(1), rows.getString(2));
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read player scene rules failed", sqlFailure);
    }

    return lookup;
  }

  private float[] sceneClassScale(Session clientSession, float[] currentFloatArray) {
    try (Connection currentConnection = this.ctx.database().open();
        PreparedStatement findGameCharacter =
            currentConnection.prepareStatement(
                "SELECT ci.Scale FROM game_character ch JOIN ClassInfo ci ON CAST(ci.ClassType AS"
                    + " INTEGER)=ch.class_id WHERE ch.id=? ORDER BY ci.row_id LIMIT 1"); ) {
      findGameCharacter.setLong(1, (long) clientSession.characterId());

      try (ResultSet currentRows = findGameCharacter.executeQuery()) {
        if (!currentRows.next()) {
          throw new IllegalArgumentException("Unknown scene character");
        }

        String text = currentRows.getString(1);
        if (text != null && !text.isBlank()) {
          double[] amounts = SdbSectorReader.parseVec(text);
          if (amounts == null || amounts.length != 3) {
            throw new IllegalStateException("Invalid ClassInfo.Scale");
          }

          currentFloatArray =
              new float[] {(float) amounts[0], (float) amounts[1], (float) amounts[2]};
        }
      }
    } catch (SQLException currentSqlFailure) {
      throw new IllegalStateException("Read class scene scale failed", currentSqlFailure);
    }

    return currentFloatArray;
  }

  private static String rule(Map<String, String> lookup, String ruleKey) {
    String text = (String) lookup.get(ruleKey);
    if (text != null && !text.isBlank()) {
      return text;
    } else {
      throw new IllegalStateException("Missing player scene rule " + ruleKey);
    }
  }

  Packet scenePlayer(
      RoleBusinessFrames.Snapshot inputSnapshot, RoleBusinessFrames.Scene inputScene) {
    return encodeScenePlayer(inputSnapshot, inputScene, RoleAppearanceValues.maximum(inputSnapshot, "MaxMp"));
  }

  /** Only the owning connection can provide current MP; status MaxMp remains the panel cap. */
  Packet scenePlayer(Snapshot snapshot, Scene scene, Session owner) {
    double current = owner.sceneMp(snapshot.account(), snapshot.character(), scene.actorSerial());
    return encodeScenePlayer(snapshot, scene, displayedMp(current, RoleAppearanceValues.maximum(snapshot, "MaxMp")));
  }

  static long displayedMp(double current, long cap) {
    if (cap < 0 || cap > Integer.MAX_VALUE || !Double.isFinite(current)
        || (current < 0.0 && current != -1.0)) {
      throw new IllegalArgumentException("Invalid scene MP");
    }
    return current == -1.0 ? cap : (long) Math.min(current, cap);
  }

  private Packet encodeScenePlayer(Snapshot inputSnapshot, Scene inputScene, long currentMp) {
    Map<String, Object> lookup = new LinkedHashMap<>();
    putScenePose(lookup, inputSnapshot, inputScene, currentMp);
    putSceneProgression(lookup, inputSnapshot, inputScene);

    Map currentLookup = this.panels.businessStatuses(inputSnapshot);
    Map localLookup =
        RoleAppearanceValues.m(
            "Player",
            lookup,
            "Status",
            currentLookup,
            "Skills",
            inputSnapshot.skills(),
            "MinimumEquipRenderInfos",
            this.panels.render(inputSnapshot),
            "IsStageMaster",
            inputScene.stageMaster() ? 1L : 0L,
            "BenefitType",
            0L,
            "SelectedSkillTabIndex",
            inputSnapshot.dynamicInfo().get("SelectedSkillTabIndex"),
            "IsMembership",
            inputSnapshot.vip().membership() ? 1L : 0L,
            "SubAvatarSlots",
            List.of(),
            "ImprintingSlots",
            List.of(),
            "ItemEffectPeriods",
            List.of(),
            "AvatarSetVisualEffectInfos",
            List.of(),
            "VipStep",
            RoleLifecycleValues.sceneVipStep(this.ctx.database(), inputSnapshot.vip().step()),
            "GraduateMentorName",
            "");
    return new Packet(7641, RoleScenePlayerNativeCodec.encode(localLookup));
  }

  private void putScenePose(
      Map<String, Object> lookup, Snapshot inputSnapshot, Scene inputScene, long currentMp) {
    lookup.putAll(
        RoleAppearanceValues.m(
            "Serial",
            Integer.toUnsignedLong(inputScene.actorSerial()),
            "ActionListId",
            inputSnapshot.actionList(),
            "ActorId",
            inputSnapshot.character().name(),
            "Position",
            RoleAppearanceValues.vec(inputScene.x(), inputScene.y(), inputScene.z()),
            "Direction",
            RoleAppearanceValues.vec(inputScene.dx(), inputScene.dy(), inputScene.dz()),
            "Scale",
            RoleAppearanceValues.vec(inputScene.sx(), inputScene.sy(), inputScene.sz()),
            "ObjectType",
            Integer.toUnsignedLong(inputScene.objectType()),
            "Buffs",
            RoleAppearanceValues.m("List", List.of(), "NextSerial", 0L),
            "DefaultActionId",
            inputSnapshot.defaultAction(),
            "RandomSeed",
            Integer.toUnsignedLong(inputScene.randomSeed()),
            "Team",
            inputScene.team(),
            "Level",
            (long) inputSnapshot.character().level(),
            "CollisionGroup",
            Integer.toUnsignedLong(inputScene.collisionGroup()),
            "IsControllable",
            1L,
            "Hp",
            RoleAppearanceValues.maximum(inputSnapshot, "MaxHp"),
            "MaxHp",
            RoleAppearanceValues.maximum(inputSnapshot, "MaxHp"),
            "IsDead",
            0L,
            "Mp",
            currentMp,
            "MaxMp",
            RoleAppearanceValues.maximum(inputSnapshot, "MaxMp")));
  }

  private void putSceneProgression(
      Map<String, Object> lookup, Snapshot inputSnapshot, Scene inputScene) {
    long characterId = inputSnapshot.character().id();
    long tierAttackPower =
        AwakeningProgressionDao.readTierAttackPower(this.ctx.database(), characterId);
    AwakeningProgressionDao.State awakening =
        AwakeningProgressionDao.read(this.ctx.database(), characterId);
    List<Map<String, Object>> awakeningPoints =
        List.of(
            RoleAppearanceValues.m("Value", (long) awakening.awakeningPoints()),
            RoleAppearanceValues.m("Value", 0L));
    lookup.putAll(
        RoleAppearanceValues.m(
            "PlayerSerial",
            inputSnapshot.playerSerial(),
            "ClassType",
            inputSnapshot.classCode(),
            "CustomizingData",
            inputSnapshot.customizing(),
            "TierAttackPower",
            tierAttackPower,
            "IsAwaken",
            awakening.awakened() ? 1L : 0L,
            "AwakeningPoints",
            awakeningPoints,
            "GameSps",
            inputSnapshot.dynamicInfo().get("GameSps"),
            "GameOverClockSps",
            inputSnapshot.dynamicInfo().get("GameOverClockSps"),
            "SelectedTitleIds",
            this.panels.selectedTitleIds(inputSnapshot),
            "PetSerials",
            List.of(),
            "VehicleHash",
            Integer.toUnsignedLong(
                VehicleValidationService.queryActiveTownVehicleHash(
                    this.ctx.database(), characterId, inputScene.village())),
            "VehicleSerial",
            0L,
            "BaseStatusSkillLevel",
            this.panels.mastery(characterId),
            "IsOvercome",
            awakening.overcome() ? 1L : 0L,
            "CatalapisExModeUseCount",
            0L,
            "IsBaseStatusChangedByBuff",
            0L,
            "TransformNpcHash",
            0L));
  }

  Packet otherPlayer(
      RoleBusinessFrames.Snapshot inputSnapshot, RoleBusinessFrames.Scene inputScene) {
    Map<String, Object> lookup = new LinkedHashMap<>();
    putOtherPlayerPose(lookup, inputSnapshot, inputScene);

    ArrayList entries = new ArrayList();
    inputSnapshot.statuses().forEach(
        (otherPlayerKey, doubleValue) ->
            entries.add(
                RoleAppearanceValues.m(
                    "Value",
                    RoleAppearanceValues.m(
                        "Key",
                        Integer.toUnsignedLong(StatusBundleCodec.statusKey(otherPlayerKey)),
                        "Value",
                        Double.toString(doubleValue)))));
    Map currentLookup =
        RoleAppearanceValues.m(
            "Player",
            lookup,
            "Status",
            entries,
            "MinimumEquipRenderInfos",
            this.panels.render(inputSnapshot),
            "BenefitType",
            0L,
            "IsMembership",
            inputSnapshot.vip().membership() ? 1L : 0L,
            "DisableWeaponInVillage",
            0L,
            "HiddenEquipments",
            inputSnapshot.dynamicInfo().get("HiddenEquipments"),
            "SubAvatarSlots",
            List.of(),
            "NameDecoboard",
            0L,
            "SpeechBubble",
            0L,
            "AvatarSetVisualEffectInfos",
            List.of(),
            "VipStep",
            RoleLifecycleValues.sceneVipStep(this.ctx.database(), inputSnapshot.vip().step()),
            "GraduateMentorName",
            "");
    return new Packet(24299, RoleOtherPlayerNativeCodec.encode(currentLookup));
  }

  private void putOtherPlayerPose(
      Map<String, Object> lookup, Snapshot inputSnapshot, Scene inputScene) {
    lookup.putAll(
        RoleAppearanceValues.m(
            "Serial",
            Integer.toUnsignedLong(inputScene.actorSerial()),
            "ActorId",
            inputSnapshot.character().name(),
            "Position",
            RoleAppearanceValues.vec(inputScene.x(), inputScene.y(), inputScene.z()),
            "Direction",
            RoleAppearanceValues.m("X", inputScene.dx(), "Z", inputScene.dz()),
            "ObjectType",
            Integer.toUnsignedLong(inputScene.objectType()),
            "Level",
            (long) inputSnapshot.character().level(),
            "MaxHp",
            RoleAppearanceValues.maximum(inputSnapshot, "MaxHp"),
            "MaxMp",
            RoleAppearanceValues.maximum(inputSnapshot, "MaxMp"),
            "ClassType",
            inputSnapshot.classCode(),
            "OidPlayer",
            inputSnapshot.playerSerial(),
            "PetSerials",
            List.of(),
            "VehicleHash",
            Integer.toUnsignedLong(
                VehicleValidationService.queryActiveTownVehicleHash(
                    this.ctx.database(), inputSnapshot.character().id(), inputScene.village())),
            "VehicleSerial",
            0L,
            "CustomizingData",
            inputSnapshot.customizing(),
            "SelectedTitleIds",
            this.panels.selectedTitleIds(inputSnapshot),
            "IsOvercome",
            AwakeningProgressionDao.read(this.ctx.database(), inputSnapshot.character().id()).overcome()
                ? 1L
                : 0L,
            "TransformNpcHash",
            0L));
  }
}
