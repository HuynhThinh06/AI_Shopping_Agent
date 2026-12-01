#!/usr/bin/env python3
"""Idempotent repair script for FPT Shop variant-mismatched offers in Neon PostgreSQL.

Repairs:
1. Targeted fixes (#354 -> #247 iPhone 16e 128GB merge, #361 iPhone 15 Pro -> 1TB).
2. General audit across all active FPT Shop offers:
   - Pins ?sku= URLs for matched multi-variant pages (e.g. #232 Galaxy S26 12GB/256GB)
     and re-syncs exact promo + original price.
   - Deactivates cross-storage mismatched FPT offers (e.g. #313, #326 64GB vs 128GB).
   - Recomputes best active price & today's product_price_history for affected products.

Usage:
  python scripts/fix_fpt_variant_offers.py --dry-run
  python scripts/fix_fpt_variant_offers.py
"""

from __future__ import annotations

import argparse
import gzip
import os
import sys
import time
import urllib.request
from datetime import datetime
from pathlib import Path
from typing import Any, Optional

import psycopg2

SCRIPT_DIR = Path(__file__).resolve().parent
ROOT_DIR = SCRIPT_DIR.parent
if str(SCRIPT_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPT_DIR))

from local_daily_price_sync import (  # noqa: E402
    ENV_FILE,
    USER_AGENT,
    VN_TZ,
    build_variant_hint,
    fetch_retail_price,
    load_env,
    normalize_original_price,
    resolve_fpt_variant,
)


def fetch_html(url: str, timeout: float) -> str:
    req = urllib.request.Request(
        url.strip(),
        method="GET",
        headers={
            "User-Agent": USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
            "Accept-Encoding": "gzip",
            "Cache-Control": "no-cache",
        },
    )
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read(4 * 1024 * 1024)
        encoding = (resp.headers.get("Content-Encoding") or "").lower()
        if "gzip" in encoding:
            raw = gzip.decompress(raw)
        return raw.decode("utf-8", errors="replace")


def build_pinned_fpt_url(base_url: str, slug: Optional[str], sku_code: Optional[str]) -> str:
    clean_slug = (slug or "").strip().lstrip("/")
    if clean_slug.startswith("http://") or clean_slug.startswith("https://"):
        url = clean_slug
    elif clean_slug:
        url = f"https://fptshop.com.vn/{clean_slug}"
    else:
        url = base_url.strip()
    if sku_code and "sku=" not in url:
        sep = "&" if "?" in url else "?"
        url = f"{url}{sep}sku={sku_code}"
    return url.strip()


def check_url_collision(cur, candidate_url: str, current_offer_id: int) -> Optional[tuple[int, int]]:
    cur.execute(
        "SELECT id, product_id FROM product_offers WHERE product_url = %s AND id <> %s",
        (candidate_url, current_offer_id),
    )
    row = cur.fetchone()
    return (int(row[0]), int(row[1])) if row else None


def recompute_best_offer(cur, product_id: int, snap_time: datetime) -> Optional[tuple[int, Optional[int], str, str]]:
    cur.execute(
        """
        SELECT price, original_price, product_url, retailer_name, in_stock
        FROM product_offers
        WHERE product_id = %s AND is_active = TRUE
        ORDER BY in_stock DESC, price ASC, id ASC
        LIMIT 1
        """,
        (product_id,),
    )
    best = cur.fetchone()
    if best is None:
        return None
    b_price, b_orig, b_url, b_rname, _ = best
    b_price_int = int(b_price)
    b_orig_norm = normalize_original_price(b_price_int, int(b_orig) if b_orig is not None else None)
    cur.execute(
        """
        UPDATE products
        SET price = %s,
            original_price = %s,
            product_url = %s,
            price_updated_at = %s,
            is_active = TRUE,
            updated_at = %s
        WHERE id = %s
        """,
        (b_price_int, b_orig_norm, b_url, snap_time, snap_time, product_id),
    )
    today_vn = snap_time.date()
    cur.execute(
        """
        INSERT INTO product_price_history
            (product_id, recorded_date, price, original_price, source, note, recorded_at)
        VALUES (%s, %s, %s, %s, 'AUTO_SYNC', %s, %s)
        ON CONFLICT (product_id, recorded_date) DO UPDATE
        SET price = EXCLUDED.price,
            original_price = EXCLUDED.original_price,
            source = EXCLUDED.source,
            note = EXCLUDED.note,
            recorded_at = EXCLUDED.recorded_at
        """,
        (product_id, today_vn, b_price_int, b_orig_norm, f"Giá tốt nhất ({b_rname})"[:255], snap_time),
    )
    return (b_price_int, b_orig_norm, b_rname, b_url)


