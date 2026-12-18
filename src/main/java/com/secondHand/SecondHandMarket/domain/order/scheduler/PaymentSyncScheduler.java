package com.secondHand.SecondHandMarket.domain.order.scheduler;

import com.secondHand.SecondHandMarket.domain.order.dto.PaymentTarget;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.order.service.PaymentResultHandler;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

@Component
@RequiredArgsConstructor
@Slf4j
public class PaymentSyncScheduler {

    private final OrderRepository orderRepository;          // 자동 확정 배치용 (1-D에서 정리 예정)
    private final OrderStatusUpdater orderStatusUpdater;
    private final PaymentResultHandler paymentResultHandler;

    // CONFIRMING이 된 지 이만큼 지난 주문만 점검
    //   사용자의 승인 요청이 아직 토스 응답을 기다리는 중(요청 타임아웃 30초)인 주문에
    //   배치가 끼어들지 않도록 충분한 여유를 둠
    //   (404 "결제 없음"을 실패로 판정하는 것도 이 시간이 지난 주문에만 적용됨)
    private static final Duration CONFIRMING_GRACE = Duration.ofMinutes(2);

    // CONFIRMING 주문 복구 배치 (5분마다)
    //
    // CONFIRMING이 남는 경우: 토스 승인 후 DB 반영 실패, 토스 응답 타임아웃, 결과가 애매한 경우(IN_PROGRESS 등)
    // → 토스 조회 API로 실제 상태를 확인해서 PAID 또는 CANCELLED로 확정 (판단 규칙: PaymentResultHandler)
    //
    // @Transactional을 붙이지 않는 이유 (1-17)
    //   이전에는 메서드 전체가 하나의 트랜잭션이라
    //   1) 토스 API를 건마다 호출하는 동안 트랜잭션/DB 커넥션을 계속 붙잡고 있었고
    //   2) 한 건에서 JPA 예외가 나면 트랜잭션이 rollback-only가 되어 정상 처리된 다른 건까지 롤백됐음
    //   → 대상 목록만 조회한 뒤, 건마다 OrderStatusUpdater의 독립 트랜잭션으로 처리
    @Scheduled(fixedDelay = 300000)
    public void syncConfirmingOrders() {

        List<PaymentTarget> targets = orderStatusUpdater.findConfirmingBefore(
                LocalDateTime.now().minus(CONFIRMING_GRACE));

        if (targets.isEmpty()) return;

        log.warn("[배치] CONFIRMING 상태 주문 {}건 감지 — 동기화 시작", targets.size());

        for (PaymentTarget target : targets) {
            try {
                // 배치에서는 토스 404(결제 없음)를 실패로 확정 (failIfNotFound = true)
                PaymentResultHandler.Outcome outcome = paymentResultHandler.resolveByLookup(target, true);
                log.info("[배치] 주문 {} 동기화 결과: {}", target.tossOrderId(), outcome);
            } catch (Exception e) {
                // 한 건 실패해도 다음 건 계속 처리 (각 건은 독립 트랜잭션이라 다른 건에 영향 없음)
                log.error("[배치] 주문 {} 동기화 실패: {}", target.tossOrderId(), e.toString());
            }
        }
    }

    // 7일 지난 PAID 주문 자동 확정
    @Scheduled(cron = "0 0 3 * * *") // 매일 새벽 3시 실행
    // @Scheduled(fixedDelay = 10000) // 테스트용 10초
    @Transactional
    public void autoConfirmOrders() {

        LocalDateTime sevenDaysAgo = LocalDateTime.now().minusDays(7);

        List<Orders> paidOrders = orderRepository
                .findByStatusAndCreatedAtBefore(OrderStatus.PAID, sevenDaysAgo);

        if (paidOrders.isEmpty()) {
            log.info("[자동확정 배치] 대상 주문 없음");
            return;
        }

        log.warn("[자동확정 배치] 대상 주문 {}건 처리 시작", paidOrders.size());

        for (Orders order : paidOrders) {
            order.confirm();
            log.info("[자동확정 배치] orderId: {} 자동 확정 완료", order.getId());
        }
    }


}