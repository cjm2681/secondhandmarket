package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.dto.TossCancelResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossLookupResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentInfo;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

// 토스가 알려준 결제 상태를 보고 주문을 어떻게 처리할지 "판단"하는 곳
// (사용자 승인 요청 / 웹훅 / CONFIRMING 복구 배치가 모두 이 판단 규칙을 공유)
//
// 판단 규칙 (docs/BEFORE_CHANGE.md 1-4 "[실측 2026-12-18] 판단 규칙 확정안")
//   토스 status                         처리
//   ─────────────────────────────────  ─────────────────────────────────────
//   DONE + 금액 일치                     성공 (PAID/SOLD, 토스가 준 paymentKey 저장)
//   DONE + 금액/주문번호 불일치           처리 보류 + log.error (관리자 확인)
//   ABORTED / EXPIRED / CANCELED        실패 (CANCELLED, 상품 SALE)
//   404 결제 없음                        배치에서만 실패 / 사용자 요청·웹훅은 보류
//   IN_PROGRESS / READY                 보류 (토스가 10분 뒤 EXPIRED로 바꾸면 배치가 실패 처리)
//   조회 실패                            보류
//   그 외 (WAITING_FOR_DEPOSIT 등)       보류 + log.error (정의하지 않은 상태는 추측하지 않음)
//
// 트랜잭션: 이 클래스는 트랜잭션을 갖지 않음 (토스 API 호출이 섞여 있으므로)
//   실제 DB 변경은 OrderStatusUpdater의 짧은 트랜잭션 메서드가 조건부 UPDATE로 수행
@Service
@RequiredArgsConstructor
@Slf4j
public class PaymentResultHandler {

    private final TossPaymentService tossPaymentService;
    private final OrderStatusUpdater orderStatusUpdater;

    // 판단 결과
    //   PAID    : 결제 완료 확정 (이번에 처리했거나, 다른 경로가 이미 처리)
    //   FAILED  : 결제 실패 확정 (주문 CANCELLED, 상품 SALE)
    //   PENDING : 아직 판단 불가 → 주문은 CONFIRMING 유지, 배치/웹훅이 다시 확인
    public enum Outcome { PAID, FAILED, PENDING }

    // 토스 Payment 정보(승인 응답 또는 조회 결과)로 판단
    public Outcome applyPaymentInfo(PaymentTarget target, TossPaymentInfo payment) {
        String status = payment.status();

        if (payment.isDone()) {
            // 복구 경로는 사람이 보지 않는 곳 → 금액/주문번호를 한 번 더 확인 (방어 코드)
            // 승인 API 응답도 200이라고 바로 믿지 않고 status·금액을 확인 (가상계좌는 200이어도 입금 전)
            if (payment.totalAmount() != target.totalPrice()
                    || (payment.orderId() != null && !payment.orderId().equals(target.tossOrderId()))) {
                log.error("[결제 판단] DONE이지만 금액/주문번호 불일치 → 처리 보류, 관리자 확인 필요 - "
                                + "orderId: {}, tossOrderId: {}, 주문금액: {}, 토스금액: {}, 토스orderId: {}",
                        target.orderId(), target.tossOrderId(), target.totalPrice(),
                        payment.totalAmount(), payment.orderId());
                return Outcome.PENDING;
            }
            if (orderStatusUpdater.completePayment(target.orderId(), payment.paymentKey())) {
                return Outcome.PAID;
            }
            return outcomeOfCurrentStatus(target.orderId());
        }

        switch (status == null ? "" : status) {
            case "ABORTED", "EXPIRED", "CANCELED" -> {
                // 토스가 확정한 실패 → 돈이 빠지지 않았거나 이미 취소됨
                if (orderStatusUpdater.failPayment(target.orderId())) {
                    return Outcome.FAILED;
                }
                return outcomeOfCurrentStatus(target.orderId());
            }
            case "IN_PROGRESS", "READY" -> {
                // 결제창 인증은 됐지만 승인이 안 된 상태 (일시 오류 등)
                // 토스는 인증 후 10분 안에 승인이 없으면 EXPIRED로 바꿈 → 그때 배치가 실패 처리
                log.info("[결제 판단] 토스 status={} → 보류 - orderId: {}", status, target.orderId());
                return Outcome.PENDING;
            }
            default -> {
                // WAITING_FOR_DEPOSIT(가상계좌 입금 대기), PARTIAL_CANCELED 등
                // 이 서비스는 카드 결제만 지원 → 정의하지 않은 상태는 성공/실패로 추측하지 않고 보류
                log.error("[결제 판단] 처리 규칙이 없는 토스 status={} → 보류, 관리자 확인 필요 - orderId: {}",
                        status, target.orderId());
                return Outcome.PENDING;
            }
        }
    }

