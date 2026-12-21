package com.secondHand.SecondHandMarket.domain.product.repository;

import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;

import java.util.Collection;
import java.util.Optional;

public interface ProductRepository extends JpaRepository<Product, Long> {

    // 목록 조회 - 삭제 안 된 것만, 제목 검색 + 페이징
    // JOIN FETCH 사용 이유:
    //   Product → Seller(User) 관계가 LAZY 로딩
    //   목록 조회 시 각 Product마다 SELECT users 쿼리 추가 발생 (N+1 문제)
    //   JOIN FETCH로 한 번의 쿼리에 Product + Seller 함께 조회
    //
    // :keyword IS NULL → keyword가 null이면 조건 무시 (전체 조회)
    // keyword 있으면 제목 LIKE 검색 적용
    @Query("""
        SELECT p FROM Product p
        JOIN FETCH p.seller
        WHERE p.isDeleted = false
        AND (:keyword IS NULL OR p.title LIKE %:keyword%)
        ORDER BY p.createdAt DESC
        """)
    Page<Product> findAllByKeyword(
            @Param("keyword") String keyword,
            Pageable pageable
    );

    // 상세 조회: Seller + Images 한 번에 조회 (N+1 방지)
    // LEFT JOIN FETCH: 이미지 없는 상품도 조회 가능 (INNER JOIN이면 이미지 없는 상품 제외됨)
    // DISTINCT: Product-Image 1:N 조인 시 Product가 이미지 수만큼 중복 조회되는 것 방지
    @Query("""
        SELECT DISTINCT p FROM Product p
        JOIN FETCH p.seller
        LEFT JOIN FETCH p.images
        WHERE p.id = :id AND p.isDeleted = false
        """)
    Optional<Product> findByIdWithImages(@Param("id") Long id);

    // 내가 올린 판매글
    Page<Product> findBySellerIdAndIsDeletedFalse(Long sellerId, Pageable pageable);

    // 조회수 1 증가 (JPQL 벌크 UPDATE)
    //
    // 엔티티 메서드(product.increaseViewCount()) + Dirty Checking 대신 이 쿼리를 쓰는 이유:
    //   1. @Version(낙관적 락)을 올리지 않음
    //      Dirty Checking으로 UPDATE하면 version도 +1 됨
    //      → 구매자가 결제하는 도중 다른 사람이 상세 페이지를 조회하기만 해도 version이 바뀌어
    //        createReady / confirmPayment 커밋 시 낙관적 락 충돌(PRODUCT_CONFLICT)이 발생했음
    //        (최악의 경우 토스 승인은 끝났는데 DB 반영만 실패)
    //      벌크 UPDATE는 version을 건드리지 않음 (Hibernate는 "UPDATE VERSIONED"일 때만 version 증가)
    //   2. 원자적 증가
    //      "읽고 +1 해서 저장"이 아니라 DB에서 view_count = view_count + 1 로 처리
    //      → 동시 조회 시 조회수가 누락되는 lost update 없음
    //   3. updatedAt(@LastModifiedDate)도 바뀌지 않음 → 조회는 "수정"이 아니므로 의도에 맞음
    //
    // 반환값: 실제 UPDATE된 행 수 (삭제된 상품이거나 없는 상품이면 0)
    @Modifying
    @Query("UPDATE Product p SET p.viewCount = p.viewCount + 1 WHERE p.id = :id AND p.isDeleted = false")
    int increaseViewCount(@Param("id") Long id);

    // 주문 처리(결제 완료/실패, 환불 완료, 만료)에서 쓰는 조건부 상품 상태 변경 — Desktop 최종 검토 (a)
    //   UPDATE product SET status = :to, version = version + 1
    //   WHERE id = (그 주문의 상품) AND status IN (:from)
    //
    // 왜 엔티티 updateStatus()(낙관적 락)가 아닌가
    //   이 경로들은 토스 승인/환불이 "이미 끝난 뒤"에 실행됨 → 상품 version 충돌로 실패하면 안 됨
    //   (돈은 빠졌는데 주문이 CONFIRMING으로 남고 "다른 사용자가 먼저 구매" 안내가 나가는 등)
    //   판매자 수정 차단(1-11)이 1차 방어선이지만, 앞으로 상품을 수정하는 기능(찜, 끌어올리기 등)이
    //   하나만 생겨도 같은 문제가 다시 생길 수 있음 → "현재 상태가 from이면 바꾼다"로 version과 무관하게 처리
    //
    // version = version + 1을 직접 올리는 이유
    //   벌크 UPDATE는 @Version을 자동으로 올리지 않음
    //   올리지 않으면, 이 변경과 겹친 판매자 수정·구매자 예약 등 "엔티티 방식" 변경이 충돌을 감지하지 못하고 덮어씀
    //   (조회수 UPDATE만 예외로 version을 올리지 않음 — 위 increaseViewCount 참고)
    //
    // 반환: 바뀐 행 수 (0 = 상품이 이미 다른 상태 → 호출한 쪽은 경고 로그만 남기고 주문 처리는 계속)
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Product p
        SET p.status = :to, p.version = p.version + 1
        WHERE p.id = (SELECT o.product.id FROM Orders o WHERE o.id = :orderId)
          AND p.status IN :from
        """)
    int updateStatusForOrder(@Param("orderId") Long orderId,
                             @Param("from") Collection<ProductStatus> from,
                             @Param("to") ProductStatus to);
}