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
  private static final java.util.Set<Integer> TRACK4_OMIT = java.util.Set.of(
    0x9C12, 0xC911, 0x73D2, 0x4512, 0xF2B4, 0x8ABB, 0xC5C0, 0xFC66,
    0x19DF, 0xE230, 0xC101, 0xDAAF, 0x0413, 0x9A1F, 0x0069, 0xBB7E,
    0xE8E5, 0xD042, 0x63E2, 0xDB4F, 0x4601, 0xA803, 0x08C0, 0xDDB5,
    0x94C9, 0x822A, 0x7493, 0xAE64, 0xC2CC, 0x9F7A, 0xBEE7, 0xA425,
    0x4E38, 0x8D7C, 0x2BB2, 0x846B, 0x9035, 0xF20A, 0x07F6, 0x3FD1,
    0x5D87, 0x54EF, 0x0C10, 0x9A08, 0x907E, 0x176E, 0x2B67, 0x305A,
    0xD966, 0xF93B, 0xBFD3, 0xD479, 0x05C5, 0xC6F4, 0x9ED3, 0x8416);
  private final GameContext context;
  private final ReadView view;
  private record ReadView(Session owner, CharacterDao.Character character, RoleBusinessFrames.Snapshot role) {}

  public ServerFrameCatalog(GameContext context) { this(context, null); }
  private ServerFrameCatalog(GameContext context, ReadView view) {
    this.context = Objects.requireNonNull(context); this.view = view;
  }
  /** A view lives only for one immutable outbound list, never across gameplay commands. */
  public ServerFrameCatalog readOnlyBurst(Session session) {
    var character = session.characterId() <= 0 ? null : context.characters().findById(session.characterId());
    var role = character == null ? null : new RoleBusinessFrames(context).snapshot(session.account(), character, session.villageEntry());
    return new ServerFrameCatalog(context, new ReadView(session, character, role));
  }

  public static int opcodeAt(int var0) {
    ServerFrameCatalog.Definition var1 = DEFINITIONS.get(var0);
    return var1 == null ? -1 : var1.opcode;
  }

  public static Collection<ServerFrameCatalog.Definition> metadata() {
    return DEFINITIONS.values();
  }

  public GameBatch.Frame frame(Session var1, int var2) {
    ServerFrameCatalog.Definition var3 = DEFINITIONS.get(var2);
    if (var3 == null) {
      return null;
    } else {
      Packet var4 = this.packet(var1, var3.opcode, var2);
      return var4 == null ? null : new GameBatch.Frame(var2, var4.opcode(), var4.body(), var3.nativeClass);
    }
  }

  public Packet packet(Session var1, int var2) {
    return this.packet(var1, var2, 0);
  }

  private Packet packet(Session var1, int var2, int var3) {
    if (view != null && view.owner != var1) throw new IllegalArgumentException("Snapshot belongs to a different session");
    if (TRACK4_OMIT.contains(var2)) return null;
    if (var2==0x906E) return var1.account()==null || var1.account().isBlank() ? null :
      NativeScalarCodec.encode(var2,Map.of("AccountId",var1.account()));
    if (var2==0xF512) return new Packet(var2,NativeStructuredCodec.encode(var2,Map.of("Reset",0L,"Infos",List.of())));
    if (var2==0xDB71) return new Packet(var2,NativeStructuredCodec.encode(var2,Map.of("Channels",List.of())));
    CharacterDao.Character var4 = view != null ? view.character : (var1.characterId() <= 0 ? null : context.characters().findById(var1.characterId()));
    String var5 = var4 == null ? "" : var4.name();
    if (var2==0x15BC) return var4==null ? null :
      NativeScalarCodec.encode(var2,Map.of("Result",0L,"PlayerId",var5,"BlockExpiration",0L));
    if (var2==0x140C) {
      if(var4==null)return null;
      Number value=view!=null && view.role!=null ? (Number)view.role.dynamicInfo().get("VillageDps") : null;
      if(value==null){
        var gear=context.equipment().snapshot(var4.id());String cls=context.classCodeOf(var4.classId());
        value=new StageCombatPowerCalculator(context.database()).calculate(cls,var4.level(),context.playerStatuses().calculate(cls,var4.level(),gear).values());
      }
      return NativeScalarCodec.encode(var2,Map.of("Value",value.longValue()));
    }
    if (var2 == 61336) {
      return NativeScalarCodec.encode(
        var2, Map.of("SecondPasswordState", new SessionValuesDao(this.context.database()).secondPasswordState(this.account(var1)))
      );
    } else if (var2 == 49034) {
      return this.context.loginFrames().switchChannelResult(var1);
    } else if (var2 == 56335) {
      boolean var11 = var3 == 125;
      return NativeScalarCodec.encode(
        var2, Map.of("AccountId", var1.account(), "SelectedPlayerId", var11 ? var5 : "", "ConnectionSerial", 0L, "SendingType", var11 ? 2L : 1L)
      );
    } else if (var2 == 20597) {
      return new Packet(
        var2,
        QuestStateNativeCodec.encode(
          var2,
          Map.of(
            "RandomQuestIdTable",
            List.of(),
            "RandomPvpMissionIdTable",
            List.of(),
            "PlayerSelected",
            var4 == null ? 0L : 1L,
            "ServerDateTime",
            LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC)),
            "ResetDaily",
            0L
          )
        )
      );
    } else if (var2 == 59316) {
      return null;
    } else if (var2 == 49492 || var2 == 38355) {
      return null;
    } else if (var2 == 9317
      || var2 == 11708
      || var2 == 60812
      || var2 == 30112
      || var2 == 2300
      || var2 == 25271
      || var2 == 6821
      || var2 == 47950
      || var2 == 43787
      || var2 == 30711
      || var2 == 47658
      || var2 == 62935
      || var2 == 55338
      || var2 == 10534
      || var2 == 6758
      || var2 == 62966) {
      return null;
    } else if (var2 == 63012 || var2 == 24299 || var2 == 63236 || var2 == 27988 || var2 == 3872) {
      return null;
    } else if (var4 != null && RoleBusinessFrames.supports(var2)) {
      RoleBusinessFrames var10 = new RoleBusinessFrames(this.context);
      RoleBusinessFrames.Snapshot var13 = view != null ? view.role : var10.snapshot(var1.account(), var4, var1.villageEntry());
      return var10.byOpcode(var13, var2);
    } else if (var2 == 60229) {
      return new StageBusinessFrames(this.context).clock();
    } else if (var2 == 36249) {
      return new StageBusinessFrames(this.context).start(var1);
    } else if (var2 == 40805) {
      return new StageBusinessFrames(this.context).loadEnd(var1);
    } else if (var2 == 7263) {
      return new StageBusinessFrames(this.context).miscs(var1);
    } else if (var2 == 5389) {
      return new Packet(var2, QuestCodec.completed(var4 == null ? List.of() : this.context.quests().snapshot(var4.id()).completed()));
    } else if (var2 == 4227) {
      return new Packet(var2, QuestCodec.states(var4 == null ? List.of() : this.context.quests().snapshot(var4.id()).states()));
    } else if (var2 == 15742) {
      return new Packet(var2, QuestCodec.notice(var4 == null ? List.of() : this.context.quests().snapshot(var4.id()).notices()));
    } else if (var2 == 38903) {
      return new Packet(var2, RoleListBuilder.wstr(var4 == null ? "" : this.context.quests().snapshot(var4.id()).mainQuestId()));
    } else if (var2 == 54262) {
      return new Packet(var2, QuestSceneCodec.marks(var5, List.of()));
    } else if (var2 == 21494) {
      return new Packet(var2, StageLicenseCodec.licenses(var4 == null ? List.of() : this.context.stageLicenses().refresh(var4.id())));
    } else if (var2 == 19427 && var4 != null) {
      return this.equipment(var1, var4);
    } else if (var2 == 61256) {
      return new Packet(
        var2,
        FeaturePackets.cashInfo(this.context.features().db().cashPoint(this.account(var1)), this.context.features().db().boundCashPoint(this.account(var1)))
      );
    } else if (var2 == 59259) {
      return this.context.loginFrames().byIndex(var1, 1);
    } else if (var2 == 15433) {
      return this.context.loginFrames().byIndex(var1, 2);
    } else if (var2 == 20065) {
      return this.context.loginFrames().byIndex(var1, 3);
    } else if (var2 == 32267 || var2 == 28780 || var2 == 22454 || var2 == 2151) {
      return this.context.loginFrames().byOpcode(var1, var2);
    } else if (var2 == 44858) {
      return DyePointCodec.changed(var1.account(), new SessionValuesDao(this.context.database()).dyePoints(this.account(var1)), null);
    } else if (var2 == 30236) {
      return new Packet(var2, MiscProtocolCodec.encode(var2, Map.of("StartPopStageList", List.of(), "EndPopStageList", List.of())));
    } else if (var2 == 32185) {
      return new Packet(var2, MiscProtocolCodec.encode(var2, Map.of("PlayerList", List.of())));
    } else if (var2 == 21060 || var2 == 34327) {
      return null;
    } else if (var2 == 59898) {
      return null;
    } else if (var2 == 8730) {
      return new Packet(var2, StatusBundleCodec.build(var1.playerSerial(), Map.of()));
    } else if (var2 == 27309) {
      return new Packet(
        var2,
        StageLifecycleNativeCodec.encode(var2, Map.of("ActorSerial", Integer.toUnsignedLong(var1.playerSerial()), "StatusBundle", List.of(), "IsRevive", 0L))
      );
    } else if (var2 == 16849) {
      return new ShopBusinessFrames(this.context).specialOffer();
    } else if (var2 == 46965) {
      return new ShopBusinessFrames(this.context).directProducts();
    } else if (!NativeScalarCodec.supports(var2)) {
      if (NativeStructuredCodec.opcodes().contains(var2)) {
        Map var9 = NativeStructuredCodec.absentState(var2);
        if (var9.containsKey("AccountId")) {
          var9.put("AccountId", var1.account());
        }

        if (var9.containsKey("PlayerId")) {
          var9.put("PlayerId", var5);
        }

        return new Packet(var2, NativeStructuredCodec.encode(var2, var9));
      } else {
        throw new IllegalStateException("No business provider for protocol 0x" + Integer.toHexString(var2));
      }
    } else {
      LinkedHashMap var6 = new LinkedHashMap();

      for (NativeScalarCodec.Field var8 : NativeScalarCodec.schemas().get(var2).fields()) {
        var6.put(var8.name(), this.scalarValue(var8, var1, var5));
      }

      return NativeScalarCodec.encode(var2, var6);
    }
  }

  public Packet equipment(Session var1, CharacterDao.Character var2) {
    EquipmentSnapshot var3 = this.context.equipment().snapshot(var2.id());
    ArrayList var4 = new ArrayList();

    for (EquipmentSnapshot.Item var6 : var3.items()) {
      var4.add(Map.of("Key", Map.of("Tab", 0L, "Slot", (long)var3.slotIndex(var6.slot())), "Value", InventoryItemBusiness.equipped(var6)));
    }

    if (var3.mainWeapon() == null) {
      var4.add(Map.of("Key", Map.of("Tab", 0L, "Slot", 0L), "Value", InventoryItemBusiness.empty()));
    }

    return new Packet(
      19427,
      ActorInventoryNativeCodec.encode(
        19427,
        Map.of(
          "PlayerId",
          var2.name(),
          "Serial",
          Integer.toUnsignedLong(var1.playerSerial()),
          "EquipmentChangeType",
          "INVALIDATE",
          "EquipInfo",
          var4,
          "OldSubAvatarSlots",
          List.of(),
          "NewSubAvatarSlots",
          List.of(),
          "AvatarSetVisualEffectInfos",
          List.of()
        )
      )
    );
  }

  private Object scalarValue(NativeScalarCodec.Field var1, Session var2, String var3) {
    String var4 = var1.name();
    if (!var1.type().equals("wstring")) {
      if (var1.type().equals("bool")) {
        return false;
      } else if (var1.type().equals("date_time")) {
        return LoginProtocolCodec.appleMicroseconds(LocalDateTime.now(ZoneOffset.UTC));
      } else if (var1.type().equals("vec2f")) {
        return List.of(0.0F, 0.0F);
      } else if (var1.type().equals("vec3f")) {
        return List.of(0.0F, 0.0F, 0.0F);
      } else if (var1.type().equals("f32")) {
        return 0.0F;
      } else if (var1.type().equals("f64")) {
        return 0.0;
      } else if (var4.equals("Serial") || var4.equals("ActorSerial")) {
        return Integer.toUnsignedLong(var2.playerSerial());
      } else if (var4.equals("ChannelNumber")) {
        return 1;
      } else if (var4.equals("Value") && var1.type().equals("i64") && var2.characterId() > 0) {
        CharacterDao.Character var5 = this.context.characters().findById((long)var2.characterId());
        EquipmentSnapshot var6 = this.context.equipment().snapshot(var5.id());
        return (long)new StageCombatPowerCalculator(this.context.database())
          .calculate(
            this.context.classCodeOf(var5.classId()),
            var5.level(),
            this.context.playerStatuses().calculate(this.context.classCodeOf(var5.classId()), var5.level(), var6).values()
          );
      } else {
        return 0L;
      }
    } else {
      return var4.equals("AccountId")
        ? var2.account()
        : (
          !var4.equals("PlayerId") && !var4.equals("SelectedPlayerId")
            ? (var4.equals("ChannelId") ? "local-game" : (var4.equals("ChannelTitle") ? this.context.config().worldName() : ""))
            : var3
        );
    }
  }

  private long account(Session var1) {
    return this.context.accounts().findOrCreate(var1.account(), "").id();
  }

  private static Map<Integer, ServerFrameCatalog.Definition> definitions() {
    try {
      Map var11;
      try (InputStream var0 = ServerFrameCatalog.class.getResourceAsStream("/server_frame_schedule.tsv")) {
        if (var0 == null) {
          throw new IllegalStateException("Missing protocol schedule definitions");
        }

        LinkedHashMap var1 = new LinkedHashMap();

        for (String var5 : new String(var0.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
          if (!var5.isBlank() && !var5.startsWith("#")) {
            String[] var6 = var5.split("\t", -1);
            if (var6.length != 3) {
              throw new IllegalArgumentException("Invalid protocol schedule");
            }

            int var7 = Integer.parseInt(var6[0]);
            if (var1.put(Integer.valueOf(var7), new ServerFrameCatalog.Definition(var7, Integer.parseInt(var6[1]), var6[2])) != null) {
              throw new IllegalArgumentException("Duplicate schedule ID");
            }
          }
        }

        var11 = Collections.unmodifiableMap(var1);
      }

      return var11;
    } catch (IOException var10) {
      throw new IllegalStateException("Cannot load protocol schedule", var10);
    }
  }

  public static record Definition(int referenceId, int opcode, String nativeClass) {
  }

}
