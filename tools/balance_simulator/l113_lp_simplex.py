"""【模块职责】纯 Python 标准库两阶段修正单纯形求解器，对偶于 RevisedSimplex.java 并支持超图套利 LP。
【上游入口与下游输出】供 l113_arbitrage_cycle_finder_pr1503 与单测调用；输出原始最优解、对偶影子价格与 KKT 残差。
【线程模型与不变量】无状态纯函数，跨阶段保持变量编号并严守 Bland 最小下标防循环规则。
【安全修改指南】修改后运行 python3 -m unittest discover -s tools/balance_simulator -p "test_l113_*.py" -v。
"""

from __future__ import annotations

from dataclasses import dataclass
import math


TOLERANCE = 1e-11
PIVOT_TOL = 1e-12
ITERATION_LIMIT = 20_000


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


def solve_hypergraph_arbitrage(
    assets: list[str],
    actions: list[dict[str, object]],
    gold_asset: str = "GOLD",
) -> HypergraphLPResult:
    """Solve max c^T x s.t. A x >= 0 (non-gold conservation), 1^T x <= 1, x >= 0."""
    if not actions:
        return HypergraphLPResult(False, 0.0, 0.0, 0.0, [], {}, 0.0)
    non_gold = [a for a in assets if a != gold_asset]
    n_actions = len(actions)
    matrix: list[list[float]] = []
    rhs: list[float] = []
    for asset in non_gold:
        row = [
            float(act["inputs"].get(asset, 0.0)) - float(act["outputs"].get(asset, 0.0))
            for act in actions
        ]
        matrix.append(row)
        rhs.append(0.0)
    matrix.append([1.0] * n_actions)
    rhs.append(1.0)
    objective = [
        float(act["outputs"].get(gold_asset, 0.0))
        - float(act["inputs"].get(gold_asset, 0.0))
        - float(act.get("fee", 0.0))
        for act in actions
    ]
    sol = maximize(matrix, rhs, objective)
    if sol.status != "OPTIMAL" or sol.objective <= 1e-9:
        shadows = {a: sol.dual[i] for i, a in enumerate(non_gold)} if sol.dual else {}
        return HypergraphLPResult(False, max(0.0, sol.objective or 0.0), 0.0, 0.0, [], shadows, sol.kkt)
    return _format_hypergraph_result(actions, non_gold, sol, gold_asset)


def _format_hypergraph_result(
    actions: list[dict[str, object]],
    non_gold: list[str],
    sol: SimplexSolution,
    gold_asset: str,
) -> HypergraphLPResult:
    active = [(idx, val) for idx, val in enumerate(sol.primal) if val > 1e-9]
    min_x = min(val for _, val in active)
    scale = 1.0 / min_x if min_x > 1e-12 else 1.0
    scaled_active = [(idx, val * scale) for idx, val in active]
    gold_in = sum(
        (float(actions[idx]["inputs"].get(gold_asset, 0.0)) + float(actions[idx].get("fee", 0.0))) * qty
        for idx, qty in scaled_active
    )
    unit_net_gold = sol.objective * scale
    net_roi = (unit_net_gold / gold_in) if gold_in > 1e-12 else math.inf
    shadows = {a: sol.dual[i] for i, a in enumerate(non_gold)}
    return HypergraphLPResult(True, sol.objective, net_roi, unit_net_gold, scaled_active, shadows, sol.kkt)
