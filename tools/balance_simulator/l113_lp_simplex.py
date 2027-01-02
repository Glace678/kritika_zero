"""【模块职责】纯 Python 标准库两阶段修正单纯形求解器，对偶于 RevisedSimplex.java 并支持超图套利 LP。
【上游入口与下游输出】供 l113_arbitrage_cycle_finder_pr1503 与单测调用；输出原始最优解、对偶影子价格与 KKT 残差。
【线程模型与不变量】无状态纯函数，跨阶段保持变量编号并严守 Bland 最小下标防循环规则。
【安全修改指南】修改后运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v。
"""

from __future__ import annotations

from dataclasses import dataclass, field
import math


TOLERANCE = 1e-11
PIVOT_TOL = 1e-12
SURPLUS_TOL = 1e-9
ITERATION_LIMIT = 20_000
SECONDARY_CURRENCIES = ("CASH", "DIA")
ALL_ASSETS_OBJECTIVE = "ALL_ASSETS"


@dataclass(frozen=True)
class SimplexSolution:
    status: str  # "OPTIMAL", "INFEASIBLE", "UNBOUNDED"
    primal: list[float]
    dual: list[float]
    objective: float
    primal_residual: float
    dual_residual: float
    complementarity: float
    duality_gap: float
    phase_one_pivots: int
    phase_two_pivots: int

    @property
    def kkt(self) -> float:
        return max(self.primal_residual, self.dual_residual, self.complementarity, self.duality_gap)


@dataclass
class _StandardForm:
    matrix: list[list[float]]
    rhs: list[float]
    signs: list[float]
    basis: list[int]
    ordinary_columns: int


class DenseLU:
    """Dense LU decomposition with partial pivoting for small/medium basis matrices."""

    def __init__(self, matrix: list[list[float]]) -> None:
        n = len(matrix)
        self.n = n
        self.lu = [row[:] for row in matrix]
        self.perm = list(range(n))
        for col in range(n):
            pivot_row = max(range(col, n), key=lambda r: abs(self.lu[r][col]))
            if abs(self.lu[pivot_row][col]) <= PIVOT_TOL:
                raise ArithmeticError("Singular basis matrix in DenseLU")
            if pivot_row != col:
                self.lu[col], self.lu[pivot_row] = self.lu[pivot_row], self.lu[col]
                self.perm[col], self.perm[pivot_row] = self.perm[pivot_row], self.perm[col]
            pivot = self.lu[col][col]
            for row in range(col + 1, n):
                factor = self.lu[row][col] / pivot
                self.lu[row][col] = factor
                for k in range(col + 1, n):
                    self.lu[row][k] -= factor * self.lu[col][k]

    def solve(self, rhs: list[float]) -> list[float]:
        n = self.n
        y = [rhs[self.perm[i]] for i in range(n)]
        for i in range(n):
            total = y[i]
            row_i = self.lu[i]
            for j in range(i):
                total -= row_i[j] * y[j]
            y[i] = total
        x = [0.0] * n
        for i in range(n - 1, -1, -1):
            total = y[i]
            row_i = self.lu[i]
            for j in range(i + 1, n):
                total -= row_i[j] * x[j]
            x[i] = total / row_i[i]
        return x

    def solve_transpose(self, rhs: list[float]) -> list[float]:
        n = self.n
        z = [0.0] * n
        for i in range(n):
            total = rhs[i]
            for j in range(i):
                total -= self.lu[j][i] * z[j]
            z[i] = total / self.lu[i][i]
        w = [0.0] * n
        for i in range(n - 1, -1, -1):
            total = z[i]
            for j in range(i + 1, n):
                total -= self.lu[j][i] * w[j]
            w[i] = total
        out = [0.0] * n
        for i in range(n):
            out[self.perm[i]] = w[i]
        return out


def maximize(
    matrix: list[list[float]], rhs: list[float], objective: list[float]
) -> SimplexSolution:
    """Maximize c^T x subject to A x <= b, x >= 0 with Phase I + Bland's rule."""
    form = _to_standard_form(matrix, rhs, objective)
    total_cols = len(form.matrix[0])
    phase1_cost = [0.0] * form.ordinary_columns + [-1.0] * (total_cols - form.ordinary_columns)
    p1_status, p1_state, p1_pivots = _optimize(form, phase1_cost, total_cols)
    if p1_status != "OPTIMAL":
        raise ArithmeticError("Phase I auxiliary objective unexpectedly unbounded")
    if _artificial_mass(form, p1_state[1]) > TOLERANCE:
        return _terminal("INFEASIBLE", p1_pivots, 0)
    cleanup = _clear_artificial_basis(form, phase1_cost)
    phase2_cost = list(objective) + [0.0] * (total_cols - len(objective))
    p2_status, p2_state, p2_pivots = _optimize(form, phase2_cost, form.ordinary_columns)
    if p2_status != "OPTIMAL":
        return _terminal(p2_status, p1_pivots + cleanup, p2_pivots)
    return _certify(form, p2_state, matrix, rhs, objective, p1_pivots + cleanup, p2_pivots)


