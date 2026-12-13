package org.jfzr.feature;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.DailyMissionWire;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Wire bridge for local to-dos. Unsupported real SDB conditions are never skipped to give a grant. */
public final class DailyMissionSync {
    private static final Logger LOG = LoggerFactory.getLogger(DailyMissionSync.class);
    private static final Map<Path, DailyMissionRules> CATALOGS = new HashMap<>();

    private DailyMissionSync() {}

    private static synchronized DailyMissionRules rules(Path path) throws IOException {
        var known = CATALOGS.get(path);
        if (known == null) {
            if (CATALOGS.size() > 8) CATALOGS.clear();
            known = DailyMissionRules.load(path);
            CATALOGS.put(path, known);
        }
        return known;
    }

    private static DailyMissionService service(GameContext c) throws IOException {
        return new DailyMissionService(c.database(), rules(Path.of(c.config().effectiveResourceRoot()).toAbsolutePath().normalize()), Clock.systemUTC());
    }

    static boolean tryHandle(GameContext c, Session s, Packet packet) {
        int op = packet.opcode();
        if (op != 0xff4c && op != 0xd3da && op != 0x1537 && op != 0x27e2) return false;
        if (!c.database().solo().enabled()) return false;
        if (!WearSync.selected(c, s)) return true;
        try {
            var missions = service(c);
            long owner = s.characterId();
            if (op == 0x1537) {
                // RequestDailyTodoWeeklyReward (0B) -> 0x6A90 DailyTodoWeeklyRewardResult(Result=0) + 0x0069 points
                org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 0, 0);
                c.sendPacket(s, new Packet(0x6A90, new org.jfzr.protocol.PacketWriter().u32(0).toByteArray()));
                c.sendPacket(s, DailyMissionWire.points(missions.points(owner)));
                return true;
            }
            if (op == 0x27e2) {
                // RequestResetDailyTodo (0B) -> 0x8671 ResetDailyTodoResult(Result=0)
                org.jfzr.protocol.NativeRequestEnvelope.payload(packet, 0, 0);
                c.sendPacket(s, new Packet(0x8671, new org.jfzr.protocol.PacketWriter().u32(0).toByteArray()));
                return true;
            }
            var nativeCmd = DailyMissionWire.read(packet);
            if (op == 0xff4c) {
                var accepted = missions.acceptOnce(owner, nativeCmd.ids());
                c.sendPacket(s, DailyMissionWire.accepted(accepted));
            } else {
                // Binary-verified from JFZR.exe (0x0082d5d0 / 0x0238b4a0): DailyTodo::MissionType 1=ONCE, 2=GROUP.
                if (nativeCmd.missionType() != 1 && nativeCmd.missionType() != 2) {
                    throw new IllegalArgumentException("Unverified daily claim lane: " + nativeCmd.missionType());
                }
                var complete = new ArrayList<String>();
                for (String id : nativeCmd.ids()) {
                    if (nativeCmd.missionType() == 1 && !missions.isOnce(id)) continue;
                    try {
                        var grant = missions.claim(owner, id);
                        if (grant.granted()) {
                            for (var item : grant.items()) c.sendPacket(s, new Packet(60812, BackpackSender.buildAcquired(item)));
                            GoldSender.send(c, s, grant.gold());
                            if (grant.experience() != null && grant.experience().applied()) {
                                ProgressionSync.publish(c, s, grant.experience(), 1);
                            }
                        }
                        complete.add(id);
                    } catch (IllegalArgumentException | RewardInventory.Full rejected) {
                        // A button click is not proof of completion, and bag-full leaves the reward claimable.
                    }
                }
                c.sendPacket(s, DailyMissionWire.complete(complete, Instant.now()));
                c.sendPacket(s, DailyMissionWire.points(missions.points(owner)));
            }
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Local daily mission operation failed", e);
        }
        return true;
    }

    public static void stageCleared(GameContext c, Session s, String stage, String run) {
        if (!c.database().solo().enabled() || s.characterId() <= 0 || run == null || stage == null) return;
        try {
            service(c).record(s.characterId(), "clear:" + run, DailyMissionRules.Event.STAGE_CLEAR, stage);
        } catch (Exception ex) {
            LOG.warn("Local daily progress could not be saved; dungeon settlement remains valid", ex);
        }
    }
}
