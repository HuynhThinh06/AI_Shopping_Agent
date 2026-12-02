#!/usr/bin/env python3
"""
Seed 31 Ground Truth benchmark queries into Neon PostgreSQL (`ground_truth_labels`)
and export the consolidated dataset to `ground_truth_full.csv`.

Combines:
- 18 labeled queries (469 rows) from `ground_truth_20.csv`
- 13 additional benchmark test queries (`is_test_query = true`, IDs 21..27, 29..34)
  labeled deterministically against the Neon `products` catalog.

Usage:
    python scripts/seed_ground_truth.py [--dry-run] [--reset]
"""

from __future__ import annotations

import argparse
import csv
import json
import os
import re
import sys
from pathlib import Path
from typing import Callable, Dict, List, Optional, Set, Tuple

import psycopg2
from psycopg2.extras import execute_values

ROOT_DIR = Path(__file__).resolve().parent.parent
ENV_PATH = ROOT_DIR / ".env"
INPUT_CSV_PATH = ROOT_DIR / "ground_truth_20.csv"
OUTPUT_CSV_PATH = ROOT_DIR / "ground_truth_full.csv"

EXTRA_TEST_QUERY_IDS: Tuple[int, ...] = (21, 22, 23, 24, 25, 26, 27, 29, 30, 31, 32, 33, 34)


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


def to_float(val) -> Optional[float]:
    if val is None or isinstance(val, bool):
        return None
    try:
        return float(val)
    except (TypeError, ValueError):
        return None


