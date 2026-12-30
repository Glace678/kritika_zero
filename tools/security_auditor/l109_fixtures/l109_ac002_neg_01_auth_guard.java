public class L109Ac002Neg01AuthGuard {
    @PacketHandler
    public void handleGrantReward(Session session, RewardPacket packet) {
        if (session == null || !session.isAuthenticated() || !session.hasRole("GM")) {
            return;
        }
        session.getPlayer().grantGold(packet.getGold());
    }
}
