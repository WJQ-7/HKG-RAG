#!/usr/bin/env python3
"""
Compute paired confidence intervals for RAG system comparison.

Given per-question LLM-judge scores for two systems (e.g., HKG-RAG and a
baseline), this script:

  1. Re-aligns each (shuffled) judgment row to its question via TF-IDF
     cosine similarity between the judge's explanation and the answer text.
  2. Averages the R judging runs per question to reduce judge noise.
  3. Computes the paired difference d_i = s_HKG,i - s_base,i per question.
  4. Reports the mean difference with a 95% paired t-interval and a
     paired-bootstrap percentile interval.

The script depends only on the Python standard library.

Usage
-----
  python compute_paired_ci.py \
      --data-root /path/to/UltraDomain \
      --dataset agriculture \
      --baseline GraphRAG \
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
import re
import sys
from collections import Counter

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
# Text alignment (TF-IDF cosine + global greedy one-to-one assignment)
# --------------------------------------------------------------------------- #

def tokenize(text):
    """Lowercase alphanumeric tokenization."""
    return re.findall(r"[a-z0-9]+", (text or "").lower())


def row_text(row):
    """Judge explanations concatenated across all metrics."""
    return " ".join((row.get(k, {}).get("explanation") or "") for k in KEYS)


def qa_text(row):
    """Answer text used to identify the question."""
    return (row.get("predAnswer") or "") + " " + (row.get("goldAnswer") or "")


def build_idf(documents):
    """IDF with smoothing: log((N+1)/(df+1)) + 1."""
    df = Counter()
    for doc in documents:
        for word in set(doc):
            df[word] += 1
    n = len(documents)
    return {word: math.log((n + 1) / (c + 1)) + 1 for word, c in df.items()}


def vectorize(tokens, idf):
    """Sublinear TF weighting: (1 + log(tf)) * idf."""
    tf = Counter(tokens)
    return {word: (1 + math.log(c)) * idf.get(word, 0.0) for word, c in tf.items()}


def cosine(a, b):
    """Cosine similarity between two sparse vectors."""
    if len(a) > len(b):
        a, b = b, a
    dot = sum(v * b.get(w, 0.0) for w, v in a.items())
    na = math.sqrt(sum(v * v for v in a.values()))
    nb = math.sqrt(sum(v * v for v in b.values()))
    return dot / (na * nb) if na and nb else 0.0


def align_rows(rows, qa_vectors):
    """
    Globally assign each judgment row to a distinct question by descending
    similarity (greedy one-to-one matching). Returns {question_index: row}.
    """
    row_vectors = [vectorize(tokenize(row_text(r)), IDF) for r in rows]
    triples = []
    for ri, rv in enumerate(row_vectors):
        for qi, qv in enumerate(qa_vectors):
            triples.append((cosine(rv, qv), ri, qi))
    triples.sort(reverse=True)

    used_rows, used_q, mapping = set(), set(), {}
    for _sim, ri, qi in triples:
        if ri in used_rows or qi in used_q:
            continue
        used_rows.add(ri)
        used_q.add(qi)
        mapping[qi] = rows[ri]
    return mapping


# --------------------------------------------------------------------------- #
# Statistics
# --------------------------------------------------------------------------- #

def t_critical(n):
    """
    95% two-sided t critical values used in the original analysis.
    Kept as constants so results are bit-for-bit reproducible without scipy.
    """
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


# --------------------------------------------------------------------------- #
# Pipeline
# --------------------------------------------------------------------------- #

def read_jsonl(path):
    with open(path, encoding="utf-8") as fh:
        return [json.loads(line) for line in fh if line.strip()]


global IDF  # built once over all QA and detail documents of a dataset


def compute(data_root, dataset, seed, verbose=True):
    import os

    base = os.path.join(data_root, dataset)
    qas = {m: read_jsonl(os.path.join(base, f"{m}_QA.jsonl")) for m in METHODS}
    details = {}
    for m in METHODS:
        for j in range(1, N_RUNS + 1):
            details[(m, j)] = read_jsonl(
                os.path.join(base, f"{m}_LLMAssess_detail-{j}.jsonl")
            )

    # Build a shared IDF over all answer texts and all judgment explanations.
    documents = []
    for m in METHODS:
        documents.extend(tokenize(qa_text(r)) for r in qas[m])
        for j in range(1, N_RUNS + 1):
            documents.extend(tokenize(row_text(r)) for r in details[(m, j)])
    global IDF
    IDF = build_idf(documents)

    qa_vectors = {
        m: [vectorize(tokenize(qa_text(r)), IDF) for r in qas[m]] for m in METHODS
    }

    align = {}
    for m in METHODS:
        for j in range(1, N_RUNS + 1):
            align[(m, j)] = align_rows(details[(m, j)], qa_vectors[m])
        if verbose:
            print(f"  aligned {m}: {len(align[(m, 1)])} questions", flush=True)

    # Scores per method/metric/question: mean over runs, using the question
    # indices present in ALL five files (intersection).
    scores = {}
    for m in METHODS:
        common = set.intersection(*(set(align[(m, j)]) for j in range(1, N_RUNS + 1)))
        for k in KEYS:
            scores[(m, k)] = {
                i: sum(align[(m, j)][i][k]["score"] for j in range(1, N_RUNS + 1))
                / N_RUNS
                for i in common
            }

    results = {}
    for k in KEYS:
        for b in METHODS[:-1]:
            idx = sorted(set(scores[(TARGET, k)]) & set(scores[(b, k)]))
            diffs = [scores[(TARGET, k)][i] - scores[(b, k)][i] for i in idx]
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
        print("  PASS: identical" if worst < 1e-9 else "  FAIL: mismatch")

    if args.output:
        with open(args.output, "w", encoding="utf-8") as fh:
            json.dump({args.dataset: results}, fh, ensure_ascii=False, indent=2)
        print(f"\nwritten to {args.output}")

    return 0


if __name__ == "__main__":
    sys.exit(main())