def resolve_env() -> dict[str, str]:
    env = load_env(ENV_FILE) if ENV_FILE.is_file() else {}
    for k in ("DB_HOST", "DB_PORT", "DB_NAME", "DB_USER", "DB_PASSWORD"):
        if os.environ.get(k):
            env[k] = os.environ[k].strip()
    return env


def main() -> int:
    parser = argparse.ArgumentParser(description="Fix FPT Shop variant-mismatched product_offers in Neon DB.")
    parser.add_argument("--dry-run", action="store_true", help="Inspect and print fixes without committing")
    parser.add_argument("--timeout", type=float, default=15.0, help="HTTP request timeout in seconds")
    parser.add_argument("--delay", type=float, default=0.15, help="Delay between HTTP fetches in seconds")
    args = parser.parse_args()

    env = resolve_env()
    conn = psycopg2.connect(
        host=env["DB_HOST"],
        port=int(env.get("DB_PORT", "5432")),
        dbname=env["DB_NAME"],
        user=env["DB_USER"],
        password=env["DB_PASSWORD"],
        sslmode="require",
        connect_timeout=15,
    )
    conn.autocommit = False

    snap_time = datetime.now(VN_TZ).replace(tzinfo=None)
    affected_pids: set[int] = set()
    handled_offer_ids: set[int] = set()

    try:
        with conn.cursor() as cur:
            # --- 1) Targeted Repair A: #354 (mis-labeled iPhone 16e 256GB) -> #247 (iPhone 16e 128GB) ---
            cur.execute("SELECT id, name, is_active FROM products WHERE id IN (247, 354)")
            prod_map = {int(r[0]): (r[1], bool(r[2])) for r in cur.fetchall()}
            cur.execute(
                """
                SELECT id, product_id, retailer_code, product_url, price, original_price, is_active
                FROM product_offers
                WHERE product_id IN (247, 354) AND is_active = TRUE
                """
            )
            rel_offers = cur.fetchall()
            has_247_fpt = any(int(r[1]) == 247 and r[2] == "FPTSHOP" for r in rel_offers)
            offer_354_fpt = next((r for r in rel_offers if int(r[1]) == 354 and r[2] == "FPTSHOP"), None)

            if prod_map.get(354, ("", False))[1] and prod_map.get(247, ("", False))[1] and offer_354_fpt and not has_247_fpt:
                oid_354 = int(offer_354_fpt[0])
                url_354 = str(offer_354_fpt[3])
                hint_247 = build_variant_hint(prod_map[247][0], {"ram": 8, "storage": 128})
                html_16e = fetch_html(url_354, args.timeout)
                res_16e = resolve_fpt_variant(html_16e, url_354, hint_247)
                if res_16e["status"] == "MATCHED" and res_16e["item"]:
                    item = res_16e["item"]
                    pinned_url = build_pinned_fpt_url(url_354, item.get("slug"), item.get("code"))
                    collision = check_url_collision(cur, pinned_url, oid_354)
                    if collision:
                        raise RuntimeError(f"URL collision on {pinned_url}: existing offer {collision}")
                    fetched, err, _ = fetch_retail_price(pinned_url, args.timeout, hint_247)
                    if fetched is None:
                        raise RuntimeError(f"Failed fetching pinned #247 URL {pinned_url}: {err}")
                    print(
                        f"[FIX-16e] Reassign offer #{oid_354} from #354 -> #247 | url={pinned_url} "
                        f"price={fetched.price:,} orig={fetched.original_price} in_stock={fetched.in_stock} & deactivate #354"
                    )
                    handled_offer_ids.add(oid_354)
                    affected_pids.add(247)
                    if not args.dry_run:
                        cur.execute(
                            """
                            UPDATE product_offers
                            SET product_id = 247,
                                product_url = %s,
                                retailer_sku = %s,
                                price = %s,
                                original_price = %s,
                                in_stock = %s,
                                last_synced_at = %s,
                                last_sync_note = %s,
                                updated_at = %s
                            WHERE id = %s
                            """,
                            (
                                pinned_url,
                                f"FPT-{item['code']}"[:120],
                                fetched.price,
                                fetched.original_price,
                                fetched.in_stock,
                                snap_time,
                                fetched.note,
                                snap_time,
                                oid_354,
                            ),
                        )
                        cur.execute(
                            "UPDATE products SET is_active = FALSE, stock_quantity = 0, updated_at = %s WHERE id = 354",
                            (snap_time,),
                        )

            # --- 2) Targeted Repair B: #361 (mis-labeled iPhone 15 Pro 128GB -> iPhone 15 Pro 1TB) ---
            cur.execute("SELECT id, name, specs, is_active FROM products WHERE id = 361")
            row_361 = cur.fetchone()
            cur.execute(
                """
                SELECT id, product_url, retailer_sku, price, original_price
                FROM product_offers
                WHERE product_id = 361 AND is_active = TRUE AND retailer_code = 'FPTSHOP'
                LIMIT 1
                """
            )
            offer_361 = cur.fetchone()
            if row_361 and bool(row_361[3]) and offer_361 and "128gb" in str(row_361[1]).lower():
                oid_361 = int(offer_361[0])
                url_361 = str(offer_361[1])
                hint_1tb = build_variant_hint("iPhone 15 Pro 1TB", {"ram": 8, "storage": 1024})
                html_15p = fetch_html(url_361, args.timeout)
                res_15p = resolve_fpt_variant(html_15p, url_361, hint_1tb)
                if res_15p["status"] == "MATCHED" and res_15p["item"] and res_15p["item"].get("inventory", 0) > 0:
                    item = res_15p["item"]
                    pinned_url = build_pinned_fpt_url(url_361, item.get("slug"), item.get("code"))
                    collision = check_url_collision(cur, pinned_url, oid_361)
                    if collision:
                        raise RuntimeError(f"URL collision on {pinned_url}: existing offer {collision}")
                    fetched, err, _ = fetch_retail_price(pinned_url, args.timeout, hint_1tb)
                    if fetched is None:
                        raise RuntimeError(f"Failed fetching pinned #361 URL {pinned_url}: {err}")
                    print(
                        f"[FIX-15Pro] Rename #361 '{row_361[1]}' -> 'iPhone 15 Pro 1TB' (storage=1024) | "
                        f"offer #{oid_361} url={pinned_url} price={fetched.price:,} orig={fetched.original_price} in_stock={fetched.in_stock}"
                    )
                    handled_offer_ids.add(oid_361)
                    affected_pids.add(361)
                    if not args.dry_run:
                        cur.execute(
                            """
                            UPDATE products
                            SET name = 'iPhone 15 Pro 1TB',
                                specs = jsonb_set(COALESCE(specs, '{}'::jsonb), '{storage}', '1024'::jsonb, TRUE),
                                updated_at = %s
                            WHERE id = 361
                            """,
                            (snap_time,),
                        )
                        cur.execute(
                            """
                            UPDATE product_offers
                            SET product_url = %s,
                                retailer_sku = %s,
                                price = %s,
                                original_price = %s,
                                in_stock = %s,
                                last_synced_at = %s,
                                last_sync_note = %s,
                                updated_at = %s
                            WHERE id = %s
                            """,
                            (
                                pinned_url,
                                f"FPT-{item['code']}"[:120],
                                fetched.price,
                                fetched.original_price,
                                fetched.in_stock,
                                snap_time,
                                fetched.note,
                                snap_time,
                                oid_361,
                            ),
                        )

            # --- 3) General audit across ALL active FPT Shop offers on active products ---
            cur.execute(
                """
                SELECT po.id, p.id, p.name, p.specs, po.price, po.original_price, po.in_stock, po.product_url, po.retailer_sku
                FROM product_offers po
                JOIN products p ON p.id = po.product_id
                WHERE po.is_active = TRUE
                  AND p.is_active = TRUE
                  AND po.retailer_code = 'FPTSHOP'
                ORDER BY p.id ASC, po.id ASC
                """
            )
            fpt_offers = cur.fetchall()
            print(f"\n[Audit] Auditing {len(fpt_offers)} active FPT Shop offers (already handled={len(handled_offer_ids)})...")

            pinned_count = 0
            deactivated_count = 0
            refreshed_count = 0

            for oid, pid, pname, pspecs, oprice, oorig, ostock, ourl, orsku in fpt_offers:
                oid = int(oid)
                pid = int(pid)
                if oid in handled_offer_ids:
                    continue

                hint = build_variant_hint(pname, pspecs)
                html = fetch_html(str(ourl), args.timeout)
                res = resolve_fpt_variant(html, str(ourl), hint)
                status = res["status"]

                if status == "MISMATCH":
                    cur.execute(
                        "SELECT COUNT(*) FROM product_offers WHERE product_id = %s AND is_active = TRUE AND id <> %s",
                        (pid, oid),
                    )
                    other_active = int(cur.fetchone()[0])
                    if other_active == 0:
                        raise RuntimeError(f"Refusing to deactivate last active offer #{oid} on SP #{pid} ({pname})")
                    print(
                        f"[MISMATCH-DEACTIVATE] offer #{oid} SP #{pid} ({pname}) | other_active={other_active} | url={ourl}"
                    )
                    deactivated_count += 1
                    affected_pids.add(pid)
                    if not args.dry_run:
                        cur.execute(
                            """
                            UPDATE product_offers
                            SET is_active = FALSE,
                                in_stock = FALSE,
                                last_synced_at = %s,
                                last_sync_note = %s,
                                updated_at = %s
                            WHERE id = %s
                            """,
                            (snap_time, "Tự động gỡ: FPT Shop không có phiên bản dung lượng khớp", snap_time, oid),
                        )
                elif status == "MATCHED" and res["item"]:
                    item = res["item"]
                    pinned_url = build_pinned_fpt_url(str(ourl), item.get("slug"), item.get("code"))
                    new_sku = f"FPT-{item['code']}"[:120]

                    url_changed = pinned_url != str(ourl)
                    if url_changed:
                        collision = check_url_collision(cur, pinned_url, oid)
                        if collision:
                            print(f"[SKIP-COLLISION] offer #{oid} SP #{pid}: {pinned_url} already held by offer {collision}")
                            pinned_url = str(ourl)
                            url_changed = False

                    if url_changed:
                        fetched, err, _ = fetch_retail_price(pinned_url, args.timeout, hint)
                        if fetched is None:
                            raise RuntimeError(f"Failed fetching newly pinned URL {pinned_url}: {err}")
                    else:
                        fetched = res["fetched"]

                    price_changed = (int(oprice) != fetched.price) or (oorig != fetched.original_price) or (bool(ostock) != fetched.in_stock)
                    sku_changed = (orsku or "") != new_sku
                    if url_changed or price_changed or sku_changed:
                        tag = "PIN+UPDATE" if url_changed else "REFRESH"
                        print(
                            f"[{tag}] offer #{oid} SP #{pid} ({pname[:48]}): "
                            f"price {int(oprice):,} -> {fetched.price:,}, orig {oorig} -> {fetched.original_price}, "
                            f"stock {ostock} -> {fetched.in_stock} | url={pinned_url}"
                        )
                        if url_changed:
                            pinned_count += 1
                        else:
                            refreshed_count += 1
                        affected_pids.add(pid)
                        if not args.dry_run:
                            cur.execute(
                                """
                                UPDATE product_offers
                                SET product_url = %s,
                                    retailer_sku = %s,
                                    price = %s,
                                    original_price = %s,
                                    in_stock = %s,
                                    last_synced_at = %s,
                                    last_sync_note = %s,
                                    updated_at = %s
                                WHERE id = %s
                                """,
                                (
                                    pinned_url,
                                    new_sku,
                                    fetched.price,
                                    fetched.original_price,
                                    fetched.in_stock,
                                    snap_time,
                                    fetched.note,
                                    snap_time,
                                    oid,
                                ),
                            )

                if args.delay > 0:
                    time.sleep(args.delay)

            # --- 4) Recompute best prices on all affected parent products ---
            if not args.dry_run:
                for pid in sorted(affected_pids):
                    best_info = recompute_best_offer(cur, pid, snap_time)
                    if best_info is None:
                        raise RuntimeError(f"Product #{pid} ended up with 0 active offers!")
                    print(
                        f"  [RECOMPUTE] SP #{pid} -> best={best_info[0]:,} orig={best_info[1]} "
                        f"retailer={best_info[2]} url={best_info[3]}"
                    )
                conn.commit()
                print(
                    f"\n[COMMITTED] targeted={len(handled_offer_ids)} pinned={pinned_count} "
                    f"refreshed={refreshed_count} deactivated={deactivated_count} recomputed_products={len(affected_pids)}"
                )
            else:
                conn.rollback()
                print(
                    f"\n[DRY-RUN] targeted={len(handled_offer_ids)} pinned={pinned_count} "
                    f"refreshed={refreshed_count} deactivated={deactivated_count} would_recompute={len(affected_pids)}"
                )
        return 0
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


if __name__ == "__main__":
    raise SystemExit(main())
