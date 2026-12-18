package com.secondHand.SecondHandMarket.domain.order.dto;

// 토스 결제 승인 API 호출 결과
//
// 이전에는 "200이면 성공, 아니면 예외"로만 처리했지만, 실제로는 세 갈래로 나눠야 함
//   APPROVED   : HTTP 200 + Payment 객체 응답
//                ※ 200이어도 status가 DONE이 아닐 수 있음 (가상계좌는 WAITING_FOR_DEPOSIT)
//                  → 호출하는 쪽에서 payment.status / totalAmount를 반드시 다시 확인
//   REJECTED   : 토스가 오류 응답을 줌 (4xx/5xx)
//                ※ 4xx라도 실제로는 성공일 수 있음 (ALREADY_PROCESSED_PAYMENT: 이미 승인된 결제에 중복 요청)
//                  → 오류 코드만 보고 실패로 단정하지 말고 토스 조회 API로 실제 상태를 확인
//   NO_RESPONSE: 타임아웃/네트워크 오류로 응답을 못 받음 → 승인됐는지 알 수 없음 → 조회로 확인
public record TossConfirmResult(
        Type type,
        TossPaymentInfo payment,   // APPROVED일 때만 값 있음
        int httpStatus,            // NO_RESPONSE면 0
        String errorCode           // REJECTED일 때 토스 오류 코드 (예: REJECT_CARD_PAYMENT)
) {

    public enum Type { APPROVED, REJECTED, NO_RESPONSE }

    public static TossConfirmResult approved(TossPaymentInfo payment) {
        return new TossConfirmResult(Type.APPROVED, payment, 200, null);
    }

    public static TossConfirmResult rejected(int httpStatus, String errorCode) {
        return new TossConfirmResult(Type.REJECTED, null, httpStatus, errorCode);
    }

    public static TossConfirmResult noResponse() {
        return new TossConfirmResult(Type.NO_RESPONSE, null, 0, null);
    }
}
