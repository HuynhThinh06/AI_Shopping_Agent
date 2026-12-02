#!/usr/bin/env python3
"""
Multi-Retailer Ingestion & Canonical Product Matching for AI Shopping Agent.

Retailers supported:
  - TGDD / DienMayXanh / TopZone (existing DB backfill)
  - CellphoneS (GraphQL catalog + PDP JSON-LD / technical specs)
  - FPT Shop (official product sitemaps + PDP JSON-LD / Next.js SSR specs)

Usage:
  python scripts/multi_retailer_ingest.py --dry-run
  python scripts/multi_retailer_ingest.py --max-new-per-cat 20
"""

from __future__ import annotations

import argparse
import html as html_lib
import json
import os
import re
import sys
import time
import unicodedata
import urllib.error
import urllib.request
from dataclasses import dataclass, field
from datetime import datetime, timezone, timedelta
from typing import Any, Dict, List, Optional, Set, Tuple

import psycopg2
from psycopg2.extras import Json

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
if SCRIPT_DIR not in sys.path:
    sys.path.insert(0, SCRIPT_DIR)

from local_daily_price_sync import (  # noqa: E402
    _extract_rendered_jsonld_sku,
    _find_fpt_rsc_original_price,
    decode_next_f_chunks,
    extract_ram_gb as fpt_extract_ram_gb,
    extract_storage_gb as fpt_extract_storage_gb,
    parse_fpt_spec_variants,
)

VN_TZ = timezone(timedelta(hours=7))

HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
    ),
    "Accept-Language": "vi-VN,vi;q=0.9,en-US;q=0.8",
}

CPS_GQL_URL = "https://api.cellphones.com.vn/v2/graphql/query"
FPT_PHONE_SITEMAP = "https://fptshop.com.vn/products/sitemap-dien-thoai.xml"
FPT_LAPTOP_SITEMAP = "https://fptshop.com.vn/products/sitemap-may-tinh-xach-tay.xml"

KNOWN_BRAND_MAP = {
    "apple": "apple",
    "iphone": "apple",
    "macbook": "apple",
    "samsung": "samsung",
    "galaxy": "samsung",
    "xiaomi": "xiaomi",
    "redmi": "xiaomi",
    "poco": "xiaomi",
    "oppo": "oppo",
    "honor": "honor",
    "vivo": "vivo",
    "realme": "realme",
    "nokia": "nokia",
    "motorola": "motorola",
    "moto": "motorola",
    "tecno": "tecno",
    "nubia": "nubia",
    "nothing": "nothing",
    "asus": "asus",
    "acer": "acer",
    "dell": "dell",
    "hp": "hp",
    "lenovo": "lenovo",
    "msi": "msi",
    "gigabyte": "gigabyte",
    "lg": "lg",
    "masstel": "masstel",
    "singpc": "singpc",
    "infinix": "infinix",
    "itel": "itel",
    "tcl": "tcl",
    "sony": "sony",
}

DISPLAY_BRAND_MAP = {
    ("apple", "phone"): "iPhone",
    ("apple", "laptop"): "MacBook",
    ("samsung", "phone"): "Samsung",
    ("samsung", "laptop"): "Samsung",
    ("xiaomi", "phone"): "Xiaomi",
    ("oppo", "phone"): "OPPO",
    ("honor", "phone"): "HONOR",
    ("vivo", "phone"): "Vivo",
    ("realme", "phone"): "realme",
    ("nokia", "phone"): "Nokia",
    ("motorola", "phone"): "Motorola",
    ("tecno", "phone"): "Tecno",
    ("nubia", "phone"): "Nubia",
    ("nothing", "phone"): "Nothing",
    ("asus", "laptop"): "Asus",
    ("acer", "laptop"): "Acer",
    ("dell", "laptop"): "Dell",
    ("hp", "laptop"): "HP",
    ("lenovo", "laptop"): "Lenovo",
    ("msi", "laptop"): "MSI",
    ("gigabyte", "laptop"): "Gigabyte",
    ("lg", "laptop"): "LG",
    ("masstel", "phone"): "Masstel",
    ("singpc", "laptop"): "SingPC",
}

PHONE_TIERS = (
    "promax",
    "pro+",
    "proplus",
    "pro",
    "plus",
    "ultra",
    "max",
    "mini",
    "fe",
    "lite",
    "neo",
    "edge",
    "fold",
    "flip",
    "5g",
    "4g",
    "se",
    "turbo",
    "play",
    "power",
    "air",
    "gt",
    "note",
    "f",
    "c",
    "s",
    "a",
    "x",
    "t",
    "z",
    "e",
    "i",
)

STOP_NOISE_WORDS = {
    "dien",
    "thoai",
    "laptop",
    "may",
    "tinh",
    "xach",
    "tay",
    "chinh",
    "hang",
    "vn/a",
    "vna",
    "moi",
    "nhap",
    "khau",
    "viet",
    "nam",
    "full",
    "hd",
    "hd+",
    "fhd",
    "fhd+",
    "wuxga",
    "oled",
    "amoled",
    "120hz",
    "144hz",
    "165hz",
    "win11",
    "win",
    "home",
    "office",
    "officeh24+365",
    "officehs24+365",
    "officehs24+365b",
    "ai",
    "gaming",
    "sac",
    "70w",
    "30w",
    "35w",
    "96w",
    "nfc",
    "doc",
    "quyen",
}


@dataclass
class CandidateProduct:
    retailer_code: str
    retailer_name: str
    category_code: str
    name: str
    brand_raw: str
    url: str
    retailer_sku: str
    price: int
    original_price: Optional[int]
    in_stock: bool
    image_url: Optional[str] = None
    avg_rating: Optional[float] = None
    review_count: int = 0
    specs: Dict[str, Any] = field(default_factory=dict)
    raw_attributes: Dict[str, str] = field(default_factory=dict)


@dataclass
class MatchSignature:
    category: str
    brand: str
    ram_gb: Optional[int]
    storage_gb: Optional[int]
    cpu_chip: Optional[str]
    gpu_chip: Optional[str]
    screen_inch: Optional[float]
    gpu_cores: Optional[int]
    charger_watt: Optional[int]
    model_codes: Set[str]
    series_key: str
    core_tokens: Tuple[str, ...]
    tier_tokens: Set[str]
    variant_tokens: Set[str]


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


ACCESSORY_KEYWORDS = (
    "op lung",
    "dan man hinh",
    "kinh cuong luc",
    "cap sac",
    "cu sac",
    "sac du phong",
    "tai nghe",
    "chuot ",
    "ban phim",
    "balo",
    "ba lo",
    "tui chong soc",
    "gia do",
    "the nho",
    "loa ",
    "sim ",
    "mieng dan",
)


def is_accessory_name(name: str) -> bool:
    folded = f" {fold_ascii(name)} "
    return any(kw in folded for kw in ACCESSORY_KEYWORDS)


def detect_retailer(url: str) -> Tuple[str, str]:
    u = (url or "").lower()
    if "thegioididong.com" in u:
        return ("TGDD", "Thế Giới Di Động")
    if "dienmayxanh.com" in u:
        return ("DMX", "Điện Máy Xanh")
    if "topzone.vn" in u:
        return ("TOPZONE", "TopZone")
    if "cellphones.com.vn" in u:
        return ("CELLPHONES", "CellphoneS")
    if "fptshop.com.vn" in u:
        return ("FPTSHOP", "FPT Shop")
    return ("OTHER", "Nhà bán lẻ đối tác")


def fold_ascii(text: str) -> str:
    if not text:
        return ""
    s = unicodedata.normalize("NFKD", text)
    s = "".join(ch for ch in s if not unicodedata.combining(ch))
    s = s.replace("đ", "d").replace("Đ", "D")
    return s.lower().strip()