def _to_standard_form(
    matrix: list[list[float]], rhs: list[float], objective: list[float]
) -> _StandardForm:
    rows = len(rhs)
    orig_cols = len(objective)
    if rows == 0 or len(matrix) != rows or orig_cols == 0:
        raise ValueError("Invalid linear program dimensions")
    ordinary_cols = orig_cols + rows
    artificial_count = sum(1 for val in rhs if val < 0.0)
    total_cols = ordinary_cols + artificial_count
    std_mat = [[0.0] * total_cols for _ in range(rows)]
    signs = [1.0] * rows
    pos_rhs = [0.0] * rows
    basis = [0] * rows
    next_art = ordinary_cols
    for r in range(rows):
        if len(matrix[r]) != orig_cols:
            raise ValueError("Matrix row width mismatch")
        sign = -1.0 if rhs[r] < 0.0 else 1.0
        signs[r] = sign
        pos_rhs[r] = sign * rhs[r]
        for c in range(orig_cols):
            std_mat[r][c] = sign * float(matrix[r][c])
        slack_col = orig_cols + r
        std_mat[r][slack_col] = sign
        basis[r] = slack_col
        if rhs[r] < 0.0:
            std_mat[r][next_art] = 1.0
            basis[r] = next_art
            next_art += 1
    return _StandardForm(std_mat, pos_rhs, signs, basis, ordinary_cols)


def _evaluate_basis(
    form: _StandardForm, cost: list[float]
) -> tuple[DenseLU, list[float], list[float]]:
    m = len(form.basis)
    b_mat = [[form.matrix[r][form.basis[c]] for c in range(m)] for r in range(m)]
    c_b = [cost[v] for v in form.basis]
    lu = DenseLU(b_mat)
    values = lu.solve(form.rhs)
    for i, val in enumerate(values):
        if not math.isfinite(val) or val < -64.0 * TOLERANCE:
            raise ArithmeticError("Basis lost primal feasibility")
        values[i] = max(0.0, val)
    dual = lu.solve_transpose(c_b)
    return lu, values, dual


def _choose_entering(
    form: _StandardForm, cost: list[float], dual: list[float], limit: int
) -> int:
    basic = set(form.basis)
    rows = len(form.basis)
    for col in range(limit):
        if col in basic:
            continue
        dot_val = sum(dual[r] * form.matrix[r][col] for r in range(rows))
        if cost[col] - dot_val > TOLERANCE:
            return col
    return -1


def _choose_leaving(basis: list[int], values: list[float], direction: list[float]) -> int:
    selected = -1
    best_ratio = math.inf
    for row, d_val in enumerate(direction):
        if d_val <= TOLERANCE:
            continue
        ratio = values[row] / d_val
        tied = abs(ratio - best_ratio) <= TOLERANCE
        if selected < 0 or ratio < best_ratio - TOLERANCE or (tied and basis[row] < basis[selected]):
            best_ratio = ratio
            selected = row
    return selected


def _optimize(
    form: _StandardForm, cost: list[float], entering_limit: int
) -> tuple[str, tuple[DenseLU, list[float], list[float]], int]:
    rows = len(form.basis)
    for pivot in range(ITERATION_LIMIT):
        state = _evaluate_basis(form, cost)
        entering = _choose_entering(form, cost, state[2], entering_limit)
        if entering < 0:
            return "OPTIMAL", state, pivot
        col_vec = [form.matrix[r][entering] for r in range(rows)]
        direction = state[0].solve(col_vec)
        leaving = _choose_leaving(form.basis, state[1], direction)
        if leaving < 0:
            return "UNBOUNDED", state, pivot
        form.basis[leaving] = entering
    raise ArithmeticError("Simplex iteration limit reached")


def _artificial_mass(form: _StandardForm, values: list[float]) -> float:
    return sum(values[r] for r, var in enumerate(form.basis) if var >= form.ordinary_columns)


def _clear_artificial_basis(form: _StandardForm, phase1_cost: list[float]) -> int:
    pivots = 0
    rows = len(form.basis)
    for row in range(rows):
        if form.basis[row] < form.ordinary_columns:
            continue
        lu, _, _ = _evaluate_basis(form, phase1_cost)
        basic = set(form.basis)
        for col in range(form.ordinary_columns):
            if col in basic:
                continue
            direction = lu.solve([form.matrix[r][col] for r in range(rows)])
            if abs(direction[row]) > TOLERANCE:
                form.basis[row] = col
                pivots += 1
                break
    return pivots


