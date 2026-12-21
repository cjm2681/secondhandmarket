package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderCreateRequest;
import com.secondHand.SecondHandMarket.domain.order.service.OrderService;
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

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

// 실제 DB(application.yaml의 MySQL)에 데이터를 넣고 동시성을 검증하는 통합 테스트
//
// 반복 실행 가능하도록 수정한 부분:
//   이전에는 고정 이메일(seller@test.com, buyer1~100@test.com)로 저장하고 정리하지 않아서
//   두 번째 실행부터 이메일 UNIQUE 제약 위반(Duplicate entry)으로 항상 실패했음
//   → 1) 실행마다 고유한 접미사(runId)를 붙여 이메일/닉네임 충돌 방지
//     2) @AfterEach에서 이 테스트가 만든 데이터(결제 → 주문 → 상품 → 회원)를 FK 순서대로 삭제
@SpringBootTest
class OrderServiceConcurrencyTest {

    @Autowired
    OrderService orderService;
    @Autowired
    UserRepository userRepository;
    @Autowired
    ProductRepository productRepository;
    @Autowired
    JdbcTemplate jdbcTemplate;   // 정리(cleanup)용: FK 순서대로 정확히 이 테스트의 데이터만 삭제

    // 실행마다 다른 값 → 이전 실행이 남긴 데이터와 이메일/닉네임이 겹치지 않음
    private final String runId = UUID.randomUUID().toString().substring(0, 8);

    // 정리 대상 ID 기록
    private Long productId;
    private final List<Long> userIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        // FK 제약 때문에 자식 → 부모 순서로 삭제
        //   payment(order_id) → orders(product_id, buyer_id) → product(seller_id) → users
        if (productId != null) {
            jdbcTemplate.update(
                    "DELETE FROM payment WHERE order_id IN (SELECT id FROM orders WHERE product_id = ?)", productId);
            jdbcTemplate.update("DELETE FROM orders WHERE product_id = ?", productId);
            jdbcTemplate.update("DELETE FROM product_image WHERE product_id = ?", productId);
            jdbcTemplate.update("DELETE FROM product WHERE id = ?", productId);
        }
        for (Long userId : userIds) {
            jdbcTemplate.update("DELETE FROM users WHERE id = ?", userId);
        }
    }

    @Test
    void N명_동시_구매_시_1명만_성공() throws InterruptedException {

        // given: 판매자 1명, 상품 1개 생성
        User seller = userRepository.save(User.builder()
                .email("seller-" + runId + "@test.com")
                .password("encoded_password")
                .nickname("판매자" + runId)
                .build());
        userIds.add(seller.getId());

        Product product = productRepository.save(Product.builder()
                .seller(seller)
                .title("테스트 상품")
                .price(50000)
                .status(ProductStatus.SALE)
                .build());
        productId = product.getId();

        // 구매자 100명 생성
        List<User> buyers = new ArrayList<>();
        for (int i = 1; i <= 100; i++) {
            User buyer = userRepository.save(User.builder()
                    .email("buyer" + i + "-" + runId + "@test.com")
                    .password("encoded_password")
                    .nickname("구매자" + i + "-" + runId)
                    .build());
            buyers.add(buyer);
            userIds.add(buyer.getId());
        }

        int threadCount = 100;
        ExecutorService executorService = Executors.newFixedThreadPool(threadCount);

        // CountDownLatch: 100개 스레드가 동시에 출발하도록 제어
        CountDownLatch startLatch = new CountDownLatch(1);   // 시작 신호
        CountDownLatch doneLatch = new CountDownLatch(threadCount);  // 완료 대기

        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger failCount = new AtomicInteger(0);

        // when: 100명 동시 구매 시도
        for (User buyer : buyers) {
            executorService.submit(() -> {
                try {
                    startLatch.await();  // 시작 신호 대기 (동시 출발)
                    orderService.createReady(
                            buyer.getId(),
                            new OrderCreateRequest(product.getId())
                    );
                    successCount.incrementAndGet();
                } catch (Exception e) {
                    failCount.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();          // 100개 스레드 동시 출발
        doneLatch.await(10, TimeUnit.SECONDS);  // 전체 완료 대기
        executorService.shutdown();      // 스레드 풀 정리 (테스트 JVM에 스레드가 남지 않도록)

        // then
        System.out.println("=== 동시성 테스트 결과 ===");
        System.out.println("총 요청: " + threadCount + "건");
        System.out.println("성공: " + successCount.get() + "건");
        System.out.println("실패(차단): " + failCount.get() + "건");

        // 성공은 무조건 1건이어야 함
        assertThat(successCount.get()).isEqualTo(1);
        assertThat(failCount.get()).isEqualTo(99);
    }
}
