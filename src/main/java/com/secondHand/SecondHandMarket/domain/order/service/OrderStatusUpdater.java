package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderResponse;
import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.entity.Payment;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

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

        // 상품 SOLD → 다른 사람이 구매 불가 (Dirty Checking)
        // updateStatusIf가 1차 캐시를 비웠으므로 여기서 조회하는 주문/상품은 DB 최신값
        Orders order = findOrder(orderId);
        order.getProduct().updateStatus(ProductStatus.SOLD);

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

        // 이 주문 때문에 예약(RESERVED)된 상품을 다시 판매중으로
        // (RESERVED가 아니면 다른 이유로 바뀐 것이므로 건드리지 않음)
        Product product = findOrder(orderId).getProduct();
        if (product.getStatus() == ProductStatus.RESERVED) {
            product.updateStatus(ProductStatus.SALE);
        }

        log.info("[결제 실패 처리] orderId: {}", orderId);
        return true;
    }

    // 현재 주문 상태 조회 (전이에 실패했을 때 "다른 경로가 무엇으로 바꿨는지" 확인용)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public OrderStatus currentStatus(Long orderId) {
        return findOrder(orderId).getStatus();
    }

    // CONFIRMING이 된 지 일정 시간이 지난 주문 목록 (복구 배치용)
    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public List<PaymentTarget> findConfirmingBefore(LocalDateTime time) {
        return orderRepository.findByStatusAndUpdatedAtBefore(OrderStatus.CONFIRMING, time)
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

    private Orders findOrder(Long orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));
    }
}
