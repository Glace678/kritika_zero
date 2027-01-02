# 【模块职责】基于对偶剪枝与两阶段单纯形法求解超图线性规划套利回路，解码正基变量最小支撑环。
# 【上游入口与下游输出】接收 ChannelGraph 中的 HyperEdge 集合，向 l113_arbitrage_cycle_finder_pr1508 返回最小支撑套利解。
# 【线程模型与不变量】纯 Python 标准库计算，Bland 规则保证有限步收敛；无副作用且不修改输入超边。
# 【安全修改指南】保持误差阈值与对偶证书判定一致，防止将临界公平汇率误报为套利或漏报多原料组合印钞。
"""Pure-Python Two-Phase Simplex and Farkas dual pre-screener for hypergraph arbitrage."""

from __future__ import annotations

from dataclasses import dataclass
from pathlib import Path
import sys

_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

from l113_channel_models import NODE_GOLD, HyperEdge


LP_TOL = 1e-9
PIVOT_TOL = 1e-11
PRIMAL_RESIDUAL_TOL = 1e-6
MAX_PIVOTS = 50_000


@dataclass(frozen=True)
class HypergraphSolution:
    """Minimal-support arbitrage ray extracted from positive LP basic variables."""

    activities: tuple[tuple[HyperEdge, float], ...]
    unit_gold_in: float
    unit_net_profit: float
    net_roi: float


@dataclass(frozen=True)
class _SimplexResult:
    """Internal result of Two-Phase Simplex maximization."""

    status: str
    objective: float
    values: tuple[float, ...]


def _pivot(tableau: list[list[float]], row_idx: int, col_idx: int) -> None:
    pivot_val = tableau[row_idx][col_idx]
    inv = 1.0 / pivot_val
    pivot_row = tableau[row_idx]
    width = len(pivot_row)
    nonzero: list[tuple[int, float]] = []
    for j in range(width):
        val = pivot_row[j] * inv
        pivot_row[j] = val
        if abs(val) > 1e-15:
            nonzero.append((j, val))
    pivot_row[col_idx] = 1.0
    for r, row in enumerate(tableau):
        if r == row_idx:
            continue
        factor = row[col_idx]
        if abs(factor) <= 1e-15:
            continue
        for j, pval in nonzero:
            row[j] -= factor * pval
        row[col_idx] = 0.0


def _choose_entering(obj_row: list[float], num_cols: int) -> int:
    for col in range(num_cols):
        if obj_row[col] > LP_TOL:
            return col
    return -1


def _choose_leaving(
    tableau: list[list[float]], basis: list[int], col_idx: int, num_rows: int
) -> int:
    best_row = -1
    best_ratio = float("inf")
    best_var = 10**9
    for row in range(num_rows):
        coeff = tableau[row][col_idx]
        if coeff <= PIVOT_TOL:
            continue
        ratio = max(0.0, tableau[row][-1]) / coeff
        better = ratio < best_ratio - 1e-12
        tie = abs(ratio - best_ratio) <= 1e-12 and basis[row] < best_var
        if better or tie:
            best_ratio = ratio
            best_row = row
            best_var = basis[row]
    return best_row


def _simplex_iterate(
    tableau: list[list[float]], basis: list[int], num_rows: int, num_cols: int
) -> str:
    for _ in range(MAX_PIVOTS):
        entering = _choose_entering(tableau[num_rows], num_cols)
        if entering < 0:
            return "optimal"
        leaving = _choose_leaving(tableau, basis, entering, num_rows)
        if leaving < 0:
            return "unbounded"
        _pivot(tableau, leaving, entering)
        basis[leaving] = entering
    return "iteration_limit"


