public class L109Ac002Neg02StateGuard {
    public void handleEquipItem(Player player, EquipPacket packet) {
        if (!player.isAlive() || player.getPhase() != StagePhase.TOWN) {
            return;
        }
        player.equipItem(packet.getSlotId());
    }
}
