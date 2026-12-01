#!/usr/bin/env python3
"""
Multi-Retailer Customer Review Sync (CellphoneS + FPT Shop) for AI Shopping Agent.

Extracts verified customer reviews embedded in SSR HTML of CellphoneS
(`productReviewsFirstPage`) and FPT Shop (`commentType: RATING`), anonymizes any
phone/email PII, filters out Q&A/spam noise, deduplicates idempotently against
`reviews`, and refreshes `products.avg_rating` / `products.review_count` so
`SummarizerService` automatically updates AI pros/cons summaries.

Usage:
  python scripts/sync_retailer_reviews.py --dry-run
  python scripts/sync_retailer_reviews.py --delay 0.25
"""

from __future__ import annotations

import argparse
import html as html_lib
import json
import os
import re
import time
import unicodedata
import urllib.request
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, List, Optional, Set, Tuple

import psycopg2

VN_TZ = timezone(timedelta(hours=7))

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    ),
    "Accept-Language": "vi-VN,vi;q=0.9,en-US;q=0.8",
}

NOISE_PHRASES = (
    "no xau",
    "gop dc k",
    "gop duoc khong",
    "tra gop",
    "con hang",
    "co hang",
    "co may nay",
    "khi nao ve",
    "khi nao co",
    "moi co hang",
    "cho hoi",
    "cho em hoi",
    "cho minh hoi",
    "gia bao nhieu",
    "bu bao nhieu",
    "bu tam bao nhieu",
    "len doi",
    "thu cu",
    "tam gia",
    "shop oi",
    "ad oi",
    "chi nhanh nao",
    "cua hang nao",
    "o dau vay",
    "bao hanh o dau",
    "tu van giup",
    "lien he zalo",
    "duoc tang kem",
    "co tang kem",
    "giam them khong",
    "co duoc giam",
)

QUESTION_REGEX = re.compile(
    r"(?:\?|\b(?:khong a|k a|vay a|ko a|k shop|khong shop|ko shop|nhiu shop|nhieu ad|khong ad|ko ad)\b)"
)