def normalize_brand(brand_raw: str, name: str) -> str:
    tokens = re.findall(r"[a-z0-9]+", fold_ascii(brand_raw or ""))
    for t in tokens:
        if t in KNOWN_BRAND_MAP:
            return KNOWN_BRAND_MAP[t]
    name_tokens = re.findall(r"[a-z0-9]+", fold_ascii(name or ""))
    for t in name_tokens[:4]:
        if t in KNOWN_BRAND_MAP:
            return KNOWN_BRAND_MAP[t]
    return tokens[0] if tokens else "other"


def format_display_brand(norm_brand: str, category: str, fallback: str) -> str:
    if (norm_brand, category) in DISPLAY_BRAND_MAP:
        return DISPLAY_BRAND_MAP[(norm_brand, category)]
    fb = (fallback or "").strip()
    if fb:
        return fb[:100]
    return norm_brand.capitalize()[:100]


def normalize_storage_gb(text: str, specs: Optional[Dict[str, Any]] = None) -> Optional[int]:
    if specs:
        val = specs.get("storage")
        if isinstance(val, (int, float)) and val >= 32:
            return int(val)
        if isinstance(val, str):
            m = re.search(r"(\d+(?:\.\d+)?)\s*(tb|gb)", fold_ascii(val))
            if m:
                n = float(m.group(1))
                return int(round(n * 1024)) if m.group(2) == "tb" else int(round(n))

    low = fold_ascii(text)
    # Match slash format like 8GB/256GB or 16/512GB
    m_pair = re.search(r"\b(\d{1,2})\s*(?:gb)?\s*/\s*(\d{2,4})\s*(gb|tb)\b", low)
    if m_pair:
        n = int(m_pair.group(2))
        return n * 1024 if m_pair.group(3) == "tb" else n
    # Match explicit storage values (64GB..2048GB, 1TB, 2TB)
    candidates: List[int] = []
    for num_str, unit in re.findall(r"\b(\d+(?:\.\d+)?)\s*(tb|gb)\b", low):
        n = float(num_str)
        gb = int(round(n * 1024)) if unit == "tb" else int(round(n))
        if gb >= 64:
            candidates.append(gb)
    if candidates:
        return max(candidates)
    return None


def normalize_ram_gb(text: str, specs: Optional[Dict[str, Any]] = None) -> Optional[int]:
    if specs:
        val = specs.get("ram")
        if isinstance(val, (int, float)) and 1 <= val <= 128:
            return int(val)
        if isinstance(val, str):
            m = re.search(r"(\d+)\s*gb", fold_ascii(val))
            if m and 1 <= int(m.group(1)) <= 128:
                return int(m.group(1))

    low = fold_ascii(text)
    m_pair = re.search(r"\b(\d{1,2})\s*(?:gb)?\s*/\s*(\d{2,4})\s*(?:gb|tb)\b", low)
    if m_pair:
        r = int(m_pair.group(1))
        if 2 <= r <= 128:
            return r
    for num_str in re.findall(r"\b(\d{1,2})\s*gb\b", low):
        r = int(num_str)
        if r in (2, 3, 4, 6, 8, 12, 16, 18, 24, 32, 36, 48, 64, 96, 128):
            return r
    return None


def extract_cpu_chip(text: str, specs: Optional[Dict[str, Any]] = None) -> Optional[str]:
    blob = fold_ascii((specs or {}).get("cpu", "") or (specs or {}).get("chipset", "")) + " " + fold_ascii(text)
    patterns = [
        r"\b(a1[4-9]\s*(?:pro|bionic)?|a2\d\s*(?:pro)?)\b",
        r"\b(m[1-6](?:\s*(?:pro|max|ultra))?)\b",
        r"\b(x1[ep]?\s*-?\s*\d{2}\s*-?\s*\d{3})\b",
        r"\b(i[3579]\s*-?\s*\d{4,5}[a-z]{0,2})\b",
        r"\b((?:core\s*(?:ultra\s*)?[3579]|ultra\s*[579])\s*-?\s*\d{3}[a-z]{0,2})\b",
        r"\b(r(?:yzen)?\s*[3579]\s*-?\s*\d{4}[a-z]{0,2}|ai\s*[579]\s*-?\s*\d{3})\b",
        r"\b(n[12]\d{2})\b",
        r"\b(snapdragon\s*\d+(?:\s*s?\s*gen\s*\d+|\s*elite|\s*\+\s*gen\s*\d+)?)\b",
        r"\b(dimensity\s*\d{4}[a-z]*)\b",
        r"\b(helio\s*g\d{2,3}[a-z]*)\b",
        r"\b(exynos\s*\d{4})\b",
    ]
    for pat in patterns:
        m = re.search(pat, blob)
        if m:
            tok = re.sub(r"[\s\-]+", "", m.group(1))
            tok = tok.replace("ryzen", "r").replace("coreultra", "ultra").replace("core", "")
            return tok
    return None


def extract_gpu_chip(text: str, specs: Optional[Dict[str, Any]] = None) -> Optional[str]:
    blob = fold_ascii((specs or {}).get("vga", "")) + " " + fold_ascii(text)
    m = re.search(r"\b(rtx\s*\d{4}(?:\s*ti)?|gtx\s*\d{4}|rx\s*\d{4}[a-z]*)\b", blob)
    if m:
        return re.sub(r"\s+", "", m.group(1))
    return None


def extract_screen_inch(text: str, specs: Optional[Dict[str, Any]] = None) -> Optional[float]:
    if specs and specs.get("screen_size"):
        try:
            s = str(specs["screen_size"])
            m = re.search(r"(\d+(?:\.\d+)?)", s)
            if m:
                val = float(m.group(1))
                if 4.0 <= val <= 19.0:
                    return round(val, 1)
        except Exception:
            pass
    m = re.search(r"\b(1[1-8](?:\.\d)?|[5-7](?:\.\d{1,2}))\s*(?:inch|\")", fold_ascii(text))
    if m:
        return round(float(m.group(1)), 1)
    return None


def build_signature(
    category: str,
    name: str,
    brand_raw: str,
    specs: Optional[Dict[str, Any]] = None,
) -> MatchSignature:
    brand = normalize_brand(brand_raw, name)
    ram_gb = normalize_ram_gb(name, specs)
    storage_gb = normalize_storage_gb(name, specs)
    cpu_chip = extract_cpu_chip(name, specs)
    gpu_chip = extract_gpu_chip(name, specs)
    screen_inch = extract_screen_inch(name, specs)

    low = fold_ascii(name)
    low = re.sub(r"\bvn\s*/\s*a\b", " ", low)
    low = low.replace("pro max", " promax ").replace("pro+", " pro+ ").replace("pro plus", " pro+ ")

    gpu_cores = None
    mg = re.search(r"\b(\d{1,2})\s*(?:nhan\s*)?gpu\b", low)
    if mg:
        gpu_cores = int(mg.group(1))

    charger_watt = None
    mw = re.search(r"\b(30|35|67|70|96|140)\s*w\b", low)
    if mw:
        charger_watt = int(mw.group(1))

    # Extract specific alphanumeric laptop model/MPN codes like al14-44p-r0sp, x1404va-eb355w, dc15250, 83ur00a4vn
    model_codes: Set[str] = set()
    for code in re.findall(r"\b([a-z]{1,4}\d{2,5}[a-z0-9]*(?:-[a-z0-9]{2,8})*)\b", low):
        if re.match(r"^(?:\d+gb|\d+tb|\d+hz|\d+w|5g|4g|i[3579]|r[3579]|m[1-6]|a1[4-9]|s2\d|a[0-9]{2})$", code):
            continue
        if len(code) >= 5 and any(ch.isdigit() for ch in code) and any(ch.isalpha() for ch in code):
            model_codes.add(code.replace("-", ""))

    # Clean tokens for model name comparison
    cleaned = re.sub(r"\([^)]*\)", " ", low)
    cleaned = re.sub(r"\b\d+\s*(?:gb|tb)\s*/\s*\d+\s*(?:gb|tb)\b", " ", cleaned)
    cleaned = re.sub(r"\b\d+\s*(?:gb|tb|hz|w|inch|cpu|gpu)\b", " ", cleaned)
    raw_tokens = re.findall(r"[a-z0-9+]+", cleaned)

    tier_tokens: Set[str] = set()
    core_tokens: List[str] = []
    for tok in raw_tokens:
        if tok in STOP_NOISE_WORDS:
            continue
        if tok == brand or tok in ("iphone", "macbook") and brand == "apple":
            if tok in ("iphone", "macbook"):
                core_tokens.append(tok)
            continue
        if tok in PHONE_TIERS:
            tier_tokens.add(tok)
        core_tokens.append(tok)

    # Extract alphanumeric phone variant suffixes attached to digits e.g. 17e, 16e, 14t, 15c, 9a, s25, x7d
    variant_tokens = {t for t in core_tokens if re.match(r"^(?:[a-z]+\d+[a-z]*|\d+[a-z]+)$", t)}
    series_key = " ".join(core_tokens[:5])
    return MatchSignature(
        category=category,
        brand=brand,
        ram_gb=ram_gb,
        storage_gb=storage_gb,
        cpu_chip=cpu_chip,
        gpu_chip=gpu_chip,
        screen_inch=screen_inch,
        gpu_cores=gpu_cores,
        charger_watt=charger_watt,
        model_codes=model_codes,
        series_key=series_key,
        core_tokens=tuple(core_tokens),
        tier_tokens=tier_tokens,
        variant_tokens=variant_tokens,
    )


