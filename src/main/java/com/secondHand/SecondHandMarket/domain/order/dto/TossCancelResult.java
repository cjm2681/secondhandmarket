package com.secondHand.SecondHandMarket.domain.order.dto;

// 토스 결제 취소 API(POST /v1/payments/{paymentKey}/cancel) 호출 결과
//
//   APPROVED : HTTP 200 + Payment 객체 → payment.status가 CANCELED인지 호출하는 쪽에서 확인
//   REJECTED : "확실한" 오류 응답 (4xx, 단 409 IDEMPOTENT_REQUEST_PROCESSING 제외)
//              토스가 요청을 받아서 처리하지 않겠다고 답한 것
//              ※ 400 ALREADY_CANCELED_PAYMENT(이미 취소됨)도 여기 → 조회하면 CANCELED라 완료 처리됨
//   UNCERTAIN: 결과를 알 수 없음 — 무응답(타임아웃/네트워크), 5xx, 409 IDEMPOTENT_REQUEST_PROCESSING
//              토스가 아직 취소를 처리하는 중일 수 있음
//              → 이때 조회 결과가 DONE이어도 PAID로 되돌리면 안 됨
//                (잠시 뒤 환불이 끝나면 "환불됐는데 PAID" → 구매 확정 시 판매자 포인트까지 적립되는 문제)
//              → CANCELLING으로 두고 배치가 10분 뒤 판단
//
// 결제 승인(TossConfirmResult)과 결과를 다르게 나누는 이유:
//   승인은 "DONE이면 성공"으로 가는 쪽이라 늦게 알아도 손해가 없지만,
//   취소에서 성급하게 PAID로 되돌리는 것은 돈 문제로 이어지므로 "확실한 거절"만 따로 구분해야 함
public record TossCancelResult(
        Type type,
        TossPaymentInfo payment,   // APPROVED일 때만 값 있음
        int httpStatus,            // 무응답이면 0
        String errorCode           // 오류 응답의 토스 코드
) {

    public enum Type { APPROVED, REJECTED, UNCERTAIN }

    public static TossCancelResult approved(TossPaymentInfo payment) {
        return new TossCancelResult(Type.APPROVED, payment, 200, null);
    }

    public static TossCancelResult rejected(int httpStatus, String errorCode) {
        return new TossCancelResult(Type.REJECTED, null, httpStatus, errorCode);
    }

    public static TossCancelResult uncertain(int httpStatus, String errorCode) {
        return new TossCancelResult(Type.UNCERTAIN, null, httpStatus, errorCode);
    }
}