def solve_lp_max(
    constraints: list[list[float]], rhs: list[float], objective: list[float]
) -> _SimplexResult:
    """Solve max objective^T x subject to constraints @ x <= rhs, x >= 0 via Two-Phase Simplex."""
    num_rows = len(constraints)
    num_vars = len(objective)
    num_slacks = num_rows
    art_rows = [i for i in range(num_rows) if rhs[i] < -LP_TOL]
    num_art = len(art_rows)
    total_cols = num_vars + num_slacks + num_art
    tableau = [[0.0] * (total_cols + 1) for _ in range(num_rows + 1)]
    basis: list[int] = []
    art_cursor = num_vars + num_slacks
    for i in range(num_rows):
        sign = -1.0 if rhs[i] < -LP_TOL else 1.0
        for j in range(num_vars):
            tableau[i][j] = sign * constraints[i][j]
        tableau[i][num_vars + i] = sign
        tableau[i][-1] = sign * rhs[i]
        if sign < 0.0:
            tableau[i][art_cursor] = 1.0
            basis.append(art_cursor)
            art_cursor += 1
        else:
            basis.append(num_vars + i)
    if num_art > 0:
        art_start = num_vars + num_slacks
        if not _run_phase_one(tableau, basis, num_rows, art_start, total_cols):
            return _SimplexResult("infeasible", 0.0, tuple([0.0] * num_vars))
        num_rows = _clear_artificial_basis(tableau, basis, num_rows, art_start)
        _strip_artificial_columns(tableau, art_start)
    _install_phase_two_objective(tableau, basis, num_rows, objective)
    status = _simplex_iterate(tableau, basis, num_rows, num_vars + num_slacks)
    if status != "optimal":
        return _SimplexResult(status, 0.0, tuple([0.0] * num_vars))
    values = [0.0] * num_vars
    for i, var_idx in enumerate(basis):
        if var_idx < num_vars:
            values[var_idx] = max(0.0, tableau[i][-1])
    _assert_primal_feasible(constraints, rhs, values)
    obj_val = sum(objective[j] * values[j] for j in range(num_vars))
    return _SimplexResult("optimal", obj_val, tuple(values))


def _run_phase_one(
    tableau: list[list[float]],
    basis: list[int],
    num_rows: int,
    art_start: int,
    total_cols: int,
) -> bool:
    obj_row = tableau[num_rows]
    for col in range(art_start, total_cols):
        obj_row[col] = -1.0
    for i, var_idx in enumerate(basis):
        if var_idx >= art_start:
            for col in range(total_cols + 1):
                obj_row[col] += tableau[i][col]
    status = _simplex_iterate(tableau, basis, num_rows, total_cols)
    if status != "optimal" or tableau[num_rows][-1] > LP_TOL:
        return False
    return all(
        tableau[i][-1] <= LP_TOL for i, var_idx in enumerate(basis) if var_idx >= art_start
    )


def _find_artificial_pivot_col(row_vals: list[float], art_start: int) -> int:
    best_col = -1
    best_abs = LP_TOL
    for col in range(art_start):
        val_abs = abs(row_vals[col])
        if val_abs > best_abs:
            best_abs = val_abs
            best_col = col
    return best_col


def _clear_artificial_basis(
    tableau: list[list[float]],
    basis: list[int],
    num_rows: int,
    art_start: int,
) -> int:
    for row in range(num_rows - 1, -1, -1):
        if basis[row] < art_start:
            continue
        if abs(tableau[row][-1]) <= LP_TOL:
            tableau[row][-1] = 0.0
        pivot_col = _find_artificial_pivot_col(tableau[row], art_start)
        if pivot_col >= 0:
            _pivot(tableau, row, pivot_col)
            basis[row] = pivot_col
        else:
            del tableau[row]
            del basis[row]
    return len(basis)


def _strip_artificial_columns(tableau: list[list[float]], art_start: int) -> None:
    for row_idx, row in enumerate(tableau):
        tableau[row_idx] = row[:art_start] + [row[-1]]


def _assert_primal_feasible(
    constraints: list[list[float]], rhs: list[float], values: list[float]
) -> None:
    max_violation = 0.0
    for row, bound in zip(constraints, rhs):
        lhs = sum(coeff * val for coeff, val in zip(row, values))
        max_violation = max(max_violation, lhs - bound)
    if max_violation > PRIMAL_RESIDUAL_TOL:
        raise AssertionError(
            f"LP solution violated primal constraints: max(Ax - b)={max_violation:.3e}"
        )


def _install_phase_two_objective(
    tableau: list[list[float]],
    basis: list[int],
    num_rows: int,
    objective: list[float],
) -> None:
    width = len(tableau[0])
    obj_row = [0.0] * width
    for j, coeff in enumerate(objective):
        obj_row[j] = coeff
    for i, var_idx in enumerate(basis):
        if var_idx < len(objective) and abs(objective[var_idx]) > 1e-15:
            coeff = objective[var_idx]
            for col in range(width):
                obj_row[col] -= coeff * tableau[i][col]
    tableau[num_rows] = obj_row


def _relax_cost_edge(edge: HyperEdge, min_cost: dict[str, float]) -> bool:
    if len(edge.outputs) != 1:
        return False
    out_asset, out_qty = next(iter(edge.outputs.items()))
    if out_qty <= 0.0 or not all(a in min_cost for a in edge.inputs):
        return False
    cand = sum(q * min_cost[a] for a, q in edge.inputs.items()) / out_qty
    if cand >= min_cost.get(out_asset, float("inf")) - 1e-12:
        return False
    min_cost[out_asset] = cand
    return True