def _certify(
    form: _StandardForm,
    state: tuple[DenseLU, list[float], list[float]],
    matrix: list[list[float]],
    rhs: list[float],
    objective: list[float],
    p1_pivots: int,
    p2_pivots: int,
) -> SimplexSolution:
    _, values, raw_dual = state
    n_vars = len(objective)
    primal = [0.0] * n_vars
    dual = [raw_dual[r] * form.signs[r] for r in range(len(rhs))]
    for r, var in enumerate(form.basis):
        if var < n_vars:
            primal[var] = values[r]
    p_res, d_res, comp = _kkt_residuals(matrix, rhs, objective, primal, dual)
    obj_val = sum(p * c for p, c in zip(primal, objective))
    gap = abs(sum(d * b for d, b in zip(dual, rhs)) - obj_val)
    return SimplexSolution("OPTIMAL", primal, dual, obj_val, p_res, d_res, comp, gap, p1_pivots, p2_pivots)


def _kkt_residuals(
    matrix: list[list[float]],
    rhs: list[float],
    objective: list[float],
    primal: list[float],
    dual: list[float],
) -> tuple[float, float, float]:
    p_res = 0.0
    d_res = 0.0
    comp = 0.0
    for r, b_val in enumerate(rhs):
        slack = b_val - sum(matrix[r][c] * primal[c] for c in range(len(primal)))
        p_res = max(p_res, -slack)
        d_res = max(d_res, -dual[r])
        comp = max(comp, abs(dual[r] * slack))
    for c, obj_c in enumerate(objective):
        red = sum(matrix[r][c] * dual[r] for r in range(len(rhs))) - obj_c
        p_res = max(p_res, -primal[c])
        d_res = max(d_res, -red)
        comp = max(comp, abs(primal[c] * red))
    return p_res, d_res, comp


def _terminal(status: str, p1_pivots: int, p2_pivots: int) -> SimplexSolution:
    return SimplexSolution(status, [], [], math.nan, math.nan, math.nan, math.nan, math.nan, p1_pivots, p2_pivots)


@dataclass(frozen=True)
class HypergraphLPResult:
    arbitrage_found: bool
    objective: float
    net_roi: float
    unit_cycle_net_gold: float
    active_actions: list[tuple[int, float]]
    shadow_prices: dict[str, float]
    kkt_residual: float
    objective_asset: str = "GOLD"
    surplus_assets: dict[str, float] = field(default_factory=dict)


def _action_net(act: dict[str, object], asset: str, gold_asset: str) -> float:
    out_qty = float(act["outputs"].get(asset, 0.0))
    in_qty = float(act["inputs"].get(asset, 0.0))
    fee = float(act.get("fee", 0.0)) if asset == gold_asset else 0.0
    return out_qty - in_qty - fee


def _collect_all_assets(
    assets: list[str], actions: list[dict[str, object]], gold_asset: str
) -> list[str]:
    ordered = list(dict.fromkeys(assets))
    has_gold_fee = any(
        gold_asset in act["inputs"]
        or gold_asset in act["outputs"]
        or abs(float(act.get("fee", 0.0))) > 0.0
        for act in actions
    )
    if has_gold_fee and gold_asset not in ordered:
        ordered.append(gold_asset)
    return ordered


def _prune_unproducible_actions(
    actions: list[dict[str, object]], constrained: list[str], gold_asset: str
) -> list[int]:
    active_ids = list(range(len(actions)))
    while active_ids:
        produced = {
            a for a in constrained
            if any(_action_net(actions[i], a, gold_asset) > 1e-15 for i in active_ids)
        }
        kept = [
            i for i in active_ids
            if all(a in produced or _action_net(actions[i], a, gold_asset) >= -1e-15 for a in constrained)
        ]
        if len(kept) == len(active_ids):
            return kept
        active_ids = kept
    return []


def _expand_primal(n_actions: int, kept_ids: list[int], sol: SimplexSolution) -> SimplexSolution:
    if len(kept_ids) == n_actions or sol.status != "OPTIMAL":
        return sol
    full_primal = [0.0] * n_actions
    for local_idx, orig_idx in enumerate(kept_ids):
        full_primal[orig_idx] = sol.primal[local_idx]
    return SimplexSolution(
        sol.status, full_primal, sol.dual, sol.objective, sol.primal_residual,
        sol.dual_residual, sol.complementarity, sol.duality_gap, sol.phase_one_pivots, sol.phase_two_pivots,
    )


