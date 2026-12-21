package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.admin.service.AdminService;
import com.secondHand.SecondHandMarket.domain.order.dto.OrderCreateRequest;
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
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 상품 상태 / 주문 만료 / 관리자 삭제 통합 테스트 (실제 MySQL) — 그룹 1-E
@SpringBootTest
class ProductOrderStateIntegrationTest {

    @Autowired
    OrderService orderService;
    @Autowired
    OrderStatusUpdater orderStatusUpdater;
    @Autowired
    AdminService adminService;
    @Autowired
    OrderRepository orderRepository;
    @Autowired
    PaymentRepository paymentRepository;
    @Autowired
    ProductRepository productRepository;
    @Autowired
    UserRepository userRepository;
    @Autowired
    TransactionTemplate transactionTemplate;
    @Autowired
    JdbcTemplate jdbcTemplate;

    private final String runId = UUID.randomUUID().toString().substring(0, 8);
    private final List<Long> userIds = new ArrayList<>();
    private final List<Long> productIds = new ArrayList<>();
    private int seq = 0;

    @AfterEach
    void cleanUp() {
        for (Long id : userIds) {
            jdbcTemplate.update("DELETE FROM point_history WHERE user_id = ?", id);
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

    private User user() {
        User u = userRepository.save(User.builder()
                .email("e" + (seq++) + "-" + runId + "@test.com").password("x").nickname("e" + seq + runId).build());
        userIds.add(u.getId());
        return u;
    }

    private Product product(User seller, ProductStatus status) {
        Product p = productRepository.save(Product.builder()
                .seller(seller).title("1E상품").price(10_000).status(status).build());
        productIds.add(p.getId());
        return p;
    }

    private Long order(User buyer, Product product, OrderStatus orderStatus, PaymentStatus paymentStatus) {
        Orders o = orderRepository.save(Orders.builder()
                .buyer(buyer).product(product).totalPrice(10_000).status(orderStatus)
                .tossOrderId("ORDER-1E-" + runId + "-" + (seq++)).build());
        paymentRepository.save(Payment.builder()
                .order(o).paymentKey("tgen_1E").amount(10_000).status(paymentStatus).build());
        return o.getId();
    }

    private OrderStatus orderStatus(Long id) {
        return orderRepository.findById(id).orElseThrow().getStatus();
    }

    private ProductStatus productStatus(Long id) {
        return productRepository.findById(id).orElseThrow().getStatus();
    }

    private ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    // ───────── 1-10 READY 만료 / 본인 재시도 ─────────

    @Test
    void 만료된_READY는_취소되고_상품이_판매중으로_돌아온다() {
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.RESERVED);
        Long orderId = order(buyer, product, OrderStatus.READY, PaymentStatus.READY);

        assertThat(orderStatusUpdater.expireReady(orderId)).isTrue();

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
        assertThat(paymentRepository.findByOrderId(orderId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.CANCELLED);
        assertThat(productStatus(product.getId())).isEqualTo(ProductStatus.SALE);
    }

    @Test
    void 본인_재시도가_먼저면_늦게_온_만료배치는_새_주문의_예약을_풀지_않는다() {
        // (나) createReady(본인 재시도) → 기존 READY 취소 + 새 READY, 상품 RESERVED 유지
        //      → 그다음 만료 배치가 "기존" 주문을 처리 → 0건 → 상품을 건드리면 안 됨
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.RESERVED);
        Long oldOrderId = order(buyer, product, OrderStatus.READY, PaymentStatus.READY);

        orderService.createReady(buyer.getId(), new OrderCreateRequest(product.getId()));

        assertThat(orderStatusUpdater.expireReady(oldOrderId)).isFalse();
        assertThat(productStatus(product.getId())).isEqualTo(ProductStatus.RESERVED);   // 새 주문의 예약 유지
        assertThat(orderStatus(oldOrderId)).isEqualTo(OrderStatus.CANCELLED);
        Integer readyCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE product_id = ? AND status = 'READY'", Integer.class, product.getId());
        assertThat(readyCount).isEqualTo(1);   // 새 주문 1건
    }

    @Test
    void 다른_구매자가_결제중이면_PRODUCT_RESERVED() {
        User seller = user();
        User buyerA = user();
        User buyerB = user();
        Product product = product(seller, ProductStatus.RESERVED);
        order(buyerA, product, OrderStatus.READY, PaymentStatus.READY);

        assertThat(errorOf(() -> orderService.createReady(buyerB.getId(), new OrderCreateRequest(product.getId()))))
                .isEqualTo(ErrorCode.PRODUCT_RESERVED);
    }

    // ───────── 1-11 판매자 변경 vs 구매자 주문 경쟁 (@Version) ─────────

    @Test
    void 판매자가_주문없음을_확인한_직후_구매자가_먼저_예약하면_판매자_변경은_version_충돌로_실패한다() throws Exception {
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.SALE);
        Long productId = product.getId();

        CountDownLatch checked = new CountDownLatch(1);
        CountDownLatch buyerDone = new CountDownLatch(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        Future<?> buyerOrder = pool.submit(() -> {
            checked.await();
            orderService.createReady(buyer.getId(), new OrderCreateRequest(productId));   // RESERVED + version+1 커밋
            buyerDone.countDown();
            return null;
        });

        // 판매자 트랜잭션: ProductService.updateStatus와 같은 순서(상품 조회 → 진행 중 주문 확인 → 상태 변경)
        assertThatThrownBy(() -> transactionTemplate.executeWithoutResult(status -> {
            Product p = productRepository.findById(productId).orElseThrow();
            boolean active = orderRepository.existsByProductIdAndStatusIn(productId, OrderStatus.ACTIVE);
            assertThat(active).isFalse();   // 확인 시점에는 주문 없음 (스냅샷)
            checked.countDown();
            try {
                assertThat(buyerDone.await(10, TimeUnit.SECONDS)).isTrue();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            p.updateStatus(ProductStatus.RESERVED);   // 판매자가 수동 예약 → 커밋 시 version 불일치
        })).isInstanceOf(ObjectOptimisticLockingFailureException.class);
        buyerOrder.get();
        pool.shutdown();

        // 구매자 주문이 이김 (판매자 변경은 반영되지 않음)
        Integer readyCount = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM orders WHERE product_id = ? AND status = 'READY'", Integer.class, productId);
        assertThat(readyCount).isEqualTo(1);
    }

    // ───────── 관리자 삭제 (주문 상태별) ─────────

    @Test
    void 관리자_삭제시_READY_주문은_취소되고_상품이_삭제된다() {
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.RESERVED);
        Long orderId = order(buyer, product, OrderStatus.READY, PaymentStatus.READY);

        adminService.deleteProduct(product.getId());

        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
        assertThat(productRepository.findById(product.getId()).orElseThrow().isDeleted()).isTrue();
    }

    @Test
    void 결제_처리중인_주문이_있으면_관리자도_삭제할_수_없고_아무것도_바뀌지_않는다() {
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.RESERVED);
        Long readyId = order(buyer, product, OrderStatus.READY, PaymentStatus.READY);
        Long confirmingId = order(user(), product, OrderStatus.CONFIRMING, PaymentStatus.CONFIRMING);

        assertThat(errorOf(() -> adminService.deleteProduct(product.getId()))).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);

