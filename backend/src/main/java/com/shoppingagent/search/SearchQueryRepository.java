package com.shoppingagent.search;

import com.shoppingagent.shared.entity.SearchQuery;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface SearchQueryRepository extends JpaRepository<SearchQuery, Long> {
    @EntityGraph(attributePaths = {"categoryDetected"})
    List<SearchQuery> findTop10ByOrderByIdDesc();

    @EntityGraph(attributePaths = {"categoryDetected"})
    List<SearchQuery> findTop10ByOrderByCreatedAtDesc();

    List<SearchQuery> findTop20ByUserIdOrderByCreatedAtDesc(Integer userId);

    @Query("SELECT sq FROM SearchQuery sq WHERE LOWER(sq.user.email) = LOWER(:email) ORDER BY sq.createdAt DESC")
    List<SearchQuery> findTop20ByUserEmailOrderByCreatedAtDesc(@Param("email") String email);

    List<SearchQuery> findTop20BySessionIdOrderByCreatedAtDesc(String sessionId);

    @Modifying
    @Query("UPDATE SearchQuery sq SET sq.user = null WHERE sq.user.id = :userId AND (sq.isTestQuery IS NULL OR sq.isTestQuery = false)")
    int detachUserHistory(@Param("userId") Integer userId);
}