def score_match(
    sig_a: MatchSignature,
    price_a: int,
    sig_b: MatchSignature,
    price_b: int,
) -> Tuple[bool, int, str]:
    """Strict canonical match decision. Returns (matched, score, reason)."""
    if sig_a.category != sig_b.category:
        return (False, 0, "diff_category")
    if sig_a.brand != sig_b.brand:
        return (False, 0, "diff_brand")
    if price_a > 0 and price_b > 0:
        diff_ratio = abs(price_a - price_b) / max(1, min(price_a, price_b))
        if diff_ratio > 0.40:
            return (False, 0, f"price_diff_{diff_ratio:.2f}")

    # Strict memory matching when both sides known
    if sig_a.storage_gb and sig_b.storage_gb and sig_a.storage_gb != sig_b.storage_gb:
        return (False, 0, "diff_storage")
    if sig_a.ram_gb and sig_b.ram_gb and sig_a.ram_gb != sig_b.ram_gb:
        return (False, 0, "diff_ram")
    if sig_a.gpu_cores and sig_b.gpu_cores and sig_a.gpu_cores != sig_b.gpu_cores:
        return (False, 0, "diff_gpu_cores")
    if sig_a.charger_watt and sig_b.charger_watt and sig_a.charger_watt != sig_b.charger_watt:
        return (False, 0, "diff_charger_watt")
    if sig_a.gpu_chip and sig_b.gpu_chip and sig_a.gpu_chip != sig_b.gpu_chip:
        return (False, 0, "diff_gpu")

    if sig_a.category == "phone":
        if (sig_a.storage_gb is None) != (sig_b.storage_gb is None):
            return (False, 0, "missing_phone_storage")
        if sig_a.tier_tokens != sig_b.tier_tokens:
            return (False, 0, "diff_phone_tier")
        # Require same Apple/Samsung/Xiaomi model number+letter tokens (e.g. 16e vs 16, 14t vs 14, note 14 vs note 15)
        nums_a = {t for t in sig_a.core_tokens if t.isdigit()}
        nums_b = {t for t in sig_b.core_tokens if t.isdigit()}
        if nums_a != nums_b:
            return (False, 0, "diff_phone_num")
        if sig_a.variant_tokens != sig_b.variant_tokens:
            return (False, 0, "diff_phone_variant")
        set_a = set(sig_a.core_tokens)
        set_b = set(sig_b.core_tokens)
        if not set_a or not set_b:
            return (False, 0, "empty_tokens")
        overlap = len(set_a & set_b)
        jaccard = overlap / len(set_a | set_b)
        is_exact_subset = set_a.issubset(set_b) or set_b.issubset(set_a)
        if (jaccard >= 0.78 or (is_exact_subset and overlap >= 2)) and (
            sig_a.storage_gb is None or sig_b.storage_gb is None or sig_a.storage_gb == sig_b.storage_gb
        ):
            bonus = 10 if (sig_a.storage_gb and sig_a.storage_gb == sig_b.storage_gb) else 0
            return (True, int(jaccard * 100) + bonus, f"phone_exact(j={jaccard:.2f},st={sig_a.storage_gb})")
        return (False, 0, "low_phone_overlap")

    # Laptop canonical matching
    if sig_a.cpu_chip and sig_b.cpu_chip and sig_a.cpu_chip != sig_b.cpu_chip:
        return (False, 0, "diff_cpu")
    if sig_a.screen_inch and sig_b.screen_inch and abs(sig_a.screen_inch - sig_b.screen_inch) > 0.6:
        return (False, 0, "diff_screen")

    # MacBook exact matching
    if sig_a.brand == "apple":
        if ("air" in sig_a.core_tokens) != ("air" in sig_b.core_tokens):
            return (False, 0, "mac_air_vs_pro")
        if ("pro" in sig_a.core_tokens) != ("pro" in sig_b.core_tokens):
            return (False, 0, "mac_pro_mismatch")
        if ("neo" in sig_a.core_tokens) != ("neo" in sig_b.core_tokens):
            return (False, 0, "mac_neo_mismatch")
        if sig_a.cpu_chip and sig_a.cpu_chip == sig_b.cpu_chip and sig_a.ram_gb == sig_b.ram_gb and sig_a.storage_gb == sig_b.storage_gb:
            watt_bonus = 5 if (sig_a.charger_watt and sig_a.charger_watt == sig_b.charger_watt) else 0
            return (True, 95 + watt_bonus, f"mac_exact({sig_a.cpu_chip}/{sig_a.ram_gb}/{sig_a.storage_gb})")
        return (False, 0, "mac_incomplete")

    # Non-Apple laptop: check exact model code overlap first!
    shared_codes = sig_a.model_codes & sig_b.model_codes
    if shared_codes:
        return (True, 100, f"laptop_code({','.join(sorted(shared_codes))})")

    # If both sides declare full model MPN codes (len >= 8) and they are disjoint, never merge via series fallback
    full_a = {c for c in sig_a.model_codes if len(c) >= 8}
    full_b = {c for c in sig_b.model_codes if len(c) >= 8}
    if full_a and full_b and not (full_a & full_b):
        return (False, 0, "diff_full_mpn")

    # Allow prefix code match when one side strips suffix e.g. al1444pr0sp vs al1444pr0sp? handled above.
    # Or series+cpu+ram+storage match when base series code matches (e.g. dc15250, x1404va, e1504fa, 14iph11)
    set_a = set(sig_a.core_tokens)
    set_b = set(sig_b.core_tokens)
    overlap = len(set_a & set_b)
    jaccard = overlap / max(1, len(set_a | set_b))
    # Require either >=1 shared shorter alphanumeric series token (len>=4 with digits) AND same cpu+ram+storage
    digits_alpha_a = {t for t in set_a if len(t) >= 4 and any(c.isdigit() for c in t) and any(c.isalpha() for c in t)}
    digits_alpha_b = {t for t in set_b if len(t) >= 4 and any(c.isdigit() for c in t) and any(c.isalpha() for c in t)}
    shared_series = digits_alpha_a & digits_alpha_b
    if shared_series and sig_a.cpu_chip and sig_a.cpu_chip == sig_b.cpu_chip and sig_a.ram_gb == sig_b.ram_gb and sig_a.storage_gb == sig_b.storage_gb:
        return (True, 92, f"laptop_series_hw({','.join(sorted(shared_series))},{sig_a.cpu_chip})")

    if jaccard >= 0.85 and sig_a.cpu_chip and sig_a.cpu_chip == sig_b.cpu_chip and sig_a.ram_gb == sig_b.ram_gb and sig_a.storage_gb == sig_b.storage_gb:
        return (True, int(jaccard * 100), f"laptop_full_hw({sig_a.cpu_chip})")

    return (False, 0, "no_laptop_match")


