package org.jfzr.game;

import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;

public final class GuildHandler {
  private final GameContext ctx;
  private final GuildDao dao;

  public GuildHandler(GameContext var1) {
    this.ctx = var1;
    this.dao = new GuildDao(this.ctx.database());
  }

  public boolean handle(Session var1, int var2, byte[] var3) {
    if (!GuildCodec.REQUESTS.contains(var2)) {
      return false;
    } else if (var1.characterId() <= 0) {
      return true;
    } else {
      Map var4 = GuildCodec.request(var2, var3);
      long var5 = (long)var1.characterId();
      CharacterDao.Character actor = this.ctx.characters().findById(var5);
      if (actor == null) return true;
      this.dao.reconcile(var5);
      switch (var2) {
        case 4224:
          CharacterDao.Character var30 = actor;
          GuildDao.Change var39 = this.dao.create(var5, string(var4, "GuildId"), string(var4, "Promotion"));
          this.send(
            var1,
            10184,
            GuildSync.m(
              "Result",
              (long)var39.result(),
              "GuildId",
              string(var4, "GuildId"),
              "BlockExpiration",
              0L,
              "MyGuild",
              GuildSync.guild(this.ctx, var39.result() == 0 ? var39.guild() : null)
            )
          );
          if (var39.changed()) {
            CharacterDao.Character var45 = this.ctx.characters().findById(var5);
            if (var45 == null) return true;
            this.ctx.sendRaw(var1, new Packet(9317, ProgressionSync.playerInfo(var45.name(), 3, var45.gold(), var30.gold(), 0)));
            GuildSync.snapshot(this.ctx, var1, true);
          }
          break;
        case 5589:
          GuildDao.Change var29 = this.dao.delegate(var5, string(var4, "GuildId"), string(var4, "CurrentGuildMasterId"), string(var4, "NewGuildMasterId"));
          this.send(
            var1,
            32941,
            GuildSync.m(
              "GuildId",
              string(var4, "GuildId"),
              "CurrentMasterId",
              string(var4, "CurrentGuildMasterId"),
              "NewMasterId",
              string(var4, "NewGuildMasterId"),
              "Result",
              var29.result() == 0 ? "SUCCESS" : "NOT_HAVE_PERMISSION"
            )
          );
          if (var29.changed()) {
            Packet var38 = GuildSync.packet(
              15682,
              GuildSync.m(
                "GuildId",
                string(var4, "GuildId"),
                "CurrentMasterId",
                string(var4, "CurrentGuildMasterId"),
                "NewMasterId",
                string(var4, "NewGuildMasterId"),
                "Grade",
                3L
              )
            );

            for (Session var49 : this.ctx.sessions().all()) {
              GuildDao.Guild var52 = var49.characterId() > 0 ? this.dao.current((long)var49.characterId()) : null;
              if (var52 != null && var52.oid() == var29.guild().oid()) {
                this.ctx.sendRaw(var49, var38);
              }
            }

            GuildSync.refreshGuild(this.ctx, var29.guild().oid());
          }
          break;
        case 5767:
          GuildDao.Change var28 = this.dao.invite(var5, string(var4, "GuildId"), string(var4, "InviterId"), string(var4, "InviteeId"));
          GuildDao.Member var37 = var28.guild() == null
            ? null
            : this.dao.members(var28.guild().oid()).stream().filter(var2x -> var2x.character() == var5).findFirst().orElse(null);
          Packet var43 = GuildSync.packet(
            14307,
            GuildSync.m(
              "GuildId",
              string(var4, "GuildId"),
              "OidGuild",
              var28.guild() == null ? 0L : var28.guild().oid(),
              "InviterId",
              string(var4, "InviterId"),
              "OidInviter",
              var37 == null ? 0L : var37.oidPlayer(),
              "InviteeId",
              string(var4, "InviteeId"),
              "Result",
              (long)var28.result(),
              "BlockExpiration",
              0L
            )
          );
          this.ctx.sendRaw(var1, var43);
          if (var28.changed()) {
            for (Session var51 : this.ctx.sessions().all()) {
              if ((long)var51.characterId() == var28.target()) {
                this.ctx.sendRaw(var51, var43);
              }
            }
          }
          break;
        case 10952:
          String var27 = string(var4, "PlayerId");
          GuildSync.floating(this.ctx, var1, List.of(var27.isBlank() ? actor.name() : var27));
          break;
        case 14256:
        case 33255:
          boolean var26 = var2 == 33255;
          GuildDao.Change var36 = this.dao.approve(var5, string(var4, "GuildId"), number(var4, "OidTargetPlayer"), var26);
          if (var26) {
            this.send(var1, 63803, GuildSync.m("GuildId", string(var4, "GuildId"), "Result", (long)var36.result(), "IsForTargetUser", 0L, "IsNoviceGuild", 0L));
            if (var36.changed()) {
              for (Session var47 : this.ctx.sessions().all()) {
                if ((long)var47.characterId() == var36.target()) {
                  this.send(var47, 63803, GuildSync.m("GuildId", string(var4, "GuildId"), "Result", 0L, "IsForTargetUser", 1L, "IsNoviceGuild", 0L));
                  GuildSync.snapshot(this.ctx, var47, true);
                }
              }
            }
          } else {
            this.send(var1, 33600, GuildSync.m("GuildId", string(var4, "GuildId"), "Result", (long)var36.result()));
          }

          if (var36.changed()) {
            this.notifyApplicants(var36.guild());
            GuildSync.refreshGuild(this.ctx, var36.guild().oid());
          }
          break;
        case 16180:
          GuildDao.Change var25 = this.dao.edit(var5, string(var4, "GuildId"), string(var4, "TargetPlayerID"), "memo", string(var4, "Memo"), "");
          GuildDao.Member var35 = var25.guild() == null
            ? null
            : this.dao.members(var25.guild().oid()).stream().filter(var1x -> var1x.character() == var25.target()).findFirst().orElse(null);
          this.send(
            var1,
            38447,
            GuildSync.m(
              "Result",
              (long)var25.result(),
              "TargetId",
              string(var4, "TargetPlayerID"),
              "TargetOidPlayer",
              var35 == null ? 0L : var35.oidPlayer(),
              "Memo",
              string(var4, "Memo"),
              "BlockExpiration",
              0L
            )
          );
          if (var25.changed()) {
            GuildSync.refreshGuild(this.ctx, var25.guild().oid());
          }
          break;
        case 17947:
          String var24 = switch ((int)number(var4, "Grade")) {
            case 2 -> "MANAGER";
            case 3 -> "NORMAL";
            default -> "";
          };
          GuildDao.Change var34 = this.dao.edit(var5, string(var4, "GuildId"), string(var4, "TargetPlayerId"), "grade", var24, string(var4, "Title"));
          this.send(
            var1,
            41093,
            GuildSync.m("RequesterId", actor.name(), "Result", (long)var34.result(), "BlockReason", "", "BlockExpiration", 0L)
          );
          if (var34.changed()) {
            GuildSync.refreshGuild(this.ctx, var34.guild().oid());
          }
          break;
        case 20947:
          GuildDao.Guild var23 = this.dao.current(var5);
          this.send(var1, 20878, GuildSync.m("Step", 0L, "MemoList", List.of()));
          if (var23 != null) {
            this.send(
              var1,
              20878,
              GuildSync.m(
                "Step", 1L, "MemoList", this.dao.members(var23.oid()).stream().map(var0 -> GuildSync.m("Key", var0.oidPlayer(), "Value", var0.memo())).toList()
              )
            );
          }

          this.send(var1, 20878, GuildSync.m("Step", 2L, "MemoList", List.of()));
          break;
        case 25565:
        case 28561:
          GuildDao.Change var22 = this.dao
            .edit(
              var5,
              string(var4, "GuildId"),
              "",
              var2 == 28561 ? "notice" : "promotion",
              string(var4, var2 == 28561 ? "Title" : "Promotion"),
              var2 == 28561 ? string(var4, "Content") : ""
            );
          this.send(var1, var2 == 28561 ? '\ue8c4' : '\u9371', GuildSync.m("Result", (long)var22.result(), "BlockReason", "", "BlockExpiration", 0L));
          if (var22.changed()) {
            GuildSync.refreshGuild(this.ctx, var22.guild().oid());
          }
          break;
        case 30322:
          boolean var21 = number(var4, "Result") == 7L;
          GuildDao.Change var33 = this.dao
            .acceptInvite(
              var5, string(var4, "GuildId"), number(var4, "OidGuild"), string(var4, "InviterId"), number(var4, "OidInviter"), string(var4, "InviteeId"), var21
            );
          GuildDao.Member var41 = var33.guild() == null
            ? null
            : this.dao.members(var33.guild().oid()).stream().filter(var2x -> var2x.character() == var5).findFirst().orElse(null);
          CharacterDao.Character var46 = actor;
          if (var41 == null) {
            var41 = new GuildDao.Member(var5, 0L, var46.name(), var46.level(), this.ctx.classCodeOf(var46.classId()), "NORMAL", "", "", 0L, 0L, 0L, var5);
          }

          Packet var50 = GuildSync.packet(
            2091,
            GuildSync.m(
              "GuildId",
              string(var4, "GuildId"),
              "InviterId",
              string(var4, "InviterId"),
              "InviteeMember",
              GuildSync.member(this.ctx, var41),
              "Result",
              (long)var33.result(),
              "BlockExpiration",
              0L
            )
          );
          this.ctx.sendRaw(var1, var50);
          long var53 = this.dao.character(string(var4, "InviterId"));

          for (Session var15 : this.ctx.sessions().all()) {
            if ((long)var15.characterId() == var53) {
              this.ctx.sendRaw(var15, var50);
            }
          }

          if (var33.changed() && var21) {
            GuildSync.snapshot(this.ctx, var1, true);
            GuildSync.refreshGuild(this.ctx, var33.guild().oid());
          }
          break;
        case 38596:
          GuildDao.Change var20 = this.dao.apply(var5, number(var4, "OidGuild"), string(var4, "TargetGuildID"), string(var4, "Memo"));
          this.send(
            var1,
            59755,
            GuildSync.m(
              "Result",
              (long)var20.result(),
              "OidGuild",
              var20.guild() == null ? 0L : var20.guild().oid(),
              "GuildId",
              var20.guild() == null ? string(var4, "TargetGuildID") : var20.guild().id(),
              "BlockExpiration",
              0L
            )
          );
          if (var20.changed()) {
            this.notifyApplicants(var20.guild());
          }
          break;
        case 40135:
          GuildDao.Guild var19 = this.dao.current(var5);
          List var32 = var19 == null ? List.of() : this.dao.members(var19.oid());
          GuildDao.Change var40 = this.dao.breakup(var5, string(var4, "GuildId"));
          this.send(var1, 12395, GuildSync.m("Result", (long)var40.result()));
          if (var40.changed()) {
            for (GuildDao.Member var11 : (java.lang.Iterable<GuildDao.Member>)(java.lang.Iterable<?>)(var32)) {
              GuildSync.removed(this.ctx, var19, var11.name(), var11.character(), false);

              for (Session var13 : this.ctx.sessions().all()) {
                if ((long)var13.characterId() == var11.character()) {
                  GuildSync.snapshot(this.ctx, var13, true);
                }
              }
            }
          }
          break;
        case 41007:
          this.applicants(var1, string(var4, "GuildId"));
          break;
        case 42501:
          GuildSync.snapshot(this.ctx, var1, false);
          break;
        case 46106:
          GuildDao.Change var18 = this.dao.kick(var5, string(var4, "GuildId"), string(var4, "ExpelleeId"));
          this.send(var1, 3479, GuildSync.m("Result", (long)var18.result(), "BlockExpiration", 0L));
          if (var18.changed()) {
            GuildSync.removed(this.ctx, var18.guild(), string(var4, "ExpelleeId"), var18.target(), true);

            for (Session var9 : this.ctx.sessions().all()) {
              if ((long)var9.characterId() == var18.target()) {
                GuildSync.snapshot(this.ctx, var9, true);
              }
            }

            GuildSync.refreshGuild(this.ctx, var18.guild().oid());
          }
          break;
        case 49769:
          this.send(var1, 1135, GuildSync.m("Result", (long)this.dao.available(var5, string(var4, "TargetGuildID"))));
          break;
        case 54617:
          GuildDao.Guild var17 = this.dao.find(number(var4, "OidGuild"), string(var4, "GuildId"));
          int var8 = this.dao.cancel(var5, number(var4, "OidGuild"), string(var4, "GuildId"));
          this.send(var1, 30280, GuildSync.m("Result", (long)var8));
          if (var17 != null && var8 == 0) {
            this.notifyApplicants(var17);
          }
          break;
        case 58391:
          GuildDao.Change var16 = this.dao.leave(var5, string(var4, "GuildId"));
          this.send(
            var1,
            10664,
            GuildSync.m(
              "GuildId",
              string(var4, "GuildId"),
              "Result",
              (long)var16.result(),
              "BlockExpiration",
              0L,
              "IsNoviceGuild",
              var16.guild() != null && var16.guild().novice() ? 1L : 0L
            )
          );
          if (var16.changed()) {
            GuildSync.removed(this.ctx, var16.guild(), actor.name(), var5, false);
            GuildSync.snapshot(this.ctx, var1, true);
            GuildSync.refreshGuild(this.ctx, var16.guild().oid());
          }
          break;
        case 65315:
          List var7 = this.dao
            .search(
              string(var4, "SearchWord"),
              (int)number(var4, "SearchType"),
              (int)number(var4, "MinimumLevel"),
              (int)number(var4, "MaximumLevel"),
              (int)number(var4, "AlignType")
            );
          this.send(
            var1,
            24556,
            GuildSync.m("Result", 0L, "GuildList", var7.stream().map(var1x -> GuildSync.m("Value", GuildSync.publicData(this.ctx, (GuildDao.Guild)var1x))).toList())
          );
          break;
        default:
          throw new IllegalStateException("Unowned guild request");
      }

      return true;
    }
  }

