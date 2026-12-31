# 【模块职责】提供与 Java SplittableRandom 同源的 64 位 SplitMix64 伪随机发生器与分片种子派生。
# 【上游入口与下游输出】由 l112_career_sim 与 l112_career_worker 调用；输出确定性随机整数流与独立分片种子。
# 【线程模型与不变量】每个分片持有独立状态，纯无锁标量运算；同输入同分片号跨进程数输出严格一致。
# 【安全修改指南】修改混合常量将破坏与既有基线的确定性复现，变动后运行 test_l112_career_sim.py 全量校验。

from __future__ import annotations

MASK64 = 0xFFFFFFFFFFFFFFFF
MASK32 = 0xFFFFFFFF
GOLDEN_GAMMA = 0x9E3779B97F4A7C15
MIX_MUL_1 = 0xBF58476D1CE4E5B9
MIX_MUL_2 = 0x94D049BB133111EB
SHARD_SALT = 0xD1B54A32D192ED03
CLASS_SALT = 0x94D049BB133111EB


def mix64(value: int) -> int:
    """Stafford variant 13 64-bit mixing function used by Java SplittableRandom."""
    z = value & MASK64
    z = ((z ^ (z >> 30)) * MIX_MUL_1) & MASK64
    z = ((z ^ (z >> 27)) * MIX_MUL_2) & MASK64
    return z ^ (z >> 31)


def derive_shard_seed(base_seed: int, shard_id: int, class_index: int = 0) -> int:
    """Derive a deterministic 64-bit shard seed independent of worker process count."""
    if shard_id < 0 or class_index < 0:
        raise ValueError("shard_id and class_index must be non-negative")
    mixed = (
        (base_seed & MASK64)
        ^ (((shard_id + 1) * SHARD_SALT) & MASK64)
        ^ (((class_index + 1) * CLASS_SALT) & MASK64)
    )
    return mix64(mixed)


class SplitMix64:
    """Deterministic 64-bit SplitMix64 PRNG aligned with Java SplittableRandom."""

    __slots__ = ("state",)

    def __init__(self, seed: int) -> None:
        self.state = seed & MASK64

    def next_u64(self) -> int:
        self.state = (self.state + GOLDEN_GAMMA) & MASK64
        z = self.state
        z = ((z ^ (z >> 30)) * MIX_MUL_1) & MASK64
        z = ((z ^ (z >> 27)) * MIX_MUL_2) & MASK64
        return z ^ (z >> 31)

    def next_u32(self) -> int:
        return (self.next_u64() >> 32) & MASK32

    def next_int_bound(self, bound: int) -> int:
        """Return an unbiased integer in [0, bound) using rejection sampling."""
        if bound <= 0:
            raise ValueError("bound must be positive")
        if bound == 1:
            return 0
        mask = bound - 1
        if (bound & mask) == 0:
            return self.next_u32() & mask
        limit = (1 << 32) - ((1 << 32) % bound)
        while True:
            sample = self.next_u32()
            if sample < limit:
                return sample % bound

    def next_int_range(self, origin: int, bound: int) -> int:
        """Return an unbiased integer in [origin, bound)."""
        if bound <= origin:
            raise ValueError("bound must exceed origin")
        return origin + self.next_int_bound(bound - origin)
