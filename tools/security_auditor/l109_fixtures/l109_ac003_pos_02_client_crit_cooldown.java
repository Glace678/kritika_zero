public class L109Ac003Pos02ClientCritCooldown {
    public void onCastSkill(SkillState skill, SkillPacket packet) {
        skill.setCooldown(packet.getCooldown());
    }
}
