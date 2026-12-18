package com.secondHand.SecondHandMarket.domain.order.dto;

import com.secondHand.SecondHandMarket.domain.order.entity.Orders;

// 결제 처리(승인/복구)에 필요한 주문 정보만 담은 불변 스냅샷
//
// 엔티티(Orders) 대신 이 값을 넘기는 이유:
//   결제 승인은 "짧은 트랜잭션 → 트랜잭션 밖에서 토스 호출 → 짧은 트랜잭션" 구조
//   (DB 락/커넥션을 잡은 채 수 초 걸리는 외부 API를 호출하지 않기 위해)
//   트랜잭션이 끝난 엔티티를 들고 다니면 LAZY 로딩 오류나 오래된 상태로 덮어쓰기 위험이 있음
//   → 판단에 필요한 기본 값(id, 토스 주문번호, 금액)만 복사해서 전달
public record PaymentTarget(
        Long orderId,
        String tossOrderId,
        int totalPrice      // 주문 생성 시점에 스냅샷한 결제 금액 (토스 금액 검증 기준)
) {
    public static PaymentTarget of(Orders order) {
        return new PaymentTarget(order.getId(), order.getTossOrderId(), order.getTotalPrice());
    }
}
