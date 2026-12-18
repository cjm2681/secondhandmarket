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
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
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

// 실제 DB로 조건부 상태 전이(공통 설계 원칙 2)를 검증하는 통합 테스트
//   - 웹훅(결제 완료)과 배치(결제 실패)가 같은 CONFIRMING 주문을 동시에 처리해도 한쪽만 이긴다
//   - 벌크 UPDATE인데도 updatedAt이 현재 시각으로 갱신된다 (배치의 "N분 경과" 판단 기준)
@SpringBootTest
class OrderStatusTransitionIntegrationTest {

    @Autowired
    OrderStatusUpdater orderStatusUpdater;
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

    @AfterEach
    void cleanUp() {
        // FK 순서: payment → orders → product → users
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

    // CONFIRMING 주문 하나를 준비 (updatedAt은 1시간 전으로 맞춰 둠)
    private Orders confirmingOrder() {
        User seller = userRepository.save(User.builder()
                .email("t-seller-" + runId + "@test.com").password("x").nickname("ts" + runId).build());
        User buyer = userRepository.save(User.builder()
                .email("t-buyer-" + runId + "@test.com").password("x").nickname("tb" + runId).build());
        userIds.add(seller.getId());
        userIds.add(buyer.getId());

        Product product = productRepository.save(Product.builder()
                .seller(seller).title("통합테스트 상품").price(50000).status(ProductStatus.RESERVED).build());
        productId = product.getId();

        Orders order = orderRepository.save(Orders.builder()
                .buyer(buyer).product(product).totalPrice(50000)
                .status(OrderStatus.CONFIRMING)
                .tossOrderId("ORDER-IT-" + runId)
                .build());
        paymentRepository.save(Payment.builder()
                .order(order).paymentKey("").amount(50000).status(PaymentStatus.CONFIRMING).build());

        jdbcTemplate.update("UPDATE orders SET updated_at = ? WHERE id = ?",
                LocalDateTime.now().minusHours(1), order.getId());
        return order;
    }

    @Test
    void 결제완료와_결제실패가_동시에_와도_한쪽만_이기고_최종상태가_일관된다() throws Exception {
        Long orderId = confirmingOrder().getId();

        // 두 스레드를 동시에 출발시켜 같은 주문을 서로 다른 상태로 전이 시도
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Callable<Boolean> complete = () -> {
            start.await();
            return orderStatusUpdater.completePayment(orderId, "tgen_IT_KEY");
        };
        Callable<Boolean> fail = () -> {
            start.await();
            return orderStatusUpdater.failPayment(orderId);
        };
        Future<Boolean> completed = pool.submit(complete);
        Future<Boolean> failed = pool.submit(fail);
        start.countDown();
        boolean completeWon = completed.get();
        boolean failWon = failed.get();
        pool.shutdown();

        // 정확히 한쪽만 전이에 성공
        assertThat(completeWon ^ failWon).isTrue();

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
}
