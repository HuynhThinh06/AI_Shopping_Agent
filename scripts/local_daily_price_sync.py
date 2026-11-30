#!/usr/bin/env python3
"""Daily retail price auto-sync script running from a Vietnam IP and writing to shared Neon DB."""

from __future__ import annotations

import argparse
import gzip
import json
import logging
import re
import sys
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from datetime import datetime, timedelta, timezone
from html import unescape
from pathlib import Path
from typing import Any, Optional
from urllib.parse import parse_qs, urlparse

import psycopg2

ROOT_DIR = Path(__file__).resolve().parent.parent
ENV_FILE = ROOT_DIR / ".env"
LOG_DIR = Path(__file__).resolve().parent / "logs"
LOG_FILE = LOG_DIR / "price_sync.log"

VN_TZ = timezone(timedelta(hours=7))

ALLOWED_DOMAINS = (
    "thegioididong.com",
    "dienmayxanh.com",
    "topzone.vn",
    "cellphones.com.vn",
    "fptshop.com.vn",
)

RETAILER_MAP = {
    "thegioididong.com": ("TGDD", "Thế Giới Di Động"),
    "dienmayxanh.com": ("DMX", "Điện Máy XANH"),
    "topzone.vn": ("TOPZONE", "TopZone"),
    "cellphones.com.vn": ("CELLPHONES", "CellphoneS"),
    "fptshop.com.vn": ("FPTSHOP", "FPT Shop"),
}

USER_AGENT = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
    "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
)

LD_JSON_RE = re.compile(
    r"<script[^>]*type=[\"']application/ld\+json[\"'][^>]*>(.*?)</script>",
    re.IGNORECASE | re.DOTALL,
)
DEL_TAG_RE = re.compile(r"<del[^>]*>(.*?)</del>", re.IGNORECASE | re.DOTALL)
PRESENT_SPAN_RE = re.compile(r"<span[^>]*text-red-5[^>]*>(.*?)</span>", re.IGNORECASE | re.DOTALL)
LEGACY_PRESENT_RE = re.compile(
    r"class=[\"'][^\"']*box-price-present[^\"']*[\"'][^>]*>(.*?)</",
    re.IGNORECASE | re.DOTALL,
)
LEGACY_OLD_RE = re.compile(
    r"class=[\"'][^\"']*(?:box-price-old|old-price|product__price--through|line-through)[^\"']*[\"'][^>]*>(.*?)</",
    re.IGNORECASE | re.DOTALL,
)
JSON_ORIG_PRICE_RE = re.compile(
    r'"(?:originalPrice|marketPrice|oldPrice|listPrice|priceOld)"\s*:\s*(\d{6,10})',
    re.IGNORECASE,
)
HTML_COMMENT_OR_TAG_RE = re.compile(r"<!--.*?-->|<[^>]+>", re.DOTALL)
DISCONTINUED_TAG_RE = re.compile(
    r">\s*(?:SẢN\s+PHẨM\s+)?(?:NGƯNG|NGỪNG|DỪNG|TẠM\s+NGƯNG|TẠM\s+NGỪNG)\s+KINH\s+DOANH\s*<",
    re.IGNORECASE,
)
DISCONTINUED_JSONLD_RE = re.compile(r'"availability"\s*:\s*"https?://schema\.org/Discontinued"', re.IGNORECASE)
INSTOCK_JSONLD_RE = re.compile(r'"availability"\s*:\s*"https?://schema\.org/InStock"', re.IGNORECASE)
OUT_OF_STOCK_JSONLD_RE = re.compile(r'"availability"\s*:\s*"https?://schema\.org/OutOfStock"', re.IGNORECASE)


@dataclass
class FetchedRetailPrice:
    price: int
    original_price: Optional[int]
    note: str
    in_stock: bool = True


def detect_retailer(source_url: Optional[str]) -> tuple[str, str]:
    if not source_url:
        return ("OTHER", "Hệ thống bán lẻ")
    host = extract_host_label(source_url)
    for domain, pair in RETAILER_MAP.items():
        if host == domain or host.endswith("." + domain):
            return pair
    return ("OTHER", host or "Hệ thống bán lẻ")


