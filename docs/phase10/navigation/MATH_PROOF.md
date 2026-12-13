# Phase 10 任务 3：精确 CDT、水陆路径及验收边界

## 结论与入口

- 几何坐标是原图 $(x,z)$ 平面坐标，Java 中名为 `Point2.x/y`，不将游戏单位臆称为米。速度为游戏世界单位/秒；$(d,R)$ 使用相同世界单位。
- 非凸域、多个孔洞、不跨越约束及精确谓词由 `ConstrainedDelaunay.build` 提供。输入为不闭合重复首点的简单环。内部约束相交时须显式输入交点；部分重合的线段被按已有点分裂、去重。环不能互触或嵌套。岸线/门槛被保存为边，但默认允许穿越；不可越过的区域须由孔洞、外边界或移除面表达。
- `TerrainNavigation.fromWaterZones(mapId, zones, verifiedDryTiles)` 直接接入现有 `WaterZoneInteractionService.load(path)` 的结果；`TerrainNavigation.fromCells` 适用于已经持有完整地形网格深度的调用方。两者均为纯内存入口，不变更地图资源、SQLite 或游戏会话。输入须为共形的轴对齐格子。缺失格不解释成干陆；明确传入的干陆格必须由调用方验证。建设与路由可以分开，必要时对已构建的白名单网格调用 `window(bounds)` 创建显式局部域。
- `Funnel.pull` 给出**指定简单通道内**的点最短路；`ShortestPath.find` 在整个同质多边形域搜索点最短路。二者不冒充带水深、半径或地形碰撞的最优解。水陆最优前沿由 `WaterNavigation.pareto` 或 `TerrainNavigation.route` 给出，限于定义的有限采样图。
- 本模块未替换线上 NPC/玩家寻路调用点。使用方须提供真实碰撞域及地表采样，图和报告不能证明原版场景碰撞可通行。

## 1. 浮点过滤与精确展开

令 $u=2^{-53}$ 为 binary64 的单位舍入。对原点平移后的二维向量 $p,q$，定义 $[p,q]=p_xq_y-p_yq_x$。令 $a'=a-c, b'=b-c$，则
$\operatorname{orient2d}(a,b,c)=\operatorname{sgn}([a',b'])$。
把 4×4 圆内行列式的每个点平移到查询点 $d$，消去最后一行，剩下三行
$(x,y,x^2+y^2)$。沿第三列展开：

$$
D=\|a'\|^2[b',c']+\|b'\|^2[c',a']+\|c'\|^2[a',b'],\qquad a'=a-d, b'=b-d, c'=c-d.
$$

$a,b,c$ 逆时针时 $D>0$ 表示点在圆内；顺时针时符号反转；零不强行定向或换对角线。这里只比较符号，不输出未经证明的浮点行列式数值。

### 快路径的误差界

以帽子标记按 Java 严格 binary64 逐运算舍入后的值。基本误差模型为
$\operatorname{fl}(x\circ y)=(x\circ y)(1+\delta),\quad |\delta|\le u$（精确零单独计）。平移差、交叉乘积和平方长度均用这一误差模型逐层展开。对于二维叉积，两个项各经历两次平移差舍入和一次乘法；最终差值再舍入。以**计算所得**的两乘积绝对值之和代替未知精确乘积，保留高阶项即可用
$E_o=(3+16u)u(|\widehat{a'_xb'_y}|+|\widehat{a'_yb'_x}|)$ 认证符号。圆内式对每项先展开乘积差、再乘长度平方、最后求和；以两乘积绝对值之和而非已发生抵消的叉积作为上界，得
$E_i=(10+96u)u\,\widehat{P}$，其中 $P$ 为三个 $\|a'\|^2(|b'_xc'_y|+|b'_yc'_x|)$ 的循环和。这里采用 [Shewchuk 论文与算法](https://www.cs.cmu.edu/~quake/robust.html) 的经过收紧的 A 级误差系数，并保持相同乘加结构；不是用统计样本拟合的容差。仅当 $|\widehat{D}|>E$ 时接受；相等和所有不确定情况进入精确后备。

### 精确路径的位级不变量