def build_extra_rules() -> Dict[int, Tuple[str, str, Callable[[dict], bool]]]:
    """
    Deterministic relevance rules for the 13 extra benchmark test queries (IDs 21..27, 29..34).
    Each entry maps test query ID -> (code, human_rule_note, predicate(product_dict)).
    """
    def has_discrete_gpu(p: dict) -> bool:
        specs = p["specs"] or {}
        blob = f"{specs.get('vga', '')} {p['name']}".lower()
        return any(k in blob for k in ("rtx", "gtx", "radeon rx", "card rời", "intel arc"))

    def is_brand_or_name(p: dict, *keywords: str) -> bool:
        blob = f"{p.get('brand') or ''} {p['name']}".lower()
        return any(k in blob for k in keywords)

    return {
        21: (
            "Q21",
            "rule:category=laptop,ram>=16,discrete_gpu",
            lambda p: p["category_id"] == 2
            and (to_float(p["specs"].get("ram")) or 0) >= 16
            and has_discrete_gpu(p),
        ),
        22: (
            "Q22",
            "rule:category=phone,price=[6M..15M],ram>=8",
            lambda p: p["category_id"] == 3
            and 6_000_000 <= p["price"] <= 15_000_000
            and (to_float(p["specs"].get("ram")) or 0) >= 8,
        ),
        23: (
            "Q23",
            "rule:category=laptop,price<=20M,ram>=16",
            lambda p: p["category_id"] == 2
            and p["price"] <= 20_000_000
            and (to_float(p["specs"].get("ram")) or 0) >= 16,
        ),
        24: (
            "Q24",
            "rule:category=phone,price<=8M,battery>=5000",
            lambda p: p["category_id"] == 3
            and p["price"] <= 8_000_000
            and (to_float(p["specs"].get("battery")) or 0) >= 5000,
        ),
        25: (
            "Q25",
            "rule:category=laptop,price<=22M,weight<=1.65kg",
            lambda p: p["category_id"] == 2
            and p["price"] <= 22_000_000
            and (to_float(p["specs"].get("weight")) is not None)
            and to_float(p["specs"].get("weight")) <= 1.65,
        ),
        26: (
            "Q26",
            "rule:category=phone,brand in {Samsung,Apple/iPhone},price<=22M",
            lambda p: p["category_id"] == 3
            and p["price"] <= 22_000_000
            and is_brand_or_name(p, "samsung", "iphone", "apple"),
        ),
        27: (
            "Q27",
            "rule:category=laptop,price in [12.5M..16.5M]",
            lambda p: p["category_id"] == 2 and 12_500_000 <= p["price"] <= 16_500_000,
        ),
        29: (
            "Q29",
            "rule:category=phone,price<=8M,ram>=8,battery>=5000",
            lambda p: p["category_id"] == 3
            and p["price"] <= 8_000_000
            and (to_float(p["specs"].get("ram")) or 0) >= 8
            and (to_float(p["specs"].get("battery")) or 0) >= 5000,
        ),
        30: (
            "Q30",
            "rule:category=laptop",
            lambda p: p["category_id"] == 2,
        ),
        31: (
            "Q31",
            "rule:category=laptop,price<=25M,ram>=16,weight<=1.8kg(or null)",
            lambda p: p["category_id"] == 2
            and p["price"] <= 25_000_000
            and (to_float(p["specs"].get("ram")) or 0) >= 16
            and (
                to_float(p["specs"].get("weight")) is None
                or to_float(p["specs"].get("weight")) <= 1.8
            ),
        ),
        32: (
            "Q32",
            "rule:category=phone,price in [6.5M..8.5M]",
            lambda p: p["category_id"] == 3 and 6_500_000 <= p["price"] <= 8_500_000,
        ),
        33: (
            "Q33",
            "rule:category=laptop,brand!=Acer,price<=20M",
            lambda p: p["category_id"] == 2
            and p["price"] <= 20_000_000
            and not is_brand_or_name(p, "acer"),
        ),
        34: (
            "Q34",
            "rule:category in {laptop,phone},price<=5M",
            lambda p: p["category_id"] in (2, 3) and p["price"] <= 5_000_000,
        ),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Seed 31 Ground Truth queries to Neon DB.")
    parser.add_argument("--dry-run", action="store_true", help="Compute and summarize without writing DB or CSV.")
    parser.add_argument("--reset", action="store_true", help="Delete all existing ground_truth_labels before seeding.")
    args = parser.parse_args()

    if not INPUT_CSV_PATH.exists():
        print(f"ERROR: Missing input CSV at {INPUT_CSV_PATH}", file=sys.stderr)
        return 1

    conn = get_db_connection()
    try:
        cur = conn.cursor()

        # 1. Load canonical test queries from search_queries
        cur.execute(
            """
            SELECT id, query_text
            FROM search_queries
            WHERE is_test_query = true
            ORDER BY id
            """
        )
        test_queries_by_norm: Dict[str, Tuple[int, str]] = {}
        test_queries_by_id: Dict[int, str] = {}
        for qid, qtext in cur.fetchall():
            test_queries_by_id[int(qid)] = qtext
            nk = normalize_query_key(qtext)
            if nk not in test_queries_by_norm:
                test_queries_by_norm[nk] = (int(qid), qtext)

        # 2. Load products catalog
        cur.execute(
            """
            SELECT id, name, brand, category_id, price, specs, is_active
            FROM products
            ORDER BY id
            """
        )
        products: Dict[int, dict] = {}
        for pid, name, brand, category_id, price, specs, is_active in cur.fetchall():
            products[int(pid)] = {
                "id": int(pid),
                "name": name,
                "brand": brand,
                "category_id": int(category_id) if category_id is not None else None,
                "price": int(price) if price is not None else 0,
                "specs": specs or {},
                "is_active": bool(is_active),
            }

        # 3. Load 18 base queries from ground_truth_20.csv
        combined_rows: List[dict] = []
        seen_pairs: Set[Tuple[int, int]] = set()
        csv_query_ids: Set[int] = set()

        with INPUT_CSV_PATH.open("r", encoding="utf-8") as fh:
            for row in csv.DictReader(fh):
                if row.get("is_relevant", "").strip().upper() != "TRUE":
                    continue
                nk = normalize_query_key(row["query_text"])
                if nk not in test_queries_by_norm:
                    raise RuntimeError(f"CSV query not found in search_queries(is_test_query=true): {row['query_text']!r}")
                db_qid, canonical_text = test_queries_by_norm[nk]
                pid = int(row["product_id"])
                if pid not in products:
                    print(f"WARNING: Skipping missing product_id={pid} for query_id={db_qid}")
                    continue
                pair = (db_qid, pid)
                if pair in seen_pairs:
                    continue
                seen_pairs.add(pair)
                csv_query_ids.add(db_qid)
                combined_rows.append(
                    {
                        "db_query_id": db_qid,
                        "query_code": row["query_id"].strip(),
                        "query_text": canonical_text,
                        "product_id": pid,
                        "product_name": row.get("product_name") or products[pid]["name"],
                        "product_price": row.get("product_price") or str(products[pid]["price"]),
                        "product_specs": row.get("product_specs") or json.dumps(products[pid]["specs"], ensure_ascii=False),
                        "violates_hard_constraint": row.get("violates_hard_constraint", ""),
                        "is_relevant": "TRUE",
                        "notes": row.get("notes", ""),
                    }
                )

        # 4. Generate deterministic labels for the 13 extra test queries
        extra_rules = build_extra_rules()
        extra_query_counts: List[Tuple[int, str, int]] = []
        for db_qid in EXTRA_TEST_QUERY_IDS:
            if db_qid not in test_queries_by_id:
                raise RuntimeError(f"Expected test query id={db_qid} missing in search_queries")
            if db_qid in csv_query_ids:
                raise RuntimeError(f"Test query id={db_qid} overlaps with CSV queries")
            qtext = test_queries_by_id[db_qid]
            code, note, predicate = extra_rules[db_qid]
            matched_cnt = 0
            for pid, prod in products.items():
                if predicate(prod):
                    pair = (db_qid, pid)
                    if pair in seen_pairs:
                        continue
                    seen_pairs.add(pair)
                    matched_cnt += 1
                    combined_rows.append(
                        {
                            "db_query_id": db_qid,
                            "query_code": code,
                            "query_text": qtext,
                            "product_id": pid,
                            "product_name": prod["name"],
                            "product_price": str(prod["price"]),
                            "product_specs": json.dumps(prod["specs"], ensure_ascii=False),
                            "violates_hard_constraint": "",
                            "is_relevant": "TRUE",
                            "notes": note,
                        }
                    )
            extra_query_counts.append((db_qid, qtext, matched_cnt))

        distinct_queries = sorted({r["db_query_id"] for r in combined_rows})
        print(f"Prepared {len(combined_rows)} Ground Truth rows across {len(distinct_queries)} queries:")
        print(f"  - CSV base queries : {len(csv_query_ids)}")
        print(f"  - Extra rule queries: {len(extra_query_counts)}")
        for db_qid, qtext, cnt in extra_query_counts:
            print(f"      Q{db_qid}: {cnt:3d} labels | {qtext}")

        if args.dry_run:
            print("DRY RUN: No database or CSV modifications performed.")
            return 0

        if args.reset:
            cur.execute("DELETE FROM ground_truth_labels")
            print("Cleared existing ground_truth_labels rows (--reset).")

        values = [(r["db_query_id"], r["product_id"], True) for r in combined_rows]
        execute_values(
            cur,
            """
            INSERT INTO ground_truth_labels (query_id, product_id, is_relevant)
            VALUES %s
            ON CONFLICT (query_id, product_id)
            DO UPDATE SET is_relevant = EXCLUDED.is_relevant
            """,
            values,
        )
        conn.commit()

        cur.execute("SELECT COUNT(*), COUNT(DISTINCT query_id) FROM ground_truth_labels WHERE is_relevant = true")
        db_total, db_queries = cur.fetchone()
        print(f"Neon DB ground_truth_labels updated: {db_total} relevant rows across {db_queries} queries.")

        # Export ground_truth_full.csv
        with OUTPUT_CSV_PATH.open("w", encoding="utf-8", newline="") as fh:
            writer = csv.writer(fh)
            writer.writerow(
                [
                    "STT",
                    "query_id",
                    "query_text",
                    "product_id",
                    "product_name",
                    "product_price",
                    "product_specs",
                    "violates_hard_constraint",
                    "is_relevant",
                    "notes",
                ]
            )
            for idx, r in enumerate(combined_rows, start=1):
                writer.writerow(
                    [
                        idx,
                        r["query_code"],
                        r["query_text"],
                        r["product_id"],
                        r["product_name"],
                        r["product_price"],
                        r["product_specs"],
                        r["violates_hard_constraint"],
                        r["is_relevant"],
                        r["notes"],
                    ]
                )
        print(f"Exported consolidated dataset to {OUTPUT_CSV_PATH}")
        return 0
    finally:
        conn.close()


if __name__ == "__main__":
    raise SystemExit(main())
