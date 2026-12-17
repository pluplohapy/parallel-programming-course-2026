"""Замеры ЛР 4. Перед запуском соберите Java-воркер."""

from __future__ import annotations

import argparse
import csv
import logging
import math
import re
import subprocess
from collections.abc import Iterable, Iterator, Mapping
from pathlib import Path
from statistics import fmean
from time import perf_counter
from typing import Final, NamedTuple

REPORT: Final = Path(__file__).resolve().parent
LAB: Final = REPORT.parent
RESULTS: Final = REPORT / "results.csv"
PARTIAL: Final = REPORT / "results.partial.csv"
PARTITIONS: Final = (1, 2, 4, 8, 16)
REPEATS: Final = 3


class Trial(NamedTuple):
    level: int
    partitions: int
    trial: int
    map_workers: int = 4
    seed: int = 404


class Sample(NamedTuple):
    elapsed_ms: float
    paid: int
    shuffle: int
    dlq: int
    dlq_unique: int
    redeliveries: int


HEADER: Final = Trial._fields + Sample._fields
Runs = Mapping[Trial, Sample]


def plan() -> Iterator[Trial]:
    """Каждый раунд проходит по всем значениям числа партиций."""
    for trial in range(1, REPEATS + 1):
        for partitions in PARTITIONS:
            for level in (1, 2):
                yield Trial(level, partitions, trial)
    yield Trial(4, 4, 1)


def command(t: Trial) -> list[str]:
    return [
        "bash", "student-java/run.sh", "--level", str(t.level),
        "--partitions", str(t.partitions), "--map-workers", str(t.map_workers),
        "--seed", str(t.seed),
    ]


def parse(t: Trial, output: str, elapsed_ms: float) -> Sample:
    """Стенд проверяет суммы, DLQ и офсеты; здесь сверяем запуск и статистику."""
    settings = f"(seed={t.seed}, map={t.map_workers}, partitions={t.partitions})"
    metrics = re.search(
        r"PAID=(\d+)\s+shuffle=(\d+)\s+по партициям=\[([\d, ]+)\]\s+"
        r"DLQ=(\d+) \(уникальных (\d+)\)\s+повторных выдач=(\d+)", output,
    )
    if (not output.startswith(f"{t.level}. ") or settings not in output.splitlines()[0]
            or not re.search(r"^PASS\b", output, re.MULTILINE) or metrics is None):
        raise ValueError(f"Нет подтверждения стенда для {t}:\n{output}")
    paid, shuffle_count, counts, dlq, unique, retries = metrics.groups()
    log_sizes = [int(value) for value in counts.split(",")]
    if len(log_sizes) != t.partitions or sum(log_sizes) != int(shuffle_count):
        raise ValueError(f"Расходятся размеры партиций: {t}")
    return Sample(elapsed_ms, int(paid), int(shuffle_count), int(dlq), int(unique), int(retries))


def measure(t: Trial) -> Sample:
    """Измеряем полное время команды, включая запуск брокера и процесса воркера."""
    args = command(t)
    start = perf_counter()
    result = subprocess.run(
        args, cwd=LAB, timeout=150, encoding="utf-8", capture_output=True, check=False,
    )
    elapsed_ms = round((perf_counter() - start) * 1000, 3)
    if result.returncode:
        raise RuntimeError(f"{t}:\n{result.stdout}\n{result.stderr}")
    return parse(t, result.stdout, elapsed_ms)


def read_runs(lines: Iterable[str]) -> dict[Trial, Sample]:
    """Прочитать только точки текущего плана, не усредняя повторно один запуск."""
    reader = csv.reader(lines)
    if next(reader, None) != list(HEADER):
        raise ValueError("Неверные столбцы CSV")
    valid = set(plan())
    runs: dict[Trial, Sample] = {}
    for row in reader:
        level, parts, index, maps, seed, ms, paid, count, dlq, unique, retries = row
        t = Trial(int(level), int(parts), int(index), int(maps), int(seed))
        s = Sample(float(ms), int(paid), int(count), int(dlq), int(unique), int(retries))
        if t not in valid or t in runs or not math.isfinite(s.elapsed_ms) or min(s) < 0:
            raise ValueError(f"Некорректная или повторная строка CSV: {reader.line_num}")
        runs[t] = s
    return runs


def benchmark(resume: bool) -> dict[Trial, Sample]:
    """При сбое сохраняем пройденные точки и не затираем предыдущий полный отчет."""
    runs: dict[Trial, Sample] = {}
    if resume:
        with PARTIAL.open(encoding="utf-8", newline="") as source:
            runs = read_runs(source)
    elif PARTIAL.exists():
        raise FileExistsError(f"Остался {PARTIAL.name}. Для продолжения используйте --resume.")
    tasks = list(plan())
    with PARTIAL.open("a" if resume else "x", encoding="utf-8", newline="") as target:
        writer = csv.writer(target, lineterminator="\n")
        if not resume:
            writer.writerow(HEADER)
            target.flush()
        for t in tasks:
            if t not in runs:
                sample = measure(t)
                writer.writerow((*t, *sample))
                target.flush()
                runs[t] = sample
                logging.info("%d/%d  L%d P%d #%d: %.1f мс  shuffle=%d",
                             len(runs), len(tasks), t.level, t.partitions,
                             t.trial, sample.elapsed_ms, sample.shuffle)
    PARTIAL.replace(RESULTS)
    return runs


