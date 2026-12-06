package org.jfzr.protocol;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.dao.ClassSkillDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SkillBuilder {
  private static final Logger log = LoggerFactory.getLogger(SkillBuilder.class);
  private static ClassSkillDao skillDao;

  public static void bindDao(ClassSkillDao var0) {
    skillDao = var0;
  }

  private static String[] slotSkillNames(String var0) {
    String[] var1 = masteryIds(var0);
    if (var1 == null) {
      return null;
    } else {
      String var2 = null;
      List var3 = skillDao == null ? null : skillDao.initialSkillIds(var0, 1);
      if (var3 != null) {
        for (String var5 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var3)) {
          if (!var5.contains("Mastery") && !var5.contains("Dodge")) {
            var2 = var5;
            break;
          }
        }
      }

      if (var2 == null) {
        String[] var9 = defaultSkills(var0);
        if (var9 != null) {
          for (String var8 : var9) {
            if (!var8.contains("Mastery") && !var8.contains("Dodge")) {
              var2 = var8;
              break;
            }
          }
        }
      }

      return var2 == null ? null : new String[]{var1[0], var1[1], var2};
    }
  }

  private static String[] defaultSkills(String var0) {
    if (skillDao != null && var0 != null && !var0.isBlank()) {
      List<String> var1 = skillDao.defaultSkillNamesByClass().get(var0);
      return var1 != null && !var1.isEmpty() ? var1.toArray(new String[0]) : null;
    } else {
      return null;
    }
  }

  private static String[] masteryIds(String var0) {
    if (skillDao != null && var0 != null && !var0.isBlank()) {
      String var1 = skillDao.findSpecialFromSkillTable(var0, "mastery");
      String var2 = skillDao.findSpecialFromSkillTable(var0, "dodge");
      if (var1 == null) {
        var1 = skillDao.findSpecial(var0, "mastery");
      }

      if (var2 == null) {
        var2 = skillDao.findSpecial(var0, "dodge");
      }

      return var1 != null && var2 != null ? new String[]{var1, var2} : null;
    } else {
      return null;
    }
  }

  private SkillBuilder() {
  }

  public static byte[] rebuild(byte[] var0, List<String> var1) {
    if (var0 != null && var1 != null && !var1.isEmpty()) {
      int var2 = indexOfHash(var0, 605508452);
      if (var2 < 0) {
        return var0;
      } else {
        int var3 = var2;

        int var4;
        for (var4 = 0; var3 + 6 <= var0.length && (readU32(var0, var3) & -256) == 605508352; var4++) {
          int var5 = recLen(var0, var3);
          if (var5 <= 0) {
            break;
          }

          var3 += var5;
        }

        if (var4 <= 0) {
          return var0;
        } else {
          ByteArrayOutputStream var8 = new ByteArrayOutputStream(var0.length + 256);
          var8.write(var0, 0, var2);

          for (int var6 = 0; var6 < var4; var6++) {
            String var7 = (String)var1.get(var6 < var1.size() ? var6 : var6 % var1.size());
            var8.writeBytes(record(605508452 + var6, var7, 31932 + var6));
          }

          var8.write(var0, var3, var0.length - var3);
          byte[] var9 = var8.toByteArray();
          log.info(
            "[Skill]   0xD2C7 @{} \u5df2\u5b66\u6280\u80fd {} \u6761\uff08\u6a21\u677f {} \u6761\uff09\uff1a{} ({}B \u2192 {}B)",
            new Object[]{var2, var1.size(), var4, String.join("/", var1), var0.length, var9.length}
          );
          return var9;
        }
      }
    } else {
      return var0;
    }
  }

  public static byte[] rebuild(byte[] var0, String var1) {
    String[] var2 = defaultSkills(var1);
    if (var2 == null) {
      return var0;
    } else {
      ArrayList var3 = new ArrayList();

      for (int var4 = 0; var4 < 3; var4++) {
        var3.add(var2[var4 % var2.length]);
      }

      return rebuild(var0, var3);
    }
  }

  private static int readU32(byte[] var0, int var1) {
    return var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8 | (var0[var1 + 2] & 0xFF) << 16 | (var0[var1 + 3] & 0xFF) << 24;
  }

  private static byte[] record(int var0, String var1, int var2) {
    byte[] var3 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream var4 = new ByteArrayOutputStream(64 + var3.length);
    writeU32(var4, var0);
    int var5 = var3.length / 2;
    var4.write(var5 & 0xFF);
    var4.write(var5 >>> 8 & 0xFF);
    var4.writeBytes(var3);
    writeU32(var4, 1);
    writeU32(var4, 960259172);
    writeU32(var4, 0);
    writeU32(var4, 0);
    writeU32(var4, var2);
    writeU32(var4, 0);
    writeU32(var4, 0);
    writeU32(var4, 0);
    var4.write(0);
    var4.write(0);
    return var4.toByteArray();
  }

  private static int recLen(byte[] var0, int var1) {
    if (var1 + 6 > var0.length) {
      return -1;
    } else {
      int var2 = var0[var1 + 4] & 255 | (var0[var1 + 5] & 255) << 8;
      if (var2 > 0 && var2 <= 64) {
        int var3 = var1 + 4 + 2 + var2 * 2 + 34;
        return var3 <= var0.length ? var3 - var1 : -1;
      } else {
        return -1;
      }
    }
  }

  private static int indexOfHash(byte[] var0, int var1) {
    byte[] var2 = new byte[]{(byte)(var1 & 0xFF), (byte)(var1 >>> 8 & 0xFF), (byte)(var1 >>> 16 & 0xFF), (byte)(var1 >>> 24 & 0xFF)};

    label24:
    for (int var3 = 0; var3 + 4 <= var0.length; var3++) {
      for (int var4 = 0; var4 < 4; var4++) {
        if (var0[var3 + var4] != var2[var4]) {
          continue label24;
        }
      }

      return var3;
    }

    return -1;
  }

  private static void writeU32(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  private static String[] hotbarSkills(String var0) {
    List var1 = skillDao == null ? null : skillDao.initialSkillIds(var0, 1);
    if (var1 != null && var1.size() >= 2) {
      return new String[]{(String)var1.get(0), (String)var1.get(1)};
    } else {
      String[] var2 = defaultSkills(var0);
      return var2 != null && var2.length >= 2 ? new String[]{var2[0], var2[1]} : null;
    }
  }

  public static byte[] rebuildHotbar(byte[] var0, String var1) {
    if (var0 != null && var1 != null) {
      String[] var2 = hotbarSkills(var1);
      if (var2 == null) {
        return var0;
      } else {
        int var3 = indexOfHash(var0, 960240040);
        if (var3 < 0) {
          return var0;
        } else {
          int var4 = var3 + 24;
          if (var4 + 2 > var0.length) {
            return var0;
          } else {
            int var6 = skipTwoWstr(var0, var4);
            if (var6 < 0) {
              return var0;
            } else {
              int var7 = var6;
              boolean var8 = var6 + 8 <= var0.length && isHotbarMagic(var0, var6 + 4);
              if (var8) {
                var7 = var6 + 8;
              }

              int var9 = skipTwoWstr(var0, var7);
              if (var9 < 0) {
                return var0;
              } else {
                ByteArrayOutputStream var10 = new ByteArrayOutputStream(var0.length + 32);
                var10.write(var0, 0, var4);
                var10.writeBytes(entry("SKILL", var2[0]));
                if (var8) {
                  writeU32(var10, 2);
                  writeU32(var10, 1418908787);
                }

                var10.writeBytes(entry("SKILL", var2[1]));
                var10.write(var0, var9, var0.length - var9);
                byte[] var11 = var10.toByteArray();
                log.info(
                  "[Skill]   \u5feb\u6377\u680f 0xE4B9 @{} \u5df2\u6309 {} \u6539\u5199\uff1a{} ({}B \u2192 {}B)",
                  new Object[]{var4, var1, String.join("/", var2), var0.length, var11.length}
                );
                return var11;
              }
            }
          }
        }
      }
    } else {
      return var0;
    }
  }

  private static byte[] entry(String var0, String var1) {
    byte[] var2 = (var0 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    byte[] var3 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream var4 = new ByteArrayOutputStream(8 + var2.length + var3.length);
    var4.write(var2.length / 2 & 0xFF);
    var4.write(var2.length / 2 >>> 8 & 0xFF);
    var4.writeBytes(var2);
    var4.write(var3.length / 2 & 0xFF);
    var4.write(var3.length / 2 >>> 8 & 0xFF);
    var4.writeBytes(var3);
    return var4.toByteArray();
  }

  private static int skipTwoWstr(byte[] var0, int var1) {
    int var2 = var1;

    for (int var3 = 0; var3 < 2; var3++) {
      if (var2 + 2 > var0.length) {
        return -1;
      }

      int var4 = var0[var2] & 255 | (var0[var2 + 1] & 255) << 8;
      if (var4 <= 0 || var4 > 64) {
        return -1;
      }

      var2 += 2 + var4 * 2;
      if (var2 > var0.length) {
        return -1;
      }
    }

    return var2;
  }

  private static boolean isHotbarMagic(byte[] var0, int var1) {
    if (var1 + 4 > var0.length) {
      return false;
    } else {
      int var2 = var0[var1] & 255 | (var0[var1 + 1] & 255) << 8 | (var0[var1 + 2] & 255) << 16 | (var0[var1 + 3] & 255) << 24;
      return var2 >= 1418908786 && var2 <= 1418908927;
    }
  }

  public static byte[] patchMastery(byte[] var0, String var1) {
    if (var0 != null && var1 != null) {
      String[] var2 = masteryIds(var1);
      if (var2 == null) {
        return var0;
      } else {
        String[] var3 = masteryIds("SIDECHARACTER3");
        if (var3 == null) {
          return var0;
        } else if (var1.equals("SIDECHARACTER3")) {
          return var0;
        } else {
          byte[] var4 = var0;
          int var5 = 0;

          for (int var6 = 0; var6 < 2; var6++) {
            byte[] var7 = var3[var6].getBytes(StandardCharsets.UTF_16LE);
            int var8 = indexOf(var4, var7, 0);
            if (var8 >= 0) {
              var4 = replaceWStrAt(var4, var8, var2[var6]);
              var5++;
            }
          }

          if (var5 > 0) {
            log.info(
              "[Skill]   \u666e\u653b/\u95ea\u907f ID \u5df2\u6309 {} \u6539\u5199 {} \u5904\uff1a{} / {} ({}B)",
              new Object[]{var1, var5, var2[0], var2[1], var4.length}
            );
          }

          return var4;
        }
      }
    } else {
      return var0;
    }
  }

  private static byte[] replaceWStrAt(byte[] var0, int var1, String var2) {
    int var3 = var1 - 2;
    if (var3 < 0) {
      return var0;
    } else {
      String var4 = var2 + "\u0000";
      byte[] var5 = var4.getBytes(StandardCharsets.UTF_16LE);
      ByteArrayOutputStream var6 = new ByteArrayOutputStream(var0.length + 16);
      var6.write(var0, 0, var3);
      var6.write(var4.length() & 0xFF);
      var6.write(var4.length() >>> 8 & 0xFF);
      var6.writeBytes(var5);
      int var7 = var0[var3] & 255 | (var0[var3 + 1] & 255) << 8;
      int var8 = var3 + 2 + var7 * 2;
      if (var8 <= var0.length) {
        var6.write(var0, var8, var0.length - var8);
      }

      try {
        return var6.toByteArray();
      } catch (Exception var10) {
        return var0;
      }
    }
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

  public static byte[] rebuildIdentity(byte[] var0, List<String> var1, List<Integer> var2, List<Integer> var3) {
    return rebuildIdentity(var0, var1, var2, var3, null);
  }

  public static byte[] rebuildIdentity(byte[] var0, List<String> var1, List<Integer> var2, List<Integer> var3, List<Integer> var4) {
    if (var0 != null && var1 != null && !var1.isEmpty()) {
      byte[] var5 = new byte[]{114, -44, 60, 57};
      int var6 = indexOf(var0, var5, 0);
      if (var6 < 0) {
        return var0;
      } else {
        int var7 = var6 + 8;
        if (var7 + 6 > var0.length) {
          return var0;
        } else {
          if ((readU32(var0, var7) & -256) != 605508352) {
            int var8 = indexOfHash(var0, 605508450);
            if (var8 < 0) {
              var8 = indexOfHash(var0, 605508452);
            }

            if (var8 < 0) {
              return var0;
            }

            var7 = var8;
            var6 = -1;
          }

          int var16 = var7;

          int var9;
          for (var9 = 0; var16 + 6 <= var0.length && (readU32(var0, var16) & -256) == 605508352; var9++) {
            int var10 = recFullLen(var0, var16);
            if (var10 <= 0) {
              break;
            }

            var16 += var10;
          }

          if (var9 <= 0) {
            return var0;
          } else {
            ByteArrayOutputStream var17 = new ByteArrayOutputStream(var0.length + 1024);
            if (var6 >= 0) {
              var17.write(var0, 0, var6 + 4);
              byte[] var11 = new byte[]{
                (byte)(var1.size() & 0xFF), (byte)(var1.size() >>> 8 & 0xFF), (byte)(var1.size() >>> 16 & 0xFF), (byte)(var1.size() >>> 24 & 0xFF)
              };

              try {
                var17.write(var11);
              } catch (IOException var15) {
              }
            } else {
              var17.write(var0, 0, var7);
            }

            for (int var18 = 0; var18 < var1.size(); var18++) {
              int var12 = var2 != null && var18 < var2.size() ? (Integer)var2.get(var18) : 1;
              int var13 = var3 != null && var18 < var3.size() ? (Integer)var3.get(var18) : 31932 + var18;
              int var14 = var4 != null && var18 < var4.size() ? (Integer)var4.get(var18) : 0;
              var17.writeBytes(writeSimple(skillHash(var18), (String)var1.get(var18), var12, var13, var14));
            }

            var17.write(var0, var16, var0.length - var16);
            byte[] var19 = var17.toByteArray();
            int var20 = var7 + (var19.length - (var0.length - var16)) - (var16 - var7);
            if (!verifyTail(var19, var19.length - (var0.length - var16))) {
              log.warn(
                "[Skill]   0x1DD9 \u91cd\u5efa\u540e\u5c3e\u90e8\u6821\u9a8c\u5931\u8d25\uff0c\u653e\u5f03\u6539\u5199\uff08\u4fdd\u7559\u539f\u5e27\uff09"
              );
              return var0;
            } else {
              log.info(
                "[Skill]   0x1DD9 \u6280\u80fd\u5757\u91cd\u5efa\uff1a\u6570\u91cf {} \u2192 {}\uff08\u539f\u5757 {} \u6761 {}B\uff09\uff0c\u603b\u957f {}B \u2192 {}B",
                new Object[]{var9, var1.size(), var9, var16 - var7, var0.length, var19.length}
              );
              return var19;
            }
          }
        }
      }
    } else {
      return var0;
    }
  }

  private static byte[] recordLv(int var0, String var1, int var2, int var3) {
    byte[] var4 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream var5 = new ByteArrayOutputStream(64 + var4.length);
    writeU32(var5, var0);
    int var6 = var4.length / 2;
    var5.write(var6 & 0xFF);
    var5.write(var6 >>> 8 & 0xFF);
    var5.writeBytes(var4);
    writeU32(var5, Math.max(1, var2));
    writeU32(var5, 960259172);
    writeU32(var5, 0);
    writeU32(var5, 0);
    writeU32(var5, var3);
    writeU32(var5, 0);
    writeU32(var5, 0);
    writeU32(var5, 0);
    var5.write(0);
    var5.write(0);
    return var5.toByteArray();
  }

  private static int recFullLen(byte[] var0, int var1) {
    if (var1 + 6 > var0.length) {
      return -1;
    } else {
      int var2 = readU16(var0, var1 + 4);
      if (var2 >= 2 && var2 <= 60) {
        int var3 = var1 + 6 + var2 * 2;
        if (var3 + 12 > var0.length) {
          return -1;
        } else {
          int var4 = readU32(var0, var3 + 8);
          if (var4 < 0 || var4 > 16) {
            return -1;
          } else if (var4 == 0) {
            int var9 = var3 + 4 + 4 + 4 + 4 + 4 + 4 + 4 + 4 + 2;
            return var9 <= var0.length ? var9 - var1 : -1;
          } else {
            int var5 = var3 + 12;

            for (int var6 = 0; var6 < var4 && var5 + 4 <= var0.length; var6++) {
              if ((readU32(var0, var5) & -65536) != 425066496) {
                return -1;
              }

              int var7 = var5 + 4;

              while (true) {
                if (var7 + 4 <= var0.length) {
                  int var8 = readU32(var0, var7);
                  if ((var8 & -65536) != 425066496 && (var8 & -256) != 605508352) {
                    var7++;
                    continue;
                  }
                }

                var5 = var7;
                break;
              }
            }

            return var5 - var1;
          }
        }
      } else {
        return -1;
      }
    }
  }

  private static byte[] writeSimple(int var0, String var1, int var2, int var3) {
    return writeSimple(var0, var1, var2, var3, 0);
  }

  private static byte[] writeSimple(int var0, String var1, int var2, int var3, int var4) {
    byte[] var5 = (var1 + "\u0000").getBytes(StandardCharsets.UTF_16LE);
    ByteArrayOutputStream var6 = new ByteArrayOutputStream(96);
    u32(var6, var0);
    u16(var6, var5.length / 2);
    var6.writeBytes(var5);
    u32(var6, Math.max(1, var2));
    u32(var6, 960259172);
    u32(var6, 0);
    u32(var6, 0);
    u32(var6, var3);
    u32(var6, 0);
    u32(var6, 0);
    u32(var6, var4);
    u16(var6, 0);
    return var6.toByteArray();
  }

  private static void u32(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
    var0.write(var1 >>> 16 & 0xFF);
    var0.write(var1 >>> 24 & 0xFF);
  }

  private static void u16(ByteArrayOutputStream var0, int var1) {
    var0.write(var1 & 0xFF);
    var0.write(var1 >>> 8 & 0xFF);
  }

  private static int readU16(byte[] var0, int var1) {
    return var1 + 2 > var0.length ? 0 : var0[var1] & 0xFF | (var0[var1 + 1] & 0xFF) << 8;
  }

  private static boolean verifyTail(byte[] var0, int var1) {
    if (var1 >= 0 && var1 + 8 <= var0.length) {
      if (readU32(var0, var1) != 1) {
        return false;
      } else {
        for (int var2 = var1; var2 + 4 <= var0.length; var2 += 4) {
          if (readU32(var0, var2) == 960287859) {
            return true;
          }
        }

        return false;
      }
    } else {
      return false;
    }
  }

  private static int skillHash(int var0) {
    return var0 < 10 ? 605508450 + var0 : 605505806 + (var0 - 10);
  }

  public static record SkRec(String name, int level, int slot, int subCount) {
  }
}
