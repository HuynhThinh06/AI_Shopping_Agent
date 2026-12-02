#!/usr/bin/env python3
"""
Evaluate Search Engine Precision@K, Recall@K, and Macro F1-Score against Neon `ground_truth_labels`.

Modes:
  --db-only (default): Evaluate using latest stored `search_results` per Ground Truth query in Neon.
  --api-url <url>    : Call live backend `POST /api/search` for every Ground Truth query
                       (respecting rate limit via `--delay`) and compute metrics on live responses.

Usage:
    python scripts/evaluate_search.py --db-only
    python scripts/evaluate_search.py --api-url http://localhost:8080 --delay 4.5 --top-k 20
"""

from __future__ import annotations

import argparse
import json
import os
import re
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Dict, List, Optional, Set, Tuple

import psycopg2

ROOT_DIR = Path(__file__).resolve().parent.parent
ENV_PATH = ROOT_DIR / ".env"

BASELINE_PRECISION = 41.94
BASELINE_RECALL = 39.20
BASELINE_MACRO_F1 = 0.3252


def load_env(env_path: Path) -> None:
    if not env_path.exists():
        return
    with env_path.open("r", encoding="utf-8") as fh:
        for raw_line in fh:
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, val = line.split("=", 1)
            key = key.strip()
            val = val.strip().strip('"').strip("'")
            if key and key not in os.environ:
                os.environ[key] = val


def get_db_connection():
    load_env(ENV_PATH)
    host = os.getenv("DB_HOST")
    port = os.getenv("DB_PORT", "5432")
    dbname = os.getenv("DB_NAME")
    user = os.getenv("DB_USER")
    password = os.getenv("DB_PASSWORD")
    if not all([host, dbname, user, password]):
        raise RuntimeError("Missing DB_HOST / DB_NAME / DB_USER / DB_PASSWORD in .env or environment.")
    return psycopg2.connect(
        host=host,
        port=port,
        dbname=dbname,
        user=user,
        password=password,
        sslmode="require",
    )


def normalize_query_key(text: Optional[str]) -> str:
    if not text:
        return ""
    cleaned = re.sub(r"[^\w\s]", " ", text.lower(), flags=re.UNICODE)
    return re.sub(r"\s+", " ", cleaned).strip()


