package com.secondHand.SecondHandMarket.domain.order.entity;

public enum OrderStatus {
    READY,      // 주문 생성
    CONFIRMING,  // 토스 승인 요청 중 (불일치 감지용)
    PAID,       // 결제 완료
    CONFIRMED, // 구매 확정 완료 (환불 불가, 판매자 정산 가능)
    CANCELLING, // 환불 진행 중 (PAID 주문 취소 → 토스 취소 API 결과 대기, 불일치 감지용)
                //   CONFIRMING과 같은 역할: 토스 호출 "전에" 커밋해 두어, 이후 단계가 실패해도
                //   배치(PaymentSyncScheduler.syncCancellingOrders)가 감지·복구할 수 있게 함
    CANCELLED   // 취소
}