def setup_logging() -> logging.Logger:
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    logger = logging.getLogger("local_daily_price_sync")
    logger.setLevel(logging.INFO)
    if not logger.handlers:
        fmt = logging.Formatter("%(asctime)s [%(levelname)s] %(message)s", "%Y-%m-%d %H:%M:%S")
        fh = logging.FileHandler(LOG_FILE, encoding="utf-8")
        fh.setFormatter(fmt)
        sh = logging.StreamHandler(sys.stdout)
        sh.setFormatter(fmt)
        logger.addHandler(fh)
        logger.addHandler(sh)
    return logger


def load_env(path: Path) -> dict[str, str]:
    env: dict[str, str] = {}
    if not path.is_file():
        raise FileNotFoundError(f"Missing .env file at {path}")
    with path.open("r", encoding="utf-8") as f:
        for raw_line in f:
            line = raw_line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            k = k.strip()
            v = v.strip()
            if len(v) >= 2 and ((v[0] == v[-1] == '"') or (v[0] == v[-1] == "'")):
                v = v[1:-1]
            env[k] = v
    return env


def is_allowed_retail_url(raw_url: Optional[str]) -> bool:
    if not raw_url or not raw_url.strip():
        return False
    try:
        parsed = urlparse(raw_url.strip())
    except Exception:
        return False
    if parsed.scheme.lower() not in ("http", "https") or not parsed.hostname:
        return False
    host = parsed.hostname.lower()
    return any(host == d or host.endswith("." + d) for d in ALLOWED_DOMAINS)


def normalize_original_price(price: Optional[int], original_price: Optional[int]) -> Optional[int]:
    if original_price is None or price is None or original_price <= price or original_price <= 0:
        return None
    return original_price


def compute_discount_percent(price: Optional[int], original_price: Optional[int]) -> Optional[int]:
    normalized = normalize_original_price(price, original_price)
    if normalized is None or price is None:
        return None
    pct = round(((normalized - price) / normalized) * 100.0)
    return max(1, min(99, pct))


def parse_vnd_digits(raw: Any) -> Optional[int]:
    if raw is None:
        return None
    if isinstance(raw, (int, float)):
        val = round(float(raw))
        return val if val >= 1000 else None
    text = str(raw).strip()
    if not text:
        return None
    digits = re.sub(r"[^\d]", "", text)
    if not digits or len(digits) > 11:
        return None
    val = int(digits)
    return val if val >= 1000 else None


def strip_tags_and_comments(raw: str) -> str:
    return unescape(HTML_COMMENT_OR_TAG_RE.sub("", raw or "")).strip()


def extract_code_param(source_url: Optional[str]) -> Optional[str]:
    if not source_url:
        return None
    try:
        qs = parse_qs(urlparse(source_url).query)
        vals = qs.get("code")
        return vals[0] if vals else None
    except Exception:
        return None


def extract_host_label(source_url: Optional[str]) -> str:
    if not source_url:
        return "nguồn bán lẻ"
    try:
        host = urlparse(source_url.strip()).hostname or ""
        return re.sub(r"^www\.", "", host.lower()) or "nguồn bán lẻ"
    except Exception:
        return "nguồn bán lẻ"


def resolve_primary_offer(offers_obj: Any) -> Optional[dict[str, Any]]:
    if isinstance(offers_obj, list) and offers_obj:
        first = offers_obj[0]
        return first if isinstance(first, dict) else None
    if isinstance(offers_obj, dict):
        return offers_obj
    return None


def extract_offer_price(offers_obj: Any) -> Optional[int]:
    offer = resolve_primary_offer(offers_obj)
    if not offer:
        return None
    price_val = offer.get("price")
    if price_val is None:
        price_val = offer.get("lowPrice")
    return parse_vnd_digits(price_val)


