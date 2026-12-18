package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderResponse;
import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.entity.Payment;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.point.service.PointService;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

// 결제 승인 흐름의 "짧은 DB 트랜잭션"들을 모아둔 컴포넌트
//
// 전체 구조 (공통 설계 원칙 1: DB 락/트랜잭션과 토스 호출을 겹치지 않는다)
//   [트랜잭션 1] startConfirming : 검증 + READY → CONFIRMING 커밋
//   [트랜잭션 없음] 토스 승인/조회 API 호출 (수 초 걸릴 수 있음)
//   [트랜잭션 2] completePayment / failPayment : CONFIRMING → PAID / CANCELLED 커밋
//
// 모든 상태 전이는 OrderRepository.updateStatusIf()(조건부 UPDATE)로만 한다 (공통 설계 원칙 2)
//   → 사용자 요청·웹훅·배치가 동시에 같은 주문을 처리해도 한 곳만 전이에 성공하고,
//     나머지는 "0건 갱신"을 보고 결제·상품을 건드리지 않는다.
//
// 별도 빈으로 분리한 이유:
//   스프링 @Transactional은 프록시 기반 → 같은 클래스 안에서 this.method()로 부르면 트랜잭션이 적용되지 않음
//   OrderService / PaymentResultHandler에서 이 빈을 주입받아 호출해야 각 메서드가 독립 트랜잭션으로 동작
//
// REQUIRES_NEW: 호출하는 쪽에 트랜잭션이 있더라도 항상 새 트랜잭션으로 즉시 커밋
//   → 토스 승인 직전의 CONFIRMING이 확실히 DB에 남아, 이후 단계가 실패해도 배치가 감지·복구할 수 있음
@Service
@RequiredArgsConstructor
@Slf4j
public class OrderStatusUpdater {

    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final PointService pointService;
    private final ProductRepository productRepository;

    // startConfirming 결과
    //   alreadyPaid = true : 이미 PAID (웹훅/배치가 먼저 처리) → 토스를 다시 호출하지 않고 성공 응답
    public record ConfirmStart(PaymentTarget target, boolean alreadyPaid) {
    }