        // 거부되면 READY 취소도 하지 않음 (먼저 거부 판단)
        assertThat(orderStatus(readyId)).isEqualTo(OrderStatus.READY);
        assertThat(orderStatus(confirmingId)).isEqualTo(OrderStatus.CONFIRMING);
        assertThat(productRepository.findById(product.getId()).orElseThrow().isDeleted()).isFalse();
    }

    @Test
    void PAID_주문이_있는_상품도_관리자는_삭제할_수_있고_그_주문은_구매자가_계속_취소_확정할_수_있다() {
        User seller = user();
        User buyerA = user();
        User buyerB = user();
        Product productA = product(seller, ProductStatus.SOLD);
        Product productB = product(seller, ProductStatus.SOLD);
        Long paidA = order(buyerA, productA, OrderStatus.PAID, PaymentStatus.PAID);
        Long paidB = order(buyerB, productB, OrderStatus.PAID, PaymentStatus.PAID);

        adminService.deleteProduct(productA.getId());
        adminService.deleteProduct(productB.getId());
        assertThat(productRepository.findById(productA.getId()).orElseThrow().isDeleted()).isTrue();

        // 삭제된 상품이 걸린 주문: 구매 확정 + 정산이 정상 동작 (소프트 삭제 필터 없음)
        orderService.confirmOrder(paidA, buyerA.getId());
        assertThat(orderStatus(paidA)).isEqualTo(OrderStatus.CONFIRMED);
        Integer earn = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM point_history WHERE order_id = ? AND type = 'EARN'", Integer.class, paidA);
        assertThat(earn).isEqualTo(1);

        // 삭제된 상품이 걸린 주문: 환불 시작(CANCELLING)이 정상 동작 (토스 호출 전 단계까지 확인)
        OrderStatusUpdater.CancelStart start = orderStatusUpdater.startCancelling(paidB, buyerB.getId());
        assertThat(start.kind()).isEqualTo(OrderStatusUpdater.CancelKind.REFUND_STARTED);
        assertThat(orderStatus(paidB)).isEqualTo(OrderStatus.CANCELLING);
        assertThat(orderStatusUpdater.completeCancel(paidB)).isTrue();
        assertThat(orderStatus(paidB)).isEqualTo(OrderStatus.CANCELLED);
    }

    // ───────── 보강 (Desktop 최종 검토) ─────────

    @Test
    void 만료배치와_결제승인이_동시에_와도_한쪽만_이기고_상태가_일관된다() throws Exception {
        // BEFORE_CHANGE 테스트 계획: "만료 배치와 결제 승인이 동시에 실행되면 결제 쪽이 이긴다(조건부 UPDATE)"
        //   → 정확히는 "둘 중 먼저 커밋한 쪽만 이기고, 진 쪽은 아무것도 바꾸지 않는다"를 확인
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.RESERVED);
        Long orderId = order(buyer, product, OrderStatus.READY, PaymentStatus.READY);
        String tossOrderId = orderRepository.findById(orderId).orElseThrow().getTossOrderId();

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        Future<Boolean> expire = pool.submit(() -> {
            start.await();
            return orderStatusUpdater.expireReady(orderId);
        });
        Future<Boolean> confirm = pool.submit(() -> {
            start.await();
            try {
                return !orderStatusUpdater.startConfirming(buyer.getId(), tossOrderId, 10_000L).alreadyPaid();
            } catch (CustomException e) {
                return false;   // 만료가 이기면 ORDER_INVALID_STATUS
            }
        });
        start.countDown();
        boolean expireWon = expire.get();
        boolean confirmWon = confirm.get();
        pool.shutdown();

        assertThat(expireWon ^ confirmWon).isTrue();
        if (confirmWon) {
            // 결제 승인이 이김 → 주문 CONFIRMING, 상품은 계속 RESERVED (만료가 상품을 풀지 않음)
            assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CONFIRMING);
            assertThat(productStatus(product.getId())).isEqualTo(ProductStatus.RESERVED);
        } else {
            // 만료가 이김 → 주문 CANCELLED, 상품 SALE, 승인은 토스 호출 전에 거부됨
            assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.CANCELLED);
            assertThat(productStatus(product.getId())).isEqualTo(ProductStatus.SALE);
        }
    }

    @Test
    void 결제완료_처리는_그사이_상품_version이_바뀌어도_실패하지_않는다() {
        // Desktop 최종 검토 (a): 토스 승인이 끝난 뒤의 상품 SOLD 처리는 version 충돌로 실패하면 안 됨
        User seller = user();
        User buyer = user();
        Product product = product(seller, ProductStatus.RESERVED);
        Long orderId = order(buyer, product, OrderStatus.CONFIRMING, PaymentStatus.CONFIRMING);
        Long versionBefore = productRepository.findById(product.getId()).orElseThrow().getVersion();

        // 결제 진행 중에 상품을 수정하는 기능이 생겼다고 가정 → version만 올라감
        jdbcTemplate.update("UPDATE product SET version = version + 5 WHERE id = ?", product.getId());

        assertThat(orderStatusUpdater.completePayment(orderId, "tgen_AFTER_EDIT")).isTrue();

        Product after = productRepository.findById(product.getId()).orElseThrow();
        assertThat(orderStatus(orderId)).isEqualTo(OrderStatus.PAID);
        assertThat(after.getStatus()).isEqualTo(ProductStatus.SOLD);
        // 벌크 UPDATE지만 version도 올림 → 겹친 엔티티 방식 변경이 충돌을 감지할 수 있음
        assertThat(after.getVersion()).isEqualTo(versionBefore + 5 + 1);
    }
}
