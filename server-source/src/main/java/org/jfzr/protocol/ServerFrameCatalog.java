/*
 * 【模块职责】把服务器帧调度表转换为按索引生成的业务帧。
 * 【上游入口与下游输出】读 server_frame_schedule.tsv；GameHandler、QuestSync 与 StageSegmentSynthesizer 使用。
 * 【线程模型与不变量】定义表只初始化一次；每次生成要以当前 Session 和角色投影为准。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改调度或生成映射后跑 zenith_native_journey.py，检查进图、回城及重登。
 */
package org.jfzr.protocol;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.SessionValuesDao;
import org.jfzr.feature.FeaturePackets;
import org.jfzr.game.GameContext;
import org.jfzr.game.StageBusinessFrames;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.session.Session;

public final class ServerFrameCatalog {
  private static final Map<Integer, ServerFrameCatalog.Definition> DEFINITIONS = definitions();
  // These 56 updates have no authoritative state or operation at the old schedule positions.
  // Dedicated gameplay senders remain authoritative (scene changes, real licenses, shop results).
  private static final java.util.Set<Integer> TRACK4_OMIT =
      java.util.Set.of(
          0x9C12, 0xC911, 0x73D2, 0x4512, 0xF2B4, 0x8ABB, 0xC5C0, 0xFC66, 0x19DF, 0xE230, 0xC101,
          0xDAAF, 0x0413, 0x9A1F, 0x0069, 0xBB7E, 0xE8E5, 0xD042, 0x63E2, 0xDB4F, 0x4601, 0xA803,
          0x08C0, 0xDDB5, 0x94C9, 0x822A, 0x7493, 0xAE64, 0xC2CC, 0x9F7A, 0xBEE7, 0xA425, 0x4E38,
          0x8D7C, 0x2BB2, 0x846B, 0x9035, 0xF20A, 0x07F6, 0x3FD1, 0x5D87, 0x54EF, 0x0C10, 0x9A08,
          0x907E, 0x176E, 0x2B67, 0x305A, 0xD966, 0xF93B, 0xBFD3, 0xD479, 0x05C5, 0xC6F4, 0x9ED3,
          0x8416);
  // A route may deliberately suppress a frame by returning null. This private identity
  // distinguishes that outcome from a route that does not handle the scheduled opcode.
  private static final Packet NO_CATALOG_ROUTE = new Packet(0, new byte[0]);
  private final GameContext context;
  private final ReadView view;

  private record ReadView(
      Session owner, CharacterDao.Character character, RoleBusinessFrames.Snapshot role) {}

  public ServerFrameCatalog(GameContext context) {
    this(context, null);
  }

  private ServerFrameCatalog(GameContext context, ReadView view) {
    this.context = Objects.requireNonNull(context);
    this.view = view;
  }

  /** A view lives only for one immutable outbound list, never across gameplay commands. */
  public ServerFrameCatalog readOnlyBurst(Session session) {
    var character =
        session.characterId() <= 0 ? null : context.characters().findById(session.characterId());
    var role =
        character == null
            ? null
            : new RoleBusinessFrames(context)
                .snapshot(session.account(), character, session.villageEntry());
    return new ServerFrameCatalog(context, new ReadView(session, character, role));
  }

  public static int opcodeAt(int opcodeAtIndex) {
    ServerFrameCatalog.Definition definition = DEFINITIONS.get(opcodeAtIndex);
    return definition == null ? -1 : definition.opcode;
  }

  public static Collection<ServerFrameCatalog.Definition> metadata() {
    return DEFINITIONS.values();
  }

  public GameBatch.Frame frame(Session clientSession, int frameIndex) {
    ServerFrameCatalog.Definition definition = DEFINITIONS.get(frameIndex);
    if (definition == null) {
      return null;
    } else {
      Packet currentPacket = this.packet(clientSession, definition.opcode, frameIndex);
      return currentPacket == null
          ? null
          : new GameBatch.Frame(
              frameIndex, currentPacket.opcode(), currentPacket.body(), definition.nativeClass);
    }
  }

  public Packet packet(Session clientSession, int packetIndex) {
    return this.packet(clientSession, packetIndex, 0);
  }