    // [트랜잭션 1] 결제 승인 시작: 검증 후 READY → CONFIRMING
    //
    // 검증 순서
    //   1. 주문 존재 / 본인 주문 (다른 사람 주문 가로채기 방지)
    //   2. 금액 = DB의 totalPrice (클라이언트 금액 위변조 방지)
    //   3. 상태
    //      PAID       → 이미 완료 (성공 반환)
    //      CONFIRMING → 다른 요청이 처리 중 (더블클릭/새로고침) → 409 PAYMENT_IN_PROGRESS
    //      READY      → 진행
    //      그 외      → 400 ORDER_INVALID_STATUS
    //         (예: 취소된 주문에 늦게 도착한 결제 성공 콜백 → 승인하면 이미 재판매 중인 상품이 이중 판매됨)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public ConfirmStart startConfirming(Long buyerId, String tossOrderId, long amount) {
        Orders order = orderRepository.findByTossOrderId(tossOrderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        if (!order.getBuyer().getId().equals(buyerId)) {
            throw new CustomException(ErrorCode.ORDER_FORBIDDEN);
        }

        // 금액 위변조 방지: 클라이언트가 보낸 금액이 아니라 DB에 저장된 주문 금액이 기준
        if (order.getTotalPrice() != amount) {
            throw new CustomException(ErrorCode.PAYMENT_AMOUNT_MISMATCH);
        }

        PaymentTarget target = PaymentTarget.of(order);
        checkConfirmable(order.getStatus());
        if (order.getStatus() == OrderStatus.PAID) {
            return new ConfirmStart(target, true);
        }

        // READY → CONFIRMING (조건부)
        int updated = orderRepository.updateStatusIf(
                order.getId(), OrderStatus.READY, OrderStatus.CONFIRMING, LocalDateTime.now());

        if (updated == 0) {
            // 방금 확인한 뒤 다른 경로가 먼저 상태를 바꿈 (동시 승인 요청, 만료 배치 등)
            // → 지금 상태를 다시 읽어 그에 맞게 응답
            OrderStatus current = currentStatus(order.getId());
            checkConfirmable(current);
            if (current == OrderStatus.PAID) {
                return new ConfirmStart(target, true);
            }
            throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
        }

        // 결제 레코드도 CONFIRMING으로 (Dirty Checking — Payment는 동시 수정 경로가 없음)
        paymentRepository.findByOrderId(order.getId())
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND))
                .confirming();

        return new ConfirmStart(target, false);
    }

    // 승인을 진행할 수 없는 상태면 예외 (PAID/READY는 통과)
    private void checkConfirmable(OrderStatus status) {
        if (status == OrderStatus.CONFIRMING) {
            throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
        }
        if (status != OrderStatus.READY && status != OrderStatus.PAID) {
            throw new CustomException(ErrorCode.ORDER_INVALID_STATUS);
        }
    }

    // [트랜잭션 2-a] 결제 완료: CONFIRMING → PAID, 결제 PAID(paymentKey 저장), 상품 SOLD
    //
    // paymentKey는 반드시 토스 응답(승인/조회)에서 받은 값을 넘길 것
    //   이전 배치 코드는 DB에 저장된 값(아직 "")을 다시 넣어 paymentKey가 빈 채로 PAID가 되는 버그가 있었음
    //   → 그 주문은 나중에 환불(취소 API)을 호출할 수 없었음
    //
    // 반환: true = 이번 호출이 PAID로 전이시킴 / false = 이미 다른 경로가 처리함(아무것도 바꾸지 않음)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean completePayment(Long orderId, String paymentKey) {
        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.CONFIRMING, OrderStatus.PAID, LocalDateTime.now());
        if (updated == 0) {
            return false;
        }

        paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND))
                .confirm(paymentKey);   // paymentKey 저장 + PAID + paidAt

        // 상품 RESERVED → SOLD (조건부 UPDATE, version + 1)
        //   토스 승인이 끝난 뒤의 처리라 상품 version 충돌로 실패하면 안 됨 → 엔티티 낙관적 락 대신 조건부 UPDATE
        changeProductStatus(orderId, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SOLD);

        log.info("[결제 완료] orderId: {}", orderId);
        return true;
    }

    // [트랜잭션 2-b] 결제 실패: CONFIRMING → CANCELLED, 결제 CANCELLED, 상품 SALE
    //
    // 결제 실패 처리는 이 메서드 하나로 모은다 (승인 실패 확정 / 웹훅 / 배치 모두 여기로)
    //   이전에는 웹훅·배치가 Orders.cancel()을 호출했는데, cancel()은 READY/PAID만 허용해서
    //   CONFIRMING 주문에서는 항상 예외 → 결제 실패 복구가 한 번도 동작하지 않았음
    //
    // 반환: true = 이번 호출이 CANCELLED로 전이시킴 / false = 이미 다른 경로가 처리함
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean failPayment(Long orderId) {
        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.CONFIRMING, OrderStatus.CANCELLED, LocalDateTime.now());
        if (updated == 0) {
            return false;
        }

        paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND))
                .fail();   // 돈이 빠지지 않았으므로 REFUNDED가 아니라 CANCELLED

        // 이 주문 때문에 예약(RESERVED)된 상품을 다시 판매중으로 (RESERVED일 때만, 조건부 UPDATE)
        changeProductStatus(orderId, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SALE);

        log.info("[결제 실패 처리] orderId: {}", orderId);
        return true;
    }

    // ───────────────────────── [1-C] 취소 / 환불 ─────────────────────────

    // startCancelling 결과
    //   READY_CANCELLED: 결제 전 주문 → 토스 호출 없이 바로 취소 완료됨
    //   REFUND_STARTED : PAID 주문 → CANCELLING으로 커밋됨 → 호출하는 쪽이 토스 취소 API를 불러야 함
    public enum CancelKind { READY_CANCELLED, REFUND_STARTED }

    public record CancelStart(
            CancelKind kind,
            PaymentTarget target,
            String paymentKey,       // REFUND_STARTED일 때만: 토스 취소 API 경로에 쓰는 결제 키
            String idempotencyKey    // REFUND_STARTED일 때만: 이번 취소 시도의 멱등키
    ) {
    }

    // [트랜잭션 1] 주문 취소 시작
    //
    // 상태별 처리 (docs/BEFORE_CHANGE.md "[개정7] 1-C 확정 설계")
    //   READY      → 조건부 READY → CANCELLED, 결제 CANCELLED, 상품 SALE (결제 전이라 토스 호출 없음)
    //   PAID       → 조건부 PAID → CANCELLING + 새 멱등키 저장 (환불은 트랜잭션 밖에서 토스 호출)
    //   CONFIRMING → 409 PAYMENT_IN_PROGRESS (결제 승인 진행 중)
    //   CANCELLING → 409 REFUND_IN_PROGRESS  (이미 환불 진행 중 — 더블클릭)
    //   CONFIRMED  → 400 ORDER_ALREADY_CONFIRMED
    //   CANCELLED  → 400 ORDER_INVALID_STATUS
    //
    // 이전 코드의 문제
    //   - PAID 취소가 DB만 REFUNDED로 바꾸고 토스에는 아무 요청도 안 보냄 → 실제 환불이 안 됐음
    //   - 결제 전(READY) 취소도 결제를 REFUNDED(환불)로 기록
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public CancelStart startCancelling(Long orderId, Long userId) {
        Orders order = findOrder(orderId);

        // 본인 주문인지 확인
        if (!order.getBuyer().getId().equals(userId)) {
            throw new CustomException(ErrorCode.ORDER_FORBIDDEN);
        }

        PaymentTarget target = PaymentTarget.of(order);
        OrderStatus status = order.getStatus();

        if (status == OrderStatus.READY) {
            if (cancelReady(orderId, "구매자 취소")) {
                return new CancelStart(CancelKind.READY_CANCELLED, target, null, null);
            }
            // 확인 직후 다른 경로가 상태를 바꿈 (예: 그 사이 결제 승인 시작) → 바뀐 상태로 다시 판단
            status = currentStatus(orderId);
        }

        if (status == OrderStatus.PAID) {
            // 조건부 UPDATE가 1차 캐시를 비우기 전에 결제 키를 먼저 읽어 둠
            String paymentKey = paymentRepository.findByOrderId(orderId)
                    .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND))
                    .getPaymentKey();

            // 취소 시도마다 새 멱등키 (주문마다 고정하면 첫 실패 응답이 15일간 반복됨 — Orders 주석 참고)
            String idempotencyKey = UUID.randomUUID().toString();

            if (orderRepository.startCancelling(orderId, idempotencyKey, LocalDateTime.now()) == 1) {
                return new CancelStart(CancelKind.REFUND_STARTED, target, paymentKey, idempotencyKey);
            }
            // 확인 직후 다른 경로가 먼저 바꿈 (예: 동시에 구매 확정 → CONFIRMED)
            status = currentStatus(orderId);
        }

        throw new CustomException(cancelRejection(status));
    }

    // 취소할 수 없는 상태 → 에러 코드
    private ErrorCode cancelRejection(OrderStatus status) {
        return switch (status) {
            case CONFIRMING -> ErrorCode.PAYMENT_IN_PROGRESS;
            case CANCELLING -> ErrorCode.REFUND_IN_PROGRESS;
            case CONFIRMED -> ErrorCode.ORDER_ALREADY_CONFIRMED;
            default -> ErrorCode.ORDER_INVALID_STATUS;
        };
    }

    // 결제 전(READY) 주문 취소 — 호출한 쪽과 같은 트랜잭션 안에서 실행
    //   사용처: 구매자 취소(startCancelling), READY 만료 배치(expireReady), 관리자 상품 삭제
    //   결제 CANCELLED: 돈이 빠지지 않았으므로 REFUNDED(환불)가 아님
    //   상품: 조건부 UPDATE가 "1건"일 때만 RESERVED → SALE
    //     0건이면(그사이 결제 시작, 본인 재시도로 이미 취소 등) 상품을 건드리지 않음
    //     → 예) 본인 재시도로 새 주문이 같은 상품을 RESERVED로 잡고 있는데,
    //           늦게 돈 만료 배치가 상품을 SALE로 풀어버리는 사고 방지 (Desktop 검토 (나))
    private boolean cancelReady(Long orderId, String reason) {
        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.READY, OrderStatus.CANCELLED, LocalDateTime.now());
        if (updated == 0) {
            return false;
        }
        paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND))
                .fail();
        changeProductStatus(orderId, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SALE);
        log.info("[주문 취소] 결제 전 주문 취소({}) - orderId: {}", reason, orderId);
        return true;
    }

    // ───────────────────────── [1-E] READY 만료 / 관리자 상품 삭제 ─────────────────────────

    // READY 주문 만료 (배치용, 주문마다 독립 트랜잭션)
    //   결제창을 닫고 떠나면 실패 페이지를 거치지 않아 취소 API가 호출되지 않음
    //   → 상품이 영원히 RESERVED로 남아 아무도 살 수 없었음 → 30분 지난 READY를 정리
    // 조건부 READY → CANCELLED라서, 그사이 사용자가 결제를 시작했다면(CONFIRMING) 0건 → 결제 쪽이 이김
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean expireReady(Long orderId) {
        return cancelReady(orderId, "결제 대기 30분 만료");
    }

    // 관리자 상품 삭제 전, 그 상품의 진행 중인 주문을 상태별로 정리 (Desktop 검토 ③)
    //
    //   READY                  → 조건부 CANCELLED (삭제된 사기 게시글에 결제가 진행되는 것 방지)
    //   CONFIRMING / CANCELLING → 삭제 거부 409 PAYMENT_IN_PROGRESS (몇 분 안에 끝나는 일시 상태)
    //   PAID                   → 삭제 허용 + 경고 로그 (환불은 구매자가 직접 취소 — 관리자 대리 환불 기능은 없음)
    //
    // propagation 기본값(REQUIRED): 호출한 쪽(상품 삭제)의 트랜잭션에 합류
    //   → 주문 정리와 상품 삭제가 함께 커밋/롤백 (중간에 거부되면 READY 취소도 되돌려짐)
    // 주의: 내부 조건부 UPDATE가 1차 캐시를 비우므로, 호출한 쪽은 이 메서드 "다음에" 상품을 조회해야 함
    @Transactional
    public void prepareProductDeletionByAdmin(Long productId) {
        List<Orders> activeOrders = orderRepository.findByProductIdAndStatusIn(productId, OrderStatus.ACTIVE);

        // 1) 결제/환불 처리 중인 주문이 있으면 먼저 거부 (아무것도 바꾸기 전에)
        for (Orders order : activeOrders) {
            if (order.getStatus() == OrderStatus.CONFIRMING || order.getStatus() == OrderStatus.CANCELLING) {
                throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
            }
        }

        List<Long> readyIds = activeOrders.stream()
                .filter(order -> order.getStatus() == OrderStatus.READY)
                .map(Orders::getId)
                .toList();
        List<Long> paidIds = activeOrders.stream()
                .filter(order -> order.getStatus() == OrderStatus.PAID)
                .map(Orders::getId)
                .toList();

        // 2) READY 주문 취소
        for (Long orderId : readyIds) {
            if (!cancelReady(orderId, "관리자 상품 삭제")) {
                // 그사이 결제가 시작됨 → 삭제 거부 (트랜잭션 롤백으로 앞에서 취소한 READY도 되돌려짐)
                if (currentStatus(orderId) != OrderStatus.CANCELLED) {
                    throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
                }
            }
        }

        // 3) PAID 주문은 그대로 두고 경고만 (구매자는 주문 내역에서 직접 취소해 환불받을 수 있음)
        for (Long orderId : paidIds) {
            log.warn("[관리자 상품 삭제] 결제 완료(PAID) 주문이 있는 상품 삭제 - productId: {}, orderId: {} "
                    + "(환불은 구매자가 직접 취소)", productId, orderId);
        }
    }

    // [트랜잭션 2-a] 환불 완료: CANCELLING → CANCELLED, 결제 REFUNDED, 상품 SALE
    // 토스가 CANCELED를 확인해 준 경우에만 호출 (취소 응답 200 또는 조회 결과)
    // 반환: true = 이번 호출이 완료 처리함 / false = 다른 경로가 이미 처리함(아무것도 바꾸지 않음)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean completeCancel(Long orderId) {
        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.CANCELLING, OrderStatus.CANCELLED, LocalDateTime.now());
        if (updated == 0) {
            return false;
        }

        paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND))
                .refund();   // 실제로 돈이 나갔다가 돌아갔으므로 REFUNDED

        // 결제 완료로 SOLD가 됐던 상품을 다시 판매중으로 (토스 환불이 끝난 뒤라 조건부 UPDATE)
        changeProductStatus(orderId, EnumSet.of(ProductStatus.SOLD, ProductStatus.RESERVED), ProductStatus.SALE);

        log.info("[환불 완료] orderId: {}", orderId);
        return true;
    }

    // [트랜잭션 2-b] 환불 실패 → 결제 완료 상태로 복구: CANCELLING → PAID
    // 토스가 취소를 확실히 거절했고 조회해도 결제가 그대로(DONE)인 경우, 또는 배치가 10분 뒤 DONE을 확인한 경우
    // 결제(PAID)·상품(SOLD)은 CANCELLING 단계에서 바꾸지 않았으므로 주문 상태만 되돌리면 됨
    // 반환: true = 이번 호출이 복구함 / false = 다른 경로가 이미 처리함
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean revertCancel(Long orderId) {
        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.CANCELLING, OrderStatus.PAID, LocalDateTime.now());
        if (updated == 1) {
            log.warn("[환불 실패] 주문을 PAID로 복구 - orderId: {}", orderId);
        }
        return updated == 1;
    }

    // ───────────────────────── [1-D] 구매 확정 ─────────────────────────

    // 구매 확정 = 조건부 PAID → CONFIRMED + 판매자 포인트 정산을 "한 트랜잭션"으로 처리
    //
    // 수동 확정(OrderService.confirmOrder)과 자동 확정 배치가 모두 이 메서드를 사용
    //   이전에는 자동 확정 배치가 상태만 바꾸고 정산을 하지 않아 판매자가 대금을 받지 못했음 (1-8)
    //
    // 한 트랜잭션으로 묶는 이유: 상태 전이와 정산 중 하나만 커밋되면 안 됨
    //   (확정됐는데 포인트 없음 / 포인트는 쌓였는데 주문은 PAID → 환불 가능)
    //   → 정산 중 예외(유니크 제약 위반 등)가 나면 상태 전이까지 함께 롤백됨
    //
    // REQUIRES_NEW: 자동 확정 배치에서 주문마다 독립 트랜잭션 → 한 건 실패가 다른 건에 영향 없음 (1-17)
    //
    // 반환: true = 이번 호출이 확정 + 정산함 / false = PAID가 아니라 확정하지 않음
    //       (이미 확정됨, 환불 진행 중(CANCELLING), 취소됨 → 포인트 적립 없음)
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean confirmPurchase(Long orderId) {
        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.PAID, OrderStatus.CONFIRMED, LocalDateTime.now());
        if (updated == 0) {
            return false;
        }
        // 조건부 UPDATE가 이 주문 행에 커밋까지 락을 잡고 있음 → 그다음 판매자 락 (락 순서: 주문 → 회원)
        pointService.earnSaleProceeds(orderId);
        return true;
    }

    // 자동 확정 대상 주문 ID (결제 완료 시각 기준 cutoff 이전의 PAID)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<Long> findAutoConfirmTargets(LocalDateTime cutoff) {
        return orderRepository.findIdsForAutoConfirm(cutoff);
    }

    // 본인 주문인지 확인 (수동 구매 확정 전 검증용)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public void checkBuyer(Long orderId, Long userId) {
        if (!findOrder(orderId).getBuyer().getId().equals(userId)) {
            throw new CustomException(ErrorCode.ORDER_FORBIDDEN);
        }
    }

    // 현재 주문 상태 조회 (전이에 실패했을 때 "다른 경로가 무엇으로 바꿨는지" 확인용)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public OrderStatus currentStatus(Long orderId) {
        return findOrder(orderId).getStatus();
    }

    // 특정 상태(CONFIRMING / CANCELLING)가 된 지 일정 시간이 지난 주문 목록 (복구 배치용)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<PaymentTarget> findStatusBefore(OrderStatus status, LocalDateTime time) {
        return orderRepository.findByStatusAndUpdatedAtBefore(status, time)
                .stream()
                .map(PaymentTarget::of)
                .toList();
    }

    // 토스 주문번호로 CONFIRMING 주문 찾기 (웹훅용) — CONFIRMING이 아니면 처리 대상 아님
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public Optional<PaymentTarget> findConfirming(String tossOrderId) {
        return orderRepository.findByTossOrderId(tossOrderId)
                .filter(order -> order.getStatus() == OrderStatus.CONFIRMING)
                .map(PaymentTarget::of);
    }

    // 주문 응답 DTO 생성 (상품/판매자/구매자 LAZY 로딩이 필요하므로 트랜잭션 안에서)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public OrderResponse buildResponse(Long orderId) {
        Orders order = findOrder(orderId);
        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));
        return OrderResponse.from(order, payment);
    }

    // 주문 처리에 따른 상품 상태 변경 (ProductRepository.updateStatusForOrder 주석 참고)
    //   0건이면 상품이 예상과 다른 상태 → 주문 처리는 그대로 진행하고 경고만 남김
    //   (예: 관리자가 수동으로 바꾼 경우 — 판매자 변경은 진행 중 주문이 있으면 막혀 있음)
    private void changeProductStatus(Long orderId, java.util.Set<ProductStatus> from, ProductStatus to) {
        if (productRepository.updateStatusForOrder(orderId, from, to) == 0) {
            log.warn("[상품 상태] 예상 상태({})가 아니어서 {}로 바꾸지 않음 - orderId: {}", from, to, orderId);
        }
    }

    private Orders findOrder(Long orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));
    }
}