def _relax_val_edge(edge: HyperEdge, max_val: dict[str, float]) -> bool:
    non_gold_in = [a for a in edge.inputs if a != NODE_GOLD]
    if len(non_gold_in) != 1:
        return False
    in_asset = non_gold_in[0]
    in_qty = edge.inputs[in_asset]
    if in_qty <= 0.0 or not all(a in max_val for a in edge.outputs):
        return False
    fee = edge.inputs.get(NODE_GOLD, 0.0)
    gross = sum(q * max_val[a] for a, q in edge.outputs.items())
    cand = (gross - fee) / in_qty
    if cand <= max_val.get(in_asset, -1.0) + 1e-12:
        return False
    max_val[in_asset] = cand
    return True


def _relax_dual_prices(
    hyper_edges: tuple[HyperEdge, ...],
) -> tuple[dict[str, float], dict[str, float]]:
    min_cost: dict[str, float] = {NODE_GOLD: 1.0}
    max_val: dict[str, float] = {NODE_GOLD: 1.0}
    for _ in range(12):
        changed = False
        for edge in hyper_edges:
            if _relax_cost_edge(edge, min_cost):
                changed = True
            if _relax_val_edge(edge, max_val):
                changed = True
        if not changed:
            break
    return min_cost, max_val


def _has_farkas_certificate(
    hyper_edges: tuple[HyperEdge, ...],
    min_cost: dict[str, float],
    max_val: dict[str, float],
) -> tuple[bool, list[HyperEdge]]:
    prices: dict[str, float] = {NODE_GOLD: 1.0}
    all_assets: set[str] = {NODE_GOLD}
    for edge in hyper_edges:
        all_assets.update(edge.inputs.keys())
        all_assets.update(edge.outputs.keys())
    for asset in all_assets:
        if asset == NODE_GOLD:
            continue
        if asset in min_cost:
            prices[asset] = min_cost[asset]
        elif asset in max_val:
            prices[asset] = max(0.0, max_val[asset])
    flagged: list[HyperEdge] = []
    for edge in hyper_edges:
        net = edge.net_vector()
        if any(a not in prices for a in net):
            flagged.append(edge)
            continue
        profit = sum(qty * prices[asset] for asset, qty in net.items())
        if profit > LP_TOL:
            flagged.append(edge)
    return (not flagged), flagged


def _extract_components(
    hyper_edges: tuple[HyperEdge, ...], flagged: list[HyperEdge]
) -> list[list[HyperEdge]]:
    asset_edges: dict[str, list[HyperEdge]] = {}
    for edge in hyper_edges:
        for asset in set(edge.inputs.keys()) | set(edge.outputs.keys()):
            if asset != NODE_GOLD:
                asset_edges.setdefault(asset, []).append(edge)
    visited_assets: set[str] = set()
    components: list[list[HyperEdge]] = []
    for seed_edge in flagged:
        seeds = [
            a for a in (set(seed_edge.inputs.keys()) | set(seed_edge.outputs.keys()))
            if a != NODE_GOLD and a not in visited_assets
        ]
        if not seeds:
            continue
        comp = _collect_component(seeds, asset_edges, visited_assets)
        pruned = _prune_unproducible(comp)
        if pruned:
            components.append(pruned)
    return components


def _expand_edge_assets(
    edge: HyperEdge, visited_assets: set[str], frontier: list[str]
) -> None:
    for nxt in set(edge.inputs.keys()) | set(edge.outputs.keys()):
        if nxt != NODE_GOLD and nxt not in visited_assets:
            visited_assets.add(nxt)
            frontier.append(nxt)


def _collect_component(
    seeds: list[str],
    asset_edges: dict[str, list[HyperEdge]],
    visited_assets: set[str],
) -> list[HyperEdge]:
    frontier = list(seeds)
    visited_assets.update(seeds)
    seen_ids: set[str] = set()
    comp: list[HyperEdge] = []
    while frontier:
        asset = frontier.pop()
        for edge in asset_edges.get(asset, ()):
            if edge.edge_id in seen_ids:
                continue
            seen_ids.add(edge.edge_id)
            comp.append(edge)
            _expand_edge_assets(edge, visited_assets, frontier)
    return comp


def _produced_assets(edges: list[HyperEdge]) -> set[str]:
    produced: set[str] = {NODE_GOLD}
    for edge in edges:
        for asset, qty in edge.net_vector().items():
            if qty > 1e-15:
                produced.add(asset)
    return produced