  private Packet packet(Session clientSession, int packetIndex, int inputPacketIndex) {
    if (view != null && view.owner != clientSession) {
      throw new IllegalArgumentException("Snapshot belongs to a different session");
    }

    if (TRACK4_OMIT.contains(packetIndex)) {
      return null;
    }

    Packet result = loginPreamble(clientSession, packetIndex);
    if (result != NO_CATALOG_ROUTE) {
      return result;
    }

    CharacterDao.Character currentCharacter = currentCharacter(clientSession);
    String characterName = currentCharacter == null ? "" : currentCharacter.name();
    result = loginSelection(clientSession, packetIndex, inputPacketIndex, currentCharacter, characterName);
    if (result != NO_CATALOG_ROUTE) {
      return result;
    }
    result = stageAndRolePacket(clientSession, packetIndex, currentCharacter);
    if (result != NO_CATALOG_ROUTE) {
      return result;
    }
    result = questSnapshotPacket(packetIndex, currentCharacter, characterName);
    if (result != NO_CATALOG_ROUTE) {
      return result;
    }
    result = equipmentAndAccountPacket(clientSession, packetIndex, currentCharacter);
    if (result != NO_CATALOG_ROUTE) {
      return result;
    }
    return remainingScheduledPacket(clientSession, packetIndex, characterName);
  }

  private Packet loginPreamble(Session clientSession, int packetIndex) {
    if (packetIndex == 0x906E) {
      return clientSession.account() == null || clientSession.account().isBlank()
          ? null
          : NativeScalarCodec.encode(packetIndex, Map.of("AccountId", clientSession.account()));
    }

    if (packetIndex == 0xF512) {
      return new Packet(
          packetIndex,
          NativeStructuredCodec.encode(packetIndex, Map.of("Reset", 0L, "Infos", List.of())));
    }

    if (packetIndex == 0xDB71) {
      return new Packet(
          packetIndex, NativeStructuredCodec.encode(packetIndex, Map.of("Channels", List.of())));
    }

    return NO_CATALOG_ROUTE;
  }

  private CharacterDao.Character currentCharacter(Session clientSession) {
    CharacterDao.Character currentCharacter;
    if (view != null) {
      currentCharacter = view.character;
    } else {
      if (clientSession.characterId() <= 0) {
        currentCharacter = null;
      } else {
        currentCharacter = context.characters().findById(clientSession.characterId());
      }
    }

    return currentCharacter;
  }