def http_get(url: str, timeout: int = 20) -> str:
    req = urllib.request.Request(url, headers=HEADERS)
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="ignore")


def post_json(url: str, payload: Dict[str, Any], extra_headers: Optional[Dict[str, str]] = None) -> Dict[str, Any]:
    hdrs = {**HEADERS, "Content-Type": "application/json", **(extra_headers or {})}
    req = urllib.request.Request(url, data=json.dumps(payload).encode("utf-8"), headers=hdrs)
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8", errors="ignore"))


def parse_json_ld_product(html_text: str) -> Optional[Dict[str, Any]]:
    for raw in re.findall(r'<script[^>]*type=["\']application/ld\+json["\'][^>]*>(.*?)</script>', html_text, re.S | re.I):
        try:
            data = json.loads(raw.strip())
        except Exception:
            continue
        objs = data if isinstance(data, list) else [data]
        for obj in objs:
            if isinstance(obj, dict) and obj.get("@type") == "Product":
                return obj
    return None


def map_raw_specs_to_standard(category: str, raw_attrs: Dict[str, str], title: str) -> Dict[str, Any]:
    specs: Dict[str, Any] = {}
    ram = normalize_ram_gb(title)
    storage = normalize_storage_gb(title)
    cpu_txt = ""
    vga_txt = ""
    os_txt = ""
    screen_val = None
    refresh_val = None
    battery_val = None
    weight_val = None
    rear_cam = ""
    front_cam = ""

    for k_raw, v_raw in raw_attrs.items():
        k = fold_ascii(k_raw)
        v = html_lib.unescape(str(v_raw)).strip()
        if not v:
            continue
        fv = fold_ascii(v)
        if "ram" in k and not ram:
            m = re.search(r"(\d+)\s*gb", fv)
            if m:
                ram = int(m.group(1))
        elif ("bo nho trong" in k or "o cung" in k or "rom" in k or "dung luong" in k) and not storage:
            st = normalize_storage_gb(v)
            if st:
                storage = st
        elif any(w in k for w in ("chip", "cpu", "vi xu ly")) and not cpu_txt:
            cpu_txt = v
        elif any(w in k for w in ("gpu", "card do hoa", "vga")) and not vga_txt:
            vga_txt = v
        elif "he dieu hanh" in k and not os_txt:
            os_txt = v
        elif "kich thuoc man hinh" in k and screen_val is None:
            m = re.search(r"(\d+(?:\.\d+)?)", v)
            if m:
                screen_val = round(float(m.group(1)), 2)
        elif "tan so quet" in k and refresh_val is None:
            m = re.search(r"(\d{2,3})\s*hz", fv)
            if m:
                refresh_val = int(m.group(1))
        elif "pin" in k and battery_val is None:
            m_mah = re.search(r"(\d{3,5})\s*mah", fv)
            m_wh = re.search(r"(\d+(?:\.\d+)?)\s*wh", fv)
            if m_mah:
                battery_val = int(m_mah.group(1))
            elif m_wh:
                battery_val = float(m_wh.group(1))
        elif ("trong luong" in k or "khoi luong" in k) and weight_val is None:
            m_kg = re.search(r"(\d+(?:\.\d+)?)\s*kg", fv)
            m_g = re.search(r"(\d+(?:\.\d+)?)\s*g\b", fv)
            if m_kg:
                weight_val = float(m_kg.group(1))
            elif m_g:
                g = float(m_g.group(1))
                weight_val = round(g / 1000.0, 2) if category == "laptop" else round(g, 1)
        elif "camera sau" in k and not rear_cam:
            rear_cam = v[:120]
        elif "camera truoc" in k and not front_cam:
            front_cam = v[:120]

    if ram:
        specs["ram"] = ram
    if storage:
        specs["storage"] = storage
    if cpu_txt:
        specs["cpu"] = cpu_txt[:150]
    if vga_txt and category == "laptop":
        specs["vga"] = vga_txt[:150]
    if os_txt:
        specs["os"] = os_txt[:100]
    if screen_val:
        specs["screen_size"] = screen_val
    if refresh_val:
        specs["refresh_rate"] = refresh_val
    if battery_val:
        specs["battery"] = battery_val
    if weight_val:
        specs["weight"] = weight_val
    if rear_cam and category == "phone":
        specs["rear_camera"] = rear_cam
    if front_cam and category == "phone":
        specs["front_camera"] = front_cam
    return specs


def fetch_cps_catalog(category: str, limit: int) -> List[Dict[str, Any]]:
    cate_id = "3" if category == "phone" else "380"
    results: List[Dict[str, Any]] = []
    page_size = 100
    page = 1
    while len(results) < limit:
        query = (
            f'query{{products(filter:{{static:{{categories:["{cate_id}"],province_id:30,stock:{{from:1}}}},dynamic:{{}}}},'
            f'page:{page},size:{page_size},sort:[{{view:desc}}])'
            f'{{general{{product_id name url_path sku}}filterable{{price special_price stock_available_id}}}}}}'
        )
        res = post_json(
            CPS_GQL_URL,
            {"query": query},
            {"Origin": "https://cellphones.com.vn", "Referer": "https://cellphones.com.vn/"},
        )
        items = res.get("data", {}).get("products") or []
        if not items:
            break
        for it in items:
            gen = it.get("general") or {}
            flt = it.get("filterable") or {}
            promo = int(flt.get("special_price") or 0)
            base = int(flt.get("price") or 0)
            price = promo if promo >= 100_000 else base
            if price < 1_000_000:
                continue
            orig = base if (promo >= 100_000 and base > promo) else None
            url_path = (gen.get("url_path") or "").lstrip("/")
            if not url_path.endswith(".html"):
                continue
            results.append(
                {
                    "name": gen.get("name") or "",
                    "url": f"https://cellphones.com.vn/{url_path}",
                    "sku": f"CPS-{gen.get('product_id') or gen.get('sku')}",
                    "price": price,
                    "original_price": orig,
                    "in_stock": flt.get("stock_available_id") in (46, None) or price > 0,
                }
            )
            if len(results) >= limit:
                break
        if len(items) < page_size:
            break
        page += 1
        time.sleep(0.25)
    return results


def hydrate_cps_pdp(item: Dict[str, Any], category: str) -> Optional[CandidateProduct]:
    try:
        page_html = http_get(item["url"])
    except Exception:
        return None
    jld = parse_json_ld_product(page_html)
    if not jld:
        return None
    offers = jld.get("offers")
    offer = offers[0] if isinstance(offers, list) and offers else (offers if isinstance(offers, dict) else {})
    avail = str(offer.get("availability") or "")
    in_stock = "OutOfStock" not in avail
    try:
        jld_price = int(float(offer.get("price") or item["price"]))
    except Exception:
        jld_price = item["price"]
    price = jld_price if jld_price >= 500_000 else item["price"]
    orig = item.get("original_price")
    if orig and orig <= price:
        orig = None

    raw_attrs: Dict[str, str] = {}
    for prop in jld.get("additionalProperty") or []:
        if isinstance(prop, dict) and prop.get("name") and prop.get("value"):
            raw_attrs[str(prop["name"])] = str(prop["value"])

    brand_obj = jld.get("brand")
    brand_raw = brand_obj.get("name") if isinstance(brand_obj, dict) else str(brand_obj or "")
    img = jld.get("image")
    if isinstance(img, list):
        img = img[0] if img else None
    if isinstance(img, str) and "/200x/" in img:
        img = img.replace("/200x/", "/x/")

    agg = jld.get("aggregateRating") or {}
    try:
        avg_rating = float(agg["ratingValue"]) if agg.get("ratingValue") else None
    except Exception:
        avg_rating = None
    try:
        review_count = int(agg["reviewCount"]) if agg.get("reviewCount") else 0
    except Exception:
        review_count = 0

    name = str(jld.get("name") or item["name"]).strip()
    specs = map_raw_specs_to_standard(category, raw_attrs, name)
    return CandidateProduct(
        retailer_code="CELLPHONES",
        retailer_name="CellphoneS",
        category_code=category,
        name=name,
        brand_raw=brand_raw,
        url=item["url"],
        retailer_sku=item["sku"][:100],
        price=price,
        original_price=orig,
        in_stock=in_stock,
        image_url=img if isinstance(img, str) and img.startswith("https://") else None,
        avg_rating=avg_rating,
        review_count=review_count,
        specs=specs,
        raw_attributes=raw_attrs,
    )


