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
            SELECT sq.id, sq.query_text, sr.product_id
            FROM search_queries sq
            JOIN search_results sr ON sr.query_id = sq.id
            ORDER BY sq.id DESC, sr.rank_position ASC
            """, nativeQuery = true)
    List<Object[]> findLatestSearchRunsRaw();
}