def _solve_target_lp(
    all_assets: list[str],
    actions: list[dict[str, object]],
    target_asset: str | None,
    gold_asset: str,
) -> tuple[SimplexSolution, list[str]]:
    constrained = list(all_assets) if target_asset is None else [a for a in all_assets if a != target_asset]
    kept = _prune_unproducible_actions(actions, constrained, gold_asset)
    if not kept:
        return SimplexSolution("OPTIMAL", [0.0] * len(actions), [0.0] * len(constrained), 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0), constrained
    sub_actions = [actions[i] for i in kept]
    matrix: list[list[float]] = []
    scales: dict[str, float] = {}
    for asset in constrained:
        nets = [_action_net(act, asset, gold_asset) for act in sub_actions]
        matrix.append([-val for val in nets])
        max_abs = max((abs(v) for v in nets), default=0.0)
        scales[asset] = max_abs if max_abs > 1e-15 else 1.0
    if target_asset is None:
        objective = [sum(_action_net(act, a, gold_asset) / scales[a] for a in constrained) for act in sub_actions]
    else:
        objective = [_action_net(act, target_asset, gold_asset) for act in sub_actions]
    if all(abs(c) <= TOLERANCE for c in objective):
        return SimplexSolution("OPTIMAL", [0.0] * len(actions), [0.0] * len(constrained), 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0), constrained
    matrix.append([1.0] * len(sub_actions))
    rhs = [0.0] * len(constrained) + [1.0]
    return _expand_primal(len(actions), kept, maximize(matrix, rhs, objective)), constrained


def solve_hypergraph_arbitrage(
    assets: list[str],
    actions: list[dict[str, object]],
    gold_asset: str = "GOLD",
) -> HypergraphLPResult:
    """Solve hypergraph arbitrage: GOLD first, then CASH/DIA, then all-asset net surplus."""
    if not actions:
        return HypergraphLPResult(False, 0.0, 0.0, 0.0, [], {}, 0.0, gold_asset, {})
    all_assets = _collect_all_assets(assets, actions, gold_asset)
    targets: list[str | None] = [gold_asset]
    targets.extend(c for c in SECONDARY_CURRENCIES if c != gold_asset and c in all_assets)
    targets.append(None)
    gold_sol: SimplexSolution | None = None
    non_gold: list[str] = []
    for target in targets:
        sol, constrained = _solve_target_lp(all_assets, actions, target, gold_asset)
        if target == gold_asset:
            gold_sol, non_gold = sol, constrained
        if sol.status == "OPTIMAL" and sol.objective > SURPLUS_TOL:
            formatted = _format_hypergraph_result(all_assets, actions, constrained, sol, target, gold_asset)
            if formatted is not None:
                return formatted
    assert gold_sol is not None
    shadows = {a: gold_sol.dual[i] for i, a in enumerate(non_gold)} if gold_sol.dual else {}
    return HypergraphLPResult(
        False, max(0.0, gold_sol.objective or 0.0), 0.0, 0.0, [], shadows, gold_sol.kkt, gold_asset, {}
    )


def _format_hypergraph_result(
    all_assets: list[str],
    actions: list[dict[str, object]],
    constrained: list[str],
    sol: SimplexSolution,
    target_asset: str | None,
    gold_asset: str,
) -> HypergraphLPResult | None:
    active = [(idx, val) for idx, val in enumerate(sol.primal) if val > SURPLUS_TOL]
    if not active:
        return None
    raw_totals = {
        a: sum(_action_net(actions[idx], a, gold_asset) * qty for idx, qty in active)
        for a in all_assets
    }
    if any(raw_totals[a] < -SURPLUS_TOL for a in constrained):
        return None
    raw_surplus = {a: v for a, v in raw_totals.items() if v > SURPLUS_TOL}
    if target_asset is None and not raw_surplus:
        return None
    if target_asset is not None and raw_totals.get(target_asset, 0.0) <= SURPLUS_TOL:
        return None
    min_x = min(val for _, val in active)
    scale = 1.0 / min_x if min_x > 1e-12 else 1.0
    scaled_active = [(idx, val * scale) for idx, val in active]
    surplus = {a: v * scale for a, v in raw_surplus.items()}
    shadows = {a: sol.dual[i] for i, a in enumerate(constrained)} if sol.dual else {}
    if target_asset is None:
        unit_net = sum(surplus.values())
        asset_in = sum(float(actions[i]["inputs"].get(a, 0.0)) * q for i, q in scaled_active for a in surplus)
        obj_name = ALL_ASSETS_OBJECTIVE
    else:
        unit_net = sol.objective * scale
        fee_factor = 1.0 if target_asset == gold_asset else 0.0
        asset_in = sum(
            (float(actions[i]["inputs"].get(target_asset, 0.0)) + fee_factor * float(actions[i].get("fee", 0.0))) * q
            for i, q in scaled_active
        )
        obj_name = target_asset
    net_roi = (unit_net / asset_in) if asset_in > 1e-12 else math.inf
    return HypergraphLPResult(
        True, sol.objective, net_roi, unit_net, scaled_active, shadows, sol.kkt, obj_name, surplus
    )