def label(x: int, y: float, text: str, size: int = 15, anchor: str = "start") -> str:
    return f'<text x="{x}" y="{y:.1f}" font-size="{size}" text-anchor="{anchor}">{text}</text>'


def svg(items: list[str], height: int) -> str:
    return "\n".join([
        f'<svg xmlns="http://www.w3.org/2000/svg" width="960" height="{height}" '
        f'viewBox="0 0 960 {height}" font-family="Arial, sans-serif" fill="#192d46">',
        '<rect width="100%" height="100%" fill="#ffffff"/>', *items, "</svg>", "",
    ])


def scaling(runs: Runs) -> str:
    """Каждый шаг по горизонтали соответствует удвоению числа партиций."""
    means = {
        (level, p): fmean(runs[Trial(level, p, i)].elapsed_ms for i in range(1, REPEATS + 1))
        for level in (1, 2) for p in PARTITIONS
    }
    tick = max(100, 100 * math.ceil(max(means.values()) / 500))
    colors = {1: "#3754b8", 2: "#00816d"}
    left = 100
    step_x = 195
    bottom = 380
    step_y = 50
    items = [
        label(25, 37, "Java · Время выполнения от числа партиций", 25),
        label(25, 65, f"Среднее за {REPEATS} запуска, мс · 4 маппера · seed 404", 16),
        f'<path d="M560 97h36" stroke="{colors[1]}" stroke-width="4"/>',
        label(607, 103, "L1 · по заказам", 17),
        f'<path d="M750 97h36" stroke="{colors[2]}" stroke-width="4" stroke-dasharray="8 4"/>',
        label(797, 103, "L2 · с Combiner", 17),
    ]
    for k in range(6):
        y = bottom - step_y * k
        width = step_x * (len(PARTITIONS) - 1)
        items.append(f'<path d="M{left} {y}h{width}" stroke="#d6e0e9"/>')
        items.append(label(left - 11, y + 5, str(k * tick), 14, "end"))
    for j, p in enumerate(PARTITIONS):
        items.append(label(left + step_x * j, 409, str(p), 16, "middle"))
    for level, color in colors.items():
        points: list[str] = []
        for j, p in enumerate(PARTITIONS):
            ms = means[level, p]
            x, y = left + step_x * j, bottom - step_y * ms / tick
            points.append(f"{x},{y:.1f}")
            other = means[3 - level, p]
            dy = -10 if ms > other or (ms == other and level == 1) else 21
            items.append(label(x, y + dy, f"{ms:.1f}".replace(".", ","), 14, "middle"))
            items.append(f'<circle cx="{x}" cy="{y:.1f}" r="4" fill="{color}"/>')
        dash = ' stroke-dasharray="8 4"' if level == 2 else ""
        items.append(f'<polyline points="{" ".join(points)}" fill="none" '
                     f'stroke="{color}" stroke-width="3"{dash}/>')
    items.append(label(490, 442, "Число партиций P", 17, "middle"))
    return svg(items, 462)


def shuffle(runs: Runs) -> str:
    counts: list[int] = []
    for level in (1, 2, 4):
        values = {s.shuffle for t, s in runs.items() if t.level == level and t.partitions == 4}
        if len(values) != 1:
            raise ValueError(f"Непостоянный shuffle для L{level}: {values}")
        counts.append(values.pop())
    peak = max(counts)
    items = [
        label(25, 37, "Java · Число записей в журнале shuffle", 25),
        label(25, 65, "4 партиции · 4 маппера · seed 404", 16),
    ]
    names = ("L1 · по заказам", "L2 · с Combiner", "L4 · с повторами")
    colors = ("#3754b8", "#00816d", "#bc6426")
    for i, (name, count, color) in enumerate(zip(names, counts, colors)):
        y = 116 + 52 * i
        width = 640 * count / peak
        items.append(label(25, y, name, 17))
        items.append(f'<rect x="215" y="{y - 21}" width="{width:.1f}" height="30" '
                     f'fill="{color}" rx="4"/>')
        items.append(label(228 + round(width), y, f"{count:,}".replace(",", " "), 18))
    return svg(items, 251)


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--dry-run", action="store_true", help="показать команды без запуска")
    mode.add_argument("--resume", action="store_true", help="продолжить results.partial.csv")
    mode.add_argument("--plot-only", action="store_true", help="перестроить SVG по results.csv")
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(message)s")
    if args.dry_run:
        for t in plan():
            logging.info("%s", " ".join(command(t)))
        return
    if args.plot_only:
        with RESULTS.open(encoding="utf-8", newline="") as source:
            runs = read_runs(source)
    else:
        runs = benchmark(args.resume)
    if set(runs) != set(plan()):
        raise ValueError("Не все запуски выполнены, графики не построены")
    for filename, image in (("scaling.svg", scaling(runs)), ("shuffle.svg", shuffle(runs))):
        (REPORT / filename).write_text(image, encoding="utf-8")


if __name__ == "__main__":
    main()
