package com.secondHand.SecondHandMarket.domain.order.controller;

import com.secondHand.SecondHandMarket.domain.order.dto.TossWebhookRequest;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

// 토스페이먼츠 웹훅 수신 (/api/webhook/toss, SecurityConfig에서 permitAll)
//
// 이전 코드의 문제
//   1. payload의 status를 그대로 믿음 → 인증 없는 엔드포인트라 누구나
//      {"eventType":"PAYMENT_STATUS_CHANGED","data":{"orderId":"...","status":"DONE"}}를 보내면
//      결제 없이 주문이 PAID/SOLD가 됐음
//   2. data가 없으면 NPE → 500
//   3. ABORTED/EXPIRED 처리에서 Orders.cancel()이 CONFIRMING을 허용하지 않아 항상 예외 → 500
//      → 토스가 실패로 보고 같은 웹훅을 계속 재전송
//
// 지금 방식
//   웹훅은 "이 주문의 결제 상태가 바뀌었다"는 알림으로만 사용
//   → 주문번호만 꺼내서 토스 조회 API(우리 시크릿 키로 직접 조회 — 위조 불가)로 실제 상태를 확인
//   → 판단은 사용자 요청·배치와 같은 규칙(PaymentResultHandler)
//
// 응답은 항상 200
//   토스는 200이 아니면 웹훅을 재전송함. 처리 실패(토스 조회 실패 등)여도 CONFIRMING 주문은
//   PaymentSyncScheduler가 주기적으로 복구하므로, 여기서는 조용히 넘어가고 재전송 폭주를 막음
@RestController
@RequestMapping("/api/webhook")
@RequiredArgsConstructor
@Slf4j
public class WebhookController {

    private static final String PAYMENT_STATUS_CHANGED = "PAYMENT_STATUS_CHANGED";

    private final PaymentResultHandler paymentResultHandler;

    @PostMapping("/toss")
    public ResponseEntity<Void> handleTossWebhook(@RequestBody(required = false) TossWebhookRequest request) {
        try {
            // null 방어: 본문/데이터/주문번호가 없으면 처리할 것이 없음
            if (request == null || request.getData() == null || request.getData().getOrderId() == null) {
                log.warn("[웹훅] 주문번호 없는 요청 무시");
                return ResponseEntity.ok().build();
            }

            String tossOrderId = request.getData().getOrderId();
            log.info("[웹훅] 수신 - eventType: {}, tossOrderId: {}", request.getEventType(), tossOrderId);

            // 결제 상태 변경 이벤트만 처리
            if (!PAYMENT_STATUS_CHANGED.equals(request.getEventType())) {
                return ResponseEntity.ok().build();
            }

            // payload의 status는 사용하지 않음 → 토스 조회로 재확인 후 처리
            paymentResultHandler.handleWebhook(tossOrderId);

        } catch (Exception e) {
            // 어떤 오류든 200 반환 (복구는 배치 담당) — 원인 추적용 로그만 남김
            log.error("[웹훅] 처리 중 오류 (배치가 복구 예정): {}", e.toString());
        }
        return ResponseEntity.ok().build();
    }
}
