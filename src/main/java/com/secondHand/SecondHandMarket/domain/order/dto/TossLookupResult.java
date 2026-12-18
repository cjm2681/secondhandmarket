package com.secondHand.SecondHandMarket.domain.order.dto;

// 토스 결제 조회 API(GET /v1/payments/orders/{orderId}) 결과
//
//   FOUND      : 결제 정보가 있음 → payment.status로 판단
//   NOT_FOUND  : 404 NOT_FOUND_PAYMENT — 토스에 이 주문번호의 결제 자체가 없음
//                (실측 2026-12-18: 결제창을 거치지 않은 주문을 조회하면 이 응답)
//                → "돈이 빠졌을 수 없음"을 뜻하지만,
//                  우리 orderId가 결제창에 넘긴 값과 다를 때(형식 버그)에도 나올 수 있으므로
//                  즉시 실패 처리는 배치에서만, 일정 시간이 지난 주문에만 적용
//   UNAVAILABLE: 조회 자체 실패 (타임아웃, 5xx, NOT_FOUND_PAYMENT_SESSION 등) → 판단 보류
public record TossLookupResult(
        Type type,
        TossPaymentInfo payment   // FOUND일 때만 값 있음
) {

    public enum Type { FOUND, NOT_FOUND, UNAVAILABLE }

    public static TossLookupResult found(TossPaymentInfo payment) {
        return new TossLookupResult(Type.FOUND, payment);
    }

    public static TossLookupResult notFound() {
        return new TossLookupResult(Type.NOT_FOUND, null);
    }

    public static TossLookupResult unavailable() {
        return new TossLookupResult(Type.UNAVAILABLE, null);
    }
}