def call_live_search(api_url: str, query_text: str, top_k: int) -> Tuple[Optional[int], List[int]]:
    base = api_url.rstrip("/")
    endpoint = f"{base}/search" if base.endswith("/api") else f"{base}/api/search"
    payload = json.dumps({"queryText": query_text, "topK": top_k}).encode("utf-8")
    hostname = (urllib.parse.urlparse(endpoint).hostname or "").lower()
    is_loopback = hostname in ("localhost", "127.0.0.1", "::1")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({})) if is_loopback else None

    data = None
    max_attempts = 3
    for attempt in range(1, max_attempts + 1):
        req = urllib.request.Request(
            endpoint,
            data=payload,
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        try:
            ctx = opener.open(req, timeout=60) if opener else urllib.request.urlopen(req, timeout=60)
            with ctx as resp:
                data = json.loads(resp.read().decode("utf-8"))
            break
        except urllib.error.HTTPError as exc:
            if (exc.code == 429 or exc.code >= 500) and attempt < max_attempts:
                retry_after = exc.headers.get("Retry-After") if exc.headers else None
                try:
                    wait_sec = float(retry_after) if retry_after is not None else 15.0
                except ValueError:
                    wait_sec = 15.0
                print(
                    f"[RETRY {attempt}/{max_attempts - 1}] HTTP {exc.code} for {query_text!r}; waiting {wait_sec:.1f}s...",
                    file=sys.stderr,
                    flush=True,
                )
                time.sleep(wait_sec)
                continue
            raise

    qid = (data or {}).get("queryId")
    product_ids: List[int] = []
    for item in (data or {}).get("results") or []:
        if isinstance(item, dict):
            pid = item.get("productId") or item.get("id") or (item.get("product") or {}).get("id")
            if pid is not None:
                product_ids.append(int(pid))
    return (int(qid) if qid is not None else None), product_ids[:top_k]


def main() -> int:
    parser = argparse.ArgumentParser(description="Evaluate search ranking metrics from Neon ground_truth_labels.")
    parser.add_argument("--db-only", action="store_true", help="Evaluate latest stored search_results in Neon DB (default).")
    parser.add_argument("--api-url", type=str, default=None, help="Live backend base URL (e.g. http://localhost:8080).")
    parser.add_argument("--delay", type=float, default=4.5, help="Delay seconds between live API calls (default: 4.5).")
    parser.add_argument("--top-k", type=int, default=20, help="Cutoff K for Precision@K / Recall@K (default: 20).")
    args = parser.parse_args()

    use_api = bool(args.api_url)
    top_k = max(1, args.top_k)

    conn = get_db_connection()
    try:
        cur = conn.cursor()

        # 1. Load Ground Truth from Neon
        cur.execute(
            """
            SELECT gt.query_id, sq.query_text, gt.product_id
            FROM ground_truth_labels gt
            JOIN search_queries sq ON sq.id = gt.query_id
            WHERE gt.is_relevant = true
            ORDER BY gt.query_id, gt.product_id
            """
        )
        gt_by_qid: Dict[int, Set[int]] = {}
        qtext_by_qid: Dict[int, str] = {}
        for qid, qtext, pid in cur.fetchall():
            qid_int = int(qid)
            qtext_by_qid[qid_int] = qtext
            gt_by_qid.setdefault(qid_int, set()).add(int(pid))

        if not gt_by_qid:
            print("ERROR: No relevant rows found in ground_truth_labels. Run scripts/seed_ground_truth.py first.", file=sys.stderr)
            return 1

        # 2. Gather runs either via live API or latest DB search_results
        latest_db_runs: Dict[str, Tuple[int, List[int]]] = {}
        if not use_api:
            cur.execute(
                """
                SELECT sq.id, sq.query_text, ARRAY_AGG(sr.product_id ORDER BY sr.rank_position)
                FROM search_queries sq
                JOIN search_results sr ON sr.query_id = sq.id
                GROUP BY sq.id, sq.query_text
                ORDER BY sq.id DESC
                """
            )
            for sid, stext, pids in cur.fetchall():
                nk = normalize_query_key(stext)
                if nk not in latest_db_runs:
                    latest_db_runs[nk] = (int(sid), [int(p) for p in pids[:top_k]])

        total_gt_labels = sum(len(s) for s in gt_by_qid.values())
        precisions: List[float] = []
        recalls: List[float] = []
        f1s: List[float] = []
        evaluated_queries = 0

        print(f"=== Search Ground Truth Evaluation (@K={top_k}, mode={'LIVE_API' if use_api else 'DB_ONLY'}) ===")
        print(f"{'QID':>4} | {'RunID':>6} | {'Ret':>3} | {'GT':>3} | {'TP':>3} | {'P@K':>7} | {'R@K':>7} | {'F1':>6} | Query")
        print("-" * 105)

        sorted_qids = sorted(gt_by_qid.keys())
        for idx, qid in enumerate(sorted_qids):
            qtext = qtext_by_qid[qid]
            gt_set = gt_by_qid[qid]
            run_id: Optional[int] = None
            retrieved: List[int] = []

            if use_api:
                try:
                    run_id, retrieved = call_live_search(args.api_url, qtext, top_k)
                except urllib.error.URLError as exc:
                    print(f"ERROR calling API for Q{qid} ({qtext!r}): {exc}", file=sys.stderr)
                    return 1
                if idx < len(sorted_qids) - 1 and args.delay > 0:
                    time.sleep(args.delay)
            else:
                nk = normalize_query_key(qtext)
                if nk in latest_db_runs:
                    run_id, retrieved = latest_db_runs[nk]

            if retrieved:
                evaluated_queries += 1

            tp = len(set(retrieved) & gt_set)
            p = (tp / len(retrieved)) if retrieved else 0.0
            r = (tp / len(gt_set)) if gt_set else 0.0
            f1 = (2.0 * p * r / (p + r)) if (p + r) > 0 else 0.0
            precisions.append(p)
            recalls.append(r)
            f1s.append(f1)

            run_str = str(run_id) if run_id is not None else "-"
            print(
                f"Q{qid:<3} | {run_str:>6} | {len(retrieved):>3} | {len(gt_set):>3} | {tp:>3} | "
                f"{p * 100:>6.2f}% | {r * 100:>6.2f}% | {f1:>6.4f} | {qtext[:44]}",
                flush=True,
            )

        n_q = len(sorted_qids)
        macro_p = (sum(precisions) / n_q) * 100.0
        macro_r = (sum(recalls) / n_q) * 100.0
        macro_f1 = sum(f1s) / n_q
        p_gain_pct = ((macro_p - BASELINE_PRECISION) / BASELINE_PRECISION) * 100.0
        f1_gain_pct = ((macro_f1 - BASELINE_MACRO_F1) / BASELINE_MACRO_F1) * 100.0

        print("-" * 105)
        print(f"Total Ground Truth Queries : {n_q} (Evaluated with runs: {evaluated_queries}/{n_q})")
        print(f"Total Relevant Labels      : {total_gt_labels}")
        print(f"Live Precision@{top_k:<2}         : {macro_p:.2f}% (vs Baseline {BASELINE_PRECISION:.2f}% -> {p_gain_pct:+.2f}%)")
        print(f"Live Recall@{top_k:<2}            : {macro_r:.2f}% (vs Baseline {BASELINE_RECALL:.2f}%)")
        print(f"Live Macro F1-Score        : {macro_f1:.4f} (vs Baseline {BASELINE_MACRO_F1:.4f} -> {f1_gain_pct:+.2f}%)")

        # 3. Inspect LLM latency stats from Neon
        cur.execute(
            """
            SELECT LOWER(request_type), COUNT(*), ROUND(AVG(latency_ms))::bigint
            FROM llm_request_logs
            WHERE status IN ('success', 'retried') AND latency_ms IS NOT NULL
            GROUP BY LOWER(request_type)
            ORDER BY LOWER(request_type)
            """
        )
        print("\n=== Neon LLM Latency Breakdown (status IN 'success', 'retried') ===")
        for rtype, cnt, avg_ms in cur.fetchall():
            print(f"  {rtype:<20}: {avg_ms:>5} ms avg ({cnt} calls)")

        return 0
    finally:
        conn.close()


if __name__ == "__main__":
    raise SystemExit(main())
