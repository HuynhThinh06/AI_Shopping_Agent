#!/usr/bin/env python3
"""
Idempotent Neon PostgreSQL index optimization for AI Shopping Agent.

Adds missing hot-path indexes (`product_images`, `reviews`), safely drops redundant
non-constraint duplicate indexes (such as `idx_price_history_product_date`), and
updates planner statistics with ANALYZE.
"""

from __future__ import annotations

import os
import psycopg2


def load_env(env_path: str) -> dict[str, str]:
    env: dict[str, str] = {}
    with open(env_path, "r", encoding="utf-8") as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            env[k.strip()] = v.strip().strip('"').strip("'")
    return env


def main() -> None:
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    env = load_env(os.path.join(root, ".env"))

    conn = psycopg2.connect(
        host=env["DB_HOST"],
        port=int(env.get("DB_PORT", 5432)),
        dbname=env["DB_NAME"],
        user=env["DB_USER"],
        password=env["DB_PASSWORD"],
        sslmode="require",
        connect_timeout=15,
    )
    conn.autocommit = True
    cur = conn.cursor()

    # 1. Create missing hot-path indexes
    cur.execute(
        """
        CREATE INDEX IF NOT EXISTS idx_product_images_product_id
        ON product_images (product_id, display_order, id);
        """
    )
    print("[Index] Ensured idx_product_images_product_id")

    cur.execute(
        """
        CREATE INDEX IF NOT EXISTS idx_reviews_product_spam_created
        ON reviews (product_id, is_spam, created_at DESC);
        """
    )
    print("[Index] Ensured idx_reviews_product_spam_created")

    # 2. Safely drop redundant non-constraint duplicate index idx_price_history_product_date
    cur.execute(
        """
        SELECT 1
        FROM pg_class i
        JOIN pg_namespace n ON n.oid = i.relnamespace
        WHERE n.nspname = 'public'
          AND i.relname = 'idx_price_history_product_date'
          AND NOT EXISTS (
              SELECT 1 FROM pg_constraint c WHERE c.conindid = i.oid
          )
        """
    )
    if cur.fetchone():
        cur.execute("DROP INDEX IF EXISTS idx_price_history_product_date;")
        print("[Index] Dropped redundant non-constraint index idx_price_history_product_date")
    else:
        print("[Index] idx_price_history_product_date already absent or constraint-backed (skipped)")

    # 3. Update planner statistics
    cur.execute("ANALYZE product_images, reviews, product_price_history, product_offers, products;")
    print("[Analyze] Updated PostgreSQL statistics")

    # 4. Verify index list & sample query plans
    cur.execute(
        """
        SELECT tablename, indexname
        FROM pg_indexes
        WHERE schemaname = 'public'
          AND tablename IN ('product_images', 'reviews', 'product_price_history', 'product_offers')
        ORDER BY tablename, indexname
        """
    )
    print("[Verify Indexes]", cur.fetchall())

    for label, sql in [
        ("product_images_by_pid", "SELECT image_url FROM product_images WHERE product_id = 232 ORDER BY display_order, id"),
        ("reviews_by_pid", "SELECT * FROM reviews WHERE product_id = 232 AND is_spam = FALSE ORDER BY created_at DESC LIMIT 20"),
    ]:
        cur.execute("EXPLAIN ANALYZE " + sql)
        plan = [r[0] for r in cur.fetchall()]
        print(f"  [{label}]", " | ".join(l.strip() for l in plan if "Scan" in l or "Execution Time" in l))

    cur.close()
    conn.close()


if __name__ == "__main__":
    main()
