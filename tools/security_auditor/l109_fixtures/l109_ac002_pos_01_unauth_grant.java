public class L109Ac002Pos01UnauthGrant {
    @PacketHandler
    public void handleGrantReward(Session session, RewardPacket packet) {
        session.getPlayer().grantGold(packet.getGold());
    }
}
