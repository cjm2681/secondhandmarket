package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderCreateRequest;
import com.secondHand.SecondHandMarket.domain.order.dto.OrderResponse;
import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.dto.TossCancelResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossConfirmResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentRequest;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.entity.Payment;
import com.secondHand.SecondHandMarket.domain.order.entity.PaymentStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.point.entity.PointHistory;
import com.secondHand.SecondHandMarket.domain.point.entity.PointType;
import com.secondHand.SecondHandMarket.domain.point.repository.PointHistoryRepository;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class OrderService {

    private final OrderRepository orderRepository;
    private final PaymentRepository paymentRepository;
    private final ProductRepository productRepository;
    private final UserRepository userRepository;

    private final TossPaymentService tossPaymentService;

    private final OrderStatusUpdater orderStatusUpdater;

    private final PaymentResultHandler paymentResultHandler;

    private final PointHistoryRepository pointHistoryRepository;

    // 내 구매 내역
    public List<OrderResponse> getMyOrders(Long buyerId) {
        return orderRepository.findByBuyerIdWithProduct(buyerId)
                .stream()
                .map(order -> {
                    Payment payment = paymentRepository.findByOrderId(order.getId())
                            .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));
                    return OrderResponse.from(order, payment);
                })
                .toList();
    }

    // 판매자 판매 내역
    public List<OrderResponse> getMySales(Long sellerId) {
        return orderRepository.findBySellerId(sellerId)
                .stream()
                .map(order -> {
                    Payment payment = paymentRepository.findByOrderId(order.getId())
                            .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));
                    return OrderResponse.from(order, payment);
                })
                .toList();
    }

    // 주문 취소 (결제 전 취소 / 결제 완료 후 환불)
    //
    // 흐름 (결제 승인과 같은 구조 — DB 트랜잭션과 토스 호출을 겹치지 않음)
    //   ① [짧은 트랜잭션] 본인/상태 확인
    //        READY → 바로 CANCELLED (결제 전이라 토스 호출 없음) → 끝
    //        PAID  → CANCELLING + 이번 시도의 멱등키 저장 후 커밋
    //   ② [트랜잭션 없음] 토스 결제 취소 API 호출 (Idempotency-Key 헤더) — 실제 환불
    //   ③ 판단 (PaymentResultHandler.applyCancelResult)
    //        200 + CANCELED → 환불 완료
    //        확실한 거절(4xx) → 토스 조회: CANCELED면 완료, DONE이면 PAID 복구
    //        무응답/5xx/처리 중 → 토스 조회: CANCELED면 완료, 그 외엔 CANCELLING 유지(배치가 10분 뒤 판단)
    //
    // 응답
    //   환불 완료(또는 결제 전 취소) → 200 주문 정보
    //   환불 실패 확정(PAID 복구)   → 400 PAYMENT_CANCEL_FAILED
    //   판단 보류                   → 409 REFUND_IN_PROGRESS
    //
    // 이전 코드는 DB 상태만 REFUNDED로 바꾸고 토스에는 요청을 보내지 않아 실제 환불이 되지 않았음
    //
    // 알려진 제한(정책): 구매자는 구매 확정 전까지 일방적으로 취소(환불)할 수 있음
    //   실서비스라면 배송 시작 후 제한이나 판매자 동의가 필요함
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public OrderResponse cancel(Long orderId, Long userId) {

        // ① 상태 확인 + 전이
        OrderStatusUpdater.CancelStart start = orderStatusUpdater.startCancelling(orderId, userId);

        if (start.kind() == OrderStatusUpdater.CancelKind.READY_CANCELLED) {
            return orderStatusUpdater.buildResponse(orderId);
        }

        // ② 토스 결제 취소 (전액)
        TossCancelResult result = tossPaymentService.cancel(
                start.paymentKey(), "구매자 요청 취소", start.idempotencyKey());

        // ③ 판단 + 상태 반영
        PaymentResultHandler.CancelOutcome outcome =
                paymentResultHandler.applyCancelResult(start.target(), result);

        return switch (outcome) {
            case REFUNDED -> orderStatusUpdater.buildResponse(orderId);
            case REVERTED -> throw new CustomException(ErrorCode.PAYMENT_CANCEL_FAILED);
            case PENDING -> throw new CustomException(ErrorCode.REFUND_IN_PROGRESS);
        };
    }

    // 주문 상세 조회
    public OrderResponse getDetail(Long orderId, Long userId) {
        Orders order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        // 구매자 또는 판매자만 조회 가능
        boolean isBuyer = order.getBuyer().getId().equals(userId);
        boolean isSeller = order.getProduct().getSeller().getId().equals(userId);

        if (!isBuyer && !isSeller) {
            throw new CustomException(ErrorCode.ORDER_FORBIDDEN);
        }

        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));

        return OrderResponse.from(order, payment);
    }



    // 1단계: 주문 생성 (결제창 띄우기 전 단계)
    // 결제 플로우: createReady() → 토스 결제창 → confirmPayment()
    // 이 단계에서 DB에 주문을 미리 생성하는 이유:
    //   결제 승인 시 서버에 저장된 가격과 비교 → 금액 위변조 방지
    //   tossOrderId를 주문과 연결 → 결제 완료 후 주문 추적 가능
    @Transactional
    public OrderResponse createReady(Long buyerId, OrderCreateRequest request) {

        User buyer = userRepository.findById(buyerId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        Product product = productRepository.findByIdWithImages(request.getProductId())
                .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));

        if (product.getSeller().getId().equals(buyerId)) {
            throw new CustomException(ErrorCode.CANNOT_BUY_OWN_PRODUCT);
        }
        if (product.getStatus() != ProductStatus.SALE) {
            throw new CustomException(ErrorCode.PRODUCT_ALREADY_SOLD);
        }
        if (orderRepository.existsByBuyerIdAndProductIdAndStatus(
                buyerId, product.getId(), OrderStatus.PAID)) {
            throw new CustomException(ErrorCode.ALREADY_PURCHASED);
        }


        // 이전에 READY 상태로 중단된 주문이 있으면 Payment 먼저 삭제 후 Order 삭제
        // 이유: 결제창 열었다가 취소하고 다시 시도하는 경우 중복 주문 방지
        // Payment 먼저 삭제하는 이유: Orders → Payment FK 제약 조건 (부모 삭제 전 자식 삭제)
        orderRepository.findByBuyerIdAndProductIdAndStatus(
                        buyerId, product.getId(), OrderStatus.READY)
                .ifPresent(oldOrder -> {
                    paymentRepository.findByOrderId(oldOrder.getId())
                            .ifPresent(paymentRepository::delete);
                    orderRepository.delete(oldOrder);
                });

        // 토스용 고유 주문번호 생성 (UUID 앞 8자 + timestamp)
        // DB auto-increment id를 쓰지 않는 이유:
        //   DB 초기화·마이그레이션·서버 이전 시 id가 재사용되어 토스 서버와 충돌 발생
        //   UUID(충돌 확률 극소) + timestamp(시간 고유성) 조합으로 전역 고유성 확보
        String tossOrderId = "ORDER-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase()
                + "-" + System.currentTimeMillis();
        // 예: ORDER-A3F9C2B1-1743320400000

        // READY 상태로 주문만 생성 (결제 전)
        Orders order = Orders.builder()
                .buyer(buyer)
                .product(product)
                .totalPrice(product.getPrice())     // 현재 시점 가격 스냅샷
                                                     // 결제 승인 시 이 값과 비교 → 위변조 방지
                                                    // (주문 생성 후 판매자가 가격 변경해도 영향 없음)
                .status(OrderStatus.READY)
                .tossOrderId(tossOrderId)
                .build();
        orderRepository.save(order);

        // Payment도 READY로 먼저 생성
        // paymentKey는 토스 승인 후 채워짐 (confirmPayment에서 payment.confirm(paymentKey) 호출)
        Payment payment = Payment.builder()
                .order(order)
                .paymentKey("")       // 결제 완료 후 채워짐
                .amount(product.getPrice())
                .status(PaymentStatus.READY)
                .build();
        paymentRepository.save(payment);

        // 상품 상태 RESERVED로 변경 (Dirty Checking)
        //
        // 동시 구매 방지 원리 (Product의 @Version 낙관적 락):
        //   UPDATE product SET status='RESERVED', version=N+1 WHERE id=? AND version=N
        //   여러 명이 동시에 예약을 시도하면 먼저 커밋한 1명만 성공하고,
        //   나머지는 커밋(flush) 시점에 ObjectOptimisticLockingFailureException이 발생
        //   → GlobalExceptionHandler.handleOptimisticLock()이 409 PRODUCT_CONFLICT로 변환
        //
        // 이전에는 이 호출을 try/catch로 감쌌지만, version 충돌은 updateStatus() 호출 시점이 아니라
        // 트랜잭션 커밋(flush) 시점에 발생하므로 catch 블록은 절대 실행되지 않는 코드였음 → 제거
        product.updateStatus(ProductStatus.RESERVED);

        return OrderResponse.from(order, payment);
    }




    // 2단계: 토스 결제 승인 (클라이언트가 결제창 인증 후 받은 paymentKey, orderId, amount를 전달)
    //
    // 흐름 (공통 설계 원칙 1 — DB 트랜잭션과 토스 호출을 겹치지 않음)
    //   ① [짧은 트랜잭션] 본인/금액/상태 검증 + READY → CONFIRMING 커밋   (OrderStatusUpdater)
    //   ② [트랜잭션 없음] 토스 승인 API 호출 — 이 시점에 실제 돈이 빠져나감
    //   ③ 결과 판단                                                    (PaymentResultHandler)
    //        승인 응답 200 → status == DONE + 금액 일치일 때만 성공 (가상계좌 등은 200이어도 입금 전)
    //        오류 응답/응답 없음 → 실패로 단정하지 않고 토스 조회로 실제 상태 확인
    //          (4xx ALREADY_PROCESSED_PAYMENT는 "이미 승인됨" = 실제로는 성공)
    //   ④ [짧은 트랜잭션] CONFIRMING → PAID 또는 CANCELLED (조건부 UPDATE)
    //
    // 응답
    //   성공       → 200 주문 정보
    //   실패 확정  → 400 PAYMENT_CONFIRM_FAILED  (주문 취소, 상품 판매중으로 복구됨)
    //   판단 보류  → 409 PAYMENT_IN_PROGRESS     (CONFIRMING 유지 → 웹훅/배치가 확정)
    //
    // NOT_SUPPORTED: 클래스 기본값(readOnly 트랜잭션)을 끄고 트랜잭션 없이 실행
    //   → 토스 응답을 기다리는 동안(최대 30초) DB 커넥션/트랜잭션을 붙잡지 않음
    //   DB 작업은 OrderStatusUpdater의 각 메서드가 자기 트랜잭션으로 짧게 처리
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public OrderResponse confirmPayment(Long buyerId, TossPaymentRequest request) {

        // ① 검증 + READY → CONFIRMING
        OrderStatusUpdater.ConfirmStart start =
                orderStatusUpdater.startConfirming(buyerId, request.getOrderId(), request.getAmount());
        PaymentTarget target = start.target();

        // 이미 PAID → 웹훅/배치가 먼저 처리한 것 → 토스를 다시 호출하지 않고 성공 반환
        if (start.alreadyPaid()) {
            return orderStatusUpdater.buildResponse(target.orderId());
        }

        // ② 토스 승인 요청
        //   금액은 클라이언트 값(request.getAmount())이 아니라 DB에 저장된 주문 금액(totalPrice)
        //   (①에서 같은지 검증했지만, 실제 청구 금액의 출처를 서버로 고정)
        TossConfirmResult result = tossPaymentService.confirm(
                request.getPaymentKey(), target.tossOrderId(), target.totalPrice());

        // ③④ 결과 판단 + 상태 반영
        PaymentResultHandler.Outcome outcome =
                (result.type() == TossConfirmResult.Type.APPROVED)
                        ? paymentResultHandler.applyPaymentInfo(target, result.payment())
                        // 오류 응답/응답 없음 → 토스 조회로 실제 상태 확인
                        // (사용자 요청 경로에서는 404여도 즉시 실패시키지 않음 → 배치가 2분 뒤 판정)
                        : paymentResultHandler.resolveByLookup(target, false);

        return switch (outcome) {
            case PAID -> orderStatusUpdater.buildResponse(target.orderId());
            case FAILED -> throw new CustomException(ErrorCode.PAYMENT_CONFIRM_FAILED);
            case PENDING -> throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
        };
    }


    // 구매 확정 → 판매자에게 포인트 적립
    //
    // [1-C] PAID → CONFIRMED를 조건부 UPDATE로 처리 (1-D에서 당겨옴)
    //   위험: 확정 요청이 PAID를 읽음 → 그 사이 취소 요청이 CANCELLING으로 바꾸고 토스 환불 진행
    //         → 확정 요청이 오래된 PAID를 기준으로 CONFIRMED를 덮어쓰고 포인트 적립
    //         → "환불도 되고 판매자 포인트도 적립"되는 사고
    //   조건부 UPDATE는 "지금 PAID일 때만" 바꾸므로 둘 중 한쪽만 성공함
    //   포인트 적립은 전이가 1건 성공했을 때만, 같은 트랜잭션 안에서 수행
    //   (판매자 포인트 동시 적립/출금 lost update 방지용 판매자 락은 1-D에서 추가 예정)
    @Transactional
    public OrderResponse confirmOrder(Long orderId, Long userId) {
        Orders order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        // 본인 주문인지 확인
        if (!order.getBuyer().getId().equals(userId)) {
            throw new CustomException(ErrorCode.ORDER_FORBIDDEN);
        }

        int updated = orderRepository.updateStatusIf(
                orderId, OrderStatus.PAID, OrderStatus.CONFIRMED, LocalDateTime.now());
        if (updated == 0) {
            // PAID가 아님 (이미 확정, 환불 진행 중, 취소됨 등) → 포인트 적립하지 않음
            throw new CustomException(ErrorCode.ORDER_CANNOT_CONFIRM);
        }

        // 조건부 UPDATE가 1차 캐시를 비웠으므로(clearAutomatically) 주문을 다시 조회
        // (이전에 읽은 order는 영속성 컨텍스트에서 분리되어 LAZY 로딩 불가)
        order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        // 판매자 포인트 적립 (수수료 3% 차감)
        User seller = order.getProduct().getSeller();
        int fee = (int) (order.getTotalPrice() * 0.03);
        int earnAmount = order.getTotalPrice() - fee;

        seller.addPoint(earnAmount);

        // 포인트 내역 기록
        PointHistory history = PointHistory.builder()
                .user(seller)
                .amount(earnAmount)
                .type(PointType.EARN)
                .description("판매 정산 - " + order.getProduct().getTitle())
                .balanceAfter(seller.getPoint())
                .build();
        pointHistoryRepository.save(history);

        log.info("[구매확정] orderId: {}, buyerId: {}, 판매자 포인트 적립: {}원 (수수료 {}원)",
                orderId, userId, earnAmount, fee);

        Payment payment = paymentRepository.findByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.PAYMENT_NOT_FOUND));

        return OrderResponse.from(order, payment);
    }


}