def _prune_unproducible(edges: list[HyperEdge]) -> list[HyperEdge]:
    active = list(edges)
    while True:
        produced = _produced_assets(active)
        filtered = [
            edge
            for edge in active
            if all(a in produced for a, q in edge.net_vector().items() if q < -1e-15)
        ]
        if len(filtered) == len(active):
            return filtered
        active = filtered


def _build_and_solve_subproblem(
    edges: list[HyperEdge], unit_activity_norm: bool
) -> _SimplexResult:
    net_vecs = [edge.net_vector() for edge in edges]
    assets = sorted(
        {a for vec in net_vecs for a in vec if a != NODE_GOLD}
    )
    asset_idx = {asset: i for i, asset in enumerate(assets)}
    num_vars = len(edges)
    constraints = [[0.0] * num_vars for _ in range(len(assets) + 1)]
    rhs = [0.0] * len(assets) + [1.0]
    objective = [0.0] * num_vars
    for j, vec in enumerate(net_vecs):
        gold_net = vec.get(NODE_GOLD, 0.0)
        objective[j] = gold_net
        for asset, qty in vec.items():
            if asset != NODE_GOLD:
                constraints[asset_idx[asset]][j] = -qty
        if unit_activity_norm:
            constraints[len(assets)][j] = 1.0
        else:
            constraints[len(assets)][j] = max(0.0, -gold_net)
    return solve_lp_max(constraints, rhs, objective)


def _extract_solution(
    edges: list[HyperEdge], values: tuple[float, ...]
) -> HypergraphSolution | None:
    active_pairs = [
        (edges[j], val) for j, val in enumerate(values) if val > LP_TOL
    ]
    if not active_pairs:
        return None
    gold_in = 0.0
    net_gold = 0.0
    for edge, val in active_pairs:
        gold_delta = edge.net_vector().get(NODE_GOLD, 0.0)
        net_gold += gold_delta * val
        if gold_delta < 0.0:
            gold_in += (-gold_delta) * val
    if net_gold <= LP_TOL:
        return None
    if gold_in > LP_TOL:
        scale = 1.0 / gold_in
        scaled = tuple((edge, val * scale) for edge, val in active_pairs)
        unit_profit = net_gold * scale
        return HypergraphSolution(
            activities=scaled,
            unit_gold_in=1.0,
            unit_net_profit=unit_profit,
            net_roi=unit_profit,
        )
    return HypergraphSolution(
        activities=tuple(active_pairs),
        unit_gold_in=0.0,
        unit_net_profit=net_gold,
        net_roi=float("inf"),
    )


def _solve_component(
    pool: list[HyperEdge], max_circuits: int
) -> list[HypergraphSolution]:
    solutions: list[HypergraphSolution] = []
    excluded: set[str] = set()
    for _ in range(max_circuits):
        current = [edge for edge in pool if edge.edge_id not in excluded]
        if not current:
            break
        result = _build_and_solve_subproblem(current, unit_activity_norm=False)
        if result.status == "unbounded":
            result = _build_and_solve_subproblem(current, unit_activity_norm=True)
        if result.status != "optimal" or result.objective <= LP_TOL:
            break
        sol = _extract_solution(current, result.values)
        if sol is None:
            break
        solutions.append(sol)
        excluded.add(_choose_bottleneck_edge(sol.activities))
    return solutions


def find_hypergraph_arbitrage(
    hyper_edges: tuple[HyperEdge, ...], max_circuits: int = 8
) -> tuple[HypergraphSolution, ...]:
    """Find minimal-support arbitrage circuits across all hyperedges."""
    if not hyper_edges:
        return ()
    min_cost, max_val = _relax_dual_prices(hyper_edges)
    certified, flagged = _has_farkas_certificate(hyper_edges, min_cost, max_val)
    if certified:
        return ()
    components = _extract_components(hyper_edges, flagged)
    solutions: list[HypergraphSolution] = []
    for comp in components:
        remaining = max_circuits - len(solutions)
        if remaining <= 0:
            break
        solutions.extend(_solve_component(comp, remaining))
    solutions.sort(key=lambda s: (-s.net_roi, s.activities[0][0].edge_id))
    return tuple(solutions)


def _choose_bottleneck_edge(activities: tuple[tuple[HyperEdge, float], ...]) -> str:
    preferred = [
        (edge, val) for edge, val in activities if edge.action not in {"npc_buy", "npc_sell"}
    ]
    candidates = preferred if preferred else list(activities)
    candidates.sort(key=lambda pair: (-pair[1], pair[0].edge_id))
    return candidates[0][0].edge_id
