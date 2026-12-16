"""Rebuild the Lab 3 charts from the recorded benchmark results."""

import csv
from collections import defaultdict
from pathlib import Path
from statistics import median
from typing import Final

import matplotlib.pyplot as plt
from matplotlib.figure import Figure
from matplotlib.ticker import FixedLocator, ScalarFormatter

REPORT: Final = Path(__file__).resolve().parent
MODES: Final = {"static": "Статическое деление", "forkjoin": "Fork/Join"}
QUERIES: Final = (1, 2, 6, 11)
MIN_RUNS: Final = 5
NANOS_PER_MS: Final = 1_000_000
COLORS: Final = ("#18689b", "#aa4b20", "#447450")


def _medians(filename: str) -> dict[tuple[str, int, int, int], float]:
    samples: dict[tuple[str, int, int, int], list[float]] = defaultdict(list)
    with (REPORT / filename).open(encoding="utf-8", newline="") as file:
        for row in csv.DictReader(file):
            configuration = (
                row["mode"], int(row["threads"]), int(row["threshold"]), int(row["query"])
            )
            samples[configuration].append(float(row["ms"]))
    if len(samples) == 0 or any(len(times) < MIN_RUNS for times in samples.values()):
        raise ValueError(f"{filename}: need at least {MIN_RUNS} samples per configuration")
    return {configuration: median(times) for configuration, times in samples.items()}


def _save(figure: Figure, name: str) -> None:
    figure.savefig(REPORT / f"{name}.png", dpi=170)
    plt.close(figure)


def _scaling() -> None:
    results = _medians("stage1-scaling.csv")
    for query in QUERIES:
        baseline, = [
            ms for (mode, _, _, q), ms in results.items() if mode == "seq" and q == query
        ]
        fig, ax = plt.subplots(figsize=(7.4, 4), layout="constrained")
        for (mode, label), color in zip(MODES.items(), COLORS):
            points = sorted(
                (threads, baseline / ms)
                for (m, threads, _, q), ms in results.items()
                if m == mode and q == query
            )
            threads, speedups = zip(*points)
            ax.plot(threads, speedups, "o-", color=color, label=label)
        ax.plot(threads, threads, "--", color="#6a7078", label="Идеал y = x")
        ax.set(
            title=f"Q{query}. Ускорение относительно последовательной версии",
            xlabel="Потоки", ylabel="Ускорение, раз", xticks=threads, ylim=(0, None),
        )
        ax.grid(axis="y", alpha=0.25)
        ax.legend()
        _save(fig, f"speedup-q{query}")


def _threshold() -> None:
    results = _medians("stage1-threshold.csv")
    query, = {q for (_, _, _, q) in results}
    threads, = {n for (_, n, _, _) in results}
    thresholds, times = zip(*sorted(
        (threshold, ms) for (_, _, threshold, _), ms in results.items()
    ))
    if len(thresholds) < MIN_RUNS:
        raise ValueError("need at least five Fork/Join thresholds")
    fig, ax = plt.subplots(figsize=(7.4, 4), layout="constrained")
    ax.plot(thresholds, times, "o-", color=COLORS[1])
    ax.set(
        title=f"Q{query}. Порог Fork/Join при {threads} потоках",
        xlabel="Первые рейсы в задаче, логарифмическая шкала", ylabel="Медиана, мс",
        xscale="log",
    )
    ax.xaxis.set_major_locator(FixedLocator(thresholds))
    ax.xaxis.set_major_formatter(ScalarFormatter())
    ax.grid(axis="y", alpha=0.25)
    _save(fig, "threshold")


def _workers() -> None:
    work: dict[str, list[float]] = defaultdict(list)
    queries: set[int] = set()
    with (REPORT / "stage1-workers.csv").open(encoding="utf-8", newline="") as file:
        for row in csv.DictReader(file):
            work[row["mode"]].append(int(row["work"]) / NANOS_PER_MS)
            queries.add(int(row["query"]))
    query, = queries
    fig, axes = plt.subplots(ncols=2, figsize=(9.4, 3.8), sharey=True, layout="constrained")
    fig.suptitle(f"Q{query}. Работа внутри одного запроса")
    for ax, (mode, label), color in zip(axes, MODES.items(), COLORS):
        threads = range(1, len(work[mode]) + 1)
        ax.bar(threads, work[mode], color=color)
        ax.set(title=label, xlabel="Поток", xticks=list(threads))
        ax.grid(axis="y", alpha=0.25)
    axes[0].set_ylabel("Время вычислений, мс")
    _save(fig, "workers")


def _harness_points(path: Path) -> list[tuple[int, float, float, bool]]:
    points = []
    for line in path.read_text(encoding="utf-8").splitlines():
        fields = line.split()
        if len(fields) == 15 and fields[-1] in ("HOLDS", "fails"):
            points.append((int(fields[0]), float(fields[3]), float(fields[7]), fields[-1] == "HOLDS"))
    if len(points) == 0:
        raise ValueError(f"{path.name}: no Harness results")
    return sorted(points)


def _pricing() -> None:
    paths = sorted(REPORT.glob("stage2-blocking-*.txt"))
    if len(paths) != 2:
        raise ValueError("need logs for two sizes of the blocking pool")
    labels = [f"Пул {path.stem.rsplit('-', 1)[1]}" for path in paths]
    paths.append(REPORT / "stage2-async.txt")
    labels.append("Виртуальные потоки")
    series = [_harness_points(path) for path in paths]
    for column, title, ylabel, limit, filename in (
        (1, "Задержка", "p99, мс", 300, "pricing-latency"),
        (2, "Полученные цены", "answered, %", 98, "pricing-answered"),
    ):
        fig, ax = plt.subplots(figsize=(7.4, 4), layout="constrained")
        for points, label, color in zip(series, labels, COLORS, strict=True):
            rates = [point[0] for point in points]
            measurements = [point[column] for point in points]
            ax.plot(rates, measurements, "o-", color=color, label=label)
            for point in points:
                if not point[3]:
                    ax.scatter(point[0], point[column], marker="x", s=95, lw=2, color=color, zorder=5)
        ax.axhline(limit, linestyle="--", color="#6a7078", label=f"Порог {limit}")
        ax.set(
            title=f"{title} при росте нагрузки",
            xlabel="Поисков в секунду", ylabel=ylabel,
            xticks=sorted({point[0] for points in series for point in points}),
        )
        ax.grid(axis="y", alpha=0.25)
        ax.legend()
        _save(fig, filename)


def main() -> None:
    """Plot all measured series and save PNGs next to the input files."""
    _scaling()
    _threshold()
    _workers()
    _pricing()


if __name__ == "__main__":
    main()
