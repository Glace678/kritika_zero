package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public final class PlayerEquipInfoBuilder {
  public static java.util.Map<Integer,java.util.Map<Integer,Boolean>> visibility(Packet packet) {
    if (packet.opcode() != 0x3f91) throw new IllegalArgumentException("Wrong wardrobe request");
    return decodeVisibility(NativeRequestEnvelope.payload(packet, 13, 182));
  }

  public static java.util.Map<Integer,java.util.Map<Integer,Boolean>> visibility(byte[] body) {
    return decodeVisibility(payload(body));
  }

  private static java.util.Map<Integer,java.util.Map<Integer,Boolean>> decodeVisibility(byte[] body) {
    var result=new java.util.LinkedHashMap<Integer,java.util.Map<Integer,Boolean>>();
    var w=new NativeWireCodec.Wire(body,null);
    w.list("VisibleInfos",52878,a->{
      int tab=(int)a.i32("Key");var slots=new java.util.LinkedHashMap<Integer,Boolean>();
      if(result.size()>=2||result.put(tab,slots)!=null)throw new IllegalArgumentException("Duplicate wear tab");
      a.list("Value","item_second_"+a.index,52878,b->{int key=(int)b.i32("Key");long v=b.bool8("Value");
        if(v>1||slots.size()>=15||slots.put(key,v!=0)!=null)throw new IllegalArgumentException("Invalid visibility entry");});
      if(slots.isEmpty())throw new IllegalArgumentException("Empty visibility request");
    });w.finish();if(result.isEmpty())throw new IllegalArgumentException("Empty visibility");return result;
  }
  private static byte[] payload(byte[] body){
    if(body==null||body.length>2048)throw new IllegalArgumentException("Oversized appearance request");
    // A real account frame has an optional three-byte sequence trailer, excluded from the native object.
    return body.length>=3 && body[body.length-2]==(byte)0xaa && body[body.length-1]==0x55?java.util.Arrays.copyOf(body,body.length-3):body;
  }
  public static java.util.List<org.jfzr.feature.AvatarDyes.Change> dyes(byte[] body){
    var out=new java.util.ArrayList<org.jfzr.feature.AvatarDyes.Change>();var w=new NativeWireCodec.Wire(payload(body),null);
    // Both inner and outer native writers use the same MD5 type-name pointer initialized at 0x023daaf0.
    w.objects("DyeAvatarInfos","7ce804c3ad055c82c36ff80e34bab0c5",a->{
      int tab=(int)a.u32("EquipTabType"),slot=(int)a.i32("SlotIndex");var channels=new java.util.LinkedHashMap<Integer,Integer>();
      a.list("DyeChannelInfos",52878,b->{int k=(int)b.i32("Key"),v=(int)b.i32("Value");if(channels.size()>=4||channels.put(k,v)!=null)throw new IllegalArgumentException("Duplicate dye channel");});
      if(out.size()>=30)throw new IllegalArgumentException("Excess dye targets");out.add(new org.jfzr.feature.AvatarDyes.Change(tab,slot,java.util.Map.copyOf(channels)));
    });w.finish();return java.util.List.copyOf(out);
  }
  private PlayerEquipInfoBuilder() {
  }

  public static byte[] build(byte[] var0, String var1, String var2, String var3) {
    if (var0 == null || var0.length < 256) {
      return null;
    } else if (var2 != null && !var2.isEmpty() && var3 != null && !var3.isEmpty()) {
      byte[] var4 = "SIDECHARACTER1".getBytes(StandardCharsets.UTF_16LE);
      byte[] var5 = "Default_Equip_GUN".getBytes(StandardCharsets.UTF_16LE);
      int var6 = indexOf(var0, var4, 0);
      int var7 = indexOf(var0, var5, 0);
      if (var6 < 0 || var7 < 0) {
        return null;
      } else if (var6 > var7) {
        return null;
      } else {
        int var8 = var6 - 2;
        int var9 = var7 - 2;
        ByteArrayOutputStream var10 = new ByteArrayOutputStream(var0.length + 32);

        try {
          var10.write(var0, 0, var8);
          writeWStrBody(var10, var2);
          int var11 = var6 + var4.length;
          var10.write(var0, var11, var9 - var11);
          writeWStrBody(var10, var3);
          int var12 = var7 + var5.length;
          var10.write(var0, var12, var0.length - var12);
        } catch (IOException var13) {
          return null;
        }

        return var10.toByteArray();
      }
    } else {
      return null;
    }
  }

  private static void writeWStrBody(ByteArrayOutputStream var0, String var1) throws IOException {
    String var2 = var1 + "\u0000";
    byte[] var3 = var2.getBytes(StandardCharsets.UTF_16LE);
    var0.write(var2.length() & 0xFF);
    var0.write(var2.length() >>> 8 & 0xFF);
    var0.write(var3);
  }

  private static int indexOf(byte[] var0, byte[] var1, int var2) {
    label24:
    for (int var3 = var2; var3 + var1.length <= var0.length; var3++) {
      for (int var4 = 0; var4 < var1.length; var4++) {
        if (var0[var3 + var4] != var1[var4]) {
          continue label24;
        }
      }

      return var3;
    }

    return -1;
  }
}
