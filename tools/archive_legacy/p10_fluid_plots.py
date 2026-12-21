#!/usr/bin/env python3
# 【模块职责】为既有浅水流体 CSV 绘制水位、岸线与守恒曲线。
# 【上游入口与下游输出】仍由原路径的五行转发器调用，命令行位置参数、输出及所有公开函数均保留。
# 【线程模型与不变量】本工具只处理显式提供的历史数值；不得把合成输入或旧数字当作本期性能实测。
# 【安全修改指南】改图时保留原始 CSV 与单位；检查输入对应同一运行而不是只看图标题。
"""Draw three numerical SWE figures from the raw Java acceptance CSV files."""

import argparse
from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
import numpy as np


def load_table(csv_dir, name):
    return np.genfromtxt(csv_dir / name, delimiter=",", names=True, dtype=None, encoding="ascii")


def plane(rows, field):
    width = int(rows["x"].max()) + 1
    height = int(rows["y"].max()) + 1
    result = np.empty((height, width))
    result[rows["y"], rows["x"]] = rows[field]
    return result


def draw_lake(csv_dir, output_dir):
    rows = load_table(csv_dir, "lake.csv")
    depth = plane(rows, "depth_m")
    terrain = plane(rows, "bed_m")
    error = plane(rows, "equilibrium_depth_error_m")
    speed = plane(rows, "speed_linf_mps")
    wet = depth > 0.0
    maximum = max(np.abs(error[wet]).max() / 1e-15, 0.01)
    speed_max = max(speed[wet].max() / 1e-15, 0.01)
    bounds = (0, 9.6, 0, 6.4)
    figure, axes = plt.subplots(1, 3, figsize=(14.5, 4.5), layout="constrained")
    terrain_panel = axes[0].imshow(terrain, origin="lower", extent=bounds, cmap="terrain")
    axes[0].contour(wet, levels=[0.5], extent=bounds, colors=["black"], linewidths=0.6)
    error_panel = axes[1].imshow(
        np.ma.array(error / 1e-15, mask=~wet), origin="lower", extent=bounds,
        cmap="RdBu_r", vmin=-maximum, vmax=maximum,
    )
    speed_panel = axes[2].imshow(
        np.ma.array(speed / 1e-15, mask=~wet), origin="lower", extent=bounds,
        cmap="magma", vmin=0, vmax=speed_max,
    )
    panels = [terrain_panel, error_panel, speed_panel]
    titles = ["Bed and shoreline", "Signed wet-cell surface error", "Wet-cell velocity magnitude"]
    labels = ["Elevation [m]", "Height error [×10⁻¹⁵ m]", "Maximum component [×10⁻¹⁵ m/s]"]
    for axis, panel, title, label in zip(axes, panels, titles, labels):
        axis.set_title(title)
        axis.set_xlabel("x [m]")
        axis.set_ylabel("y [m]")
        axis.set_facecolor("#dfdfdf")
        figure.colorbar(panel, ax=axis, label=label, shrink=0.83)
    figure.suptitle("Lake at rest after 10,000 SSP-RK2 steps · 32×32 · dry terrain masked in error panels")
    save(figure, output_dir / "01_lake_stability.png")


def shoreline_fields(rows):
    depth = plane(rows, "depth_m")
    qx = plane(rows, "qx_m2ps")
    qy = plane(rows, "qy_m2ps")
    surface = plane(rows, "surface_m")
    wet = depth > 1e-6
    vx = np.divide(qx, depth, out=np.full_like(depth, np.nan), where=wet)
    vy = np.divide(qy, depth, out=np.full_like(depth, np.nan), where=wet)
    vorticity = np.gradient(vy, 0.18, axis=1) - np.gradient(vx, 0.18, axis=0)
    return wet, surface, vorticity