def fetch_fpt_urls(category: str) -> List[str]:
    sitemap_url = FPT_PHONE_SITEMAP if category == "phone" else FPT_LAPTOP_SITEMAP
    xml_text = http_get(sitemap_url)
    return re.findall(r"<loc>(https://fptshop\.com\.vn/[^<]+)</loc>", xml_text)


def hydrate_fpt_pdp_variants(url: str, category: str) -> List[Tuple[CandidateProduct, bool]]:
    try:
        page_html = http_get(url)
    except Exception:
        return []
    jld = parse_json_ld_product(page_html)
    if not jld:
        return []

    raw_attrs: Dict[str, str] = {}
    for k, v in re.findall(r'"(?:name|displayName)"\s*:\s*"([^"]{2,50})"\s*,\s*"value"\s*:\s*"([^"]{1,100})"', page_html):
        if k not in raw_attrs:
            raw_attrs[k] = v

    brand_obj = jld.get("brand")
    brand_raw = brand_obj.get("name") if isinstance(brand_obj, dict) else str(brand_obj or "")
    img = jld.get("image")
    if isinstance(img, list):
        img = img[0] if img else None
    image_url = img if isinstance(img, str) and img.startswith("https://") else None
    agg = jld.get("aggregateRating") or {}
    try:
        avg_rating = float(agg["ratingValue"]) if agg.get("ratingValue") else None
    except Exception:
        avg_rating = None
    try:
        review_count = int(agg["reviewCount"]) if agg.get("reviewCount") else 0
    except Exception:
        review_count = 0

    base_name = str(jld.get("name") or "").strip()
    if not base_name:
        return []

    spec_items = parse_fpt_spec_variants(page_html)
    if spec_items:
        grouped: Dict[Tuple[Optional[int], Optional[int]], List[Dict[str, Any]]] = {}
        for it in spec_items:
            p_val = it.get("price") or 0
            if p_val < 1_000_000:
                continue
            key = (it.get("ram_gb"), it.get("rom_gb"))
            grouped.setdefault(key, []).append(it)

        if grouped:
            rendered_sku = _extract_rendered_jsonld_sku(page_html) or next(
                (it["code"] for it in spec_items if it.get("is_default_sku")), None
            )
            rendered_rom_gb = next(
                (it.get("rom_gb") for it in spec_items if rendered_sku and it["code"].lower() == rendered_sku.lower()),
                None,
            )

            default_key: Optional[Tuple[Optional[int], Optional[int]]] = None
            for it in spec_items:
                if it.get("is_default_sku") and it.get("inventory", 0) > 0 and (it.get("ram_gb"), it.get("rom_gb")) in grouped:
                    default_key = (it.get("ram_gb"), it.get("rom_gb"))
                    break
            if default_key is None:
                in_stock_keys = [
                    k for k, items in grouped.items() if any(it.get("inventory", 0) > 0 for it in items)
                ]
                if in_stock_keys:
                    default_key = min(
                        in_stock_keys,
                        key=lambda k: min(it["price"] for it in grouped[k] if it.get("inventory", 0) > 0),
                    )
                else:
                    default_key = next(iter(grouped.keys()))

            candidates: List[Tuple[CandidateProduct, bool]] = []
            for key, items in grouped.items():
                v_ram, v_rom = key
                in_stock_items = [it for it in items if it.get("inventory", 0) > 0]
                pool = in_stock_items if in_stock_items else items
                best = min(
                    pool,
                    key=lambda it: (
                        it["price"],
                        not bool(it.get("is_default_sku")),
                        -it.get("inventory", 0),
                    ),
                )
                cand_price = int(best["price"])
                cand_in_stock = best.get("inventory", 0) > 0

                slug = (best.get("slug") or "").lstrip("/")
                if slug.startswith("http://") or slug.startswith("https://"):
                    pinned_url = slug
                elif slug:
                    pinned_url = f"https://fptshop.com.vn/{slug}"
                else:
                    pinned_url = url
                if "sku=" not in pinned_url and best.get("code"):
                    sep = "&" if "?" in pinned_url else "?"
                    pinned_url = f"{pinned_url}{sep}sku={best['code']}"

                cand_name = (best.get("display_name") or "").strip() or base_name
                if category == "phone" and v_rom and not normalize_storage_gb(cand_name):
                    suffix = f"{v_rom // 1024}TB" if v_rom >= 1024 and v_rom % 1024 == 0 else f"{v_rom}GB"
                    cand_name = f"{cand_name} {suffix}"

                specs = map_raw_specs_to_standard(category, raw_attrs, cand_name)
                if v_rom:
                    specs["storage"] = int(v_rom)
                elif specs.get("storage") is None:
                    inferred_st = fpt_extract_storage_gb(cand_name)
                    if inferred_st:
                        specs["storage"] = inferred_st
                if v_ram:
                    specs["ram"] = int(v_ram)
                elif specs.get("ram") is None:
                    inferred_ram = fpt_extract_ram_gb(cand_name, specs.get("storage"))
                    if inferred_ram:
                        specs["ram"] = inferred_ram

                same_rendered = (rendered_sku and best["code"].lower() == rendered_sku.lower()) or (
                    v_rom is not None and rendered_rom_gb is not None and v_rom == rendered_rom_gb
                )
                orig: Optional[int] = None
                if same_rendered and cand_in_stock:
                    rsc_explicit, rsc_orig = _find_fpt_rsc_original_price(decode_next_f_chunks(page_html), cand_price)
                    if rsc_explicit:
                        orig = rsc_orig
                    else:
                        for pat in (
                            r'\\?"(?:originalPrice|marketPrice|priceOrigin|oldPrice)\\?"\s*:\s*(\d{6,11})',
                            r'line-through[^>]*>\s*([0-9.,]{6,15})\s*(?:₫|đ)',
                        ):
                            m_orig = re.search(pat, page_html)
                            if m_orig:
                                val = int(re.sub(r"[^\d]", "", m_orig.group(1)) or 0)
                                if cand_price < val <= cand_price * 2:
                                    orig = val
                                    break

                cand = CandidateProduct(
                    retailer_code="FPTSHOP",
                    retailer_name="FPT Shop",
                    category_code=category,
                    name=cand_name,
                    brand_raw=brand_raw,
                    url=pinned_url,
                    retailer_sku=f"FPT-{best['code']}"[:100],
                    price=cand_price,
                    original_price=orig,
                    in_stock=cand_in_stock,
                    image_url=image_url,
                    avg_rating=avg_rating,
                    review_count=review_count,
                    specs=specs,
                    raw_attributes=raw_attrs,
                )
                candidates.append((cand, key == default_key))

            if candidates:
                return candidates

    offers = jld.get("offers")
    offer = offers[0] if isinstance(offers, list) and offers else (offers if isinstance(offers, dict) else {})
    avail = str(offer.get("availability") or "")
    in_stock = "OutOfStock" not in avail
    try:
        price = int(float(offer.get("price") or 0))
    except Exception:
        price = 0
    if price < 1_000_000:
        return []

    orig = None
    for pat in (
        r'\\?"(?:originalPrice|marketPrice|priceOrigin|oldPrice)\\?"\s*:\s*(\d{6,11})',
        r'line-through[^>]*>\s*([0-9.,]{6,15})\s*(?:₫|đ)',
    ):
        m_orig = re.search(pat, page_html)
        if m_orig:
            val = int(re.sub(r"[^\d]", "", m_orig.group(1)) or 0)
            if price < val <= price * 2:
                orig = val
                break

    name = base_name
    sku = str(jld.get("sku") or url.rstrip("/").split("/")[-1])
    specs = map_raw_specs_to_standard(category, raw_attrs, name)

    # Enrich phone title with storage variant if missing in JSON-LD name e.g. "iPhone 16 Pro Max" + specs.storage=256
    if category == "phone" and specs.get("storage") and not normalize_storage_gb(name):
        st = int(specs["storage"])
        suffix = f"{st // 1024}TB" if st >= 1024 and st % 1024 == 0 else f"{st}GB"
        name = f"{name} {suffix}"

    cand = CandidateProduct(
        retailer_code="FPTSHOP",
        retailer_name="FPT Shop",
        category_code=category,
        name=name,
        brand_raw=brand_raw,
        url=url,
        retailer_sku=f"FPT-{sku}"[:100],
        price=price,
        original_price=orig,
        in_stock=in_stock,
        image_url=image_url,
        avg_rating=avg_rating,
        review_count=review_count,
        specs=specs,
        raw_attributes=raw_attrs,
    )
    return [(cand, True)]


