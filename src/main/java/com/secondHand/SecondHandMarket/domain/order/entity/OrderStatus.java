package com.secondHand.SecondHandMarket.domain.order.entity;

public enum OrderStatus {
    READY,      // 주문 생성
    CONFIRMING,  // 토스 승인 요청 중 (불일치 감지용)
    PAID,       // 결제 완료
    CONFIRMED, // 구매 확정 완료 (환불 불가, 판매자 정산 가능)
    CANCELLED   // 취소
}