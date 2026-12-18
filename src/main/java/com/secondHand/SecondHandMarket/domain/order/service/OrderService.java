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

        Product product = productRepository.findByIdWithImages(request.getProductId())
                .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));

        if (product.getSeller().getId().equals(buyerId)) {
            throw new CustomException(ErrorCode.CANNOT_BUY_OWN_PRODUCT);
        }

        // [1-E] 상품이 RESERVED인 경우: 본인 재시도인지 확인
        //   이전 코드는 "SALE이 아니면 PRODUCT_ALREADY_SOLD"라서, 결제창을 닫았다 다시 시도하는 본인도 막혔고
        //   (기존 READY를 지우는 코드는 그 뒤에 있어 실행될 수 없었음),
        //   다른 사람이 결제 중일 때도 "이미 판매된 상품"이라는 틀린 안내가 나갔음
        boolean keepReservation = false;   // true = 본인 기존 주문을 취소하고 RESERVED를 그대로 이어받음
        if (product.getStatus() == ProductStatus.RESERVED) {
            Orders myReadyOrder = orderRepository.findByBuyerIdAndProductIdAndStatus(
                            buyerId, product.getId(), OrderStatus.READY)
                    // 내 READY 주문이 없음 = 다른 구매자가 결제 중
                    .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_RESERVED));

            // 기존 주문을 DELETE하지 않고 조건부 READY → CANCELLED (기록이 남고, 결제 중인 주문을 지우는 사고 방지)
            //   이전 DELETE 방식은 같은 구매자가 다른 탭에서 그 주문을 결제하는 중이면(CONFIRMING 전환 중)
            //   진행 중인 주문을 지워버릴 수 있었음
            int cancelled = orderRepository.updateStatusIf(
                    myReadyOrder.getId(), OrderStatus.READY, OrderStatus.CANCELLED, LocalDateTime.now());

            if (cancelled == 1) {
                paymentRepository.findByOrderId(myReadyOrder.getId()).ifPresent(Payment::fail);
                // 상품은 RESERVED 유지 → SALE로 풀었다 다시 잡지 않으므로 다른 사람이 끼어들 틈이 없음
                keepReservation = true;
            } else {
                // 0건: 다른 경로가 먼저 상태를 바꿈 → 지금 상태로 판단
                OrderStatus current = orderRepository.findById(myReadyOrder.getId())
                        .map(Orders::getStatus)
                        .orElse(OrderStatus.CANCELLED);
                if (current != OrderStatus.CANCELLED) {
                    // CONFIRMING 등: 그 주문으로 결제가 진행 중 → 새 주문을 만들지 않음
                    throw new CustomException(ErrorCode.PAYMENT_IN_PROGRESS);
                }
                // CANCELLED: 만료 배치가 먼저 취소하고 상품을 SALE로 돌려놓음 → 아래 일반 구매 흐름으로 진행
                //   (409를 주면 안 됨 — Desktop 검토 (가))
            }

            // 조건부 UPDATE가 1차 캐시를 비웠으므로(clearAutomatically) 상품을 다시 조회
            product = productRepository.findByIdWithImages(request.getProductId())
                    .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));
        }

        if (!keepReservation) {
            if (product.getStatus() == ProductStatus.RESERVED) {
                throw new CustomException(ErrorCode.PRODUCT_RESERVED);
            }
            if (product.getStatus() != ProductStatus.SALE) {
                throw new CustomException(ErrorCode.PRODUCT_ALREADY_SOLD);
            }
        }

        // 구매자는 위의 1차 캐시 비우기 이후에 조회 (분리된 엔티티를 새 주문에 연결하지 않도록)
        User buyer = userRepository.findById(buyerId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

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
        // 본인 재시도로 RESERVED를 이어받은 경우에는 상품을 건드리지 않음
        if (!keepReservation) {
            product.updateStatus(ProductStatus.RESERVED);
        }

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
    // 흐름
    //   ① 본인 주문인지 확인
    //   ② OrderStatusUpdater.confirmPurchase(): 조건부 PAID → CONFIRMED + 판매자 정산을 한 트랜잭션으로
    //        → 자동 확정 배치와 같은 메서드를 공유 (정산 로직은 PointService.earnSaleProceeds 하나)
    //
    // 조건부 UPDATE인 이유 (1-C): 확정과 환불이 동시에 와도 한쪽만 성공 → "환불 + 포인트 적립" 사고 방지
    // 판매자 락 (1-D): 정산과 출금이 동시에 와도 판매자 point가 덮어써지지 않음 (PointService.lockUser)
    //
    // NOT_SUPPORTED: 검증·전이·응답 생성이 각각 짧은 트랜잭션으로 실행되도록 (다른 결제 흐름과 같은 구조)
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public OrderResponse confirmOrder(Long orderId, Long userId) {
        orderStatusUpdater.checkBuyer(orderId, userId);

        if (!orderStatusUpdater.confirmPurchase(orderId)) {
            // PAID가 아님 (이미 확정, 환불 진행 중, 취소됨 등) → 포인트 적립하지 않음
            throw new CustomException(ErrorCode.ORDER_CANNOT_CONFIRM);
        }

        log.info("[구매확정] orderId: {}, buyerId: {}", orderId, userId);
        return orderStatusUpdater.buildResponse(orderId);
    }
}
