package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderResponse;
import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.dto.TossConfirmResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossLookupResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentInfo;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentRequest;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderService;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler;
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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// OrderService.confirmPayment() 흐름 테스트
//   토스 API(TossPaymentService)와 DB 전이(OrderStatusUpdater)만 mock으로 두고,
//   판단 로직(PaymentResultHandler)은 실제 객체를 연결해서 "토스 응답 → 주문 처리 결과"를 끝까지 검증
@ExtendWith(MockitoExtension.class)
class OrderConfirmPaymentTest {

    @Mock
    TossPaymentService tossPaymentService;
    @Mock
    OrderStatusUpdater orderStatusUpdater;

    OrderService orderService;

    private final PaymentTarget target = new PaymentTarget(10L, "ORDER-TEST", 50000);
    // 클라이언트 요청 (금액 검증은 startConfirming에서 끝났다고 가정)
    private final TossPaymentRequest request = new TossPaymentRequest("tgen_REAL_KEY", "ORDER-TEST", 50000L);

    @BeforeEach
    void setUp() {
        PaymentResultHandler handler = new PaymentResultHandler(tossPaymentService, orderStatusUpdater);
        orderService = new OrderService(
                mock(OrderRepository.class), mock(PaymentRepository.class),
                mock(ProductRepository.class), mock(UserRepository.class),
                tossPaymentService, orderStatusUpdater, handler,
                mock(PointHistoryRepository.class));

        // 기본 시나리오: READY → CONFIRMING 전환 성공
        // lenient: "이미 PAID" 테스트처럼 이 스텁을 덮어쓰는 테스트에서 불필요 스텁 경고가 나지 않게 함
        lenient().when(orderStatusUpdater.startConfirming(1L, "ORDER-TEST", 50000L))
                .thenReturn(new OrderStatusUpdater.ConfirmStart(target, false));
    }

    private TossPaymentInfo toss(String status) {
        return new TossPaymentInfo(status, "tgen_REAL_KEY", 50000, "ORDER-TEST");
    }

    @Test
    void 승인_200_DONE이면_결제완료_그리고_토스에는_DB금액을_보낸다() {
        when(tossPaymentService.confirm("tgen_REAL_KEY", "ORDER-TEST", 50000))
                .thenReturn(TossConfirmResult.approved(toss("DONE")));
        when(orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY")).thenReturn(true);
        OrderResponse response = OrderResponse.builder().orderId(10L).orderStatus("PAID").build();
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(response);

        assertThat(orderService.confirmPayment(1L, request)).isSameAs(response);
        // 토스 승인 금액은 클라이언트 값이 아니라 PaymentTarget.totalPrice(DB 스냅샷)
        verify(tossPaymentService).confirm("tgen_REAL_KEY", "ORDER-TEST", 50000L);
    }

    @Test
    void 이미_처리된_결제_4xx여도_토스_조회가_DONE이면_취소하지_않고_결제완료() {
        // 같은 결제에 승인 요청이 두 번 감 → 두 번째는 400 ALREADY_PROCESSED_PAYMENT지만 실제로는 성공
        when(tossPaymentService.confirm(anyString(), anyString(), anyLong()))
                .thenReturn(TossConfirmResult.rejected(400, "ALREADY_PROCESSED_PAYMENT"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("DONE")));
        when(orderStatusUpdater.completePayment(10L, "tgen_REAL_KEY")).thenReturn(true);
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(OrderResponse.builder().orderId(10L).build());

        orderService.confirmPayment(1L, request);

        verify(orderStatusUpdater).completePayment(10L, "tgen_REAL_KEY");
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void 승인_200이어도_가상계좌_입금대기면_결제완료로_만들지_않고_409() {
        when(tossPaymentService.confirm(anyString(), anyString(), anyLong()))
                .thenReturn(TossConfirmResult.approved(toss("WAITING_FOR_DEPOSIT")));

        assertThatThrownBy(() -> orderService.confirmPayment(1L, request))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        verify(orderStatusUpdater, never()).completePayment(anyLong(), anyString());
    }

    @Test
    void 승인_거절_후_조회가_ABORTED면_실패확정_400() {
        when(tossPaymentService.confirm(anyString(), anyString(), anyLong()))
                .thenReturn(TossConfirmResult.rejected(403, "REJECT_CARD_PAYMENT"));
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.found(toss("ABORTED")));
        when(orderStatusUpdater.failPayment(10L)).thenReturn(true);

        assertThatThrownBy(() -> orderService.confirmPayment(1L, request))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_CONFIRM_FAILED);
    }

    @Test
    void 응답을_못받고_조회도_404면_사용자요청에서는_취소하지_않고_409() {
        // 404는 orderId 형식 버그일 수도 있음 → 사용자 요청 중에는 실패로 단정하지 않고 배치가 판정
        when(tossPaymentService.confirm(anyString(), anyString(), anyLong()))
                .thenReturn(TossConfirmResult.noResponse());
        when(tossPaymentService.getPayment("ORDER-TEST")).thenReturn(TossLookupResult.notFound());

        assertThatThrownBy(() -> orderService.confirmPayment(1L, request))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        verify(orderStatusUpdater, never()).failPayment(anyLong());
    }

    @Test
    void 이미_PAID면_토스를_호출하지_않는다() {
        when(orderStatusUpdater.startConfirming(eq(1L), eq("ORDER-TEST"), eq(50000L)))
                .thenReturn(new OrderStatusUpdater.ConfirmStart(target, true));
        when(orderStatusUpdater.buildResponse(10L)).thenReturn(OrderResponse.builder().orderId(10L).build());

        orderService.confirmPayment(1L, request);

        verify(tossPaymentService, never()).confirm(anyString(), anyString(), anyLong());
    }
}
