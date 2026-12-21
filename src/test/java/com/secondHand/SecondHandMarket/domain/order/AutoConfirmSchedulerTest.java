package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.scheduler.PaymentSyncScheduler;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 자동 확정 배치: 한 건이 실패해도 다음 건을 계속 처리하는지 (1-17)
@ExtendWith(MockitoExtension.class)
class AutoConfirmSchedulerTest {

    @Mock
    OrderStatusUpdater orderStatusUpdater;
    @Mock
    PaymentResultHandler paymentResultHandler;
    @InjectMocks
    PaymentSyncScheduler scheduler;

    @Test
    void 한_건이_예외로_실패해도_나머지_주문은_계속_확정한다() {
        when(orderStatusUpdater.findAutoConfirmTargets(any())).thenReturn(List.of(1L, 2L, 3L));
        when(orderStatusUpdater.confirmPurchase(1L)).thenReturn(true);
        when(orderStatusUpdater.confirmPurchase(2L))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("uk_point_history_order_type"));
        when(orderStatusUpdater.confirmPurchase(3L)).thenReturn(true);

        scheduler.autoConfirmOrders();

        // 2번이 실패해도 3번까지 호출됨 (각 건은 REQUIRES_NEW라 2번만 롤백)
        verify(orderStatusUpdater).confirmPurchase(1L);
        verify(orderStatusUpdater).confirmPurchase(2L);
        verify(orderStatusUpdater).confirmPurchase(3L);
    }
}
