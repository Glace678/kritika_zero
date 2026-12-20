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

## 工坊只读显示

现有命令增加 --json 生成同一核对结果的 JSON，原文本方式不变。
在已经启动同一配方工坊的本机来源侧可以显式设置 --boss-source
REPORT SHA256 ITEM。报告必须与给定材料及可识别的静态来源摘要相同，
仅提供 GET 只读显示；没有上传、游戏账号或掉率查询接口，默认隐藏。

真实 Chromium 159 从真实 Java 原资料回执读取上述 HELL 案例，
显示领主、关卡和原具名物件路径；错物件或错报告 SHA 拒绝，
默认路径返回 404。不承诺战斗掉落、实际概率、保底或拾取。

## 仅按物件 ID 的反查

BossDropSourceInspector 现在也可用 <Common/Database>
<approved-catalog> --item ITEM_ID。按已注册原版关卡逐一对照该物件、
明确难度、具名出生与 BOSS 专属直接池；不会把泛阶池、分类池、
未核确的场景/难度或概率当成来源。结果仍通过原本机工坊的
报告摘要和准确目标开关显示，老单条报告继续工作。

真实国服只读验证扫描 396 个注册唯一关卡，原文件缺失数为 0；
RgSp_Coin_01 确认一条 HELL Lanips_A；另一件真实物品在已查
范围没找到，报告 coverageComplete=false，不表示没有掉落来源。
真实 Chromium 同一路径读取两类报告；没有运行原版击杀、
掉率或拾取，也没有打开私人玩家库。
