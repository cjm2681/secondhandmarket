package com.secondHand.SecondHandMarket.domain.board.repository;

import com.secondHand.SecondHandMarket.domain.board.entity.Board;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface BoardRepository extends JpaRepository<Board, Long> {

    @Query("""
        SELECT b FROM Board b
        JOIN FETCH b.user
        WHERE b.isDeleted = false
        AND (:keyword IS NULL OR b.title LIKE %:keyword%)
        ORDER BY b.createdAt DESC
        """)
    Page<Board> findAllByKeyword(
            @Param("keyword") String keyword,
            Pageable pageable
    );

    // 상세 조회 - 댓글까지 한 번에
    @Query("""
        SELECT DISTINCT b FROM Board b
        JOIN FETCH b.user
        WHERE b.id = :id AND b.isDeleted = false
        """)
    Optional<Board> findByIdWithUser(@Param("id") Long id);

    Page<Board> findByUserIdAndIsDeletedFalse(Long userId, Pageable pageable);

    // 조회수 1 증가 (JPQL 벌크 UPDATE)
    // 엔티티 Dirty Checking("읽고 +1 해서 저장") 대신 DB에서 view_count = view_count + 1 로 처리
    // → 동시 조회 시 조회수 누락(lost update) 방지, 게시글 updatedAt(수정일)도 바뀌지 않음
    @Modifying
    @Query("UPDATE Board b SET b.viewCount = b.viewCount + 1 WHERE b.id = :id AND b.isDeleted = false")
    int increaseViewCount(@Param("id") Long id);


}