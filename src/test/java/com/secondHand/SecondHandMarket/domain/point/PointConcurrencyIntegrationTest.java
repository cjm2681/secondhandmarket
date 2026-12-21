package com.secondHand.SecondHandMarket.domain.point;

import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.entity.Payment;
import com.secondHand.SecondHandMarket.domain.order.entity.PaymentStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalRequest;
import com.secondHand.SecondHandMarket.domain.point.service.PointService;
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
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 포인트 동시성/정산 통합 테스트 (실제 MySQL) — 그룹 1-D
@SpringBootTest
class PointConcurrencyIntegrationTest {

    @Autowired
    PointService pointService;
    @Autowired
    OrderStatusUpdater orderStatusUpdater;
    @Autowired
    UserRepository userRepository;
    @Autowired
    ProductRepository productRepository;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    PaymentRepository paymentRepository;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    JdbcTemplate jdbcTemplate;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();
    private final String runId = UUID.randomUUID().toString().substring(0, 8);
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> productIds = new ArrayList<>();
    private int seq = 0;

    @AfterEach
    void cleanUp() {
        // FK 순서: point_history → withdrawal → payment → orders → product → users
        for (Long id : userIds) {
            jdbcTemplate.update("DELETE FROM point_history WHERE user_id = ?", id);
            jdbcTemplate.update("DELETE FROM withdrawal WHERE user_id = ?", id);
        }
        for (Long pid : productIds) {
            jdbcTemplate.update(
                    "DELETE FROM payment WHERE order_id IN (SELECT id FROM orders WHERE product_id = ?)", pid);
            jdbcTemplate.update("DELETE FROM orders WHERE product_id = ?", pid);
            jdbcTemplate.update("DELETE FROM product WHERE id = ?", pid);
        }
        for (Long id : userIds) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", id);
        }
    }

    private User user(String prefix, int point) {
        User u = userRepository.save(User.builder()
                .email(prefix + (seq++) + "-" + runId + "@test.com").password("x")
                .nickname(prefix + seq + runId).point(point).build());
        userIds.add(u.getId());
        return u;
    }

    // PAID 주문 생성 (paidAt / createdAt 지정 가능)
    private Long paidOrder(User seller, User buyer, int price, LocalDateTime paidAt, LocalDateTime createdAt) {
        Product product = productRepository.save(Product.builder()
                .seller(seller).title("정산테스트상품").price(price).status(ProductStatus.SOLD).build());
        productIds.add(product.getId());
        Orders order = orderRepository.save(Orders.builder()
                .buyer(buyer).product(product).totalPrice(price).status(OrderStatus.PAID)
                .tossOrderId("ORDER-PT-" + runId + "-" + (seq++)).build());
        paymentRepository.save(Payment.builder()
                .order(order).paymentKey("tgen_PT").amount(price).status(PaymentStatus.PAID).paidAt(paidAt).build());
        jdbcTemplate.update("UPDATE orders SET created_at = ? WHERE id = ?", createdAt, order.getId());
        return order.getId();
    }

    private WithdrawalRequest withdrawalRequest(int amount) {
        return jsonMapper.readValue(
                "{\"amount\":" + amount + ",\"bankName\":\"국민\",\"accountNumber\":\"123\"}",
                WithdrawalRequest.class);
    }

    private int pointOf(Long userId) {
        return jdbcTemplate.queryForObject("SELECT point FROM users WHERE id = ?", Integer.class, userId);
    }

    // ───────── (a) Desktop 지적 함정 재현: 판매자를 먼저 로딩한 트랜잭션 ─────────

    @Test
    void 판매자를_먼저_로딩한_트랜잭션에서_정산해도_그사이_커밋된_출금이_사라지지_않는다() throws Exception {
        // given: 판매자 잔액 10,000원, 판매 대금 50,000원 주문
        User seller = user("s", 10_000);
        User buyer = user("b", 0);
        Long orderId = paidOrder(seller, buyer, 50_000, LocalDateTime.now(), LocalDateTime.now());

        CountDownLatch preloaded = new CountDownLatch(1);
        CountDownLatch withdrawn = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();

        // 다른 트랜잭션: 판매자가 미리 로딩된 뒤에 10,000원 출금 신청을 커밋
        Future<?> withdrawal = pool.submit(() -> {
            preloaded.await();
            pointService.requestWithdrawal(seller.getId(), withdrawalRequest(10_000));
            withdrawn.countDown();
            return null;
        });

        // when: 트랜잭션 A — 판매자를 먼저(락 없이) 로딩 → (그사이 출금 커밋) → 같은 트랜잭션에서 정산
        transactionTemplate.executeWithoutResult(status -> {
            User preloadedSeller = userRepository.findById(seller.getId()).orElseThrow();
            assertThat(preloadedSeller.getPoint()).isEqualTo(10_000);   // 1차 캐시 + InnoDB 스냅샷에 10,000 고정
            preloaded.countDown();
            try {
                assertThat(withdrawn.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            pointService.earnSaleProceeds(orderId);   // 같은 트랜잭션에 합류 (REQUIRED)
        });
        withdrawal.get();
        pool.shutdown();

        // then: 10,000 - 10,000(출금) + 48,500(정산) = 48,500
        //   lockUser가 일반 @Lock 조회였다면 1차 캐시의 10,000을 그대로 써서 58,500(출금이 사라짐)이 됨
        assertThat(pointOf(seller.getId())).isEqualTo(48_500);
        Integer lastBalance = jdbcTemplate.queryForObject(
                "SELECT balance_after FROM point_history WHERE user_id = ? AND type = 'EARN'", Integer.class, seller.getId());
        assertThat(lastBalance).isEqualTo(48_500);
    }

    // ───────── (a) 동시 출금: 잔액 검사 우회 방지 ─────────

    @Test
    void 잔액_5000원에서_1000원_출금을_10번_동시에_신청하면_정확히_5번만_성공한다() throws Exception {
        User user = user("w", 5_000);
        int threads = 10;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger success = new AtomicInteger();
        List<Future<?>> futures = new ArrayList<>();

        for (int i = 0; i < threads; i++) {
            futures.add(pool.submit(() -> {
                start.await();
                try {
                    pointService.requestWithdrawal(user.getId(), withdrawalRequest(1_000));
                    success.incrementAndGet();
                } catch (Exception ignored) {
                    // INSUFFICIENT_POINT
                }
                return null;
            }));
        }
        start.countDown();
        for (Future<?> f : futures) f.get();
        pool.shutdown();

        assertThat(success.get()).isEqualTo(5);
        assertThat(pointOf(user.getId())).isZero();
        Integer withdrawals = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM withdrawal WHERE user_id = ?", Integer.class, user.getId());
        assertThat(withdrawals).isEqualTo(5);
    }

    // ───────── (b) 자동 확정 ─────────

    @Test
    void 자동확정은_결제일_기준이고_paidAt이_없으면_생성일로_판단한다() {
        User seller = user("s", 0);
        User buyer = user("b", 0);
        LocalDateTime now = LocalDateTime.now();
        Long paidLongAgo = paidOrder(seller, buyer, 10_000, now.minusDays(8), now.minusDays(9));
        Long paidRecently = paidOrder(seller, buyer, 10_000, now.minusDays(1), now.minusDays(9));   // 생성은 오래됐지만 결제는 최근
        Long paidAtNull = paidOrder(seller, buyer, 10_000, null, now.minusDays(9));                // 예전 데이터

        List<Long> targets = orderStatusUpdater.findAutoConfirmTargets(now.minusDays(7));

        assertThat(targets).contains(paidLongAgo, paidAtNull).doesNotContain(paidRecently);
    }

    @Test
    void 자동확정은_상태전이와_정산을_한번에_처리하고_order_id를_기록한다() {
        User seller = user("s", 0);
        User buyer = user("b", 0);
        Long orderId = paidOrder(seller, buyer, 50_000, LocalDateTime.now().minusDays(8), LocalDateTime.now().minusDays(8));

        assertThat(orderStatusUpdater.confirmPurchase(orderId)).isTrue();
        assertThat(orderStatusUpdater.confirmPurchase(orderId)).isFalse();   // 두 번째는 PAID가 아니라 무시

        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(pointOf(seller.getId())).isEqualTo(48_500);
        Integer earnWithOrder = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_history WHERE order_id = ? AND type = 'EARN'", Integer.class, orderId);
        assertThat(earnWithOrder).isEqualTo(1);
    }

    @Test
    void 이미_정산기록이_있는_주문은_유니크_제약으로_실패하고_상태전이까지_롤백된다() {
        User seller = user("s", 0);
        User buyer = user("b", 0);
        Long orderId = paidOrder(seller, buyer, 50_000, LocalDateTime.now().minusDays(8), LocalDateTime.now().minusDays(8));

        // 어떤 경로로 이미 이 주문의 EARN 기록이 들어가 있는 상황을 가정
        jdbcTemplate.update("""
                INSERT INTO point_history (user_id, order_id, amount, type, description, balance_after, created_at, updated_at)
                VALUES (?, ?, 48500, 'EARN', '판매 정산 - 기존', 48500, NOW(), NOW())""",
                seller.getId(), orderId);

        assertThatThrownBy(() -> orderStatusUpdater.confirmPurchase(orderId))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);

        // 정산만 실패한 게 아니라 확정(상태 전이)까지 롤백 → 주문은 PAID, 포인트 변화 없음
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(pointOf(seller.getId())).isZero();
    }
}