def hydrate_fpt_pdp(url: str, category: str) -> Optional[CandidateProduct]:
    variants = hydrate_fpt_pdp_variants(url, category)
    if not variants:
        return None
    for cand, is_default in variants:
        if is_default:
            return cand
    return variants[0][0]


def ensure_product_offers_schema_and_backfill(cur, dry_run: bool) -> int:
    if dry_run:
        cur.execute("SELECT to_regclass('public.product_offers')")
        exists = cur.fetchone()[0] is not None
        if not exists:
            cur.execute("SELECT COUNT(*) FROM products WHERE product_url IS NOT NULL AND TRIM(product_url) <> ''")
            return int(cur.fetchone()[0])
        cur.execute(
            """
            SELECT COUNT(*) FROM products p
            WHERE p.product_url IS NOT NULL AND TRIM(p.product_url) <> ''
              AND NOT EXISTS (SELECT 1 FROM product_offers o WHERE o.product_url = p.product_url)
            """
        )
        return int(cur.fetchone()[0])

    cur.execute(
        """
        CREATE TABLE IF NOT EXISTS product_offers (
            id BIGSERIAL PRIMARY KEY,
            product_id BIGINT NOT NULL REFERENCES products(id) ON DELETE CASCADE,
            retailer_code VARCHAR(30) NOT NULL,
            retailer_name VARCHAR(100) NOT NULL,
            product_url VARCHAR(1000) NOT NULL UNIQUE,
            retailer_sku VARCHAR(120),
            price BIGINT NOT NULL,
            original_price BIGINT,
            in_stock BOOLEAN NOT NULL DEFAULT TRUE,
            is_active BOOLEAN NOT NULL DEFAULT TRUE,
            last_synced_at TIMESTAMP,
            last_sync_note VARCHAR(255),
            created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        );
        CREATE INDEX IF NOT EXISTS idx_product_offers_product ON product_offers(product_id);
        CREATE INDEX IF NOT EXISTS idx_product_offers_retailer ON product_offers(retailer_code);
        """
    )

    cur.execute(
        """
        SELECT id, sku, price, original_price, is_active, product_url, price_updated_at
        FROM products
        WHERE product_url IS NOT NULL AND TRIM(product_url) <> ''
        """
    )
    rows = cur.fetchall()
    inserted = 0
    for pid, sku, price, orig, is_active, purl, updated_at in rows:
        rcode, rname = detect_retailer(purl)
        cur.execute(
            """
            INSERT INTO product_offers (
                product_id, retailer_code, retailer_name, product_url, retailer_sku,
                price, original_price, in_stock, is_active, last_synced_at, last_sync_note
            )
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s)
            ON CONFLICT (product_url) DO NOTHING
            """,
            (
                pid,
                rcode,
                rname,
                purl.strip(),
                sku,
                price,
                orig if orig and orig > price else None,
                bool(is_active),
                bool(is_active),
                updated_at or datetime.now(VN_TZ).replace(tzinfo=None),
                "BACKFILLED_FROM_PRODUCT",
            ),
        )
        inserted += cur.rowcount
    return inserted


def recompute_product_best_price(cur, product_id: int, now_naive: datetime) -> None:
    cur.execute(
        """
        SELECT id, price, original_price, product_url, in_stock, is_active
        FROM product_offers
        WHERE product_id = %s AND is_active = TRUE
        ORDER BY in_stock DESC, price ASC, id ASC
        """,
        (product_id,),
    )
    offers = cur.fetchall()
    if not offers:
        cur.execute("UPDATE products SET is_active = FALSE, updated_at = %s WHERE id = %s", (now_naive, product_id))
        return

    best = offers[0]
    best_price = int(best[1])
    best_orig = int(best[2]) if best[2] and int(best[2]) > best_price else None
    best_url = best[3]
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
        (best_price, best_orig, best_url, now_naive, now_naive, product_id),
    )
    today_vn = now_naive.date()
    cur.execute(
        """
        INSERT INTO product_price_history (product_id, recorded_date, recorded_at, price, original_price, source, note)
        VALUES (%s, %s, %s, %s, %s, 'MULTI_RETAILER_INGEST', 'BEST_OFFER_UPDATED')
        ON CONFLICT (product_id, recorded_date)
        DO UPDATE SET price = EXCLUDED.price,
                      original_price = EXCLUDED.original_price,
                      recorded_at = EXCLUDED.recorded_at,
                      note = EXCLUDED.note
        """,
        (product_id, today_vn, now_naive, best_price, best_orig),
    )


def prioritize_fpt_urls(urls: List[str], db_sigs: List[Tuple[int, str, int, MatchSignature]], limit: int) -> List[str]:
    """Select FPT URLs likely matching DB products first, plus top recent/popular URLs."""
    db_keys: Set[str] = set()
    for _, _, _, sig in db_sigs:
        for t in sig.core_tokens:
            if len(t) >= 3:
                db_keys.add(t)
        for c in sig.model_codes:
            db_keys.add(c[:6])

    scored: List[Tuple[int, str]] = []
    for u in urls:
        slug = u.rstrip("/").split("/")[-1].lower()
        toks = set(re.findall(r"[a-z0-9]+", slug))
        score = sum(2 for t in toks if t in db_keys)
        scored.append((score, u))

    # Keep top overlap candidates plus head of sitemap (newest/popular models)
    top_overlap = [u for sc, u in sorted(scored, key=lambda x: -x[0]) if sc >= 4]
    selected: List[str] = []
    seen: Set[str] = set()
    for u in top_overlap + urls:
        if u in seen:
            continue
        seen.add(u)
        selected.append(u)
        if len(selected) >= limit:
            break
    return selected


