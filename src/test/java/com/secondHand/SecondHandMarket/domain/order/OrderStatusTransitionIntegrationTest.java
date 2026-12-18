package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.entity.Payment;
import com.secondHand.SecondHandMarket.domain.order.entity.PaymentStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderService;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 실제 DB로 조건부 상태 전이(공통 설계 원칙 2)를 검증하는 통합 테스트
//   [1-B] 웹훅(결제 완료)과 배치(결제 실패)가 같은 CONFIRMING 주문을 동시에 처리해도 한쪽만 이긴다
//   [1-B] 벌크 UPDATE인데도 updatedAt이 현재 시각으로 갱신된다 (배치의 "N분 경과" 판단 기준)
//   [1-C] 구매 확정과 환불 시작이 동시에 와도 한쪽만 이긴다 → "환불 + 포인트 적립" 사고 방지
//   [1-C] 환불 완료와 PAID 복구가 동시에 와도 한쪽만 이긴다
@SpringBootTest
class OrderStatusTransitionIntegrationTest {

    @Autowired
    OrderStatusUpdater orderStatusUpdater;
    @Autowired
    OrderService orderService;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    PaymentRepository paymentRepository;
    @Autowired
    ProductRepository productRepository;
    @Autowired
    UserRepository userRepository;
    @Autowired
    JdbcTemplate jdbcTemplate;

    private final String runId = UUID.randomUUID().toString().substring(0, 8);
    private final List<Long> userIds = new ArrayList<>();
    private Long productId;
    private Long sellerId;
    private Long buyerId;