def load_env(env_path: str) -> Dict[str, str]:
    env: Dict[str, str] = {}
    if env_path and os.path.exists(env_path):
        with open(env_path, "r", encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                env[k.strip()] = v.strip().strip('"').strip("'")
    for k in ("DB_HOST", "DB_PORT", "DB_NAME", "DB_USER", "DB_PASSWORD"):
        if os.environ.get(k):
            env[k] = os.environ[k].strip()
    return env


def open_db_connection(env: Dict[str, str]):
    return psycopg2.connect(
        host=env["DB_HOST"],
        port=int(env.get("DB_PORT") or 5432),
        dbname=env["DB_NAME"],
        user=env["DB_USER"],
        password=env["DB_PASSWORD"],
        sslmode="require",
        connect_timeout=15,
    )


def fold_ascii(text: str) -> str:
    if not text:
        return ""
    s = unicodedata.normalize("NFKD", text)
    s = "".join(ch for ch in s if not unicodedata.combining(ch))
    return s.replace("đ", "d").replace("Đ", "D").lower().strip()


def normalize_content_key(text: str) -> str:
    s = re.sub(r"\s+", " ", (text or "").strip()).lower()
    return re.sub(r"(.)\1{2,}", r"\1\1", s)


def clean_content(raw_text: str) -> str:
    txt = html_lib.unescape(str(raw_text or ""))
    txt = re.sub(r"<[^>]+>", " ", txt)
    txt = re.sub(r"\s+", " ", txt).strip()
    return txt


def is_quality_review(content: str, is_purchased: Optional[bool] = None, require_purchased: bool = False) -> bool:
    if not content or len(content) < 15:
        return False
    words = [w for w in content.split(" ") if w]
    if len(words) < 4:
        return False
    if content.endswith("?") or "?" in content:
        return False
    folded = fold_ascii(content)
    if QUESTION_REGEX.search(folded):
        return False
    if any(phrase in folded for phrase in NOISE_PHRASES):
        return False
    if require_purchased and is_purchased is not True:
        return False
    if is_purchased is False and len(content) < 30:
        return False
    return True


def sanitize_reviewer_name(raw_name: Optional[str], retailer_label: str) -> str:
    fallback = f"Khách hàng {retailer_label}"
    if not raw_name:
        return fallback
    name = re.sub(r"\s+", " ", html_lib.unescape(str(raw_name))).strip()
    if not name or "@" in name or re.fullmatch(r"[x*\s._-]+", name.lower()):
        return fallback
    digits_only = re.sub(r"\D", "", name)
    if len(digits_only) >= 7:
        return fallback
    if len(name) > 80:
        name = name[:80].strip()
    return f"{name} ({retailer_label})"[:120]


def parse_created_at(raw_dt: Optional[str], default_dt: datetime) -> datetime:
    if not raw_dt:
        return default_dt
    try:
        iso = str(raw_dt).strip().replace("Z", "+00:00")
        dt = datetime.fromisoformat(iso)
        if dt.tzinfo is not None:
            dt = dt.astimezone(VN_TZ).replace(tzinfo=None)
        return dt
    except Exception:
        return default_dt


def extract_balanced_bracket(text: str, start_idx: int, open_ch: str, close_ch: str) -> Optional[str]:
    depth = 0
    in_str = False
    escaped = False
    for idx in range(start_idx, len(text)):
        ch = text[idx]
        if in_str:
            if escaped:
                escaped = False
            elif ch == "\\":
                escaped = True
            elif ch == '"':
                in_str = False
        else:
            if ch == '"':
                in_str = True
            elif ch == open_ch:
                depth += 1
            elif ch == close_ch:
                depth -= 1
                if depth == 0:
                    return text[start_idx : idx + 1]
    return None


def decode_next_f_chunks(page_html: str) -> str:
    """Unescape Next.js App Router `self.__next_f.push([1, "..."])` payloads into clean JSON text."""
    chunks: List[str] = []
    for raw in re.findall(r'self\.__next_f\.push\(\[1,"((?:[^"\\]|\\.)*)"\]\)', page_html, re.S):
        try:
            chunks.append(json.loads(f'"{raw}"'))
        except Exception:
            pass
    return "\n".join(chunks)


def parse_cps_reviews(page_html: str, default_dt: datetime) -> List[Dict[str, Any]]:
    results: List[Dict[str, Any]] = []
    seen_local: Set[str] = set()
    decoded = decode_next_f_chunks(page_html)
    search_space = decoded if '"productReviewsFirstPage"' in decoded else page_html

    for m in re.finditer(r'"productReviewsFirstPage"\s*:\s*\[', search_space):
        arr_start = search_space.find("[", m.start())
        raw_arr = extract_balanced_bracket(search_space, arr_start, "[", "]")
        if not raw_arr:
            continue
        try:
            items = json.loads(raw_arr)
        except Exception:
            continue
        if not isinstance(items, list):
            continue
        for item in items:
            if not isinstance(item, dict):
                continue
            if item.get("is_admin") is True:
                continue
            status = str(item.get("status") or "").lower()
            if status and status != "accepted":
                continue
            try:
                rating = int(item.get("rating_id") or 0)
            except Exception:
                rating = 0
            if not (1 <= rating <= 5):
                continue
            content = clean_content(item.get("content") or "")
            is_purchased = item.get("is_purchased")
            if not is_quality_review(content, is_purchased=is_purchased, require_purchased=True):
                continue
            norm_key = normalize_content_key(content)
            if norm_key in seen_local:
                continue
            seen_local.add(norm_key)
            cust = item.get("customer") or {}
            raw_author = cust.get("fullname") if isinstance(cust, dict) else None
            results.append(
                {
                    "reviewer_name": sanitize_reviewer_name(raw_author, "CellphoneS"),
                    "rating": rating,
                    "content": content,
                    "created_at": parse_created_at(item.get("created_at"), default_dt),
                }
            )
    return results


def parse_fpt_reviews(page_html: str, default_dt: datetime) -> List[Dict[str, Any]]:
    results: List[Dict[str, Any]] = []
    seen_local: Set[str] = set()
    decoded = decode_next_f_chunks(page_html)
    search_space = decoded if '"commentType"' in decoded else page_html

    for m in re.finditer(r'"commentType"\s*:\s*"RATING"', search_space):
        search_win_start = max(0, m.start() - 1500)
        segment = search_space[search_win_start : m.end() + 20]
        obj_matches = list(re.finditer(r'\{"id"\s*:', segment))
        if not obj_matches:
            continue
        obj_start = search_win_start + obj_matches[-1].start()
        raw_obj = extract_balanced_bracket(search_space, obj_start, "{", "}")
        if not raw_obj:
            continue
        try:
            obj_data = json.loads(raw_obj)
        except Exception:
            continue
        if not isinstance(obj_data, dict):
            continue
        if obj_data.get("isAdministrator") is True:
            continue
        try:
            rating = int(obj_data.get("score") or 0)
        except Exception:
            rating = 0
        if not (1 <= rating <= 5):
            continue
        content = clean_content(obj_data.get("content") or "")
        if not is_quality_review(content):
            continue
        norm_key = normalize_content_key(content)
        if norm_key in seen_local:
            continue
        seen_local.add(norm_key)
        results.append(
            {
                "reviewer_name": sanitize_reviewer_name(obj_data.get("fullName"), "FPT Shop"),
                "rating": rating,
                "content": content,
                "created_at": parse_created_at(obj_data.get("creationTime"), default_dt),
            }
        )
    return results


def fetch_html(url: str, timeout: int = 20) -> str:
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="ignore")