def is_offer_in_stock(offers_obj: Any) -> bool:
    offer = resolve_primary_offer(offers_obj)
    if not offer:
        return False
    avail = offer.get("availability")
    return avail is not None and "instock" in str(avail).lower()


def matches_variant_code(variant: dict[str, Any], target_code: str) -> bool:
    sku = str(variant.get("sku") or "")
    vid = str(variant.get("@id") or "")
    offers = variant.get("offers")
    offer_url = str(offers.get("url") or "") if isinstance(offers, dict) else ""
    return (
        sku.lower() == target_code.lower()
        or target_code in vid
        or target_code in offer_url
    )


def find_offer_price_in_jsonld(node: Any, target_code: Optional[str]) -> Optional[int]:
    if isinstance(node, list):
        for item in node:
            price = find_offer_price_in_jsonld(item, target_code)
            if price is not None:
                return price
        return None
    if not isinstance(node, dict):
        return None

    node_type = str(node.get("@type") or "")
    if node_type.lower() == "productgroup":
        variants = node.get("hasVariant")
        if isinstance(variants, list) and variants:
            fallback_price: Optional[int] = None
            for v in variants:
                if not isinstance(v, dict):
                    continue
                v_price = extract_offer_price(v.get("offers"))
                if v_price is None or v_price < 1000:
                    continue
                if target_code and matches_variant_code(v, target_code):
                    return v_price
                if is_offer_in_stock(v.get("offers")) and fallback_price is None:
                    fallback_price = v_price
                elif fallback_price is None:
                    fallback_price = v_price
            if fallback_price is not None:
                return fallback_price

    if node_type.lower() == "product" and "offers" in node:
        price = extract_offer_price(node.get("offers"))
        if price is not None and price >= 1000:
            return price

    if "@graph" in node:
        return find_offer_price_in_jsonld(node.get("@graph"), target_code)
    return None


def extract_price_from_jsonld(html: str, source_url: str) -> Optional[int]:
    target_code = extract_code_param(source_url)
    for raw_json in LD_JSON_RE.findall(html):
        raw_clean = (raw_json or "").strip()
        if not raw_clean:
            continue
        try:
            parsed = json.loads(raw_clean)
        except Exception:
            continue
        found = find_offer_price_in_jsonld(parsed, target_code)
        if found is not None and found >= 1000:
            return found
    return None


def extract_first_valid_price(pattern: re.Pattern[str], html: str) -> Optional[int]:
    for match in pattern.findall(html):
        candidate = parse_vnd_digits(strip_tags_and_comments(match))
        if candidate is not None and candidate >= 1000:
            return candidate
    return None


def extract_original_price_from_del(html: str, current_price: int) -> Optional[int]:
    max_reasonable = round(current_price * 2.5)
    for match in DEL_TAG_RE.findall(html):
        candidate = parse_vnd_digits(strip_tags_and_comments(match))
        if candidate is not None and current_price < candidate <= max_reasonable:
            return candidate
    return None


def extract_price_from_html(html: str, source_url: str) -> Optional[FetchedRetailPrice]:
    if not html or not html.strip():
        return None

    current_price = extract_price_from_jsonld(html, source_url)
    if current_price is None:
        current_price = extract_first_valid_price(PRESENT_SPAN_RE, html)
    if current_price is None:
        current_price = extract_first_valid_price(LEGACY_PRESENT_RE, html)
    if current_price is None or current_price < 1000:
        return None

    original_price = extract_original_price_from_del(html, current_price)
    if original_price is None:
        legacy_old = extract_first_valid_price(LEGACY_OLD_RE, html)
        if legacy_old is not None and current_price < legacy_old <= round(current_price * 2.5):
            original_price = legacy_old
    if original_price is None:
        for raw_orig in JSON_ORIG_PRICE_RE.findall(html):
            cand = parse_vnd_digits(raw_orig)
            if cand is not None and current_price < cand <= round(current_price * 2.5):
                original_price = cand
                break

    in_stock = (not OUT_OF_STOCK_JSONLD_RE.search(html)) or bool(INSTOCK_JSONLD_RE.search(html))
    normalized_orig = normalize_original_price(current_price, original_price)
    discount_pct = compute_discount_percent(current_price, normalized_orig)
    _, retailer_label = detect_retailer(source_url)
    note = (
        f"Đồng bộ tự động ({retailer_label}, giảm {discount_pct}%)"
        if discount_pct is not None
        else f"Đồng bộ tự động ({retailer_label})"
    )
    return FetchedRetailPrice(
        price=current_price,
        original_price=normalized_orig,
        note=note[:255],
        in_stock=in_stock,
    )


