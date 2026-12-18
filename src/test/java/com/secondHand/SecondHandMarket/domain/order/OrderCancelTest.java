package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderResponse;
import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.dto.TossCancelResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossLookupResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentInfo;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderService;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater.CancelKind;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater.CancelStart;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler.CancelOutcome;
import com.secondHand.SecondHandMarket.domain.order.service.TossPaymentService;
import com.secondHand.SecondHandMarket.domain.point.repository.PointHistoryRepository;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 주문 취소/환불 흐름 테스트 (docs/BEFORE_CHANGE.md "[개정7] 1-C 확정 설계" 취소 판단 규칙 표)
//   토스 API와 DB 전이만 mock, 판단 로직(PaymentResultHandler)은 실제 객체를 연결
@ExtendWith(MockitoExtension.class)
class OrderCancelTest {

    @Mock
    TossPaymentService tossPaymentService;
    @Mock
    OrderStatusUpdater orderStatusUpdater;

    OrderService orderService;
    PaymentResultHandler handler;

    private final PaymentTarget target = new PaymentTarget(10L, "ORDER-TEST", 50000);
    private final CancelStart refundStarted =
            new CancelStart(CancelKind.REFUND_STARTED, target, "tgen_REAL_KEY", "idem-key-1");

    @BeforeEach
    void setUp() {
        handler = new PaymentResultHandler(tossPaymentService, orderStatusUpdater);
        orderService = new OrderService(
                mock(OrderRepository.class), mock(PaymentRepository.class),
                mock(ProductRepository.class), mock(UserRepository.class),
                tossPaymentService, orderStatusUpdater, handler,
                mock(PointHistoryRepository.class));
    }

    private TossPaymentInfo toss(String status) {
        return new TossPaymentInfo(status, "tgen_REAL_KEY", 50000, "ORDER-TEST");
    }

    private void givenRefundStarted() {
        when(orderStatusUpdater.startCancelling(10L, 1L)).thenReturn(refundStarted);
    }

    private ErrorCode errorCodeOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    @Test
    void 결제전_READY_주문은_토스를_호출하지_않고_바로_취소() {
        when(orderStatusUpdater.startCancelling(10L, 1L))
                .thenReturn(new CancelStart(CancelKind.READY_CANCELLED, target, null, null));
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(OrderResponse.builder().orderId(10L).build());

        orderService.cancel(10L, 1L);

        verify(tossPaymentService, never()).cancel(anyString(), anyString(), anyString());
    }

    @Test
    void 취소_200_CANCELED면_멱등키를_실어_호출하고_환불완료() {
        givenRefundStarted();
        when(tossPaymentService.cancel("tgen_REAL_KEY", "구매자 요청 취소", "idem-key-1"))
                .thenReturn(TossCancelResult.approved(toss("CANCELED")));
        when(orderStatusUpdater.completeCancel(10L)).thenReturn(true);
        OrderResponse response = OrderResponse.builder().orderId(10L).orderStatus("CANCELLED").build();
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(response);

        assertThat(orderService.cancel(10L, 1L)).isSameAs(response);
        verify(tossPaymentService, never()).getPayment(anyString());   // 200 CANCELED면 조회 불필요
    }

