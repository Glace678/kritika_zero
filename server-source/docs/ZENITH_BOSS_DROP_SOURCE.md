# 原版领主直接物品来源查询

BossDropSourceInspector <Common/Database> <approved-catalog>
<stage> <difficulty> <boss> <item> 是本机只读命令。它使用已核国服
静态目录，验证明确注册的关卡、出生项、领主与物品定义，并复用
普通怪物掉落加载的明确难度覆盖选择。只有具名领主原直接物件
清单支持该项，才输出源路径和物件。它不是爆率模拟器，也不
扫描分类池、保底、其他玩法或玩家持有记录。

真实资料核对：RgSp_St01 / HELL / Lanips_A / RgSp_Coin_01，
固定物件定义与原 Item/NpcItemDrop_CN.xml 匹配；NORMAL 被拒，
因为原图没有明确配置该难度。这不表示其他正常入口没有该物品。
没有运行原生击杀、地面掉落、拾取、实际概率或游戏客户端验证。