def draw_coast(csv_dir, output_dir):
    rows = load_table(csv_dir, "coast.csv")
    step_numbers = [36, 100, 380]
    origin_wet, _, _ = shoreline_fields(rows[rows["step"] == 0])
    snapshots = [shoreline_fields(rows[rows["step"] == step]) for step in step_numbers]
    figure, axes = plt.subplots(2, 3, figsize=(14.6, 8.6), layout="constrained")
    bounds = (0, 8.64, 0, 8.64)
    height_limit = max(np.quantile(np.abs(surface[wet]), 0.99) for wet, surface, _ in snapshots)
    curl_limit = max(np.nanquantile(np.abs(curl), 0.99) for _, _, curl in snapshots)
    for column, (step, fields) in enumerate(zip(step_numbers, snapshots)):
        wet, surface, curl = fields
        heights, vorticity = draw_coast_column(
            axes[:, column], bounds, step, wet, surface, curl, origin_wet, height_limit, curl_limit,
        )
    figure.colorbar(
        heights, ax=axes[0, :], shrink=0.85, label="Free-surface elevation [m] (99th percentile scale)",
    )
    figure.colorbar(
        vorticity, ax=axes[1, :], shrink=0.85, label="Vertical vorticity [s⁻¹] (99th percentile scale)",
    )
    figure.suptitle("Action-driven wetting and drying · 48×48 · dashed line: initial shoreline")
    save(figure, output_dir / "02_shoreline_wave_vorticity.png")


def draw_coast_column(axes, bounds, step, wet, surface, curl, origin_wet, height_limit, curl_limit):
    heights = axes[0].imshow(
        np.ma.array(surface, mask=~wet), origin="lower", extent=bounds,
        cmap="RdBu_r", vmin=-height_limit, vmax=height_limit,
    )
    vorticity = axes[1].imshow(
        curl, origin="lower", extent=bounds, cmap="PuOr", vmin=-curl_limit, vmax=curl_limit,
    )
    axes[0].set_title(f"Surface · step {step}")
    axes[1].set_title(f"Vorticity · step {step}")
    for axis in axes:
        axis.contour(origin_wet, levels=[0.5], extent=bounds, colors=["#383838"], linewidths=0.55, linestyles="--")
        axis.set_xlabel("x [m]")
        axis.set_ylabel("y [m]")
        axis.set_facecolor("#c9c9c9")
    return heights, vorticity


def draw_budget(csv_dir, output_dir):
    rows = load_table(csv_dir, "budget.csv")
    figure, axes = plt.subplots(2, 1, figsize=(13, 7), sharex=True, layout="constrained")
    seconds = rows["time_s"]
    height_error = rows["relative_drift"] / 1e-16
    axes[0].plot(seconds, height_error, color="#17698c", linewidth=0.7)
    axes[0].set_ylabel("Signed relative volume drift\n[×10⁻¹⁶]")
    axes[0].grid(alpha=0.22)
    axes[0].set_title(f"Closed volume, initial {rows['mass_m3'][0]:.9f} m³ (signed error, not absolute value)")
    energy_change = rows["energy_per_density"] - rows["energy_per_density"][0]
    unaccounted = rows["actor_work"] - rows["drag_loss"] - energy_change
    axes[1].plot(seconds, energy_change, color="#ba5300", label="Mechanical energy change")
    axes[1].plot(seconds, rows["actor_work"], color="#0f706c", label="Cumulative action work")
    axes[1].plot(seconds, rows["drag_loss"], color="#4047a4", label="Explicit bottom-drag loss")
    axes[1].plot(seconds, unaccounted, color="#5c6320", linestyle="--", label="Numerical budget residual")
    axes[1].set_title("Forcing, dissipative drag and numerical residual kept separate")
    axes[1].set_ylabel("Energy per unit density [m⁵/s²]")
    axes[1].set_xlabel("Simulated time [s]")
    axes[1].grid(alpha=0.22)
    axes[1].legend(loc="upper left")
    figure.suptitle("Wet/dry shoreline experiment · 10,000 accepted adaptive steps")
    save(figure, output_dir / "03_mass_energy_budget.png")


def save(figure, path):
    figure.savefig(path, dpi=280, facecolor="white")
    plt.close(figure)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("csv_dir", type=Path)
    parser.add_argument("output_dir", type=Path)
    args = parser.parse_args()
    args.output_dir.mkdir(parents=True, exist_ok=True)
    draw_lake(args.csv_dir, args.output_dir)
    draw_coast(args.csv_dir, args.output_dir)
    draw_budget(args.csv_dir, args.output_dir)


if __name__ == "__main__":
    main()
