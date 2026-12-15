/*
 * 【模块职责】区分显式波次怪与按 PopInfo 索引创建的初始怪，保留生命和状态。
 * 【上游入口与下游输出】StageBusinessFrames 构造 0xF704；UniversalStageRegression 回读 0xF704、0x6D54。
 * 【线程模型与不变量】不分配序号、不扣血；两个布局的序号和生命字段不可混用。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改字段后跑 UniversalStageRegression、StageRegistryRegression。
 */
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
  private static final List<String> STATUS_CONTAINERS =
      List.of(
          "StringContainer",
          "FloatContainer",
          "IntContainer",
          "BoolContainer",
          "VectorContainer",
          "Int64Container",
          "KeyDataContainer");

  private NpcSpawnCodec() {}

  public static NpcSpawnCodec.CreateNpc wave(
      String waveKey,
      String inputWaveKey,
      int waveIndex,
      int inputWaveIndex,
      float amount,
      float inputAmount,
      float localAmount,
      float amount2,
      float amount3,
      long waveId,
      float amount4,
      float amount5,
      float amount6) {
    return new NpcSpawnCodec.CreateNpc(
        waveKey,
        "NPC",
        inputWaveKey == null ? "" : inputWaveKey,
        "",
        waveIndex,
        0,
        0,
        inputWaveIndex,
        waveId,
        0,
        waveId,
        0,
        0,
        1,
        -1,
        new NpcSpawnCodec.Vec2(amount, inputAmount),
        new NpcSpawnCodec.Vec3(localAmount, amount2, amount3),
        new NpcSpawnCodec.Vec3(amount4, amount5, amount6),
        new NpcSpawnCodec.Flags(
            true, true, false, false, false, false, true, false, false, false, false),
        Map.of(),
        NpcSpawnCodec.Buffs.empty());
  }

  public static byte[] encode(NpcSpawnCodec.CreateNpc createNpc) {
    Objects.requireNonNull(createNpc);
    NpcSpawnCodec.Writer writer = new NpcSpawnCodec.Writer();
    writer.string(createNpc.npcId);
    writer.string(createNpc.teamId);
    writer.string(createNpc.defaultActionId);
    writer.string(createNpc.locationId);
    writer.u32(createNpc.serial);
    writer.u32(createNpc.masterSerial);
    writer.u32(createNpc.requestSerial);
    writer.u32(createNpc.ownerSerial);
    writer.i64(createNpc.hp);
    writer.u32(createNpc.mp);
    writer.i64(createNpc.maxHp);
    writer.u32(createNpc.maxMp);
    writer.u32(createNpc.randomSeed);
    writer.u32(createNpc.level);
    writer.u32(createNpc.miscIndex);
    writer.vec(createNpc.position);
    writer.vec(createNpc.direction);
    writer.vec(createNpc.scale);
    NpcSpawnCodec.Flags currentFlags = createNpc.flags;
    writer.bool(currentFlags.dropItemWhenDie);
    writer.bool(currentFlags.giveExpWhenDie);
    writer.bool(currentFlags.requestFromClient);
    writer.bool(currentFlags.requestFromPlayer);
    writer.bool(currentFlags.attachEffectWhenCreated);
    writer.bool(currentFlags.controllable);
    writer.bool(currentFlags.stageObject);
    writer.bool(currentFlags.stageFailObject);
    writer.bool(currentFlags.uninfluencedByQuest);
    writer.bool(currentFlags.intrusionNpcDropItem);
    writer.bool(currentFlags.createByClient);
    writer.emptyStatus();
    writer.bundle(createNpc.statusBundle);
    writer.buffs(createNpc.buffs);
    return writer.bytes();
  }

  public static byte[] encode(NpcSpawnCodec.CreatePopInfoNpc createPopInfoNpc) {
    Objects.requireNonNull(createPopInfoNpc);
    NpcSpawnCodec.Writer writer = new NpcSpawnCodec.Writer();
    writer.u32(createPopInfoNpc.index);
    writer.u32(createPopInfoNpc.serial);
    writer.u32(createPopInfoNpc.stageMasterSerial);
    writer.u32(createPopInfoNpc.randomSeed);
    writer.u32(createPopInfoNpc.miscIndex);
    writer.i64(createPopInfoNpc.maxHp);
    writer.i64(createPopInfoNpc.hp);
    if (createPopInfoNpc.scale != null) {
      writer.vec(createPopInfoNpc.scale);
    }

    writer.buffs(createPopInfoNpc.buffs);
    writer.bundle(createPopInfoNpc.statusBundle);
    return writer.bytes();
  }

  public static NpcSpawnCodec.Decoded<NpcSpawnCodec.CreateNpc> decodeCreateNpc(byte[] payload) {
    NpcSpawnCodec.Reader reader = new NpcSpawnCodec.Reader(payload);
    String currentString = reader.string("NpcId");
    String localString = reader.string("TeamId");
    String string2 = reader.string("DefaultActionId");
    String string3 = reader.string("LocationId");
    int currentU32 = reader.u32("Serial");
    int localU32 = reader.u32("MasterSerial");
    int u322 = reader.u32("RequestSerial");
    int u323 = reader.u32("OwnerSerial");
    long currentI64 = reader.i64("Hp");
    int currentI32 = reader.i32("Mp");
    long localI64 = reader.i64("MaxHp");
    int localI32 = reader.i32("MaxMp");
    int u324 = reader.u32("RandomSeed");
    int u325 = reader.u32("Level");
    int u326 = reader.u32("MiscIndex");
    NpcSpawnCodec.Vec2 currentVec2 = reader.vec2("Position");
    NpcSpawnCodec.Vec3 currentVec3 = reader.vec3("Direction");
    NpcSpawnCodec.Vec3 localVec3 = reader.vec3("Scale");
    NpcSpawnCodec.Flags currentFlags = readCreateNpcFlags(reader);
    reader.emptyStatus();
    Map lookup = reader.bundle();
    NpcSpawnCodec.Buffs currentBuffs = reader.buffs();
    reader.end();
    return new NpcSpawnCodec.Decoded<>(
        new NpcSpawnCodec.CreateNpc(
            currentString,
            localString,
            string2,
            string3,
            currentU32,
            localU32,
            u322,
            u323,
            currentI64,
            currentI32,
            localI64,
            localI32,
            u324,
            u325,
            u326,
            currentVec2,
            currentVec3,
            localVec3,
            currentFlags,
            lookup,
            currentBuffs),
        reader.fields);
  }

  private static NpcSpawnCodec.Flags readCreateNpcFlags(NpcSpawnCodec.Reader reader) {
    return new NpcSpawnCodec.Flags(
        reader.bool("DropItemWhenDie"),
        reader.bool("GiveExpWhenDie"),
        reader.bool("RequestFromClient"),
        reader.bool("RequestFromPlayer"),
        reader.bool("AttachEffectWhenCreated"),
        reader.bool("IsControllable"),
        reader.bool("IsStageObject"),
        reader.bool("IsStageFailObject"),
        reader.bool("UninfluencedByQuest"),
        reader.bool("IsIntrusionNpcDropItem"),
        reader.bool("IsCreateByClient"));
  }

  public static NpcSpawnCodec.Decoded<NpcSpawnCodec.CreatePopInfoNpc> decodeCreatePopInfoNpc(
      byte[] payload) {
    NpcSpawnCodec.Reader reader = new NpcSpawnCodec.Reader(payload);
    int currentU32 = reader.u32("Index");
    int localU32 = reader.u32("Serial");
    int u322 = reader.u32("StageMasterSerial");
    int u323 = reader.u32("RandomSeed");
    int u324 = reader.u32("MiscIndex");
    long currentI64 = reader.i64("MaxHp");
    long localI64 = reader.i64("Hp");
    NpcSpawnCodec.Vec3 currentVec3 = u324 == -1 ? null : reader.vec3("Scale");
    NpcSpawnCodec.Buffs currentBuffs = reader.buffs();
    Map lookup = reader.bundle();
    reader.end();
    return new NpcSpawnCodec.Decoded<>(
        new NpcSpawnCodec.CreatePopInfoNpc(
            currentU32,
            localU32,
            u322,
            u323,
            u324,
            currentI64,
            localI64,
            currentVec3,
            currentBuffs,
            lookup),
        reader.fields);
  }

  private static void finite(float amount) {
    if (!Float.isFinite(amount)) {
      throw new IllegalArgumentException("Nonfinite vector");
    }
  }

  private static void validString(String validStringKey) {
    if (validStringKey == null
        || validStringKey.length() > 65534
        || validStringKey.indexOf(0) >= 0) {
      throw new IllegalArgumentException("Invalid wire string");
    }
  }

  private static Map<Integer, Double> checkedValues(Map<Integer, Double> lookup) {
    Objects.requireNonNull(lookup);
    LinkedHashMap orderedLookup = new LinkedHashMap();
    lookup.forEach(
        (number, doubleValue) -> {
          if (number != null && doubleValue != null && Double.isFinite(doubleValue)) {
            orderedLookup.put(number, doubleValue);
          } else {
            throw new IllegalArgumentException("Invalid status bundle");
          }
        });
    return Collections.unmodifiableMap(orderedLookup);
  }

  private static int hash(String inputIndex) {
    long identifier = 0L;

    for (int currentIndex = 0; currentIndex < inputIndex.length(); currentIndex++) {
      identifier = ((long) (inputIndex.charAt(currentIndex) % 31) + identifier * 31L) % 64000000L;
    }

    return (int) identifier & 65535;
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
      int randomSeed) {
    public BuffInstance(
        String buffId,
        int level,
        int serial,
        int casterSerial,
        int casterOwnerSerial,
        int targetSerial,
        long endTimeMicrosSince1400,
        float duration,
        int randomSeed) {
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
      NpcSpawnCodec.Buffs buffs) {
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
        NpcSpawnCodec.Buffs buffs) {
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
      Map<Integer, Double> statusBundle) {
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
        Map<Integer, Double> statusBundle) {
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
      this.value = (T) value;
      this.fields = fields;
    }
  }

  public static record Field(String name, String type, int offset, int bytes, Object value) {}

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
      boolean createByClient) {}

  private static final class Reader {
    final byte[] body;
    final List<NpcSpawnCodec.Field> fields = new ArrayList<>();
    int pos;

    Reader(byte[] payload) {
      this.body = Objects.requireNonNull(payload);
    }

    IllegalArgumentException error(String errorKey) {
      return new IllegalArgumentException(errorKey + " at byte " + this.pos);
    }

    void need(int needIndex) {
      if (needIndex < 0 || needIndex > this.body.length - this.pos) {
        throw this.error("Truncated NPC packet");
      }
    }

    int raw16() {
      this.need(2);
      int number = this.body[this.pos] & 255 | (this.body[this.pos + 1] & 255) << 8;
      this.pos += 2;
      return number;
    }

    int raw32() {
      return this.raw16() | this.raw16() << 16;
    }

    long raw64() {
      return Integer.toUnsignedLong(this.raw32()) | Integer.toUnsignedLong(this.raw32()) << 32;
    }

    <T> T field(String fieldKey, String inputFieldKey, int fieldIndex, T entryValue) {
      this.fields.add(
          new NpcSpawnCodec.Field(
              fieldKey, inputFieldKey, fieldIndex, this.pos - fieldIndex, entryValue));
      return (T) entryValue;
    }

    int u32(String u32Key) {
      int number = this.pos;
      int currentRaw32 = this.raw32();
      this.field(u32Key, "u32", number, Integer.toUnsignedLong(currentRaw32));
      return currentRaw32;
    }

    int i32(String i32Key) {
      int number = this.pos;
      int currentRaw32 = this.raw32();
      return this.<Integer>field(i32Key, "i32", number, currentRaw32);
    }

    long i64(String i64Key) {
      int number = this.pos;
      return this.<Long>field(i64Key, "i64", number, this.raw64());
    }

    float rawFloat() {
      float intBitsToFloat = Float.intBitsToFloat(this.raw32());
      NpcSpawnCodec.finite(intBitsToFloat);
      return intBitsToFloat;
    }

    NpcSpawnCodec.Vec2 vec2(String vec2Key) {
      int number = this.pos;
      return this.field(
          vec2Key, "vec2f", number, new NpcSpawnCodec.Vec2(this.rawFloat(), this.rawFloat()));
    }

    NpcSpawnCodec.Vec3 vec3(String vec3Key) {
      int number = this.pos;
      return this.field(
          vec3Key,
          "vec3f",
          number,
          new NpcSpawnCodec.Vec3(this.rawFloat(), this.rawFloat(), this.rawFloat()));
    }

    boolean bool(String boolKey) {
      int number = this.pos;
      this.need(1);
      int currentNumber = this.body[this.pos++] & 255;
      if (currentNumber > 1) {
        throw this.error("Invalid boolean");
      } else {
        return this.<Boolean>field(boolKey, "bool", number, currentNumber == 1);
      }
    }

    String string(String stringKey) {
      int number = this.pos;
      int currentRaw16 = this.raw16();
      if (currentRaw16 == 0) {
        throw this.error("Missing wire string NUL");
      } else {
        this.need(currentRaw16 * 2);
        if (this.body[this.pos + currentRaw16 * 2 - 2] == 0
            && this.body[this.pos + currentRaw16 * 2 - 1] == 0) {
          String text =
              new String(this.body, this.pos, (currentRaw16 - 1) * 2, StandardCharsets.UTF_16LE);
          NpcSpawnCodec.validString(text);
          this.pos += currentRaw16 * 2;
          return this.field(stringKey, "wstring", number, text);
        } else {
          throw this.error("Missing wire string NUL");
        }
      }
    }

    void object(String objectKey, int objectIndex) {
      int number = this.pos;
      int currentRaw16 = this.raw16();
      int localRaw16 = this.raw16();
      if (currentRaw16 == NpcSpawnCodec.hash(objectKey) && localRaw16 == objectIndex) {
        this.fields.add(
            new NpcSpawnCodec.Field(objectKey + ".$fieldTag", "u16", number, 2, currentRaw16));
        this.fields.add(
            new NpcSpawnCodec.Field(objectKey + ".$typeTag", "u16", number + 2, 2, localRaw16));
      } else {
        throw this.error("Unexpected " + objectKey + " object header");
      }
    }

    void emptyStatus() {
      this.object("Status", 38510);

      for (String text : NpcSpawnCodec.STATUS_CONTAINERS) {
        this.object(text, 14652);
        if (this.u32("Status." + text + ".size") != 0) {
          throw this.error("Nonempty " + text + " requires a proven entry codec");
        }
      }
    }

    NpcSpawnCodec.Buffs buffs() {
      this.object("Buffs", 28627);
      this.object("List", 14652);
      int currentU32 = this.u32("Buffs.List.size");
      if (currentU32 >= 0 && currentU32 <= (this.body.length - this.pos) / 48) {
        ArrayList entries = new ArrayList();

        for (int currentIndex = 0; currentIndex < currentU32; currentIndex++) {
          this.object("item_" + currentIndex, 32518);
          String text = "Buffs.List[" + currentIndex + "].";
          String currentString = this.string(text + "BuffId");
          int localU32 = this.u32(text + "Level");
          int u322 = this.u32(text + "Serial");
          int u323 = this.u32(text + "CasterSerial");
          int u324 = this.u32(text + "CasterOwnerSerial");
          int u325 = this.u32(text + "TargetSerial");
          this.object("EndTime", 30425);
          long currentI64 = this.i64(text + "EndTime.MicrosecondsSince1400");
          int number = this.pos;
          float currentRawFloat = this.rawFloat();
          this.field(text + "Duration", "f32", number, currentRawFloat);
          int u326 = this.u32(text + "RandomSeed");
          entries.add(
              new NpcSpawnCodec.BuffInstance(
                  currentString,
                  localU32,
                  u322,
                  u323,
                  u324,
                  u325,
                  currentI64,
                  currentRawFloat,
                  u326));
        }

        return new NpcSpawnCodec.Buffs(entries, this.u32("Buffs.NextSerial"));
      } else {
        throw this.error("Invalid BuffInstance count");
      }
    }

    Map<Integer, Double> bundle() {
      this.object("StatusBundle", 52878);
      int currentU32 = this.u32("StatusBundle.size");
      if (currentU32 >= 0 && (long) currentU32 * 12L <= (long) (this.body.length - this.pos)) {
        LinkedHashMap orderedLookup = new LinkedHashMap();

        for (int currentIndex = 0; currentIndex < currentU32; currentIndex++) {
          int localU32 = this.u32("StatusBundle[" + currentIndex + "].key");
          int number = this.pos;
          double longBitsToDouble = Double.longBitsToDouble(this.raw64());
          if (!Double.isFinite(longBitsToDouble)
              || orderedLookup.putIfAbsent(
                      Integer.valueOf(localU32), Double.valueOf(longBitsToDouble))
                  != null) {
            throw this.error("Invalid StatusBundle entry");
          }

          this.field("StatusBundle[" + currentIndex + "].value", "f64", number, longBitsToDouble);
        }

        return orderedLookup;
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

    private Writer() {}

    void u16(int u16Index) {
      this.out.write(u16Index);
      this.out.write(u16Index >>> 8);
    }

    void u32(int u32Index) {
      this.u16(u32Index);
      this.u16(u32Index >>> 16);
    }

    void i64(long i64Id) {
      this.u32((int) i64Id);
      this.u32((int) (i64Id >>> 32));
    }

    void bool(boolean enabled) {
      this.out.write(enabled ? 1 : 0);
    }

    void string(String stringKey) {
      NpcSpawnCodec.validString(stringKey);
      this.u16(stringKey.length() + 1);
      this.out.writeBytes(stringKey.getBytes(StandardCharsets.UTF_16LE));
      this.u16(0);
    }

    void f32(float amount) {
      NpcSpawnCodec.finite(amount);
      this.u32(Float.floatToRawIntBits(amount));
    }

    void vec(NpcSpawnCodec.Vec2 inputVec2) {
      this.f32(inputVec2.x);
      this.f32(inputVec2.z);
    }

    void vec(NpcSpawnCodec.Vec3 inputVec3) {
      this.f32(inputVec3.x);
      this.f32(inputVec3.y);
      this.f32(inputVec3.z);
    }

    void object(String objectKey, int objectIndex) {
      this.u16(NpcSpawnCodec.hash(objectKey));
      this.u16(objectIndex);
    }

    void emptyStatus() {
      this.object("Status", 38510);

      for (String text : NpcSpawnCodec.STATUS_CONTAINERS) {
        this.object(text, 14652);
        this.u32(0);
      }
    }

    void buffs(NpcSpawnCodec.Buffs inputBuffs) {
      this.object("Buffs", 28627);
      this.object("List", 14652);
      this.u32(inputBuffs.list.size());

      for (int currentIndex = 0; currentIndex < inputBuffs.list.size(); currentIndex++) {
        this.object("item_" + currentIndex, 32518);
        NpcSpawnCodec.BuffInstance buffInstance = inputBuffs.list.get(currentIndex);
        this.string(buffInstance.buffId);
        this.u32(buffInstance.level);
        this.u32(buffInstance.serial);
        this.u32(buffInstance.casterSerial);
        this.u32(buffInstance.casterOwnerSerial);
        this.u32(buffInstance.targetSerial);
        this.object("EndTime", 30425);
        this.i64(buffInstance.endTimeMicrosSince1400);
        this.f32(buffInstance.duration);
        this.u32(buffInstance.randomSeed);
      }

      this.u32(inputBuffs.nextSerial);
    }

    void bundle(Map<Integer, Double> lookup) {
      this.object("StatusBundle", 52878);
      this.u32(lookup.size());
      lookup.forEach(
          (number, doubleValue) -> {
            this.u32(number);
            this.i64(Double.doubleToRawLongBits(doubleValue));
          });
    }

    byte[] bytes() {
      return this.out.toByteArray();
    }
  }
}
