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
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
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
        Orders order = order(OrderStatus.PAID);   // 조건부 UPDATE 후 다시 읽은 상태
        Payment payment = Payment.builder().paymentKey("").amount(50000).build();
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.CONFIRMING), eq(OrderStatus.PAID), any()))
                .thenReturn(1);
        when(paymentRepository.findByOrderId(10L)).thenReturn(Optional.of(payment));
        when(orderRepository.findById(10L)).thenReturn(Optional.of(order));

        boolean result = orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY");

        assertThat(result).isTrue();
        assertThat(payment.getPaymentKey()).isEqualTo("tgen_REAL_KEY");   // 빈 문자열 버그 수정 확인
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(order.getProduct().getStatus()).isEqualTo(ProductStatus.SOLD);
    }

    @Test
    void 다른_경로가_먼저_처리했으면_결제와_상품을_건드리지_않는다() {
        // 웹훅과 배치가 동시에 같은 주문을 처리 → 늦게 온 쪽은 0건 갱신
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.CONFIRMING), eq(OrderStatus.PAID), any()))
                .thenReturn(0);

        assertThat(orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY")).isFalse();
        verify(paymentRepository, never()).findByOrderId(anyLong());
        verify(orderRepository, never()).findById(anyLong());
    }

    @Test
    void 결제실패_전이에_성공하면_결제는_CANCELLED_상품은_SALE로() {
        Orders order = order(OrderStatus.CANCELLED);
        Payment payment = Payment.builder().paymentKey("").amount(50000).status(PaymentStatus.CONFIRMING).build();
        when(orderRepository.updateStatusIf(eq(10L), eq(OrderStatus.CONFIRMING), eq(OrderStatus.CANCELLED), any()))
                .thenReturn(1);
        when(paymentRepository.findByOrderId(10L)).thenReturn(Optional.of(payment));
        when(orderRepository.findById(10L)).thenReturn(Optional.of(order));

        boolean result = orderStatusUpdater.failPayment(10L);

        assertThat(result).isTrue();
        // 돈이 빠지지 않았으므로 REFUNDED(환불)가 아니라 CANCELLED
        assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(order.getProduct().getStatus()).isEqualTo(ProductStatus.SALE);
    }
}