    @Test
    void 이미_취소됨_4xx여도_조회가_CANCELED면_환불완료() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.rejected(400, "ALREADY_CANCELED_PAYMENT"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("CANCELED")));
        when(orderStatusUpdater.completeCancel(10L)).thenReturn(true);
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(OrderResponse.builder().orderId(10L).build());

        orderService.cancel(10L, 1L);

        verify(orderStatusUpdater).completeCancel(10L);
        verify(orderStatusUpdater, never()).revertCancel(anyLong());
    }

    @Test
    void 확실한_거절_후_조회가_DONE이면_PAID로_복구하고_400() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.rejected(400, "NOT_CANCELABLE_PAYMENT"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("DONE")));
        when(orderStatusUpdater.revertCancel(10L)).thenReturn(true);

        assertThat(errorCodeOf(() -> orderService.cancel(10L, 1L))).isEqualTo(ErrorCode.PAYMENT_CANCEL_FAILED);
        verify(orderStatusUpdater, never()).completeCancel(anyLong());
    }

    @Test
    void 응답을_못받았는데_조회가_DONE이면_PAID로_되돌리지_않고_409_환불처리중() {
        // 핵심 케이스: 토스가 아직 취소를 처리하는 중일 수 있음
        // 바로 PAID로 되돌리면 잠시 뒤 환불이 끝나 "환불됐는데 PAID" → 구매 확정 시 포인트까지 적립되는 사고
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.uncertain(0, null));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("DONE")));

        assertThat(errorCodeOf(() -> orderService.cancel(10L, 1L))).isEqualTo(ErrorCode.REFUND_IN_PROGRESS);
        verify(orderStatusUpdater, never()).revertCancel(anyLong());
        verify(orderStatusUpdater, never()).completeCancel(anyLong());
    }

    @Test
    void 토스_5xx여도_조회가_DONE이면_되돌리지_않는다() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.uncertain(500, "FAILED_INTERNAL_SYSTEM_PROCESSING"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("DONE")));

        assertThat(errorCodeOf(() -> orderService.cancel(10L, 1L))).isEqualTo(ErrorCode.REFUND_IN_PROGRESS);
        verify(orderStatusUpdater, never()).revertCancel(anyLong());
    }

    @Test
    void 처리중_409여도_조회가_이미_CANCELED면_환불완료() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.uncertain(409, "IDEMPOTENT_REQUEST_PROCESSING"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("CANCELED")));
        when(orderStatusUpdater.completeCancel(10L)).thenReturn(true);
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(OrderResponse.builder().orderId(10L).build());

        orderService.cancel(10L, 1L);

        verify(orderStatusUpdater).completeCancel(10L);
    }

    @Test
    void 취소_200인데_부분취소_같은_규칙에_없는_상태면_보류() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.approved(toss("PARTIAL_CANCELED")));

        assertThat(errorCodeOf(() -> orderService.cancel(10L, 1L))).isEqualTo(ErrorCode.REFUND_IN_PROGRESS);
        verify(orderStatusUpdater, never()).completeCancel(anyLong());
        verify(orderStatusUpdater, never()).revertCancel(anyLong());
    }

    @Test
    void 확실한_거절_후_토스에_결제가_없으면_PAID로_복구() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.rejected(404, "NOT_FOUND_PAYMENT"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.notFound());
        when(orderStatusUpdater.revertCancel(10L)).thenReturn(true);

        assertThat(errorCodeOf(() -> orderService.cancel(10L, 1L))).isEqualTo(ErrorCode.PAYMENT_CANCEL_FAILED);
    }

    @Test
    void 응답을_못받고_조회도_실패하면_보류() {
        givenRefundStarted();
        when(tossPaymentService.cancel(anyString(), anyString(), anyString()))
                .thenReturn(TossCancelResult.uncertain(0, null));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.unavailable());

        assertThat(errorCodeOf(() -> orderService.cancel(10L, 1L))).isEqualTo(ErrorCode.REFUND_IN_PROGRESS);
    }

    // ───────── 배치 (10분 경과 후 조회만) ─────────

    @Test
    void 배치는_10분_뒤에도_DONE이면_PAID로_복구한다() {
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("DONE")));
        when(orderStatusUpdater.revertCancel(10L)).thenReturn(true);

        assertThat(handler.resolveCancelByLookup(target, true)).isEqualTo(CancelOutcome.REVERTED);
    }

    @Test
    void 배치에서_CANCELED면_환불완료() {
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("CANCELED")));
        when(orderStatusUpdater.completeCancel(10L)).thenReturn(true);

        assertThat(handler.resolveCancelByLookup(target, true)).isEqualTo(CancelOutcome.REFUNDED);
    }

    @Test
    void 환불완료_전이에_졌으면_현재상태로_결과를_알려준다() {
        // 사용자 요청과 배치가 동시에 완료 처리 → 늦은 쪽은 0건 → 현재 CANCELLED 기준 REFUNDED
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("CANCELED")));
        when(orderStatusUpdater.completeCancel(10L)).thenReturn(false);
        when(orderStatusUpdater.currentStatus(10L)).thenReturn(OrderStatus.CANCELLED);

        assertThat(handler.resolveCancelByLookup(target, true)).isEqualTo(CancelOutcome.REFUNDED);
    }
}
