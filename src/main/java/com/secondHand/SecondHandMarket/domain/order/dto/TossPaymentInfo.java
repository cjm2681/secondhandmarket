package com.secondHand.SecondHandMarket.domain.order.dto;

import tools.jackson.databind.JsonNode;

// 토스 Payment 객체 중 우리 서버가 판단에 쓰는 필드만 담은 값 객체
// (토스 승인 API / 조회 API 모두 같은 Payment 객체를 응답으로 줌)
//
// status    : 토스 결제 상태
//             READY(인증 전) / IN_PROGRESS(인증 완료, 승인 대기) / DONE(승인 완료)
//             ABORTED(승인 실패) / EXPIRED(유효시간 경과) / CANCELED(전액 취소)
//             PARTIAL_CANCELED(부분 취소) / WAITING_FOR_DEPOSIT(가상계좌 입금 대기)
// paymentKey: 토스 결제 고유 키 — 나중에 환불(취소 API) 호출에 반드시 필요
//             배치/웹훅 복구 시 이 값을 저장해야 함 (이전에는 빈 문자열로 저장되던 버그)
// totalAmount: 결제 금액 — 복구 경로에서 DB의 totalPrice와 비교해 금액 위변조/불일치 방어
// orderId   : 우리가 결제창에 넘긴 tossOrderId
public record TossPaymentInfo(
        String status,
        String paymentKey,
        long totalAmount,
        String orderId
) {

    public static final String DONE = "DONE";

    // 토스 응답 JSON → TossPaymentInfo
    // 이전 코드는 문자열 indexOf("\"status\":\"")로 잘라냈음
    //   → 필드 순서나 중첩 객체(취소 내역 등)에 같은 이름이 있으면 엉뚱한 값을 읽을 위험
    //   → JSON 트리 파싱으로 최상위 필드만 정확히 읽음
    public static TossPaymentInfo from(JsonNode node) {
        return new TossPaymentInfo(
                node.path("status").asString(null),
                node.path("paymentKey").asString(null),
                node.path("totalAmount").asLong(-1),
                node.path("orderId").asString(null)
        );
    }

    public boolean isDone() {
        return DONE.equals(status);
    }
}