    // 토스 조회 API로 실제 상태를 확인해서 판단
    //
    // failIfNotFound:
    //   true  → 배치 전용. 토스에 결제 자체가 없음(404) = 돈이 빠졌을 수 없음 → 실패 처리
    //   false → 사용자 요청·웹훅. 404여도 즉시 실패시키지 않고 보류
    //           (우리 orderId가 결제창에 넘긴 값과 다른 형식 버그여도 404가 나오므로,
    //            사용자 요청 중에 성급히 취소하지 않고 2분 뒤 배치가 판정)
    public Outcome resolveByLookup(PaymentTarget target, boolean failIfNotFound) {
        TossLookupResult lookup = tossPaymentService.getPayment(target.tossOrderId());

        return switch (lookup.type()) {
            case FOUND -> applyPaymentInfo(target, lookup.payment());
            case NOT_FOUND -> {
                if (!failIfNotFound) {
                    log.info("[결제 판단] 토스 결제 없음(404) → 보류(배치가 판정) - orderId: {}", target.orderId());
                    yield Outcome.PENDING;
                }
                log.warn("[결제 판단] 토스 결제 없음(404) → 실패 처리 - orderId: {}", target.orderId());
                yield orderStatusUpdater.failPayment(target.orderId())
                        ? Outcome.FAILED
                        : outcomeOfCurrentStatus(target.orderId());
            }
            case UNAVAILABLE -> Outcome.PENDING;   // 조회 실패 → 판단 보류
        };
    }

    // 웹훅 수신 처리
    //   웹훅 payload의 status는 믿지 않음 (permitAll 엔드포인트라 누구나 "DONE"을 보낼 수 있음)
    //   → 주문번호만 받아서 토스 조회 API로 실제 상태를 확인
    //   CONFIRMING이 아닌 주문(이미 처리됨, 존재하지 않음)은 무시
    public void handleWebhook(String tossOrderId) {
        orderStatusUpdater.findConfirming(tossOrderId).ifPresentOrElse(
                target -> {
                    Outcome outcome = resolveByLookup(target, false);
                    log.info("[웹훅] 처리 결과 {} - orderId: {}", outcome, target.orderId());
                },
                () -> log.info("[웹훅] 처리 대상 아님(CONFIRMING 아님 또는 없음) - tossOrderId: {}", tossOrderId)
        );
    }

    // ───────────────────────── [1-C] 환불(결제 취소) 판단 ─────────────────────────
    //
    // 판단 규칙 (docs/BEFORE_CHANGE.md "[개정7] 1-C 확정 설계" 표)
    //   취소 API 결과              조회 CANCELED  조회 DONE              조회 404               조회 실패/기타
    //   ───────────────────────  ────────────  ────────────────────  ────────────────────  ─────────────
    //   200 + CANCELED           (조회 없이) 완료
    //   확실한 4xx (REJECTED)    완료          PAID 복구              PAID 복구 + log.error   보류
    //   무응답/5xx/409 처리중      완료          보류 ★                 보류 + log.error        보류
    //   배치 (10분 경과)          완료          PAID 복구 + log.error   PAID 복구 + log.error   보류
    //
    //   ★ 응답을 못 받았을 때 DONE이 보여도 PAID로 되돌리지 않는 이유:
    //     토스가 아직 취소를 처리하는 중일 수 있음 → 바로 되돌리면 잠시 뒤 환불이 끝나
    //     "환불됐는데 PAID" → 구매자가 구매 확정을 누르면 판매자 포인트까지 적립되는 사고
    //     → CANCELLING으로 두고, 토스 처리가 끝났을 10분 뒤에 배치가 판단
    //
    //   표에 없는 상태(PARTIAL_CANCELED 등)는 추측하지 않고 보류 + log.error (결제 판단과 같은 원칙)

    // 환불 판단 결과
    //   REFUNDED : 환불 완료 확정 (주문 CANCELLED, 결제 REFUNDED, 상품 SALE)
    //   REVERTED : 환불 실패 확정 → 주문을 PAID로 복구
    //   PENDING  : 아직 판단 불가 → CANCELLING 유지, 배치가 10분 뒤 확정
    public enum CancelOutcome { REFUNDED, REVERTED, PENDING }

