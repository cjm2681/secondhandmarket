package com.secondHand.SecondHandMarket.domain.order.repository;

import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Orders, Long> {

    // 내 구매 내역 (최신순)
    @Query("""
        SELECT o FROM Orders o
        JOIN FETCH o.product p
        JOIN FETCH p.seller
        WHERE o.buyer.id = :buyerId
        ORDER BY o.createdAt DESC
        """)
    List<Orders> findByBuyerIdWithProduct(@Param("buyerId") Long buyerId);

    // 판매자 입장 판매 내역
    @Query("""
        SELECT o FROM Orders o
        JOIN FETCH o.product p
        JOIN FETCH o.buyer
        WHERE p.seller.id = :sellerId
        ORDER BY o.createdAt DESC
        """)
    List<Orders> findBySellerId(@Param("sellerId") Long sellerId);

    // 특정 상태로 바뀐 지 일정 시간이 지난 주문 조회 (CONFIRMING 복구 배치용)
    // updatedAt = 마지막 상태 변경 시각 (조건부 UPDATE에서 직접 갱신 — updateStatusIf 주석 참고)
    // 배치는 id/tossOrderId/totalPrice 같은 기본 컬럼만 쓰므로 연관관계 fetch join 불필요
    List<Orders> findByStatusAndUpdatedAtBefore(OrderStatus status, LocalDateTime time);

    // 조건부 상태 전이: 현재 상태가 from일 때만 to로 변경
    //   UPDATE orders SET status = :to, updated_at = :now WHERE id = :id AND status = :from
    //
    // 왜 엔티티 메서드 + Dirty Checking이 아니라 조건부 UPDATE인가:
    //   CONFIRMING 주문은 사용자 요청 / 웹훅 / 배치 세 곳에서 동시에 건드릴 수 있음
    //   Orders에는 @Version이 없어서, 엔티티 저장 방식이면 "먼저 읽어둔 오래된 상태"로 덮어써버림
    //   예) 배치가 READY 주문을 읽음 → 그 사이 사용자가 결제 승인(CONFIRMING) → 배치가 CANCELLED로 덮어씀
    //       → 결제는 됐는데 주문 취소 + 상품 재판매
    //   조건부 UPDATE는 DB가 "지금 상태가 from인가"를 원자적으로 확인 → 늦게 온 쪽은 0건 갱신으로 끝남
    //
    // 반환값: 실제로 바뀐 행 수 (1 = 내가 전이시킴, 0 = 다른 경로가 이미 다른 상태로 바꿈 → 아무것도 하지 말 것)
    //
    // updatedAt = :now를 직접 넣는 이유:
    //   벌크 UPDATE는 영속성 컨텍스트를 거치지 않아 @LastModifiedDate가 동작하지 않음
    //   배치는 "CONFIRMING이 된 지 N분 지났는가"를 updatedAt으로 판단하므로 반드시 갱신해야 함
    //   :now는 DB NOW()가 아니라 Java LocalDateTime.now() → @LastModifiedDate(Java 시간)와 기준 통일
    //
    // clearAutomatically = true: UPDATE 후 1차 캐시를 비움 → 같은 트랜잭션에서 다시 조회하면 DB 최신값을 읽음
    // flushAutomatically = true: UPDATE 전에 대기 중인 변경을 먼저 DB에 반영 → 캐시를 비울 때 변경이 유실되지 않음
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Orders o SET o.status = :to, o.updatedAt = :now WHERE o.id = :id AND o.status = :from")
    int updateStatusIf(@Param("id") Long id,
                       @Param("from") OrderStatus from,
                       @Param("to") OrderStatus to,
                       @Param("now") LocalDateTime now);

    // 환불 시작: PAID일 때만 CANCELLING으로 바꾸면서, 이번 취소 시도의 멱등키를 함께 저장
    //   UPDATE orders SET status='CANCELLING', cancel_idempotency_key=:key, updated_at=:now
    //   WHERE id=:id AND status='PAID'
    // 상태 변경과 멱등키 저장을 한 문장으로 처리 → "CANCELLING인데 키가 없는" 중간 상태가 생기지 않음
    // 반환값/clearAutomatically/updatedAt 직접 갱신 이유는 updateStatusIf와 동일
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
        UPDATE Orders o
        SET o.status = com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus.CANCELLING,
            o.cancelIdempotencyKey = :key,
            o.updatedAt = :now
        WHERE o.id = :id
          AND o.status = com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus.PAID
        """)
    int startCancelling(@Param("id") Long id,
                        @Param("key") String idempotencyKey,
                        @Param("now") LocalDateTime now);

    boolean existsByBuyerIdAndProductIdAndStatus(
            Long buyerId, Long productId, OrderStatus status);

    // 기존 deleteBy 대신 findBy로 변경
    Optional<Orders> findByBuyerIdAndProductIdAndStatus(
            Long buyerId, Long productId, OrderStatus status);

    Optional<Orders> findByTossOrderId(String tossOrderId);


    // PAID 상태이면서 특정 시간 이전에 생성된 주문 조회
    List<Orders> findByStatusAndCreatedAtBefore(OrderStatus status, LocalDateTime dateTime);

}