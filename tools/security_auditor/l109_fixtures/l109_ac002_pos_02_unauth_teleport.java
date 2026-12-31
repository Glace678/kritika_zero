public class L109Ac002Pos02UnauthTeleport {
    public void onPacketTeleport(Player player, TeleportPacket packet) {
        player.teleportTo(packet.getZoneId(), packet.getX(), packet.getY());
    }
}