def is_discontinued_html(html: str) -> bool:
    if not html or not html.strip():
        return False
    if DISCONTINUED_TAG_RE.search(html):
        return True
    return bool(DISCONTINUED_JSONLD_RE.search(html) and not INSTOCK_JSONLD_RE.search(html))


def fetch_retail_price(
    url: str, timeout_sec: float
) -> tuple[Optional[FetchedRetailPrice], Optional[str], bool]:
    if not is_allowed_retail_url(url):
        return None, "URL nguồn chưa thuộc domain hỗ trợ", False

    html: Optional[str] = None
    last_err: Optional[str] = None

    for attempt in range(2):
        req = urllib.request.Request(
            url.strip(),
            method="GET",
            headers={
                "User-Agent": USER_AGENT,
                "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,*/*;q=0.8",
                "Accept-Language": "vi-VN,vi;q=0.9,en-US;q=0.8,en;q=0.7",
                "Accept-Encoding": "gzip",
                "Cache-Control": "no-cache",
            },
        )
        try:
            with urllib.request.urlopen(req, timeout=timeout_sec) as resp:
                if resp.status < 200 or resp.status >= 300:
                    return None, f"HTTP {resp.status}", False
                raw_bytes = resp.read(4 * 1024 * 1024)
                encoding = (resp.headers.get("Content-Encoding") or "").lower()
                if "gzip" in encoding:
                    raw_bytes = gzip.decompress(raw_bytes)
                html = raw_bytes.decode("utf-8", errors="replace")
                break
        except urllib.error.HTTPError as e:
            if e.code in (404, 410):
                return None, f"HTTP {e.code} - trang nguồn đã gỡ", True
            return None, f"HTTP {e.code}", False
        except Exception as ex:
            last_err = f"{type(ex).__name__}: {ex}"
            if attempt == 0:
                time.sleep(1.0)
                continue
            return None, last_err, False

    if html is None:
        return None, last_err or "Lỗi tải trang nguồn", False

    if is_discontinued_html(html):
        return None, "NGƯNG KINH DOANH trên trang nguồn", True

    fetched = extract_price_from_html(html, url)
    if fetched is None:
        return None, "Không đọc được giá từ HTML trang nguồn", False
    return fetched, None, False


