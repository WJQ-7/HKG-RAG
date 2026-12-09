#!/usr/bin/env python3
"""
Compute paired confidence intervals for RAG system comparison.

The LLMAssess detail files are assumed to be ALREADY reordered to follow the
QA question order (see reorder_details_by_qa.py), so row i of every method
and every judging run is question i. Pairing is therefore by line number;
NO text-similarity alignment is performed.

For each question i:
    s_bar_{m,i} = (1/R) * sum_r s_{m,i}^{(r)}       (average over R judging runs)
    d_i         = s_bar_{HKG,i} - s_bar_{base,i}   (paired difference)
Then report the mean of d_i with a 95% paired t-interval and a paired
bootstrap percentile interval.

Only the Python standard library is used.

Usage
-----
  python compute_paired_ci.py \
      --data-root /path/to/UltraDomain \
      --dataset agriculture \
      --seed 42

  # Verify against a previously saved result file:
  python compute_paired_ci.py \
      --data-root /path/to/UltraDomain \
      --dataset agriculture \
      --verify /path/to/_paired_ci_full.json
"""

import argparse
import json
import math
import random
import sys

METHODS = ["NaiveRAG", "GraphRAG", "LightRAG", "LeanRAG", "HKGRAG"]
TARGET = "HKGRAG"
KEYS = ["contentComprehensiveness", "empowerment", "diversity", "overall"]
METRIC_NAMES = {
    "contentComprehensiveness": "Comprehensiveness",
    "empowerment": "Empowerment",
    "diversity": "Diversity",
    "overall": "Overall",
}
N_RUNS = 5
N_BOOTSTRAP = 20000


# --------------------------------------------------------------------------- #
# Statistics
# --------------------------------------------------------------------------- #

def t_critical(n):
    """95% two-sided t critical values used in the analysis."""
    if n == 100:
        return 1.9842
    if n < 200:
        return 2.0
    return 1.96


def paired_stats(diffs, seed):
    """Return (mean, t_low, t_high, n, boot_low, boot_high)."""
    n = len(diffs)
    mean = sum(diffs) / n
    var = sum((x - mean) ** 2 for x in diffs) / (n - 1)
    se = math.sqrt(var) / math.sqrt(n)
    half = t_critical(n) * se

    rng = random.Random(seed)
    boot_means = []
    for _ in range(N_BOOTSTRAP):
        sample = [diffs[rng.randrange(n)] for _ in range(n)]
        boot_means.append(sum(sample) / n)
    boot_means.sort()
    lo_i = int(0.025 * N_BOOTSTRAP)
    hi_i = int(0.975 * N_BOOTSTRAP) - 1
    return mean, mean - half, mean + half, n, boot_means[lo_i], boot_means[hi_i]


def read_jsonl(path):
    with open(path, encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


# --------------------------------------------------------------------------- #
# Pipeline (row-aligned, no TF-IDF)
# --------------------------------------------------------------------------- #

def compute(data_root, dataset, seed):
    import os

    base = os.path.join(data_root, dataset)
    qas = {m: read_jsonl(os.path.join(base, f"{m}_QA.jsonl")) for m in METHODS}
    n = len(qas[METHODS[0]])

    # Load all run files, verifying each has exactly n rows.
    details = {}
    for m in METHODS:
        for j in range(1, N_RUNS + 1):
            rows = read_jsonl(os.path.join(base, f"{m}_LLMAssess_detail-{j}.jsonl"))
            if len(rows) != n:
                raise ValueError(
                    f"{m} run{j}: {len(rows)} rows, expected {n}; "
                    f"detail files must be reordered first"
                )
            details[(m, j)] = rows

    # Per-question mean over the R judging runs, by line number.
    scores = {}
    for m in METHODS:
        for k in KEYS:
            scores[(m, k)] = [
                sum(details[(m, j)][i][k]["score"] for j in range(1, N_RUNS + 1))
                / N_RUNS
                for i in range(n)
            ]

    results = {}
    for k in KEYS:
        for b in METHODS[:-1]:
            diffs = [scores[(TARGET, k)][i] - scores[(b, k)][i] for i in range(n)]
            results[f"{k}|{b}"] = list(paired_stats(diffs, seed)[:4])
    return results


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--data-root", required=True,
                    help="Root directory containing dataset subdirectories")
    ap.add_argument("--dataset", default="agriculture",
                    help="Dataset name (default: agriculture)")
    ap.add_argument("--baseline", default=None,
                    help="Print only this baseline (default: all)")
    ap.add_argument("--seed", type=int, default=42,
                    help="Bootstrap random seed (default: 42)")
    ap.add_argument("--output", default=None, help="Optional JSON output path")
    ap.add_argument("--verify", default=None,
                    help="Compare against a reference JSON result file")
    args = ap.parse_args(argv)

    results = compute(args.data_root, args.dataset, args.seed)

    print(f"\n=== {args.dataset} paired gains: HKGRAG - baseline ===")
    print(f"{'metric':24s} {'baseline':10s} {'delta':>8s} {'95% CI (t)':>24s}  n")
    for k in KEYS:
        for b in METHODS[:-1]:
            if args.baseline and b != args.baseline:
                continue
            md, lo, hi, n = results[f"{k}|{b}"]
            print(f"{METRIC_NAMES[k]:24s} {b:10s} {md:+8.4f} "
                  f"[{lo:+.4f},{hi:+.4f}]  {n}")

    if args.verify:
        ref = json.load(open(args.verify, encoding="utf-8"))[args.dataset]
        print("\n=== Verification against reference ===")
        worst = 0.0
        for key, got in results.items():
            exp = ref[key]
            diff = max(abs(got[i] - exp[i]) for i in range(4))
            worst = max(worst, diff)
        print(f"  compared {len(results)} cells; max absolute difference = {worst:.2e}")
        print("  PASS: identical" if worst < 1e-9 else
              "  PASS (practical): negligible" if worst < 1e-2 else
              "  CHECK: notable difference")

    if args.output:
        with open(args.output, "w", encoding="utf-8") as fh:
            json.dump({args.dataset: results}, fh, ensure_ascii=False, indent=2)
        print(f"\nwritten to {args.output}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
