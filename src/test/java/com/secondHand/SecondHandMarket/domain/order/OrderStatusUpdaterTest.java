package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.entity.Payment;
import com.secondHand.SecondHandMarket.domain.order.entity.PaymentStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.EnumSet;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// OrderStatusUpdater 단위 테스트 — 결제 승인 시작 검증 + 조건부 상태 전이
@ExtendWith(MockitoExtension.class)
class OrderStatusUpdaterTest {

    @Mock
    OrderRepository orderRepository;
    @Mock
    PaymentRepository paymentRepository;
    @Mock
    ProductRepository productRepository;
    @Mock
    com.secondHand.SecondHandMarket.domain.point.service.PointService pointService;
    @InjectMocks
    OrderStatusUpdater orderStatusUpdater;

    private Orders order(OrderStatus status) {
        return Orders.builder()
                .id(10L)
                .buyer(User.builder().id(1L).build())
                .product(Product.builder().id(5L).status(ProductStatus.RESERVED).version(0L).build())
                .totalPrice(50000)   // DB에 저장된 실제 가격
                .tossOrderId("ORDER-TEST")
                .status(status)
                .build();
    }

    // ───────── startConfirming: 검증 ─────────

    @Test
    void 금액_위변조_시_예외_발생() {
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.READY)));

        // 조작된 금액 1원
        assertThatThrownBy(() -> orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 1L))
                .isInstanceOf(CustomException.class)
                .hasMessage("결제 금액이 일치하지 않습니다");
        verify(orderRepository, never()).updateStatusIf(anyLong(), any(), any(), any());
    }

    @Test
    void 다른_사람의_주문은_승인할_수_없다() {
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.READY)));

        assertThatThrownBy(() -> orderStatusUpdater.startConfirming(999L, "ORDER-TEST", 50000L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_FORBIDDEN);
    }

    @Test
    void 취소된_주문에_늦게_온_승인_요청은_거부된다() {
        // 주문 취소 후 이전 결제창의 성공 콜백이 늦게 도착한 상황 → 승인하면 이중 판매
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.CANCELLED)));

        assertThatThrownBy(() -> orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 50000L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_INVALID_STATUS);
        verify(orderRepository, never()).updateStatusIf(anyLong(), any(), any(), any());
    }

    @Test
    void 이미_CONFIRMING인_주문에_중복_승인_요청이_오면_409_처리중() {
        // 더블클릭/새로고침
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.CONFIRMING)));

        assertThatThrownBy(() -> orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 50000L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
    }

    @Test
    void 이미_PAID면_토스를_다시_부르지_않도록_alreadyPaid를_반환한다() {
        // 웹훅/배치가 먼저 처리한 경우
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.PAID)));

        OrderStatusUpdater.ConfirmStart start = orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 50000L);

        assertThat(start.alreadyPaid()).isTrue();
        verify(orderRepository, never()).updateStatusIf(anyLong(), any(), any(), any());
    }

    @Test
    void READY면_조건부_UPDATE로_CONFIRMING_전환하고_updatedAt을_현재시각으로_넣는다() {
        Payment payment = Payment.builder().paymentKey("").amount(50000).build();
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.READY)));
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.READY), eq(OrderStatus.CONFIRMING), any()))
                .thenReturn(1);
        when(paymentRepository.findByOrderId(10L)).thenReturn(Optional.of(payment));

        LocalDateTime before = LocalDateTime.now();
        OrderStatusUpdater.ConfirmStart start = orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 50000L);

        assertThat(start.alreadyPaid()).isFalse();
        assertThat(start.target().totalPrice()).isEqualTo(50000);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CONFIRMING);
        // 벌크 UPDATE는 @LastModifiedDate가 안 먹으므로 Java 현재 시각을 직접 넘겨야 함
        verify(orderRepository).updateStatusIf(eq(10L), eq(OrderStatus.READY), eq(OrderStatus.CONFIRMING),
                org.mockito.ArgumentMatchers.argThat(now -> !now.isBefore(before)));
    }

    @Test
    void READY_전환에_실패하고_그사이_CONFIRMING이_됐으면_409_처리중() {
        // 확인 직후 다른 요청이 먼저 CONFIRMING으로 바꾼 경쟁 상황
        Orders readyOrder = order(OrderStatus.READY);
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(readyOrder));
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.READY), eq(OrderStatus.CONFIRMING), any()))
                .thenReturn(0);
        when(orderRepository.findById(10L)).thenReturn(Optional.of(order(OrderStatus.CONFIRMING)));

        assertThatThrownBy(() -> orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 50000L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        verify(paymentRepository, never()).findByOrderId(anyLong());
    }

    // ───────── completePayment / failPayment ─────────

    @Test
    void 결제완료_전이에_성공하면_토스_paymentKey를_저장하고_상품을_SOLD로() {
        Payment payment = Payment.builder().paymentKey("").amount(50000).build();
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.CONFIRMING), eq(OrderStatus.PAID), any()))
                .thenReturn(1);
        when(paymentRepository.findByOrderId(10L)).thenReturn(Optional.of(payment));
        when(productRepository.updateStatusForOrder(10L, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SOLD))
                .thenReturn(1);

        boolean result = orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY");

        assertThat(result).isTrue();
        assertThat(payment.getPaymentKey()).isEqualTo("tgen_REAL_KEY");   // 빈 문자열 버그 수정 확인
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
        // 상품 SOLD는 조건부 UPDATE(RESERVED일 때만, version+1) — 결제 완료 후 version 충돌로 실패하지 않음
        verify(productRepository).updateStatusForOrder(10L, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SOLD);
    }

    @Test
    void 다른_경로가_먼저_처리했으면_결제와_상품을_건드리지_않는다() {
        // 웹훅과 배치가 동시에 같은 주문을 처리 → 늦게 온 쪽은 0건 갱신
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.CONFIRMING), eq(OrderStatus.PAID), any()))
                .thenReturn(0);

        assertThat(orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY")).isFalse();
        verify(paymentRepository, never()).findByOrderId(anyLong());
        verify(productRepository, never()).updateStatusForOrder(anyLong(), any(), any());
    }

    @Test
    void 결제실패_전이에_성공하면_결제는_CANCELLED_상품은_SALE로() {
        Payment payment = Payment.builder().paymentKey("").amount(50000).status(PaymentStatus.CONFIRMING).build();
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.CONFIRMING), eq(OrderStatus.CANCELLED), any()))
                .thenReturn(1);
        when(paymentRepository.findByOrderId(10L)).thenReturn(Optional.of(payment));
        when(productRepository.updateStatusForOrder(10L, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SALE))
                .thenReturn(1);

        boolean result = orderStatusUpdater.failPayment(10L);

        assertThat(result).isTrue();
        // 돈이 빠지지 않았으므로 REFUNDED(환불)가 아니라 CANCELLED
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        verify(productRepository).updateStatusForOrder(10L, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SALE);
    }

    // ───────── [1-C] startCancelling: 상태별 취소 허용 범위 ─────────

    private ErrorCode cancelErrorFor(OrderStatus status) {
        when(orderRepository.findById(10L)).thenReturn(Optional.of(order(status)));
        try {
            orderStatusUpdater.startCancelling(10L, 1L);
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    @Test
    void 결제승인_진행중_CONFIRMING은_취소_불가_409() {
        assertThat(cancelErrorFor(OrderStatus.CONFIRMING)).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
    }

    @Test
    void 이미_환불중_CANCELLING에_또_취소하면_409_환불처리중() {
        assertThat(cancelErrorFor(OrderStatus.CANCELLING)).isEqualTo(ErrorCode.REFUND_IN_PROGRESS);
    }

    @Test
    void 구매확정된_주문은_취소_불가() {
        assertThat(cancelErrorFor(OrderStatus.CONFIRMED)).isEqualTo(ErrorCode.ORDER_ALREADY_CONFIRMED);
    }

    @Test
    void 이미_취소된_주문은_다시_취소_불가() {
        assertThat(cancelErrorFor(OrderStatus.CANCELLED)).isEqualTo(ErrorCode.ORDER_INVALID_STATUS);
    }

    @Test
    void 다른_사람_주문은_취소_불가() {
        when(orderRepository.findById(10L)).thenReturn(Optional.of(order(OrderStatus.PAID)));

        assertThatThrownBy(() -> orderStatusUpdater.startCancelling(10L, 999L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_FORBIDDEN);
    }

    @Test
    void 결제전_READY_취소는_결제를_REFUNDED가_아니라_CANCELLED로_기록하고_상품을_SALE로() {
        Orders ready = order(OrderStatus.READY);
        Payment payment = Payment.builder().paymentKey("").amount(50000).build();
        when(orderRepository.findById(10L)).thenReturn(Optional.of(ready));
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.READY), eq(OrderStatus.CANCELLED), any()))
                .thenReturn(1);
        when(paymentRepository.findByOrderId(10L)).thenReturn(Optional.of(payment));
        when(productRepository.updateStatusForOrder(10L, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SALE))
                .thenReturn(1);

        OrderStatusUpdater.CancelStart start = orderStatusUpdater.startCancelling(10L, 1L);

        assertThat(start.kind()).isEqualTo(OrderStatusUpdater.CancelKind.READY_CANCELLED);
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);   // 이전 버그: REFUNDED로 기록
        verify(productRepository).updateStatusForOrder(10L, EnumSet.of(ProductStatus.RESERVED), ProductStatus.SALE);
    }

    @Test
    void PAID_취소는_시도마다_새_멱등키로_CANCELLING_전환() {
        when(orderRepository.findById(10L)).thenReturn(Optional.of(order(OrderStatus.PAID)));
        when(paymentRepository.findByOrderId(10L))
                .thenReturn(Optional.of(Payment.builder().paymentKey("tgen_REAL_KEY").amount(50000).build()));
        when(orderRepository.startCancelling(eq(10L), anyString(), any())).thenReturn(1);

        OrderStatusUpdater.CancelStart first = orderStatusUpdater.startCancelling(10L, 1L);
        OrderStatusUpdater.CancelStart second = orderStatusUpdater.startCancelling(10L, 1L);   // 복구 후 재시도 가정

        assertThat(first.kind()).isEqualTo(OrderStatusUpdater.CancelKind.REFUND_STARTED);
        assertThat(first.paymentKey()).isEqualTo("tgen_REAL_KEY");
        // 주문마다 고정 키면 첫 실패 응답이 15일간 반복됨 → 시도마다 달라야 함
        assertThat(first.idempotencyKey()).isNotBlank().isNotEqualTo(second.idempotencyKey());
        verify(orderRepository).startCancelling(eq(10L), eq(first.idempotencyKey()), any());
    }

    @Test
    void PAID_전환에_실패하고_그사이_구매확정됐으면_취소_불가() {
        // 확정과 취소가 동시에 → 확정이 먼저 이김 → 취소는 0건 → 현재 CONFIRMED 기준 거부
        when(orderRepository.findById(10L))
                .thenReturn(Optional.of(order(OrderStatus.PAID)))
                .thenReturn(Optional.of(order(OrderStatus.CONFIRMED)));
        when(paymentRepository.findByOrderId(10L))
                .thenReturn(Optional.of(Payment.builder().paymentKey("tgen_REAL_KEY").amount(50000).build()));
        when(orderRepository.startCancelling(eq(10L), anyString(), any())).thenReturn(0);

        assertThatThrownBy(() -> orderStatusUpdater.startCancelling(10L, 1L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.ORDER_ALREADY_CONFIRMED);
    }

    @Test
    void 웹훅용_조회는_CANCELLING_주문을_처리대상으로_보지_않는다() {
        // CANCELLING은 배치 담당 → 웹훅이 와도 결제 승인 판단 로직으로 들어가면 안 됨
        when(orderRepository.findByTossOrderId("ORDER-TEST")).thenReturn(Optional.of(order(OrderStatus.CANCELLING)));

        assertThat(orderStatusUpdater.findConfirming("ORDER-TEST")).isEmpty();
    }
}
