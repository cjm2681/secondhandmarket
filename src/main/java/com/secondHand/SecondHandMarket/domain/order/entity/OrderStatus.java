package com.secondHand.SecondHandMarket.domain.order.entity;

import java.util.EnumSet;
import java.util.Set;

public enum OrderStatus {
    READY,      // 주문 생성
    CONFIRMING,  // 토스 승인 요청 중 (불일치 감지용)
    PAID,       // 결제 완료
    CONFIRMED, // 구매 확정 완료 (환불 불가, 판매자 정산 가능)
    CANCELLING, // 환불 진행 중 (PAID 주문 취소 → 토스 취소 API 결과 대기, 불일치 감지용)
                //   CONFIRMING과 같은 역할: 토스 호출 "전에" 커밋해 두어, 이후 단계가 실패해도
                //   배치(PaymentSyncScheduler.syncCancellingOrders)가 감지·복구할 수 있게 함
    CANCELLED;  // 취소

    // [1-E] "진행 중인 주문" — 상품에 이 상태의 주문이 있으면 판매자가 상품을 변경/수정/삭제할 수 없음
    //   READY: 구매자가 결제창에 있음 (상품 RESERVED)
    //   CONFIRMING: 토스 승인 진행 중
    //   PAID: 결제 완료, 구매 확정 전 (환불 가능)
    //   CANCELLING: 환불 진행 중
    //   (CONFIRMED / CANCELLED는 끝난 주문이라 포함하지 않음)
    public static final Set<OrderStatus> ACTIVE = EnumSet.of(READY, CONFIRMING, PAID, CANCELLING);
}