  private void applicants(Session var1, String var2) {
    GuildDao.Guild var3 = this.dao.current((long)var1.characterId());
    GuildDao.Member var4 = var3 == null
      ? null
      : this.dao.members(var3.oid()).stream().filter(var1x -> var1x.character() == (long)var1.characterId()).findFirst().orElse(null);
    boolean var5 = var3 != null && !var3.novice() && var3.id().equals(var2) && var4 != null && List.of("MASTER", "MANAGER").contains(var4.grade());
    this.send(
      var1,
      48053,
      GuildSync.m(
        "Result",
        var5 ? 0L : 1L,
        "ApplicantList",
        var5
          ? this.dao
            .applicants(var3.oid())
            .stream()
            .map(
              var0 -> GuildSync.m(
                  "Value",
                  GuildSync.m(
                    "OidPlayer",
                    var0.oidPlayer(),
                    "PlayerId",
                    var0.name(),
                    "ClassType",
                    var0.classCode(),
                    "Level",
                    (long)var0.level(),
                    "Message",
                    var0.memo(),
                    "IsOvercome",
                    0L
                  )
                )
            )
            .toList()
          : List.of()
      )
    );
  }

  private void notifyApplicants(GuildDao.Guild var1) {
    for (Session var3 : this.ctx.sessions().all()) {
      if (var3.characterId() > 0) {
        GuildDao.Guild var4 = this.dao.current((long)var3.characterId());
        if (var4 != null && var4.oid() == var1.oid()) {
          this.applicants(var3, var1.id());
        }
      }
    }
  }

  private void send(Session var1, int var2, Map<String, Object> var3) {
    this.ctx.sendRaw(var1, GuildSync.packet(var2, var3));
  }

  private static String string(Map<String, Object> var0, String var1) {
    return (String)var0.get(var1);
  }

  private static long number(Map<String, Object> var0, String var1) {
    return ((Number)var0.get(var1)).longValue();
  }
}