  private Packet loginSelection(
      Session clientSession,
      int packetIndex,
      int inputPacketIndex,
      CharacterDao.Character currentCharacter,
      String text) {
    if (packetIndex == 0x15BC) {
      return currentCharacter == null
          ? null
          : NativeScalarCodec.encode(
              packetIndex, Map.of("Result", 0L, "PlayerId", text, "BlockExpiration", 0L));
    }

    if (packetIndex == 0x140C) {
      return villageDpsPacket(packetIndex, currentCharacter);
    }
    if (packetIndex == 61336) {
      return NativeScalarCodec.encode(
          packetIndex,
          Map.of(
              "SecondPasswordState",
              new SessionValuesDao(this.context.database())
                  .secondPasswordState(this.account(clientSession))));
    } else if (packetIndex == 49034) {
      return this.context.loginFrames().switchChannelResult(clientSession);
    } else if (packetIndex == 56335) {
      boolean includeSelectedPlayer = inputPacketIndex == 125;
      return NativeScalarCodec.encode(
          packetIndex,
          Map.of(
              "AccountId",
              clientSession.account(),
              "SelectedPlayerId",
              includeSelectedPlayer ? text : "",
              "ConnectionSerial",
              0L,
              "SendingType",
              includeSelectedPlayer ? 2L : 1L));
    } else if (packetIndex == 20597) {
      return new Packet(
          packetIndex,
          QuestStateNativeCodec.encode(
              packetIndex,
              Map.of(
                  "RandomQuestIdTable",
                  List.of(),
                  "RandomPvpMissionIdTable",
                  List.of(),
                  "PlayerSelected",
                  currentCharacter == null ? 0L : 1L,
                  "ServerDateTime",
                  LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC)),
                  "ResetDaily",
                  0L)));
    }
    return NO_CATALOG_ROUTE;
  }

  private Packet villageDpsPacket(int packetIndex, CharacterDao.Character currentCharacter) {
    if (currentCharacter == null) {
      return null;
    }

    Number value =
        view != null && view.role != null
            ? (Number) view.role.dynamicInfo().get("VillageDps")
            : null;
    if (value == null) {
      var gear = context.equipment().snapshot(currentCharacter.id());
      String cls = context.classCodeOf(currentCharacter.classId());
      value =
          new StageCombatPowerCalculator(context.database())
              .calculate(
                  cls,
                  currentCharacter.level(),
                  context.playerStatuses().calculate(cls, currentCharacter.level(), gear).values());
    }
    return NativeScalarCodec.encode(packetIndex, Map.of("Value", value.longValue()));
  }

  private Packet stageAndRolePacket(
      Session clientSession, int packetIndex, CharacterDao.Character currentCharacter) {
    if (packetIndex == 59316) {
      return null;
    } else if (packetIndex == 49492 || packetIndex == 38355) {
      return null;
    } else if (packetIndex == 9317
        || packetIndex == 11708
        || packetIndex == 60812
        || packetIndex == 30112
        || packetIndex == 2300
        || packetIndex == 25271
        || packetIndex == 6821
        || packetIndex == 47950
        || packetIndex == 43787
        || packetIndex == 30711
        || packetIndex == 47658
        || packetIndex == 62935
        || packetIndex == 55338
        || packetIndex == 10534
        || packetIndex == 6758
        || packetIndex == 62966) {
      return null;
    } else if (packetIndex == 63012
        || packetIndex == 24299
        || packetIndex == 63236
        || packetIndex == 27988
        || packetIndex == 3872) {
      return null;
    } else if (currentCharacter != null && RoleBusinessFrames.supports(packetIndex)) {
      RoleBusinessFrames roleBusinessFrames = new RoleBusinessFrames(this.context);
      RoleBusinessFrames.Snapshot snapshot =
          view != null
              ? view.role
              : roleBusinessFrames.snapshot(
                  clientSession.account(), currentCharacter, clientSession.villageEntry());
      return roleBusinessFrames.byOpcode(snapshot, packetIndex);
    } else if (packetIndex == 60229) {
      return new StageBusinessFrames(this.context).clock();
    } else if (packetIndex == 36249) {
      return new StageBusinessFrames(this.context).start(clientSession);
    } else if (packetIndex == 40805) {
      return new StageBusinessFrames(this.context).loadEnd(clientSession);
    } else if (packetIndex == 7263) {
      return new StageBusinessFrames(this.context).miscs(clientSession);
    }
    return NO_CATALOG_ROUTE;
  }

  private Packet questSnapshotPacket(
      int packetIndex, CharacterDao.Character currentCharacter, String text) {
    if (packetIndex == 5389) {
      return new Packet(
          packetIndex,
          QuestCodec.completed(
              currentCharacter == null
                  ? List.of()
                  : this.context.quests().snapshot(currentCharacter.id()).completed()));
    } else if (packetIndex == 4227) {
      return new Packet(
          packetIndex,
          QuestCodec.states(
              currentCharacter == null
                  ? List.of()
                  : this.context.quests().snapshot(currentCharacter.id()).states()));
    } else if (packetIndex == 15742) {
      return new Packet(
          packetIndex,
          QuestCodec.notice(
              currentCharacter == null
                  ? List.of()
                  : this.context.quests().snapshot(currentCharacter.id()).notices()));
    } else if (packetIndex == 38903) {
      return new Packet(
          packetIndex,
          RoleListBuilder.wstr(
              currentCharacter == null
                  ? ""
                  : this.context.quests().snapshot(currentCharacter.id()).mainQuestId()));
    } else if (packetIndex == 54262) {
      return new Packet(packetIndex, QuestSceneCodec.marks(text, List.of()));
    } else if (packetIndex == 21494) {
      return new Packet(
          packetIndex,
          StageLicenseCodec.licenses(
              currentCharacter == null
                  ? List.of()
                  : this.context.stageLicenses().refresh(currentCharacter.id())));
    }
    return NO_CATALOG_ROUTE;
  }

  private Packet equipmentAndAccountPacket(
      Session clientSession, int packetIndex, CharacterDao.Character currentCharacter) {
    if (packetIndex == 19427 && currentCharacter != null) {
      return this.equipment(clientSession, currentCharacter);
    } else if (packetIndex == 61256) {
      return new Packet(
          packetIndex,
          FeaturePackets.cashInfo(
              this.context.features().db().cashPoint(this.account(clientSession)),
              this.context.features().db().boundCashPoint(this.account(clientSession))));
    } else if (packetIndex == 59259) {
      return this.context.loginFrames().byIndex(clientSession, 1);
    } else if (packetIndex == 15433) {
      return this.context.loginFrames().byIndex(clientSession, 2);
    } else if (packetIndex == 20065) {
      return this.context.loginFrames().byIndex(clientSession, 3);
    } else if (packetIndex == 32267
        || packetIndex == 28780
        || packetIndex == 22454
        || packetIndex == 2151) {
      return this.context.loginFrames().byOpcode(clientSession, packetIndex);
    }
    return NO_CATALOG_ROUTE;
  }

  private Packet remainingScheduledPacket(Session clientSession, int packetIndex, String text) {
    if (packetIndex == 44858) {
      return DyePointCodec.changed(
          clientSession.account(),
          new SessionValuesDao(this.context.database()).dyePoints(this.account(clientSession)),
          null);
    } else if (packetIndex == 30236) {
      return new Packet(
          packetIndex,
          MiscProtocolCodec.encode(
              packetIndex, Map.of("StartPopStageList", List.of(), "EndPopStageList", List.of())));
    } else if (packetIndex == 32185) {
      return new Packet(
          packetIndex, MiscProtocolCodec.encode(packetIndex, Map.of("PlayerList", List.of())));
    } else if (packetIndex == 21060 || packetIndex == 34327) {
      return null;
    } else if (packetIndex == 59898) {
      return null;
    } else if (packetIndex == 8730) {
      return new Packet(
          packetIndex, StatusBundleCodec.build(clientSession.playerSerial(), Map.of()));
    } else if (packetIndex == 27309) {
      return new Packet(
          packetIndex,
          StageLifecycleNativeCodec.encode(
              packetIndex,
              Map.of(
                  "ActorSerial",
                  Integer.toUnsignedLong(clientSession.playerSerial()),
                  "StatusBundle",
                  List.of(),
                  "IsRevive",
                  0L)));
    } else if (packetIndex == 16849) {
      return new ShopBusinessFrames(this.context).specialOffer();
    } else if (packetIndex == 46965) {
      return new ShopBusinessFrames(this.context).directProducts();
    } else if (!NativeScalarCodec.supports(packetIndex)) {
      return structuredDefaults(clientSession, packetIndex, text);
    } else {
      return scalarDefaults(clientSession, packetIndex, text);
    }
  }

  public Packet equipment(Session clientSession, CharacterDao.Character inputCharacter) {
    EquipmentSnapshot equipmentSnapshot = this.context.equipment().snapshot(inputCharacter.id());
    ArrayList entries = new ArrayList();

    for (EquipmentSnapshot.Item item : equipmentSnapshot.items()) {
      entries.add(
          Map.of(
              "Key",
              Map.of("Tab", 0L, "Slot", (long) equipmentSnapshot.slotIndex(item.slot())),
              "Value",
              InventoryItemBusiness.equipped(item)));
    }

    if (equipmentSnapshot.mainWeapon() == null) {
      entries.add(
          Map.of("Key", Map.of("Tab", 0L, "Slot", 0L), "Value", InventoryItemBusiness.empty()));
    }

    return new Packet(
        19427,
        ActorInventoryNativeCodec.encode(
            19427,
            Map.of(
                "PlayerId",
                inputCharacter.name(),
                "Serial",
                Integer.toUnsignedLong(clientSession.playerSerial()),
                "EquipmentChangeType",
                "INVALIDATE",
                "EquipInfo",
                entries,
                "OldSubAvatarSlots",
                List.of(),
                "NewSubAvatarSlots",
                List.of(),
                "AvatarSetVisualEffectInfos",
                List.of())));
  }

  private Packet structuredDefaults(Session clientSession, int packetIndex, String text) {
    if (!NativeStructuredCodec.opcodes().contains(packetIndex)) {
      throw new IllegalStateException(
          "No business provider for protocol 0x" + Integer.toHexString(packetIndex));
    }
    Map lookup = NativeStructuredCodec.absentState(packetIndex);
    if (lookup.containsKey("AccountId")) {
      lookup.put("AccountId", clientSession.account());
    }
    if (lookup.containsKey("PlayerId")) {
      lookup.put("PlayerId", text);
    }
    return new Packet(packetIndex, NativeStructuredCodec.encode(packetIndex, lookup));
  }

  private Packet scalarDefaults(Session clientSession, int packetIndex, String text) {
    Map<String, Object> orderedLookup = new LinkedHashMap<>();
    for (NativeScalarCodec.Field field : NativeScalarCodec.schemas().get(packetIndex).fields()) {
      orderedLookup.put(field.name(), this.scalarValue(field, clientSession, text));
    }
    return NativeScalarCodec.encode(packetIndex, orderedLookup);
  }

  private Object scalarValue(
      NativeScalarCodec.Field field, Session clientSession, String scalarValueKey) {
    String name = field.name();
    return switch (field.type()) {
      case "wstring" -> stringValue(name, clientSession, scalarValueKey);
      case "bool" -> false;
      case "date_time" -> LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC));
      case "vec2f" -> List.of(0.0F, 0.0F);
      case "vec3f" -> List.of(0.0F, 0.0F, 0.0F);
      case "f32" -> 0.0F;
      case "f64" -> 0.0;
      default -> integerValue(field, clientSession, name);
    };
  }

  private Object stringValue(String name, Session clientSession, String scalarValueKey) {
    return switch (name) {
      case "AccountId" -> clientSession.account();
      case "PlayerId", "SelectedPlayerId" -> scalarValueKey;
      case "ChannelId" -> "local-game";
      case "ChannelTitle" -> this.context.config().worldName();
      default -> "";
    };
  }

  private Object integerValue(NativeScalarCodec.Field field, Session clientSession, String name) {
    if (name.equals("Serial") || name.equals("ActorSerial")) {
      return Integer.toUnsignedLong(clientSession.playerSerial());
    }
    if (name.equals("ChannelNumber")) {
      return 1;
    }
    if (name.equals("Value") && field.type().equals("i64") && clientSession.characterId() > 0) {
      CharacterDao.Character currentCharacter =
          this.context.characters().findById((long) clientSession.characterId());
      EquipmentSnapshot equipmentSnapshot =
          this.context.equipment().snapshot(currentCharacter.id());
      return (long)
          new StageCombatPowerCalculator(this.context.database())
              .calculate(
                  this.context.classCodeOf(currentCharacter.classId()),
                  currentCharacter.level(),
                  this.context
                      .playerStatuses()
                      .calculate(
                          this.context.classCodeOf(currentCharacter.classId()),
                          currentCharacter.level(),
                          equipmentSnapshot)
                      .values());
    }
    return 0L;
  }

  private long account(Session clientSession) {
    return this.context.accounts().findOrCreate(clientSession.account(), "").id();
  }

  private static Map<Integer, ServerFrameCatalog.Definition> definitions() {
    try (InputStream input =
        ServerFrameCatalog.class.getResourceAsStream("/server_frame_schedule.tsv")) {
      if (input == null) {
        throw new IllegalStateException("Missing protocol schedule definitions");
      }
      Map<Integer, Definition> orderedLookup = new LinkedHashMap<>();
      for (String scheduleLine : new String(input.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
        if (!scheduleLine.isBlank() && !scheduleLine.startsWith("#")) {
          addScheduleDefinition(scheduleLine, orderedLookup);
        }
      }
      return Collections.unmodifiableMap(orderedLookup);
    } catch (IOException ioException) {
      throw new IllegalStateException("Cannot load protocol schedule", ioException);
    }
  }

  private static void addScheduleDefinition(String text, Map<Integer, Definition> orderedLookup) {
    String[] split = text.split("\t", -1);
    if (split.length != 3) {
      throw new IllegalArgumentException("Invalid protocol schedule");
    }
    int frameIndex = Integer.parseInt(split[0]);
    if (orderedLookup.put(frameIndex, new Definition(frameIndex, Integer.parseInt(split[1]), split[2]))
        != null) {
      throw new IllegalArgumentException("Duplicate schedule ID");
    }
  }

  public static record Definition(int referenceId, int opcode, String nativeClass) {}
}