def run_ingestion(args: argparse.Namespace) -> None:
    env = load_env(args.env_file)
    conn = open_db_connection(env)
    cur = conn.cursor()
    now_naive = datetime.now(VN_TZ).replace(tzinfo=None)

    backfill_cnt = ensure_product_offers_schema_and_backfill(cur, dry_run=args.dry_run)
    print(f"[Schema/Backfill] {'Would backfill' if args.dry_run else 'Backfilled'} {backfill_cnt} product_offers from existing products.")

    # Load category IDs and existing products
    cur.execute("SELECT code, id FROM categories")
    cat_id_map = {code: cid for code, cid in cur.fetchall()}

    cur.execute(
        """
        SELECT p.id, c.code, p.name, p.brand, p.price, p.specs, p.product_url
        FROM products p
        JOIN categories c ON p.category_id = c.id
        WHERE p.product_url IS NOT NULL AND TRIM(p.product_url) <> ''
        ORDER BY p.id
        """
    )
    db_rows = cur.fetchall()
    db_index: Dict[str, List[Tuple[int, str, int, MatchSignature]]] = {"phone": [], "laptop": []}
    for pid, ccode, pname, pbrand, pprice, pspecs, purl in db_rows:
        if ccode not in db_index:
            continue
        sig = build_signature(ccode, pname, pbrand or "", pspecs or {})
        db_index[ccode].append((pid, pname, int(pprice), sig))

    print(f"[DB Catalog] Loaded {len(db_index['phone'])} phones and {len(db_index['laptop'])} laptops.")

    # Track best match per (product_id, retailer_code) so a product never gets duplicate offers from the same retailer
    best_per_product_retailer: Dict[Tuple[int, str], Tuple[int, str, int, CandidateProduct, str, int]] = {}
    new_pool: Dict[str, List[CandidateProduct]] = {"phone": [], "laptop": []}
    seen_urls: Set[str] = {r[6].strip() for r in db_rows if r[6]}
    cur.execute("SELECT to_regclass('public.product_offers')")
    if cur.fetchone()[0] is not None:
        cur.execute("SELECT product_url FROM product_offers WHERE product_url IS NOT NULL AND TRIM(product_url) <> ''")
        for (offer_url,) in cur.fetchall():
            seen_urls.add(offer_url.strip())
    seen_base_urls: Set[str] = {u.split("?", 1)[0].rstrip("/") for u in seen_urls}
    print(f"[Seen URLs] Tracking {len(seen_urls)} existing product + offer URLs ({len(seen_base_urls)} base slugs) for idempotency.")

    def consider_candidate(category: str, cand: CandidateProduct, allow_new: bool = True) -> None:
        if cand.url in seen_urls or is_accessory_name(cand.name):
            return
        cand_sig = build_signature(category, cand.name, cand.brand_raw, cand.specs)
        best_match = None
        best_score = -1
        for pid, pname, pprice, dbsig in db_index[category]:
            ok, sc, reason = score_match(dbsig, pprice, cand_sig, cand.price)
            if ok and sc > best_score:
                best_match = (pid, pname, pprice, reason, sc)
                best_score = sc
        if best_match:
            pid, pname, pprice, reason, sc = best_match
            key = (pid, cand.retailer_code)
            prev = best_per_product_retailer.get(key)
            # Prefer higher score, then exact closest price to existing DB price
            if prev is None or (sc, -abs(cand.price - pprice)) > (prev[5], -abs(prev[3].price - pprice)):
                best_per_product_retailer[key] = (pid, pname, pprice, cand, reason, sc)
        elif allow_new and cand.in_stock and cand.price >= 1_500_000 and cand.image_url and len(cand.specs) >= 3:
            new_pool[category].append(cand)

    for category in ("phone", "laptop"):
        print(f"\n=== Scanning category: {category} ===")
        # 1) CellphoneS GraphQL
        cps_items = fetch_cps_catalog(category, args.limit_cps)
        print(f"[CPS {category}] Catalog items fetched via GraphQL: {len(cps_items)}")

        cps_to_hydrate: List[Dict[str, Any]] = []
        for it in cps_items:
            if it["url"] in seen_urls:
                continue
            cand_sig = build_signature(category, it["name"], "", None)
            best_match = None
            best_score = 0
            for pid, pname, pprice, dbsig in db_index[category]:
                ok, sc, reason = score_match(dbsig, pprice, cand_sig, it["price"])
                if ok and sc > best_score:
                    best_match = (pid, pname, pprice, reason)
                    best_score = sc
            if best_match or len(cps_to_hydrate) < args.limit_cps:
                cps_to_hydrate.append(it)

        hydrated_cps_count = 0
        for it in cps_to_hydrate:
            if hydrated_cps_count >= args.max_pdp_per_source:
                break
            cand = hydrate_cps_pdp(it, category)
            hydrated_cps_count += 1
            time.sleep(args.delay)
            if cand:
                consider_candidate(category, cand)

        # 2) FPT Shop Sitemaps
        fpt_all_urls = fetch_fpt_urls(category)
        fpt_target_urls = prioritize_fpt_urls(fpt_all_urls, db_index[category], args.limit_fpt)
        print(f"[FPT {category}] Sitemap URLs={len(fpt_all_urls)}, selected={len(fpt_target_urls)}")

        hydrated_fpt_count = 0
        for url in fpt_target_urls:
            if hydrated_fpt_count >= args.max_pdp_per_source:
                break
            norm_url = url.strip().rstrip("/")
            if url in seen_urls or norm_url in seen_base_urls:
                continue
            variants = hydrate_fpt_pdp_variants(url, category)
            hydrated_fpt_count += 1
            time.sleep(args.delay)
            for cand, is_default in variants:
                consider_candidate(category, cand, allow_new=is_default)

    matched_offers = [(pid, pname, pprice, cand, reason) for (pid, pname, pprice, cand, reason, _) in best_per_product_retailer.values()]

    print(f"\n=== STRICT MATCHES TO EXISTING PRODUCTS ({len(matched_offers)}) ===")
    for pid, pname, pprice, cand, reason in matched_offers:
        print(
            f"  MATCH #{pid} [{pname} | {pprice:,}d]  <==>  "
            f"[{cand.retailer_code}] [{cand.name} | {cand.price:,}d] ({reason})"
        )

    # Deduplicate/cluster genuine new products across CPS + FPT so same product becomes 1 canonical product with 2 offers!
    clustered_new: Dict[str, List[List[CandidateProduct]]] = {"phone": [], "laptop": []}
    for category in ("phone", "laptop"):
        for cand in new_pool[category]:
            cand_sig = build_signature(category, cand.name, cand.brand_raw, cand.specs)
            placed = False
            for group in clustered_new[category]:
                if any(g.retailer_code == cand.retailer_code for g in group):
                    continue
                rep = group[0]
                rep_sig = build_signature(category, rep.name, rep.brand_raw, rep.specs)
                ok, _, _ = score_match(rep_sig, rep.price, cand_sig, cand.price)
                if ok:
                    group.append(cand)
                    placed = True
                    break
            if not placed:
                clustered_new[category].append([cand])

        # Prioritize groups sold at BOTH retailers (len >= 2) first, then highest rating/specs completeness!
        clustered_new[category].sort(key=lambda grp: (-len(grp), -max(g.review_count for g in grp), -len(grp[0].specs)))
        clustered_new[category] = clustered_new[category][: args.max_new_per_cat]

        print(f"\n=== SELECTED NEW {category.upper()} GROUPS ({len(clustered_new[category])}) ===")
        for idx, grp in enumerate(clustered_new[category], 1):
            summary = " + ".join(f"{g.retailer_code}:{g.name}({g.price:,}d)" for g in grp)
            print(f"  NEW #{idx}: {summary}")

    if args.dry_run:
        conn.rollback()
        cur.close()
        conn.close()
        print("\n[DRY-RUN COMPLETE] Zero database mutations were committed.")
        write_github_step_summary(
            dry_run=True,
            matched_offers=matched_offers,
            clustered_new=clustered_new,
            upserted_matches=0,
            inserted_products=0,
            inserted_new_offers=0,
            active_products=None,
            multi_offer_products=None,
            offers_by_retailer=[],
        )
        return

    # Persist matched offers
    touched_products: Set[int] = set()
    upserted_matches = 0
    for pid, _, _, cand, _ in matched_offers:
        cur.execute(
            """
            INSERT INTO product_offers (
                product_id, retailer_code, retailer_name, product_url, retailer_sku,
                price, original_price, in_stock, is_active, last_synced_at, last_sync_note
            )
            VALUES (%s, %s, %s, %s, %s, %s, %s, %s, TRUE, %s, %s)
            ON CONFLICT (product_url) DO UPDATE SET
                price = EXCLUDED.price,
                original_price = EXCLUDED.original_price,
                in_stock = EXCLUDED.in_stock,
                is_active = TRUE,
                last_synced_at = EXCLUDED.last_synced_at,
                last_sync_note = EXCLUDED.last_sync_note,
                updated_at = CURRENT_TIMESTAMP
            """,
            (
                pid,
                cand.retailer_code,
                cand.retailer_name,
                cand.url,
                cand.retailer_sku,
                cand.price,
                cand.original_price,
                cand.in_stock,
                now_naive,
                "INGEST_MATCH_OK",
            ),
        )
        upserted_matches += 1
        touched_products.add(pid)

    # Insert genuine new canonical products + primary image + offers
    inserted_products = 0
    inserted_new_offers = 0
    for category in ("phone", "laptop"):
        cid = cat_id_map.get(category)
        if not cid:
            continue
        for grp in clustered_new[category]:
            grp_sorted = sorted(grp, key=lambda c: (not c.in_stock, c.price))
            best = grp_sorted[0]
            norm_brand = normalize_brand(best.brand_raw, best.name)
            disp_brand = format_display_brand(norm_brand, category, best.brand_raw)

            merged_specs: Dict[str, Any] = {}
            for g in grp_sorted:
                for k, v in g.specs.items():
                    if k not in merged_specs or not merged_specs[k]:
                        merged_specs[k] = v

            # Ensure unique SKU
            sku_candidate = best.retailer_sku[:95]
            cur.execute("SELECT 1 FROM products WHERE sku = %s", (sku_candidate,))
            if cur.fetchone():
                sku_candidate = f"{best.retailer_code[:3]}-{int(time.time())}-{inserted_products}"

            cur.execute(
                """
                INSERT INTO products (
                    category_id, sku, name, brand, stock_quantity, price, original_price,
                    price_updated_at, product_url, avg_rating, review_count, specs, is_active,
                    created_at, updated_at
                )
                VALUES (%s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, %s, TRUE, %s, %s)
                RETURNING id
                """,
                (
                    cid,
                    sku_candidate,
                    best.name[:495],
                    disp_brand,
                    15,
                    best.price,
                    best.original_price if best.original_price and best.original_price > best.price else None,
                    now_naive,
                    best.url,
                    round(best.avg_rating, 2) if best.avg_rating else None,
                    best.review_count or 0,
                    Json(merged_specs),
                    now_naive,
                    now_naive,
                ),
            )
            new_pid = int(cur.fetchone()[0])
            inserted_products += 1

            # Primary image
            img_url = next((g.image_url for g in grp_sorted if g.image_url), None)
            if img_url:
                cur.execute(
                    """
                    INSERT INTO product_images (product_id, image_url, is_primary, display_order)
                    VALUES (%s, %s, TRUE, 0)
                    """,
                    (new_pid, img_url),
                )

            for g in grp_sorted:
                cur.execute(
                    """
                    INSERT INTO product_offers (
                        product_id, retailer_code, retailer_name, product_url, retailer_sku,
                        price, original_price, in_stock, is_active, last_synced_at, last_sync_note
                    )
                    VALUES (%s, %s, %s, %s, %s, %s, %s, %s, TRUE, %s, %s)
                    ON CONFLICT (product_url) DO NOTHING
                    """,
                    (
                        new_pid,
                        g.retailer_code,
                        g.retailer_name,
                        g.url,
                        g.retailer_sku,
                        g.price,
                        g.original_price,
                        g.in_stock,
                        now_naive,
                        "INGEST_NEW_PRODUCT",
                    ),
                )
                inserted_new_offers += cur.rowcount

            touched_products.add(new_pid)

    for pid in touched_products:
        recompute_product_best_price(cur, pid, now_naive)

    conn.commit()
    cur.execute("SELECT COUNT(*) FROM products WHERE is_active = TRUE")
    active_products = cur.fetchone()[0]
    cur.execute("SELECT retailer_code, COUNT(*) FROM product_offers GROUP BY retailer_code ORDER BY COUNT(*) DESC")
    offers_by_retailer = cur.fetchall()
    cur.execute(
        """
        SELECT COUNT(*) FROM (
            SELECT product_id FROM product_offers WHERE is_active = TRUE GROUP BY product_id HAVING COUNT(*) >= 2
        ) t
        """
    )
    multi_offer_products = cur.fetchone()[0]
    cur.close()
    conn.close()

    print("\n=== LIVE INGESTION SUMMARY ===")
    print(f"Upserted matched offers: {upserted_matches}")
    print(f"Inserted new canonical products: {inserted_products} (with {inserted_new_offers} offers)")
    print(f"Total active products in DB: {active_products}")
    print(f"Products with >=2 active retailer offers: {multi_offer_products}")
    print(f"Offers breakdown by retailer: {offers_by_retailer}")
    write_github_step_summary(
        dry_run=False,
        matched_offers=matched_offers,
        clustered_new=clustered_new,
        upserted_matches=upserted_matches,
        inserted_products=inserted_products,
        inserted_new_offers=inserted_new_offers,
        active_products=active_products,
        multi_offer_products=multi_offer_products,
        offers_by_retailer=offers_by_retailer,
    )


