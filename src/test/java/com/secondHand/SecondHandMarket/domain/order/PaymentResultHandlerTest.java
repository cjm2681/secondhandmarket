package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.dto.TossLookupResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentInfo;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler.Outcome;
import com.secondHand.SecondHandMarket.domain.order.service.TossPaymentService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 결제 판단 규칙 테스트 (docs/BEFORE_CHANGE.md 1-4 "판단 규칙 확정안" 표의 각 행)
@ExtendWith(MockitoExtension.class)
class PaymentResultHandlerTest {

    @Mock
    TossPaymentService tossPaymentService;
    @Mock
    OrderStatusUpdater orderStatusUpdater;
    @InjectMocks
    PaymentResultHandler handler;

    private final PaymentTarget target = new PaymentTarget(10L, "ORDER-TEST", 50000);

    private TossPaymentInfo toss(String status, long amount) {
        return new TossPaymentInfo(status, "tgen_REAL_KEY", amount, "ORDER-TEST");
    }

    @Test
    void DONE이고_금액이_맞으면_토스가_준_paymentKey로_결제완료() {
        when(orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY")).thenReturn(true);

        assertThat(handler.applyPaymentInfo(target, toss("DONE", 50000))).isEqualTo(Outcome.PAID);
    }

    @Test
    void DONE이어도_금액이_다르면_처리하지_않고_보류() {
        assertThat(handler.applyPaymentInfo(target, toss("DONE", 1000))).isEqualTo(Outcome.PENDING);
        verify(orderStatusUpdater, never()).completePayment(anyLong(), anyString());
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void DONE이어도_주문번호가_다르면_처리하지_않고_보류() {
        TossPaymentInfo other = new TossPaymentInfo("DONE", "tgen_REAL_KEY", 50000, "ORDER-OTHER");

        assertThat(handler.applyPaymentInfo(target, other)).isEqualTo(Outcome.PENDING);
        verify(orderStatusUpdater, never()).completePayment(anyLong(), anyString());
    }

    @Test
    void ABORTED_EXPIRED_CANCELED는_결제실패_처리() {
        when(orderStatusUpdater.failPayment(10L)).thenReturn(true);

        assertThat(handler.applyPaymentInfo(target, toss("ABORTED", 50000))).isEqualTo(Outcome.FAILED);
        assertThat(handler.applyPaymentInfo(target, toss("EXPIRED", 50000))).isEqualTo(Outcome.FAILED);
        assertThat(handler.applyPaymentInfo(target, toss("CANCELED", 50000))).isEqualTo(Outcome.FAILED);
    }

    @Test
    void IN_PROGRESS는_보류() {
        assertThat(handler.applyPaymentInfo(target, toss("IN_PROGRESS", 50000))).isEqualTo(Outcome.PENDING);
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void 가상계좌_입금대기처럼_규칙에_없는_상태는_성공도_실패도_아닌_보류() {
        // 승인 API가 200을 줘도 WAITING_FOR_DEPOSIT이면 입금 전 → PAID로 만들면 안 됨
        assertThat(handler.applyPaymentInfo(target, toss("WAITING_FOR_DEPOSIT", 50000))).isEqualTo(Outcome.PENDING);
        assertThat(handler.applyPaymentInfo(target, toss("PARTIAL_CANCELED", 50000))).isEqualTo(Outcome.PENDING);
        verify(orderStatusUpdater, never()).completePayment(anyLong(), anyString());
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void 토스_404는_사용자요청_경로에서는_보류() {
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.notFound());

        assertThat(handler.resolveByLookup(target, false)).isEqualTo(Outcome.PENDING);
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void 토스_404는_배치에서만_실패_처리() {
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.notFound());
        when(orderStatusUpdater.failPayment(10L)).thenReturn(true);

        assertThat(handler.resolveByLookup(target, true)).isEqualTo(Outcome.FAILED);
    }

    @Test
    void 토스_조회_실패는_보류() {
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.unavailable());

        assertThat(handler.resolveByLookup(target, true)).isEqualTo(Outcome.PENDING);
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void 결제완료_전이에_졌으면_실제_현재상태로_결과를_알려준다() {
        // 웹훅이 먼저 CANCELLED로 만든 뒤 늦게 온 DONE → 전이 0건 → 현재 상태(CANCELLED) 기준 FAILED
        when(orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY")).thenReturn(false);
        when(orderStatusUpdater.currentStatus(10L)).thenReturn(OrderStatus.CANCELLED);

        assertThat(handler.applyPaymentInfo(target, toss("DONE", 50000))).isEqualTo(Outcome.FAILED);
    }

    @Test
    void 웹훅은_CONFIRMING_주문이_아니면_토스를_조회하지_않는다() {
        when(orderStatusUpdater.findConfirming("ORDER-TEST")).thenReturn(Optional.empty());

        handler.handleWebhook("ORDER-TEST");

        verify(tossPaymentService, never()).getPayment(anyString());
    }

    @Test
    void 웹훅은_payload가_아니라_토스_조회_결과로_처리한다() {
        // payload에 DONE이라고 와도, 토스 조회가 ABORTED면 실패 처리 (위조 웹훅 방어)
        when(orderStatusUpdater.findConfirming("ORDER-TEST")).thenReturn(Optional.of(target));
        when(tossPaymentService.getPayment("ORDER-TEST"))
                .thenReturn(TossLookupResult.found(toss("ABORTED", 50000)));
        when(orderStatusUpdater.failPayment(10L)).thenReturn(true);

        handler.handleWebhook("ORDER-TEST");

        verify(orderStatusUpdater).failPayment(10L);
        verify(orderStatusUpdater, never()).completePayment(anyLong(), anyString());
    }

    @Test
    void 웹훅에서_토스_404는_즉시_실패시키지_않는다() {
        when(orderStatusUpdater.findConfirming("ORDER-TEST")).thenReturn(Optional.of(target));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.notFound());

        handler.handleWebhook("ORDER-TEST");

        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }
}