def main() -> int:
    parser = argparse.ArgumentParser(description="Vietnam-local retail price sync to Neon PostgreSQL.")
    parser.add_argument("--limit", type=int, default=0, help="Max products to sync (0 = all)")
    parser.add_argument("--delay", type=float, default=0.4, help="Delay seconds between HTTP requests")
    parser.add_argument("--timeout", type=float, default=12.0, help="HTTP request timeout seconds")
    parser.add_argument(
        "--skip-if-synced-today",
        action="store_true",
        help="Exit cleanly if today already has >= 50 AUTO_SYNC rows in product_price_history",
    )
    parser.add_argument(
        "--allow-large-drop",
        action="store_true",
        help="Override anomaly protection (>70%% drop or >3x spike)",
    )
    parser.add_argument(
        "--no-auto-deactivate",
        action="store_true",
        help="Do not automatically mark discontinued retail products as is_active=FALSE",
    )
    parser.add_argument("--dry-run", action="store_true", help="Scrape without committing DB updates")
    args = parser.parse_args()

    logger = setup_logging()
    started = time.monotonic()

    env = load_env(ENV_FILE)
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

    now_vn = datetime.now(VN_TZ).replace(tzinfo=None)
    today_vn = now_vn.date()

    try:
        with conn.cursor() as cur:
            if args.skip_if_synced_today:
                cur.execute(
                    """
                    SELECT COUNT(DISTINCT product_id)
                    FROM product_price_history
                    WHERE source = 'AUTO_SYNC' AND recorded_date = %s
                    """,
                    (today_vn,),
                )
                already = cur.fetchone()[0] or 0
                if already >= 50:
                    logger.info("Already synced %d products today (%s); skipping.", already, today_vn)
                    return 0

            cur.execute("SELECT to_regclass('public.product_offers') IS NOT NULL")
            has_offers_table = bool(cur.fetchone()[0])

            offer_targets = []
            if has_offers_table:
                cur.execute(
                    """
                    SELECT po.id, po.product_id, po.retailer_name, po.price, po.original_price, po.in_stock, po.product_url
                    FROM product_offers po
                    JOIN products p ON p.id = po.product_id
                    WHERE po.is_active = TRUE
                      AND po.product_url IS NOT NULL
                      AND TRIM(po.product_url) <> ''
                    ORDER BY po.last_synced_at ASC NULLS FIRST, po.id ASC
                    """
                )
                offer_targets = [r for r in cur.fetchall() if is_allowed_retail_url(r[6])]

            if offer_targets:
                if args.limit and args.limit > 0:
                    offer_targets = offer_targets[: args.limit]
                logger.info("Starting multi-retailer offer sync for %d active offers (dry_run=%s).", len(offer_targets), args.dry_run)

                scraped = 0
                updated = 0
                unchanged = 0
                discounted = 0
                skipped_anomaly = 0
                failed = 0
                failure_samples: list[str] = []
                discontinued_offers: list[tuple[int, int, str, str]] = []
                affected_pids: set[int] = set()

                for idx, (oid, pid, rname, existing_price, existing_orig, existing_stock, url) in enumerate(offer_targets, start=1):
                    fetched, err, is_disc = fetch_retail_price(url, args.timeout)
                    if fetched is None:
                        failed += 1
                        if is_disc:
                            discontinued_offers.append((oid, pid, rname, err or "NGƯNG KINH DOANH"))
                        if len(failure_samples) < 10:
                            failure_samples.append(f"Offer #{oid} ({rname}): {err}")
                    else:
                        scraped += 1
                        new_price = fetched.price
                        if not args.allow_large_drop and existing_price and existing_price > 0:
                            if new_price < round(existing_price * 0.30) or new_price > existing_price * 3:
                                skipped_anomaly += 1
                                continue
                        resolved_orig = (
                            normalize_original_price(new_price, fetched.original_price)
                            if fetched.original_price is not None
                            else normalize_original_price(new_price, existing_orig)
                        )
                        if resolved_orig is not None:
                            discounted += 1
                        changed = (existing_price != new_price) or (existing_orig != resolved_orig) or (existing_stock != fetched.in_stock)
                        if changed:
                            updated += 1
                        else:
                            unchanged += 1
                        affected_pids.add(pid)
                        if not args.dry_run:
                            snap_time = datetime.now(VN_TZ).replace(tzinfo=None)
                            cur.execute(
                                """
                                UPDATE product_offers
                                SET price = %s, original_price = %s, in_stock = %s,
                                    last_synced_at = %s, last_sync_note = %s, updated_at = %s
                                WHERE id = %s
                                """,
                                (new_price, resolved_orig, fetched.in_stock, snap_time, fetched.note, snap_time, oid),
                            )

                    if idx % 25 == 0 or idx == len(offer_targets):
                        if not args.dry_run:
                            conn.commit()
                        logger.info("Offers progress %d/%d: scraped=%d updated=%d unchanged=%d failed=%d", idx, len(offer_targets), scraped, updated, unchanged, failed)
                    if args.delay > 0 and idx < len(offer_targets):
                        time.sleep(args.delay)

                deactivated_offers = 0
                if not args.no_auto_deactivate and discontinued_offers:
                    within_safety = len(offer_targets) < 5 or (len(discontinued_offers) / len(offer_targets)) <= 0.30
                    if within_safety:
                        snap_time = datetime.now(VN_TZ).replace(tzinfo=None)
                        for oid, pid, rname, reason in discontinued_offers:
                            affected_pids.add(pid)
                            if not args.dry_run:
                                cur.execute(
                                    "UPDATE product_offers SET is_active = FALSE, in_stock = FALSE, last_synced_at = %s, last_sync_note = %s, updated_at = %s WHERE id = %s AND is_active = TRUE",
                                    (snap_time, reason[:255], snap_time, oid),
                                )
                            deactivated_offers += 1

                # Recompute best active price onto canonical products
                deactivated_products = 0
                if not args.dry_run and affected_pids:
                    snap_time = datetime.now(VN_TZ).replace(tzinfo=None)
                    for pid in sorted(affected_pids):
                        cur.execute(
                            """
                            SELECT price, original_price, product_url, retailer_name, in_stock
                            FROM product_offers
                            WHERE product_id = %s AND is_active = TRUE
                            ORDER BY in_stock DESC, price ASC
                            LIMIT 1
                            """,
                            (pid,),
                        )
                        best = cur.fetchone()
                        if best is None:
                            cur.execute("UPDATE products SET is_active = FALSE, updated_at = %s WHERE id = %s AND is_active = TRUE", (snap_time, pid))
                            if cur.rowcount > 0:
                                deactivated_products += 1
                        else:
                            b_price, b_orig, b_url, b_rname, _ = best
                            b_orig_norm = normalize_original_price(b_price, b_orig)
                            cur.execute(
                                """
                                UPDATE products
                                SET price = %s, original_price = %s, product_url = %s, price_updated_at = %s, is_active = TRUE
                                WHERE id = %s
                                """,
                                (b_price, b_orig_norm, b_url, snap_time, pid),
                            )
                            cur.execute(
                                """
                                INSERT INTO product_price_history
                                    (product_id, recorded_date, price, original_price, source, note, recorded_at)
                                VALUES (%s, %s, %s, %s, 'AUTO_SYNC', %s, %s)
                                ON CONFLICT (product_id, recorded_date) DO UPDATE
                                SET price = EXCLUDED.price, original_price = EXCLUDED.original_price,
                                    source = EXCLUDED.source, note = EXCLUDED.note, recorded_at = EXCLUDED.recorded_at
                                """,
                                (pid, today_vn, b_price, b_orig_norm, f"Giá tốt nhất ({b_rname})"[:255], snap_time),
                            )
                    conn.commit()

                elapsed = time.monotonic() - started
                logger.info(
                    "Finished offer sync in %.1fs: offers=%d scraped=%d updated=%d unchanged=%d discounted=%d skipped=%d failed=%d disc_offers=%d deact_products=%d",
                    elapsed, len(offer_targets), scraped, updated, unchanged, discounted, skipped_anomaly, failed, deactivated_offers, deactivated_products,
                )
                return 0 if scraped > 0 or not offer_targets else 1

            cur.execute(
                """
                SELECT id, name, price, original_price, product_url
                FROM products
                WHERE is_active = TRUE
                  AND product_url IS NOT NULL
                  AND TRIM(product_url) <> ''
                ORDER BY id ASC
                """
            )
            all_rows = cur.fetchall()

        targets = [r for r in all_rows if is_allowed_retail_url(r[4])]
        if args.limit and args.limit > 0:
            targets = targets[: args.limit]

        logger.info("Starting local price sync for %d eligible retail products (dry_run=%s).", len(targets), args.dry_run)

        scraped = 0
        updated = 0
        unchanged = 0
        discounted = 0
        skipped_anomaly = 0
        failed = 0
        failure_samples: list[str] = []
        discontinued_items: list[tuple[int, str, str]] = []

        with conn.cursor() as cur:
            for idx, (pid, pname, existing_price, existing_original, url) in enumerate(targets, start=1):
                fetched, err, is_discontinued = fetch_retail_price(url, args.timeout)
                if fetched is None:
                    failed += 1
                    if is_discontinued:
                        discontinued_items.append((pid, pname, err or "NGƯNG KINH DOANH"))
                    if len(failure_samples) < 10:
                        failure_samples.append(f"SP #{pid}: {err}")
                else:
                    scraped += 1
                    new_price = fetched.price
                    if not args.allow_large_drop and existing_price and existing_price > 0:
                        if new_price < round(existing_price * 0.30) or new_price > existing_price * 3:
                            skipped_anomaly += 1
                            logger.warning(
                                "Skipped anomaly SP #%d (%s): %d -> %d VND",
                                pid,
                                pname[:50],
                                existing_price,
                                new_price,
                            )
                            continue

                    if fetched.original_price is not None:
                        resolved_orig = normalize_original_price(new_price, fetched.original_price)
                    else:
                        resolved_orig = normalize_original_price(new_price, existing_original)

                    if resolved_orig is not None:
                        discounted += 1

                    changed = (existing_price != new_price) or (existing_original != resolved_orig)
                    if changed:
                        updated += 1
                    else:
                        unchanged += 1

                    if not args.dry_run:
                        snap_time = datetime.now(VN_TZ).replace(tzinfo=None)
                        cur.execute(
                            """
                            UPDATE products
                            SET price = %s,
                                original_price = %s,
                                price_updated_at = %s
                            WHERE id = %s
                            """,
                            (new_price, resolved_orig, snap_time, pid),
                        )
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
                            (pid, today_vn, new_price, resolved_orig, fetched.note, snap_time),
                        )

                if idx % 25 == 0 or idx == len(targets):
                    if not args.dry_run:
                        conn.commit()
                    logger.info(
                        "Progress %d/%d: scraped=%d updated=%d unchanged=%d discounted=%d failed=%d",
                        idx,
                        len(targets),
                        scraped,
                        updated,
                        unchanged,
                        discounted,
                        failed,
                    )

                if args.delay > 0 and idx < len(targets):
                    time.sleep(args.delay)

        deactivated_count = 0
        if not args.no_auto_deactivate and discontinued_items:
            within_safety = len(targets) < 5 or (len(discontinued_items) / len(targets)) <= 0.30
            if within_safety:
                with conn.cursor() as cur:
                    for pid, pname, reason in discontinued_items:
                        if not args.dry_run:
                            cur.execute(
                                """
                                UPDATE products
                                SET is_active = FALSE,
                                    updated_at = %s
                                WHERE id = %s AND is_active = TRUE
                                """,
                                (datetime.now(VN_TZ).replace(tzinfo=None), pid),
                            )
                            if cur.rowcount > 0:
                                deactivated_count += 1
                        else:
                            deactivated_count += 1
                        logger.info("Auto-deactivated discontinued SP #%d (%s): %s", pid, pname[:60], reason)
            else:
                logger.warning(
                    "Safety guard tripped: skipped auto-deactivating %d/%d discontinued products (>30%% threshold).",
                    len(discontinued_items),
                    len(targets),
                )

        if not args.dry_run:
            conn.commit()

        elapsed = time.monotonic() - started
        logger.info(
            "Finished in %.1fs: total=%d scraped=%d updated=%d unchanged=%d discounted=%d skipped_anomaly=%d failed=%d discontinued_found=%d deactivated=%d",
            elapsed,
            len(targets),
            scraped,
            updated,
            unchanged,
            discounted,
            skipped_anomaly,
            failed,
            len(discontinued_items),
            deactivated_count,
        )
        if failure_samples:
            logger.warning("Sample failures (%d shown): %s", len(failure_samples), " | ".join(failure_samples))
        return 0 if scraped > 0 or not targets else 1
    except Exception:
        conn.rollback()
        logger.exception("Fatal error during local price sync")
        return 1
    finally:
        conn.close()


if __name__ == "__main__":
    raise SystemExit(main())