    // 사용자 취소 요청: 토스 취소 API 결과로 판단
    public CancelOutcome applyCancelResult(PaymentTarget target, TossCancelResult result) {
        if (result.type() == TossCancelResult.Type.APPROVED) {
            if (isCanceled(result.payment())) {
                return completeCancel(target.orderId());
            }
            // 200인데 CANCELED가 아님 (부분 취소 등) → 정의하지 않은 상태 → 보류
            log.error("[환불 판단] 취소 응답 200이지만 status={} → 보류, 관리자 확인 필요 - orderId: {}",
                    result.payment().status(), target.orderId());
            return CancelOutcome.PENDING;
        }
        // REJECTED(확실한 거절)일 때만 조회 결과 DONE → PAID 복구
        // UNCERTAIN(무응답/5xx/처리 중)이면 DONE이어도 보류
        boolean definitelyRejected = result.type() == TossCancelResult.Type.REJECTED;
        return resolveCancelByLookup(target, definitelyRejected);
    }

    // 토스 조회 결과로 환불 판단
    //   revertIfNotCanceled = true : 확실한 거절 또는 배치(10분 경과) → 결제가 그대로(DONE)/없음(404)이면 PAID 복구
    //   revertIfNotCanceled = false: 결과 불명 → DONE이어도 보류 (토스가 아직 처리 중일 수 있음)
    public CancelOutcome resolveCancelByLookup(PaymentTarget target, boolean revertIfNotCanceled) {
        TossLookupResult lookup = tossPaymentService.getPayment(target.tossOrderId());

        switch (lookup.type()) {
            case UNAVAILABLE -> {
                return CancelOutcome.PENDING;   // 조회 실패 → 판단 보류
            }
            case NOT_FOUND -> {
                // PAID였던 주문인데 토스에 결제가 없음 → 데이터 이상 (정상 흐름에서는 나올 수 없음)
                log.error("[환불 판단] 토스에 결제 없음(404) — 데이터 이상, 관리자 확인 필요 - orderId: {}",
                        target.orderId());
                return revertIfNotCanceled ? revertCancel(target.orderId()) : CancelOutcome.PENDING;
            }
            default -> {
                // FOUND
            }
        }

        TossPaymentInfo payment = lookup.payment();
        if (isCanceled(payment)) {
            if (payment.orderId() != null && !payment.orderId().equals(target.tossOrderId())) {
                log.error("[환불 판단] CANCELED이지만 주문번호 불일치 → 보류 - orderId: {}, 토스orderId: {}",
                        target.orderId(), payment.orderId());
                return CancelOutcome.PENDING;
            }
            return completeCancel(target.orderId());
        }
        if (payment.isDone()) {
            if (revertIfNotCanceled) {
                return revertCancel(target.orderId());
            }
            log.info("[환불 판단] 응답 불명 + 토스 아직 DONE → 보류(배치가 10분 뒤 판단) - orderId: {}",
                    target.orderId());
            return CancelOutcome.PENDING;
        }

        log.error("[환불 판단] 처리 규칙이 없는 토스 status={} → 보류, 관리자 확인 필요 - orderId: {}",
                payment.status(), target.orderId());
        return CancelOutcome.PENDING;
    }

    private static boolean isCanceled(TossPaymentInfo payment) {
        return payment != null && "CANCELED".equals(payment.status());
    }

    private CancelOutcome completeCancel(Long orderId) {
        return orderStatusUpdater.completeCancel(orderId)
                ? CancelOutcome.REFUNDED
                : cancelOutcomeOfCurrentStatus(orderId);
    }

    private CancelOutcome revertCancel(Long orderId) {
        return orderStatusUpdater.revertCancel(orderId)
                ? CancelOutcome.REVERTED
                : cancelOutcomeOfCurrentStatus(orderId);
    }

    // 환불 전이에 실패(0건 갱신)했을 때: 다른 경로가 이미 바꿔놓은 상태로 결과를 알려줌
    private CancelOutcome cancelOutcomeOfCurrentStatus(Long orderId) {
        return switch (orderStatusUpdater.currentStatus(orderId)) {
            case CANCELLED -> CancelOutcome.REFUNDED;
            case PAID, CONFIRMED -> CancelOutcome.REVERTED;
            default -> CancelOutcome.PENDING;
        };
    }

    // 전이에 실패(0건 갱신)했을 때: 다른 경로가 이미 바꿔놓은 상태로 결과를 알려줌
    private Outcome outcomeOfCurrentStatus(Long orderId) {
        OrderStatus current = orderStatusUpdater.currentStatus(orderId);
        return switch (current) {
            case PAID, CONFIRMED -> Outcome.PAID;
            case CANCELLED -> Outcome.FAILED;
            default -> Outcome.PENDING;
        };
    }
}
