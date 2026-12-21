package com.secondHand.SecondHandMarket.domain.order.entity;

import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "orders")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Builder
@AllArgsConstructor
public class Orders extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "buyer_id", nullable = false)
    private User buyer;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "product_id", nullable = false)
    private Product product;

    @Column(nullable = false)
    private int totalPrice;     // 구매 시점 가격 스냅샷

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(20)")
    @Builder.Default
    private OrderStatus status = OrderStatus.READY;


    @Column(nullable = false, unique = true)
    private String tossOrderId;  // 토스에 보낼 고유 주문번호

    // 토스 결제 취소 API의 멱등키 (Idempotency-Key 헤더 값)
    //
    // 취소 "시도"마다 새로 만든다 (주문마다 고정하지 않음)
    //   토스 멱등키는 같은 키로 다시 요청하면 15일 동안 "첫 응답"을 그대로 돌려줌 (공식 문서 확인)
    //   → 주문마다 고정하면, 첫 취소가 실패로 끝나 PAID로 되돌린 뒤 사용자가 다시 취소해도
    //     같은 실패 응답만 반복되어 영영 환불할 수 없게 됨
    //   → PAID → CANCELLING으로 바꿀 때마다 새 UUID를 저장하고, 그 시도 안에서만 같은 키를 사용
    //
    // 값은 조건부 UPDATE(OrderRepository.startCancelling)로만 기록 → 엔티티에는 조회용 getter만 둠
    @Column(length = 64)
    private String cancelIdempotencyKey;

    // [1-B/1-C] 주문 상태 전이는 엔티티 메서드가 아니라 OrderRepository의 조건부 UPDATE로만 처리한다.
    //   결제 승인: READY → CONFIRMING → PAID / CANCELLED
    //   취소/환불: READY → CANCELLED, PAID → CANCELLING → CANCELLED / PAID(복구)
    //   구매 확정: PAID → CONFIRMED
    //   사용자 요청·웹훅·배치가 동시에 같은 주문을 건드릴 수 있어서,
    //   "현재 상태가 X일 때만" 바꾸는 원자적 처리가 필요하기 때문 (OrderStatusUpdater 참고)
    //   예) 구매 확정과 환불이 동시에 오면, 엔티티 방식은 오래된 PAID를 보고 둘 다 성공해
    //       "환불도 되고 판매자 포인트도 적립"되는 문제가 생김 → 조건부 UPDATE는 한쪽만 성공

}