# 已核原版空练习场入场

单机本地试用设置 `-Djfzr.p14.verifiedPracticeEntry=true`，默认关闭。原有角色归属、许可、Lv.3 门槛和 NORMAL 难度都不放宽。仅接受原版 `RgEvent_Training02` 首扇区，原 XML 摘要、真实入口坐标、地图绑定、四条条件任务演员及无普通怪物/传送门的 SQL 状态必须一致。

授权后把不可变原版姿态交给该角色、当前房间与局号。已准入的场次可在开关关闭后完成当次加载；下一次入场重新检查。断开、角色或局号变化后，旧姿态不能用于新帧。复用正常 `0xD20F → 0x8D99 → 0xFE97 → 0x1DD9 / 0x9F65`，无新增协议、资产或结算。不添加假训练靶或剧情 NPC。

`tools/prepare_verified_practice_fixture.py` 只能消费经审核的指定零玩家静态目录副本。为 `NormalPracticeStageTrial.java` 传投影库、新建的 `owned-loop-*` 工作目录、真实只读原始 Resource 目录两次（迁移与运行）。隔离测试的匿名角色是已具备原版资格的测试记录，不等于从 Lv.1 游玩到 Lv.3。没有验证实际 TCP、Win11 地图、原版靶、施法接触或 GV-29。