`TwoSum` 先得到舍入和 $s$，重构先被舍入的两个虚拟加数，再取原加数与虚拟加数之差。通过 Sterbenz 引理及有效位分离，两残差可精确相加，所以 $s+e=a+b$。当 $|a|\ge|b|$ 时 `FastTwoSum` 用三次运算直接取 $e=b-(s-a)$。乘积先用 $2^{27}+1$ 分割每个 53 位数为高、低两片；四项乘积由位宽保证精确，按高高、低高、高低、低低顺序补回舍入残差，得到 $(p,e)$ 的精确和。两个有序展开以绝对值归并，再依次分离低残差及较大累加项；标量缩放先精确拆开每个乘积，再用 TwoSum/FastTwoSum 顺序累加。展开之间的乘法为各分量缩放后用同样的线性展开加法归并。见 [原始乘积、线性求和、缩放算法](https://people.eecs.berkeley.edu/~jrs/papers/robust-predicates.pdf)。

非重叠意味着最大非零分量的最低有效位严格高于其余分量的最高有效位；这些互不重叠的低位的绝对值总和小于这个最低位，所以最大分量判定精确符号。零分量丢弃，空值用单个零表达。仅当每个非零输入坐标绝对值位于 $[2^{-180},2^{180}]$ 时使用上述 binary64 运算：细分后最小格点为 $2^{-232}$，四次乘积最低位不低于 $2^{-928}$；分割最大指数与四次乘积最大指数均远小于溢出界。极端次正规数、巨大数和跨指数输入改用 `new BigDecimal(double)` 表达原始 binary64 值，不用 `valueOf` 或十进制显示文本。按相同代数式、无舍入上下文求符号。

## 2. 约束 Delaunay 与拓扑

1. 用单调链构造真实凸包并扇形初始化。没有人为超级三角形，因此不需放大坐标或猜测裕度。剩余点若落在脸内，分一为三；若落在边上，用该点同时分割该边两侧已有面。所有三角形都以精确非零正向构造。
2. 使用 [Sloan 约束边恢复](https://www.newcastle.edu.au/__data/assets/pdf_file/0019/22519/23_A-fast-algortithm-for-generating-constrained-Delaunay-triangulations.pdf) 的穿越队列：从要求线段出发面顺着穿越的三角形前进，只翻转严格凸四边形。每次替换覆盖同一凸四边形的两面，并保持两面之外所有边不变；因此不引入交叉，也不移除已保护约束。当队列没有交叉边且段内部没有第三点，三角剖分只能含该段。
3. 队列停滞或超过显式守卫时使用有限保底：从已验证约束起，穷举 $\binom{n}{2}$ 个顶点对，只加入不穿过已有边、不穿过第三顶点的线段。被拒绝的段在添加更多边后依然不合法，因此结果是极大平面直线图。凸包边必然存在；若有非三角有界面，边界存在合法可见非邻点（弱简单面情况下先连接分量/桥两侧），与极大性矛盾。按精确极角排序遍历有向半边恢复所有有界三角面。此路径高至 $O(n^3)$，定位/验证也是离线构建复杂度，不宣称适合逐帧重建。
4. Lawson 合法化只翻转严格凸四边形中圆内符号为正的自由边。提升 $p$ 至 $(p_x,p_y,\|p\|^2)$，翻转等价于严格降低该四边形上线性插值提升面的积分；其余积分不变。有限个只使用原顶点的剖分不可能组成严格下降循环；零圆内符号不翻转。这给出固定约束后的局部空圆条件，即约束 Delaunay，而非要求受约束边的两侧也满足无条件空圆。
5. 从凸包之外的奇偶标记 0 出发，穿过外环/孔环边翻转，普通约束边不翻转。Jordan 曲线性质保证不靠圆整重心取样即可剔除凹外区域与孔内部。验证检查边归属数、交叉边、正向面积、自由边圆内符号。结构化 `TerrainNavigation` 另有直接构建路径：共形轴对齐格每个单元都是共圆四边形，单元边为约束，所以内部任一对角线都合法，构图 $O(n\log n)$。

## 3. 路径、半径和帕累托目标

### Funnel 与全局点最短路

通道中的下一条门边使从当前顶点出发的可见角区间收缩。当新区间越过另一侧包络，任意通过这组门边的路径若不接触该侧转折点，都能在通道内部用较短直线取代在该侧的折返；所以把包络顶点确定为下一个转折点并从那里重启。所有收紧/越界判定为精确 `orient2d`。共线只收紧不强行发出拐点。该局部最优论证应用到连续各段，说明算法在**固定、按共享边连续的简单通道**内输出最短欧氏折线；并不从任意对偶路线推导全局最短。实现思路对照 [Mononen 的 Simple Stupid Funnel](https://digestingduck.blogspot.com/2010/03/simple-stupid-funnel-algorithm.html)。

在整个静态同质多边形域中，任何非障碍顶点处的转弯都可以局部换成更短线段，故整体点最短路只在可见边界顶点转弯。以所有边界顶点和起终点建立可见图。检查线段 $p(t)=a+t(b-a)$ 对每个面三条半平面不等式所得区间的交集；每个边约束在 $t$ 上是仿射式，区间端点为无舍入有理数。合并全部面区间，覆盖 $[0,1]$ 当且仅当线段在闭可行域。这样算法上的最优性来自**整个域的可见图**，不是从少数 A* 通道抄近似结果。路径长度是 `Math.hypot` 与 binary64 累加，因此超近并列路线没有根式精确排序保证；最短算法的队列启发式不用于排除未确认标签。零半径把域边界当合法路径（可在障碍顶点转弯）；要严格安全空隙请给正半径。

### 正半径和深水

角色圆盘不与墙相交等价于中心线段到所有阻挡边的欧氏距离不少于 $R$。若候选和墙真横穿则拒绝；否则最小距离来自两条线段的端点到对方线段，包含平行与端点退化情形。设 $v$ 为墙边方向、$w$ 为到端点的偏移，投影位于内部时，使用
$(v\times w)^2\ge R^2(v\cdot v)$ 代替除法和开方。所有比较都是精确 binary64 输入的 `BigDecimal` 运算，极小缝隙不会因容差放行。先四舍五入向外扩展 AABB，仅用于排除肯定更远的墙。深水面被从可行域移除，接壤边自动升为墙，半径同样受其约束。这相当于对路径执行精确的圆盘内缩安全证书。**不构造圆弧边界的完整内缩多边形**，采样不足时可能返回无路，不能据此断言圆盘配置空间不连通，也不承诺有限半径严格全局最短。

### 加权对偶图与双目标

状态由三角面及其入面门边采样点组成。每条共享边采样含两个端点和中点；若舍入的中点未严格在边上则丢弃。每一步在三角形内走直线到另一门边或终点，以本面的 $d$ 计代价：
$$
v(d)=v_0/(1+kd),\qquad T=\ell/v(d),\qquad W=\ell\cdot\mathbf{1}_{d>0}.
$$
水域格用四角最大值作为整个双线性水深上界；不同池重叠时用最大深度、最大阻力和最严格涉水上限。$d$ 因此是保守离散模型，不把仅部分浸水的角落当成已证安全。单元边上的路径可从可接触的干陆一侧计价。未通过半径证书的图边不进入搜索。

队列按 $T+\|p-g\|/v_0$ 排序。理论上这个时间启发式是下界，但实装不使用浮点启发式做淘汰。保留每个状态 $(T,W)$ 的不被支配标签；从同一状态接任意后缀，两项只能单调相加，所以被支配标签没有必要探索。终点同样维护不被支配集合；只有已完成标签支配当前**实际累加代价**时才提前剪枝。非负代价使循环不能使某项改善，零代价重复标签按相等淘汰。结果是**给定 portal 采样和 binary64 代价模型下**的 Pareto 前沿。连续二维非均匀介质可能在非采样点折射；这一前沿并非连续折射/最短涉水曲线的证明，也没有全图实时性能承诺。

### 来自真实资源的安全细化

源 zone 的某个角深于上限并不意味着整个单元不可涉。`BilinearWaterTile` 在原始 XZ 格内均匀划分多级小矩形，然后重新对**实际 binary64 子格坐标**作全精度权重计算。令原格左右/上下界为 $(x_l,x_h,z_l,z_h)$；在查询点处以四个权重
$(x_h-x)(z_h-z),(x-x_l)(z_h-z),(x-x_l)(z-z_l),(x_h-x)(z-z_l)$
乘 SW、SE、NE、NW 源角深，精确加总，最后除以正分母 $(x_h-x_l)(z_h-z_l)$。除法以 50 位十进制朝两端舍入，转换二进制又朝外修正。由于双线性函数在一个固定坐标方向上是仿射，矩形每条线上的最大最小值都在边界；再沿边取极值便得到四角最大/最小。所以四个**向上**包围值的最大值是子格全域安全上界；没有以中心或误差容差替代最坏点。

粗格中全角不安全的源区仍保持拒绝，只有真实派生子格通过单独深度和半径认证才进入局部域。23 张图各取一条跨相邻子格的正半径路线，且两个端点的**向下**深度值都严格大于零，保证不是把干陆冒充涉水。Python 独立 `fractions.Fraction` 使用原始源角及记录的真实子格坐标复算端点、四角上界。直线证书另证连接两端点的线段属于安全子域并满足同一半径，因此欧氏三角不等式给出该用例的解析长度下界；测试也量化采样路线相对这一下界的差。测试不是任意非匀质图连续时间最优的证明。

## 4. 运行方法与证据

以 **服务端仓库根目录**为当前目录。JDK 21+；脚本只读原始输入。替换 `<...>` 外部数据路径。若用真实库中额外地图补齐验收，原图 SHA-256 必须匹配索引；使用 `--require-all-indexed-maps` 确保供应数据不漏索引项（该开关验证索引里的 zone 分组是否都实际存在，不证明原图已提供）。

```bash
set -euo pipefail
work="$(mktemp -d)"
mkdir -p "$work/classes"
phys=server-source/src/main/java/org/jfzr/physics
javac --release 21 -d "$work/classes" "$phys"/{Vec,FluidDragModel,WaterZoneInteractionService}.java \
  "$phys"/fluid/*.java "$phys"/navigation/*.java server-source/src/test/java/Phase10Navigation*.java
java -Xmx384m -cp "$work/classes" Phase10NavigationRegression
java -Xmx384m -cp "$work/classes" org.jfzr.physics.navigation.Phase10NavigationFallbackRegression
java -Xmx384m -cp "$work/classes" Phase10NavigationAdversarialRegression
java -Xmx384m -cp "$work/classes" Phase10NavigationParetoOracle
java -Xmx384m -cp "$work/classes" Phase10NavigationBenchmark
python3 tools/p10_navigation_zones.py --zones '<water_zones_nav.json>' --require-all-indexed-maps \
  --expected-maps 23 --expected-zones 18606 --source-audit '<r2_real_23_water_maps_audit.json>' \
  --classes "$work/classes" --scratch "$work/zone_shards" --result "$work/resource_adapter.json"
python3 tools/p10_navigation_overview.py --zones '<water_zones_nav.json>' \
  --verification "$work/resource_adapter.json" --output "$work"
python3 tools/p10_navigation_maps.py --zones '<water_zones_nav.json>' \
  --sources '<original FE126 .exportedmap directory>' --client-tools '<client checkout>/tools' \
  --classes "$work/classes" --scratch "$work/maps" --output "$work"
python3 tools/p10_navigation_full_terrain.py --zones '<water_zones_nav.json>' \
  --sources '<original FE126 .exportedmap directory>' --client-tools '<client checkout>/tools' \
  --classes "$work/classes" --scratch "$work/whole" --result "$work/full_terrain.json"
```

| 证据 | 结果和口径 |
|---|---|
| [validation.json](validation.json) | 10,000 组约 $10^{-15}$ 扰动、另 400 组广指数随机位型；40,800 次独立 BigDecimal 齐次行列式符号对照，0 不一致。1,000 组三孔/非凸/共线随机几何及 200 组额外随机径向两孔几何，无拓扑或路径证书失败。1,000 组矩形绕障解析最优值的二进制浮点长度差最大实测 0。 |
| 独立回归 `Phase10NavigationFallbackRegression` | 显式走穷举保底的 500 次构建；独立核对约束、解析面积、自由边和 Euler 示性数。 |
| [benchmark.json](benchmark.json) | 本次 Linux / JDK 25 编译为 Java 21；64×64 全图构建与 11×8 局部正半径路由分别计时，含样本数，不外推游戏帧时间。 |
| [resource_adapter.json](resource_adapter.json) | 用现有游戏端加载器跑可用三张图共 1,736 个 zone，得到 3,472 面；按四角最大深度保守允许 180 个格中心，阻断 1,556 个。9 条同格正半径路线过独立精确证书。 |
| [real23_resource_adapter.json](real23_resource_adapter.json) | 完整源 nav v2 SHA-256 `638b1c3904d872bcf20914b2cfbfed10e78da201521a1118fd6947f83913d702`，23/23 ID、18,606/18,606 条记录走游戏加载器与 CDT，37,212 面，无格网拓扑失败。6,701 粗格通过全角深度上限、11,905 粗格拒绝，60 条粗格内正半径通过；23/23 另有跨子格正半径、双端浅水及 Funnel 域证书。5,934 次独立精确有理数深度复算，23 条见证的可行直线解析长度对照最大差实测 0。 |
| [23 图格网总览](real23_nav_cdt_overview.svg) / [三张粗格全拒图的细化路径](real23_adaptive_routes.svg) | 直接使用全部源 zone 与实测见证，缺失地面留白；三幅细化图保留重复数据组的独立地图 ID，不把相同几何当成独立样本。 |
| [original_map_windows.json](original_map_windows.json) | 逐条对 1,736 个 zone 校对原图 FE126 池编号区域、深度和液面。每张可用图跑 9×9 泛化 CDT 至 162 面，共 486 面，路径与域实测校验。 |
| [full_terrain.json](full_terrain.json) | 三张原图完整矩形 heightfield 水陆格均已构网：61,060 地形格 / 122,120 三角面，逐图精确自由边共圆、盘形 Euler 示性数及深水 mask 面数通过。三个全宽直线 probe 又通过正半径证书（159.0 / 374.5 / 198.666672587 原图单位）。整图仅就地形/水域，不包括关卡碰撞和物体。 |
| 独立回归 `Phase10NavigationAdversarialRegression` | 拒绝环自交、重叠、外置/互触/嵌套孔洞和缺失交点的约束；精确相切通过，向墙内移动 1 ULP 拒绝；深水、未知格均视为墙。 |
| 独立回归 `Phase10NavigationParetoOracle` | 独立按路径边数推进 Bellman–Ford 动态规划，不依赖生产 A* 优先队列或完成标签剪枝；5 个阻力参数下的 Pareto 前沿逐项对账。 |
| [真实地形 CDT](real_map_cdt.svg) / [真实地形 Funnel](real_map_funnel.svg) | 矢量图用真实记录与实际路径直接生成。每图显示三地图窗口；路径图对比采样最快、漏斗与全局同质最短，非同一指标。 |

`Rg08_Adv02_0405` 在测得的局部原图窗口中有 3 个图帕累托选择：时间/涉水长度约
$(3.53313\,s,2.82405), (3.55454\,s,2.66667), (3.82624\,s,0)$。
`Rg05_St03_06` 和 `Rg05_St0B_01` 的本次所选起终点没有优于干陆的涉水标签；未补造前沿点。

新 Java 文件通过独立编译器 AST 快照：单函数有效代码行数不超过 60，控制结构深度不超过 4；新 Java 与 Python 源最大行宽不超过 115。Java 子集以 `javac --release 21 -Xlint:all -Werror` 编译通过；不把此子集结论推为两仓全量门禁。

**最终验收边界。** 23/23 地图的 v2 水域层和 18,606 zone 全量用于导航格网；没有根据索引虚构其余水深。去掉地图 ID 后，zone 的坐标、角深和属性只有 **21 种独立指纹**：`Rg03_St03_040507` / `Rg08_Adv02_0405` 一组相同，`Guild01_Lv70_St02_03` / `RgSd_St10_01` 一组相同。它们各自独立运行，不能算 23 种不同的几何。若要进一步验证原始关卡而不是导航资源，则只有 3 份原始 FE126 完整高度场可用：这三图能核验 61,060 整图地形格、源区深度与通道，**其余 20 图没有在本环境复核原始地形、干陆和物体碰撞**。所有图的原版场景障碍碰撞、服务器 NPC 会话接入、全局连续折射 Pareto、完整圆盘内缩最短路均未认证。