def recalculate_product_rating_stats(cur, product_id: int) -> Tuple[Optional[float], int]:
    cur.execute(
        """
        SELECT COUNT(*), AVG(rating)::numeric(4,2)
        FROM reviews
        WHERE product_id = %s AND is_active = TRUE AND is_spam = FALSE AND rating IS NOT NULL
        """,
        (product_id,),
    )
    cnt, avg_val = cur.fetchone()
    cnt_int = int(cnt or 0)
    avg_float = float(avg_val) if avg_val is not None and cnt_int > 0 else None
    cur.execute(
        """
        UPDATE products
        SET avg_rating = %s,
            review_count = %s,
            updated_at = CURRENT_TIMESTAMP
        WHERE id = %s
        """,
        (avg_float, cnt_int, product_id),
    )
    return avg_float, cnt_int


def run_sync(args: argparse.Namespace) -> None:
    env = load_env(args.env_file)
    conn = open_db_connection(env)
    cur = conn.cursor()
    now_naive = datetime.now(VN_TZ).replace(tzinfo=None)

    cur.execute(
        """
        SELECT o.product_id, p.name, o.retailer_code, o.product_url
        FROM product_offers o
        JOIN products p ON p.id = o.product_id
        WHERE p.is_active = TRUE
          AND o.is_active = TRUE
          AND o.retailer_code IN ('CELLPHONES', 'FPTSHOP')
          AND o.product_url IS NOT NULL
          AND TRIM(o.product_url) <> ''
        ORDER BY o.product_id ASC, o.id ASC
        """
    )
    targets = cur.fetchall()
    if args.limit and args.limit > 0:
        targets = targets[: args.limit]
    print(f"[Targets] Loaded {len(targets)} active CellphoneS/FPT Shop offers to scan for reviews.")

    # Load existing review contents per product for idempotent deduplication
    product_ids = sorted({r[0] for r in targets})
    existing_keys_by_product: Dict[int, Set[str]] = {pid: set() for pid in product_ids}
    if product_ids:
        cur.execute(
            """
            SELECT product_id, content
            FROM reviews
            WHERE product_id = ANY(%s)
            """,
            (product_ids,),
        )
        for pid, raw_content in cur.fetchall():
            existing_keys_by_product.setdefault(pid, set()).add(normalize_content_key(raw_content))

    scanned = 0
    failed = 0
    new_reviews_buffer: List[Tuple[int, str, str, int, str, datetime]] = []
    touched_products: Set[int] = set()

    for pid, pname, rcode, purl in targets:
        scanned += 1
        try:
            html_text = fetch_html(purl)
        except Exception as exc:
            failed += 1
            print(f"  [Warn] Fetch failed #{pid} ({rcode}): {exc}")
            time.sleep(args.delay)
            continue

        parsed = (
            parse_cps_reviews(html_text, now_naive)
            if rcode == "CELLPHONES"
            else parse_fpt_reviews(html_text, now_naive)
        )

        seen_for_prod = existing_keys_by_product.setdefault(pid, set())
        added_here = 0
        for rev in parsed:
            norm = normalize_content_key(rev["content"])
            if not norm or norm in seen_for_prod:
                continue
            seen_for_prod.add(norm)
            new_reviews_buffer.append(
                (pid, pname, rev["reviewer_name"], rev["rating"], rev["content"], rev["created_at"])
            )
            touched_products.add(pid)
            added_here += 1

        if added_here > 0:
            print(f"  + #{pid} [{rcode}] {pname[:55]} -> {added_here} new reviews")
        time.sleep(args.delay)

    print(f"\n=== REVIEW SYNC SUMMARY ({'DRY-RUN' if args.dry_run else 'LIVE'}) ===")
    print(f"Offers scanned: {scanned} | Fetch failures: {failed}")
    print(f"New quality reviews found: {len(new_reviews_buffer)} across {len(touched_products)} products")

    for pid, pname, rname, rating, content, _ in new_reviews_buffer[:30]:
        print(f"  Sample #{pid} [{rname} | {rating}*]: {content[:110]}")

    if args.dry_run:
        conn.rollback()
        write_step_summary(True, scanned, failed, len(new_reviews_buffer), len(touched_products))
        cur.close()
        conn.close()
        print("[DRY-RUN COMPLETE] Zero database mutations were committed.")
        return

    inserted = 0
    for pid, _, rname, rating, content, created_dt in new_reviews_buffer:
        cur.execute(
            """
            INSERT INTO reviews (
                product_id, user_id, reviewer_name, rating, content,
                is_spam, is_active, created_at, updated_at
            )
            VALUES (%s, NULL, %s, %s, %s, FALSE, TRUE, %s, %s)
            """,
            (pid, rname, rating, content, created_dt, now_naive),
        )
        inserted += 1

    for pid in sorted(touched_products):
        recalculate_product_rating_stats(cur, pid)

    conn.commit()
    write_step_summary(False, scanned, failed, inserted, len(touched_products))
    cur.close()
    conn.close()
    print(f"Inserted {inserted} reviews and recalculated ratings for {len(touched_products)} products.")


def write_step_summary(dry_run: bool, scanned: int, failed: int, count: int, products_cnt: int) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary_path:
        return
    try:
        mode = "DRY-RUN" if dry_run else "LIVE"
        with open(summary_path, "a", encoding="utf-8") as sf:
            sf.write(f"### Multi-Retailer Review Sync ({mode})\n\n")
            sf.write(f"- **Offers scanned:** {scanned} (failed: {failed})\n")
            sf.write(
                f"- **{'Would insert' if dry_run else 'Inserted'} quality reviews:** "
                f"{count} across {products_cnt} products\n\n"
            )
    except Exception as exc:
        print(f"[Warn] Unable to write GITHUB_STEP_SUMMARY: {exc}")


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Sync CellphoneS & FPT Shop reviews into PostgreSQL")
    p.add_argument("--env-file", default=os.path.join(os.path.dirname(os.path.dirname(__file__)), ".env"))
    p.add_argument("--dry-run", action="store_true", help="Preview extracted reviews without DB writes")
    p.add_argument("--limit", type=int, default=0, help="Max offers to scan (0 = all)")
    p.add_argument("--delay", type=float, default=0.25, help="Polite delay between requests")
    return p.parse_args()


if __name__ == "__main__":
    run_sync(parse_args())
