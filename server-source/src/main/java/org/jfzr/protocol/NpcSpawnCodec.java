package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class NpcSpawnCodec {
  public static final int CREATE_NPC = 27988;
  public static final int CREATE_POP_INFO_NPC = 63236;
  private static final List<String> STATUS_CONTAINERS = List.of(
    "StringContainer", "FloatContainer", "IntContainer", "BoolContainer", "VectorContainer", "Int64Container", "KeyDataContainer"
  );

  private NpcSpawnCodec() {
  }

  public static NpcSpawnCodec.CreateNpc wave(
    String var0, String var1, int var2, int var3, float var4, float var5, float var6, float var7, float var8, long var9, float var11, float var12, float var13
  ) {
    return new NpcSpawnCodec.CreateNpc(
      var0,
      "NPC",
      var1 == null ? "" : var1,
      "",
      var2,
      0,
      0,
      var3,
      var9,
      0,
      var9,
      0,
      0,
      1,
      -1,
      new NpcSpawnCodec.Vec2(var4, var5),
      new NpcSpawnCodec.Vec3(var6, var7, var8),
      new NpcSpawnCodec.Vec3(var11, var12, var13),
      new NpcSpawnCodec.Flags(true, true, false, false, false, false, true, false, false, false, false),
      Map.of(),
      NpcSpawnCodec.Buffs.empty()
    );
  }

  public static byte[] encode(NpcSpawnCodec.CreateNpc var0) {
    Objects.requireNonNull(var0);
    NpcSpawnCodec.Writer var1 = new NpcSpawnCodec.Writer();
    var1.string(var0.npcId);
    var1.string(var0.teamId);
    var1.string(var0.defaultActionId);
    var1.string(var0.locationId);
    var1.u32(var0.serial);
    var1.u32(var0.masterSerial);
    var1.u32(var0.requestSerial);
    var1.u32(var0.ownerSerial);
    var1.i64(var0.hp);
    var1.u32(var0.mp);
    var1.i64(var0.maxHp);
    var1.u32(var0.maxMp);
    var1.u32(var0.randomSeed);
    var1.u32(var0.level);
    var1.u32(var0.miscIndex);
    var1.vec(var0.position);
    var1.vec(var0.direction);
    var1.vec(var0.scale);
    NpcSpawnCodec.Flags var2 = var0.flags;
    var1.bool(var2.dropItemWhenDie);
    var1.bool(var2.giveExpWhenDie);
    var1.bool(var2.requestFromClient);
    var1.bool(var2.requestFromPlayer);
    var1.bool(var2.attachEffectWhenCreated);
    var1.bool(var2.controllable);
    var1.bool(var2.stageObject);
    var1.bool(var2.stageFailObject);
    var1.bool(var2.uninfluencedByQuest);
    var1.bool(var2.intrusionNpcDropItem);
    var1.bool(var2.createByClient);
    var1.emptyStatus();
    var1.bundle(var0.statusBundle);
    var1.buffs(var0.buffs);
    return var1.bytes();
  }

  public static byte[] encode(NpcSpawnCodec.CreatePopInfoNpc var0) {
    Objects.requireNonNull(var0);
    NpcSpawnCodec.Writer var1 = new NpcSpawnCodec.Writer();
    var1.u32(var0.index);
    var1.u32(var0.serial);
    var1.u32(var0.stageMasterSerial);
    var1.u32(var0.randomSeed);
    var1.u32(var0.miscIndex);
    var1.i64(var0.maxHp);
    var1.i64(var0.hp);
    if (var0.scale != null) {
      var1.vec(var0.scale);
    }

    var1.buffs(var0.buffs);
    var1.bundle(var0.statusBundle);
    return var1.bytes();
  }

  public static NpcSpawnCodec.Decoded<NpcSpawnCodec.CreateNpc> decodeCreateNpc(byte[] var0) {
    NpcSpawnCodec.Reader var1 = new NpcSpawnCodec.Reader(var0);
    String var2 = var1.string("NpcId");
    String var3 = var1.string("TeamId");
    String var4 = var1.string("DefaultActionId");
    String var5 = var1.string("LocationId");
    int var6 = var1.u32("Serial");
    int var7 = var1.u32("MasterSerial");
    int var8 = var1.u32("RequestSerial");
    int var9 = var1.u32("OwnerSerial");
    long var10 = var1.i64("Hp");
    int var12 = var1.i32("Mp");
    long var13 = var1.i64("MaxHp");
    int var15 = var1.i32("MaxMp");
    int var16 = var1.u32("RandomSeed");
    int var17 = var1.u32("Level");
    int var18 = var1.u32("MiscIndex");
    NpcSpawnCodec.Vec2 var19 = var1.vec2("Position");
    NpcSpawnCodec.Vec3 var20 = var1.vec3("Direction");
    NpcSpawnCodec.Vec3 var21 = var1.vec3("Scale");
    NpcSpawnCodec.Flags var22 = new NpcSpawnCodec.Flags(
      var1.bool("DropItemWhenDie"),
      var1.bool("GiveExpWhenDie"),
      var1.bool("RequestFromClient"),
      var1.bool("RequestFromPlayer"),
      var1.bool("AttachEffectWhenCreated"),
      var1.bool("IsControllable"),
      var1.bool("IsStageObject"),
      var1.bool("IsStageFailObject"),
      var1.bool("UninfluencedByQuest"),
      var1.bool("IsIntrusionNpcDropItem"),
      var1.bool("IsCreateByClient")
    );
    var1.emptyStatus();
    Map var23 = var1.bundle();
    NpcSpawnCodec.Buffs var24 = var1.buffs();
    var1.end();
    return new NpcSpawnCodec.Decoded<>(
      new NpcSpawnCodec.CreateNpc(
        var2, var3, var4, var5, var6, var7, var8, var9, var10, var12, var13, var15, var16, var17, var18, var19, var20, var21, var22, var23, var24
      ),
      var1.fields
    );
  }

  public static NpcSpawnCodec.Decoded<NpcSpawnCodec.CreatePopInfoNpc> decodeCreatePopInfoNpc(byte[] var0) {
    NpcSpawnCodec.Reader var1 = new NpcSpawnCodec.Reader(var0);
    int var2 = var1.u32("Index");
    int var3 = var1.u32("Serial");
    int var4 = var1.u32("StageMasterSerial");
    int var5 = var1.u32("RandomSeed");
    int var6 = var1.u32("MiscIndex");
    long var7 = var1.i64("MaxHp");
    long var9 = var1.i64("Hp");
    NpcSpawnCodec.Vec3 var11 = var6 == -1 ? null : var1.vec3("Scale");
    NpcSpawnCodec.Buffs var12 = var1.buffs();
    Map var13 = var1.bundle();
    var1.end();
    return new NpcSpawnCodec.Decoded<>(new NpcSpawnCodec.CreatePopInfoNpc(var2, var3, var4, var5, var6, var7, var9, var11, var12, var13), var1.fields);
  }

  private static void finite(float var0) {
    if (!Float.isFinite(var0)) {
      throw new IllegalArgumentException("Nonfinite vector");
    }
  }

  private static void validString(String var0) {
    if (var0 == null || var0.length() > 65534 || var0.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Invalid wire string");
    }
  }

  private static Map<Integer, Double> checkedValues(Map<Integer, Double> var0) {
    Objects.requireNonNull(var0);
    LinkedHashMap var1 = new LinkedHashMap();
    var0.forEach((var1x, var2) -> {
      if (var1x != null && var2 != null && Double.isFinite(var2)) {
        var1.put(var1x, var2);
      } else {
        throw new IllegalArgumentException("Invalid status bundle");
      }
    });
    return Collections.unmodifiableMap(var1);
  }

  private static int hash(String var0) {
    long var1 = 0L;

    for (int var3 = 0; var3 < var0.length(); var3++) {
      var1 = ((long)(var0.charAt(var3) % 31) + var1 * 31L) % 64000000L;
    }

    return (int)var1 & 65535;
  }

  public static record BuffInstance(
    String buffId,
    int level,
    int serial,
    int casterSerial,
    int casterOwnerSerial,
    int targetSerial,
    long endTimeMicrosSince1400,
    float duration,
    int randomSeed
  ) {
    public BuffInstance(
      String buffId,
      int level,
      int serial,
      int casterSerial,
      int casterOwnerSerial,
      int targetSerial,
      long endTimeMicrosSince1400,
      float duration,
      int randomSeed
    ) {
      NpcSpawnCodec.validString(buffId);
      NpcSpawnCodec.finite(duration);
      this.buffId = buffId;
      this.level = level;
      this.serial = serial;
      this.casterSerial = casterSerial;
      this.casterOwnerSerial = casterOwnerSerial;
      this.targetSerial = targetSerial;
      this.endTimeMicrosSince1400 = endTimeMicrosSince1400;
      this.duration = duration;
      this.randomSeed = randomSeed;
    }
  }

  public static record Buffs(List<NpcSpawnCodec.BuffInstance> list, int nextSerial) {
    public Buffs(List<NpcSpawnCodec.BuffInstance> list, int nextSerial) {
      list = List.copyOf(list);
      this.list = list;
      this.nextSerial = nextSerial;
    }

    public static NpcSpawnCodec.Buffs empty() {
      return new NpcSpawnCodec.Buffs(List.of(), 0);
    }
  }

  public static record CreateNpc(
    String npcId,
    String teamId,
    String defaultActionId,
    String locationId,
    int serial,
    int masterSerial,
    int requestSerial,
    int ownerSerial,
    long hp,
    int mp,
    long maxHp,
    int maxMp,
    int randomSeed,
    int level,
    int miscIndex,
    NpcSpawnCodec.Vec2 position,
    NpcSpawnCodec.Vec3 direction,
    NpcSpawnCodec.Vec3 scale,
    NpcSpawnCodec.Flags flags,
    Map<Integer, Double> statusBundle,
    NpcSpawnCodec.Buffs buffs
  ) {
    public CreateNpc(
      String npcId,
      String teamId,
      String defaultActionId,
      String locationId,
      int serial,
      int masterSerial,
      int requestSerial,
      int ownerSerial,
      long hp,
      int mp,
      long maxHp,
      int maxMp,
      int randomSeed,
      int level,
      int miscIndex,
      NpcSpawnCodec.Vec2 position,
      NpcSpawnCodec.Vec3 direction,
      NpcSpawnCodec.Vec3 scale,
      NpcSpawnCodec.Flags flags,
      Map<Integer, Double> statusBundle,
      NpcSpawnCodec.Buffs buffs
    ) {
      NpcSpawnCodec.validString(npcId);
      NpcSpawnCodec.validString(teamId);
      NpcSpawnCodec.validString(defaultActionId);
      NpcSpawnCodec.validString(locationId);
      Objects.requireNonNull(position);
      Objects.requireNonNull(direction);
      Objects.requireNonNull(scale);
      Objects.requireNonNull(flags);
      Objects.requireNonNull(buffs);
      statusBundle = NpcSpawnCodec.checkedValues(statusBundle);
      this.npcId = npcId;
      this.teamId = teamId;
      this.defaultActionId = defaultActionId;
      this.locationId = locationId;
      this.serial = serial;
      this.masterSerial = masterSerial;
      this.requestSerial = requestSerial;
      this.ownerSerial = ownerSerial;
      this.hp = hp;
      this.mp = mp;
      this.maxHp = maxHp;
      this.maxMp = maxMp;
      this.randomSeed = randomSeed;
      this.level = level;
      this.miscIndex = miscIndex;
      this.position = position;
      this.direction = direction;
      this.scale = scale;
      this.flags = flags;
      this.statusBundle = statusBundle;
      this.buffs = buffs;
    }
  }

  public static record CreatePopInfoNpc(
    int index,
    int serial,
    int stageMasterSerial,
    int randomSeed,
    int miscIndex,
    long maxHp,
    long hp,
    NpcSpawnCodec.Vec3 scale,
    NpcSpawnCodec.Buffs buffs,
    Map<Integer, Double> statusBundle
  ) {
    public CreatePopInfoNpc(
      int index,
      int serial,
      int stageMasterSerial,
      int randomSeed,
      int miscIndex,
      long maxHp,
      long hp,
      NpcSpawnCodec.Vec3 scale,
      NpcSpawnCodec.Buffs buffs,
      Map<Integer, Double> statusBundle
    ) {
      if (miscIndex == -1 != (scale == null)) {
        throw new IllegalArgumentException("Scale condition does not match MiscIndex");
      } else {
        Objects.requireNonNull(buffs);
        statusBundle = NpcSpawnCodec.checkedValues(statusBundle);
        this.index = index;
        this.serial = serial;
        this.stageMasterSerial = stageMasterSerial;
        this.randomSeed = randomSeed;
        this.miscIndex = miscIndex;
        this.maxHp = maxHp;
        this.hp = hp;
        this.scale = scale;
        this.buffs = buffs;
        this.statusBundle = statusBundle;
      }
    }
  }

  public static record Decoded<T>(T value, List<NpcSpawnCodec.Field> fields) {
    public Decoded(T value, List<NpcSpawnCodec.Field> fields) {
      fields = List.copyOf(fields);
      this.value = (T)value;
      this.fields = fields;
    }
  }

  public static record Field(String name, String type, int offset, int bytes, Object value) {
  }

  public static record Flags(
    boolean dropItemWhenDie,
    boolean giveExpWhenDie,
    boolean requestFromClient,
    boolean requestFromPlayer,
    boolean attachEffectWhenCreated,
    boolean controllable,
    boolean stageObject,
    boolean stageFailObject,
    boolean uninfluencedByQuest,
    boolean intrusionNpcDropItem,
    boolean createByClient
  ) {
  }

  private static final class Reader {
    final byte[] body;
    final List<NpcSpawnCodec.Field> fields = new ArrayList<>();
    int pos;

    Reader(byte[] var1) {
      this.body = Objects.requireNonNull(var1);
    }

    IllegalArgumentException error(String var1) {
      return new IllegalArgumentException(var1 + " at byte " + this.pos);
    }

    void need(int var1) {
      if (var1 < 0 || var1 > this.body.length - this.pos) {
        throw this.error("Truncated NPC packet");
      }
    }

    int raw16() {
      this.need(2);
      int var1 = this.body[this.pos] & 255 | (this.body[this.pos + 1] & 255) << 8;
      this.pos += 2;
      return var1;
    }

    int raw32() {
      return this.raw16() | this.raw16() << 16;
    }

    long raw64() {
      return Integer.toUnsignedLong(this.raw32()) | Integer.toUnsignedLong(this.raw32()) << 32;
    }

    <T> T field(String var1, String var2, int var3, T var4) {
      this.fields.add(new NpcSpawnCodec.Field(var1, var2, var3, this.pos - var3, var4));
      return (T)var4;
    }

    int u32(String var1) {
      int var2 = this.pos;
      int var3 = this.raw32();
      this.field(var1, "u32", var2, Integer.toUnsignedLong(var3));
      return var3;
    }

    int i32(String var1) {
      int var2 = this.pos;
      int var3 = this.raw32();
      return this.<Integer>field(var1, "i32", var2, var3);
    }

    long i64(String var1) {
      int var2 = this.pos;
      return this.<Long>field(var1, "i64", var2, this.raw64());
    }

    float rawFloat() {
      float var1 = Float.intBitsToFloat(this.raw32());
      NpcSpawnCodec.finite(var1);
      return var1;
    }

    NpcSpawnCodec.Vec2 vec2(String var1) {
      int var2 = this.pos;
      return this.field(var1, "vec2f", var2, new NpcSpawnCodec.Vec2(this.rawFloat(), this.rawFloat()));
    }

    NpcSpawnCodec.Vec3 vec3(String var1) {
      int var2 = this.pos;
      return this.field(var1, "vec3f", var2, new NpcSpawnCodec.Vec3(this.rawFloat(), this.rawFloat(), this.rawFloat()));
    }

    boolean bool(String var1) {
      int var2 = this.pos;
      this.need(1);
      int var3 = this.body[this.pos++] & 255;
      if (var3 > 1) {
        throw this.error("Invalid boolean");
      } else {
        return this.<Boolean>field(var1, "bool", var2, var3 == 1);
      }
    }

    String string(String var1) {
      int var2 = this.pos;
      int var3 = this.raw16();
      if (var3 == 0) {
        throw this.error("Missing wire string NUL");
      } else {
        this.need(var3 * 2);
        if (this.body[this.pos + var3 * 2 - 2] == 0 && this.body[this.pos + var3 * 2 - 1] == 0) {
          String var4 = new String(this.body, this.pos, (var3 - 1) * 2, StandardCharsets.UTF_16LE);
          NpcSpawnCodec.validString(var4);
          this.pos += var3 * 2;
          return this.field(var1, "wstring", var2, var4);
        } else {
          throw this.error("Missing wire string NUL");
        }
      }
    }

    void object(String var1, int var2) {
      int var3 = this.pos;
      int var4 = this.raw16();
      int var5 = this.raw16();
      if (var4 == NpcSpawnCodec.hash(var1) && var5 == var2) {
        this.fields.add(new NpcSpawnCodec.Field(var1 + ".$fieldTag", "u16", var3, 2, var4));
        this.fields.add(new NpcSpawnCodec.Field(var1 + ".$typeTag", "u16", var3 + 2, 2, var5));
      } else {
        throw this.error("Unexpected " + var1 + " object header");
      }
    }

    void emptyStatus() {
      this.object("Status", 38510);

      for (String var2 : NpcSpawnCodec.STATUS_CONTAINERS) {
        this.object(var2, 14652);
        if (this.u32("Status." + var2 + ".size") != 0) {
          throw this.error("Nonempty " + var2 + " requires a proven entry codec");
        }
      }
    }

    NpcSpawnCodec.Buffs buffs() {
      this.object("Buffs", 28627);
      this.object("List", 14652);
      int var1 = this.u32("Buffs.List.size");
      if (var1 >= 0 && var1 <= (this.body.length - this.pos) / 48) {
        ArrayList var2 = new ArrayList();

        for (int var3 = 0; var3 < var1; var3++) {
          this.object("item_" + var3, 32518);
          String var4 = "Buffs.List[" + var3 + "].";
          String var5 = this.string(var4 + "BuffId");
          int var6 = this.u32(var4 + "Level");
          int var7 = this.u32(var4 + "Serial");
          int var8 = this.u32(var4 + "CasterSerial");
          int var9 = this.u32(var4 + "CasterOwnerSerial");
          int var10 = this.u32(var4 + "TargetSerial");
          this.object("EndTime", 30425);
          long var11 = this.i64(var4 + "EndTime.MicrosecondsSince1400");
          int var13 = this.pos;
          float var14 = this.rawFloat();
          this.field(var4 + "Duration", "f32", var13, var14);
          int var15 = this.u32(var4 + "RandomSeed");
          var2.add(new NpcSpawnCodec.BuffInstance(var5, var6, var7, var8, var9, var10, var11, var14, var15));
        }

        return new NpcSpawnCodec.Buffs(var2, this.u32("Buffs.NextSerial"));
      } else {
        throw this.error("Invalid BuffInstance count");
      }
    }

    Map<Integer, Double> bundle() {
      this.object("StatusBundle", 52878);
      int var1 = this.u32("StatusBundle.size");
      if (var1 >= 0 && (long)var1 * 12L <= (long)(this.body.length - this.pos)) {
        LinkedHashMap var2 = new LinkedHashMap();

        for (int var3 = 0; var3 < var1; var3++) {
          int var4 = this.u32("StatusBundle[" + var3 + "].key");
          int var5 = this.pos;
          double var6 = Double.longBitsToDouble(this.raw64());
          if (!Double.isFinite(var6) || var2.putIfAbsent(Integer.valueOf(var4), Double.valueOf(var6)) != null) {
            throw this.error("Invalid StatusBundle entry");
          }

          this.field("StatusBundle[" + var3 + "].value", "f64", var5, var6);
        }

        return var2;
      } else {
        throw this.error("Invalid StatusBundle count");
      }
    }

    void end() {
      if (this.pos != this.body.length) {
        throw this.error("Unexpected trailing NPC bytes");
      }
    }
  }

  public static record Vec2(float x, float z) {
    public Vec2(float x, float z) {
      NpcSpawnCodec.finite(x);
      NpcSpawnCodec.finite(z);
      this.x = x;
      this.z = z;
    }
  }

  public static record Vec3(float x, float y, float z) {
    public Vec3(float x, float y, float z) {
      NpcSpawnCodec.finite(x);
      NpcSpawnCodec.finite(y);
      NpcSpawnCodec.finite(z);
      this.x = x;
      this.y = y;
      this.z = z;
    }
  }

  private static final class Writer {
    final ByteArrayOutputStream out = new ByteArrayOutputStream();

    private Writer() {
    }

    void u16(int var1) {
      this.out.write(var1);
      this.out.write(var1 >>> 8);
    }

    void u32(int var1) {
      this.u16(var1);
      this.u16(var1 >>> 16);
    }

    void i64(long var1) {
      this.u32((int)var1);
      this.u32((int)(var1 >>> 32));
    }

    void bool(boolean var1) {
      this.out.write(var1 ? 1 : 0);
    }

    void string(String var1) {
      NpcSpawnCodec.validString(var1);
      this.u16(var1.length() + 1);
      this.out.writeBytes(var1.getBytes(StandardCharsets.UTF_16LE));
      this.u16(0);
    }

    void f32(float var1) {
      NpcSpawnCodec.finite(var1);
      this.u32(Float.floatToRawIntBits(var1));
    }

    void vec(NpcSpawnCodec.Vec2 var1) {
      this.f32(var1.x);
      this.f32(var1.z);
    }

    void vec(NpcSpawnCodec.Vec3 var1) {
      this.f32(var1.x);
      this.f32(var1.y);
      this.f32(var1.z);
    }

    void object(String var1, int var2) {
      this.u16(NpcSpawnCodec.hash(var1));
      this.u16(var2);
    }

    void emptyStatus() {
      this.object("Status", 38510);

      for (String var2 : NpcSpawnCodec.STATUS_CONTAINERS) {
        this.object(var2, 14652);
        this.u32(0);
      }
    }

    void buffs(NpcSpawnCodec.Buffs var1) {
      this.object("Buffs", 28627);
      this.object("List", 14652);
      this.u32(var1.list.size());

      for (int var2 = 0; var2 < var1.list.size(); var2++) {
        this.object("item_" + var2, 32518);
        NpcSpawnCodec.BuffInstance var3 = var1.list.get(var2);
        this.string(var3.buffId);
        this.u32(var3.level);
        this.u32(var3.serial);
        this.u32(var3.casterSerial);
        this.u32(var3.casterOwnerSerial);
        this.u32(var3.targetSerial);
        this.object("EndTime", 30425);
        this.i64(var3.endTimeMicrosSince1400);
        this.f32(var3.duration);
        this.u32(var3.randomSeed);
      }

      this.u32(var1.nextSerial);
    }

    void bundle(Map<Integer, Double> var1) {
      this.object("StatusBundle", 52878);
      this.u32(var1.size());
      var1.forEach((var1x, var2) -> {
        this.u32(var1x);
        this.i64(Double.doubleToRawLongBits(var2));
      });
    }

    byte[] bytes() {
      return this.out.toByteArray();
    }
  }
}