    @AfterEach
    void cleanUp() {
        // FK 순서: point_history → payment → orders → product → users
        for (Long id : userIds) {
            jdbcTemplate.update("DELETE FROM point_history WHERE user_id = ?", id);
        }
        if (productId != null) {
            jdbcTemplate.update(
                    "DELETE FROM payment WHERE order_id IN (SELECT id FROM orders WHERE product_id = ?)", productId);
            jdbcTemplate.update("DELETE FROM orders WHERE product_id = ?", productId);
            jdbcTemplate.update("DELETE FROM product WHERE id = ?", productId);
        }
        for (Long id : userIds) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", id);
        }
    }

    // CONFIRMING 주문 (결제 승인 진행 중)
    private Orders confirmingOrder() {
        return createOrder(OrderStatus.CONFIRMING, PaymentStatus.CONFIRMING, "", ProductStatus.RESERVED);
    }

    // PAID 주문 (결제 완료, 구매 확정 전)
    private Orders paidOrder() {
        return createOrder(OrderStatus.PAID, PaymentStatus.PAID, "tgen_PAID_KEY", ProductStatus.SOLD);
    }

    // 판매자/구매자/상품/주문/결제를 만들고, 주문의 updatedAt은 1시간 전으로 맞춰 둠
    private Orders createOrder(OrderStatus orderStatus, PaymentStatus paymentStatus,
                               String paymentKey, ProductStatus productStatus) {
        User seller = userRepository.save(User.builder()
                .email("t-seller-" + runId + "@test.com").password("x").nickname("ts" + runId).build());
        User buyer = userRepository.save(User.builder()
                .email("t-buyer-" + runId + "@test.com").password("x").nickname("tb" + runId).build());
        userIds.add(seller.getId());
        userIds.add(buyer.getId());
        sellerId = seller.getId();
        buyerId = buyer.getId();

        Product product = productRepository.save(Product.builder()
                .seller(seller).title("통합테스트 상품").price(50000).status(productStatus).build());
        productId = product.getId();

        Orders order = orderRepository.save(Orders.builder()
                .buyer(buyer).product(product).totalPrice(50000)
                .status(orderStatus)
                .tossOrderId("ORDER-IT-" + runId)
                .build());
        paymentRepository.save(Payment.builder()
                .order(order).paymentKey(paymentKey).amount(50000).status(paymentStatus).build());

        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusHours(1), order.getId());
        return order;
    }

    // 두 작업을 동시에 출발시키고 각 결과(true = 성공)를 돌려줌
    private boolean[] race(Callable<Boolean> first, Callable<Boolean> second) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> a = pool.submit(() -> {
            start.await();
            return first.call();
        });
        Future<Boolean> b = pool.submit(() -> {
            start.await();
            return second.call();
        });
        start.countDown();
        boolean[] result = {a.get(), b.get()};
        pool.shutdown();
        return result;
    }

    // ───────── [1-B] 결제 승인 결과 반영 ─────────

    @Test
    void 결제완료와_결제실패가_동시에_와도_한쪽만_이기고_최종상태가_일관된다() throws Exception {
        Long orderId = confirmingOrder().getId();

        boolean[] won = race(
                () -> orderStatusUpdater.completePayment(orderId, "tgen_IT_KEY"),
                () -> orderStatusUpdater.failPayment(orderId));
        boolean completeWon = won[0];

        // 정확히 한쪽만 전이에 성공
        assertThat(won[0] ^ won[1]).isTrue();

        // 최종 상태가 이긴 쪽과 일치 (주문·결제·상품이 서로 어긋나지 않음)
        Orders order = orderRepository.findById(orderId).orElseThrow();
        Payment payment = paymentRepository.findByOrderId(orderId).orElseThrow();
        ProductStatus productStatus = productRepository.findById(productId).orElseThrow().getStatus();
        if (completeWon) {
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
            assertThat(payment.getPaymentKey()).isEqualTo("tgen_IT_KEY");
            assertThat(productStatus).isEqualTo(ProductStatus.SOLD);
        } else {
            assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.CANCELLED);
            assertThat(productStatus).isEqualTo(ProductStatus.SALE);
        }
    }

    @Test
    void 조건부_UPDATE는_updatedAt을_현재시각으로_갱신한다() {
        Long orderId = confirmingOrder().getId();   // updatedAt = 1시간 전
        LocalDateTime before = LocalDateTime.now().minusSeconds(1);

        orderStatusUpdater.failPayment(orderId);

        LocalDateTime updatedAt = orderRepository.findById(orderId).orElseThrow().getUpdatedAt();
        assertThat(updatedAt).isAfterOrEqualTo(before);
    }

    @Test
    void 이미_다른_상태면_전이하지_않고_결제와_상품을_그대로_둔다() {
        Long orderId = confirmingOrder().getId();
        orderStatusUpdater.completePayment(orderId, "tgen_FIRST");   // 먼저 PAID

        // 늦게 도착한 실패 처리 → 0건 갱신 → 아무것도 바꾸지 않음
        assertThat(orderStatusUpdater.failPayment(orderId)).isFalse();

        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PAID);
        assertThat(productRepository.findById(productId).orElseThrow().getStatus()).isEqualTo(ProductStatus.SOLD);
    }

    // ───────── [1-C] 구매 확정 vs 환불 ─────────

    @Test
    void 구매확정과_환불시작이_동시에_와도_한쪽만_이기고_환불되면_포인트가_적립되지_않는다() throws Exception {
        Long orderId = paidOrder().getId();

        boolean[] won = race(
                () -> {
                    try {
                        orderService.confirmOrder(orderId, buyerId);
                        return true;
                    } catch (CustomException e) {
                        return false;   // 졌으면 ORDER_CANNOT_CONFIRM
                    }
                },
                () -> {
                    try {
                        orderStatusUpdater.startCancelling(orderId, buyerId);
                        return true;
                    } catch (CustomException e) {
                        return false;   // 졌으면 ORDER_ALREADY_CONFIRMED
                    }
                });
        boolean confirmWon = won[0];

        // 정확히 한쪽만 성공
        assertThat(won[0] ^ won[1]).isTrue();

        Orders order = orderRepository.findById(orderId).orElseThrow();
        Integer earnCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_history WHERE user_id = ? AND type = 'EARN'", Integer.class, sellerId);
        Integer sellerPoint = jdbcTemplate.queryForObject(
                "SELECT point FROM users WHERE id = ?", Integer.class, sellerId);

        if (confirmWon) {
            // 확정이 이김 → 환불 시작 안 됨, 포인트 1번 적립 (50000 - 수수료 3% = 48500)
            assertThat(order.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
            assertThat(earnCount).isEqualTo(1);
            assertThat(sellerPoint).isEqualTo(48500);
        } else {
            // 환불이 이김 → 확정 안 됨, 포인트 적립 없음, 이번 시도의 멱등키 저장됨
            assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLING);
            assertThat(order.getCancelIdempotencyKey()).isNotBlank();
            assertThat(earnCount).isZero();
            assertThat(sellerPoint).isZero();
        }
    }

    @Test
    void 환불중_CANCELLING_주문은_구매확정되지_않고_포인트도_적립되지_않는다() {
        Long orderId = paidOrder().getId();
        orderStatusUpdater.startCancelling(orderId, buyerId);   // PAID → CANCELLING

        assertThatThrownBy(() -> orderService.confirmOrder(orderId, buyerId))
                .isInstanceOf(CustomException.class);

        Integer historyCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_history WHERE user_id = ?", Integer.class, sellerId);
        assertThat(historyCount).isZero();
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.CANCELLING);
    }

    @Test
    void 환불완료와_PAID복구가_동시에_와도_한쪽만_이긴다() throws Exception {
        Long orderId = paidOrder().getId();
        orderStatusUpdater.startCancelling(orderId, buyerId);   // CANCELLING

        boolean[] won = race(
                () -> orderStatusUpdater.completeCancel(orderId),
                () -> orderStatusUpdater.revertCancel(orderId));
        boolean completeWon = won[0];

        assertThat(won[0] ^ won[1]).isTrue();

        Orders order = orderRepository.findById(orderId).orElseThrow();
        Payment payment = paymentRepository.findByOrderId(orderId).orElseThrow();
        ProductStatus productStatus = productRepository.findById(productId).orElseThrow().getStatus();
        if (completeWon) {
            assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(productStatus).isEqualTo(ProductStatus.SALE);
        } else {
            assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
            assertThat(payment.getStatus()).isEqualTo(PaymentStatus.PAID);
            assertThat(productStatus).isEqualTo(ProductStatus.SOLD);
        }
    }
}
