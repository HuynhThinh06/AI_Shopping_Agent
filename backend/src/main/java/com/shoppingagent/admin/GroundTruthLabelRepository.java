package com.shoppingagent.admin;

import com.shoppingagent.shared.entity.GroundTruthLabel;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface GroundTruthLabelRepository extends JpaRepository<GroundTruthLabel, Integer> {

    @Query(value = """
            SELECT gt.query_id, sq.query_text, gt.product_id
            FROM ground_truth_labels gt
            JOIN search_queries sq ON sq.id = gt.query_id
            WHERE gt.is_relevant = true
            ORDER BY gt.query_id, gt.product_id
            """, nativeQuery = true)
    List<Object[]> findAllRelevantLabelsRaw();

    @Query(value = """
            WITH gt_keys AS (
                SELECT DISTINCT TRIM(REGEXP_REPLACE(LOWER(sq.query_text), '[^[:alnum:]]+', ' ', 'g')) AS norm_key
                FROM ground_truth_labels gt
                JOIN search_queries sq ON sq.id = gt.query_id
                WHERE gt.is_relevant = true
            ),
            ranked_runs AS (
                SELECT sq.id,
                       sq.query_text,
                       ROW_NUMBER() OVER (
                           PARTITION BY TRIM(REGEXP_REPLACE(LOWER(sq.query_text), '[^[:alnum:]]+', ' ', 'g'))
                           ORDER BY sq.id DESC
                       ) AS rn
                FROM search_queries sq
                WHERE EXISTS (SELECT 1 FROM search_results sr0 WHERE sr0.query_id = sq.id)
                  AND TRIM(REGEXP_REPLACE(LOWER(sq.query_text), '[^[:alnum:]]+', ' ', 'g')) IN (SELECT norm_key FROM gt_keys)
            )
            SELECT rr.id, rr.query_text, sr.product_id
            FROM ranked_runs rr
            JOIN search_results sr ON sr.query_id = rr.id
            WHERE rr.rn = 1 AND sr.rank_position <= 5
            ORDER BY rr.id DESC, sr.rank_position ASC
            """, nativeQuery = true)
    List<Object[]> findLatestSearchRunsRaw();
}