def write_github_step_summary(
    *,
    dry_run: bool,
    matched_offers: List[Tuple[int, str, int, CandidateProduct, str]],
    clustered_new: Dict[str, List[List[CandidateProduct]]],
    upserted_matches: int,
    inserted_products: int,
    inserted_new_offers: int,
    active_products: Optional[int],
    multi_offer_products: Optional[int],
    offers_by_retailer: List[Tuple[str, int]],
) -> None:
    summary_path = os.environ.get("GITHUB_STEP_SUMMARY")
    if not summary_path:
        return
    try:
        mode = "DRY-RUN" if dry_run else "LIVE"
        with open(summary_path, "a", encoding="utf-8") as sf:
            sf.write(f"### Weekly Catalog Discovery & Ingest ({mode})\n\n")
            if dry_run:
                sf.write(f"- **Would match existing products:** {len(matched_offers)} offers\n")
                sf.write(
                    f"- **Would insert new products:** "
                    f"{sum(len(v) for v in clustered_new.values())} canonical products\n\n"
                )
            else:
                sf.write(f"- **Upserted matched offers:** {upserted_matches}\n")
                sf.write(f"- **Inserted new products:** {inserted_products} ({inserted_new_offers} offers)\n")
                sf.write(f"- **Total active products:** {active_products}\n")
                sf.write(f"- **Products with >= 2 retailers:** {multi_offer_products}\n")
                sf.write(f"- **Offers by retailer:** {offers_by_retailer}\n\n")

            for cat in ("phone", "laptop"):
                groups = clustered_new.get(cat) or []
                if groups:
                    sf.write(f"#### New {cat} ({len(groups)})\n")
                    for grp in groups:
                        desc = " + ".join(f"**{g.retailer_code}**: {g.name} ({g.price:,} đ)" for g in grp)
                        sf.write(f"- {desc}\n")
                    sf.write("\n")
    except Exception as exc:
        print(f"[Warn] Unable to write GITHUB_STEP_SUMMARY: {exc}")


def parse_args() -> argparse.Namespace:
    p = argparse.ArgumentParser(description="Multi-Retailer Ingestion (TGDD + CellphoneS + FPT Shop)")
    p.add_argument("--env-file", default=os.path.join(os.path.dirname(os.path.dirname(__file__)), ".env"))
    p.add_argument("--dry-run", action="store_true", help="Inspect matches and new candidates without writing to DB")
    p.add_argument("--limit-cps", type=int, default=120, help="Max CellphoneS catalog items per category")
    p.add_argument("--limit-fpt", type=int, default=120, help="Max FPT Shop URLs prioritized per category")
    p.add_argument("--max-pdp-per-source", type=int, default=90, help="Max PDP HTTP fetches per source per category")
    p.add_argument("--max-new-per-cat", type=int, default=15, help="Max new products per category to insert")
    p.add_argument("--delay", type=float, default=0.35, help="Polite delay between PDP HTTP fetches")
    return p.parse_args()


if __name__ == "__main__":
    run_ingestion(parse_args())
