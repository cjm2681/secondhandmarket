package com.secondHand.SecondHandMarket.domain.product;

import com.secondHand.SecondHandMarket.domain.product.dto.ProductResponse;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductImageRepository;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.product.service.ImageService;
import com.secondHand.SecondHandMarket.domain.product.service.ProductService;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.Optional;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 상품 상세 조회 시 조회수 처리 검증
//   - Redis setIfAbsent로 "1시간 내 첫 조회"를 원자적으로 판단하는지
//   - 조회수는 엔티티 수정(@Version 증가)이 아니라 벌크 UPDATE로 증가하는지
//   - 비로그인 사용자는 X-Real-IP 기준으로 식별되는지
@ExtendWith(MockitoExtension.class)
class ProductServiceViewCountTest {

    @Mock
    ProductRepository productRepository;
    @Mock
    ProductImageRepository productImageRepository;
    @Mock
    UserRepository userRepository;
    @Mock
    ImageService imageService;
    @Mock
    RedisTemplate<String, String> redisTemplate;
    @Mock
    ValueOperations<String, String> valueOperations;
    @InjectMocks
    ProductService productService;

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    private Product product(int viewCount) {
        return Product.builder()
                .id(1L)
                .seller(User.builder().id(9L).nickname("판매자").build())
                .title("상품")
                .price(10000)
                .viewCount(viewCount)
                .version(3L)
                .build();
    }

    private MockHttpServletRequest requestFrom(String realIp) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("172.18.0.5");   // nginx 컨테이너 IP
        request.addHeader("X-Real-IP", realIp);
        return request;
    }

    @Test
    void 첫_조회면_벌크_UPDATE로_조회수를_올리고_그_다음에_상품을_조회한다() {
        // given: 이번이 1시간 내 첫 조회 (setIfAbsent 성공)
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("VIEW:PRODUCT:1:IP:203.0.113.10"), eq("1"), anyLong(), eq(TimeUnit.HOURS)))
                .thenReturn(true);
        Product product = product(6);   // DB에서 증가 후 값(6)이 조회된다고 가정
        when(productRepository.findByIdWithImages(1L)).thenReturn(Optional.of(product));

        // when
        ProductResponse response = productService.getDetail(1L, requestFrom("203.0.113.10"));

        // then: 증가 → 조회 순서 (증가 전에 조회하면 응답에 옛 조회수가 담김)
        InOrder order = inOrder(productRepository);
        order.verify(productRepository).increaseViewCount(1L);
        order.verify(productRepository).findByIdWithImages(1L);

        assertThat(response.getViewCount()).isEqualTo(6);
        // 엔티티는 수정되지 않았으므로 @Version도 그대로 (결제 중 낙관적 락 충돌 없음)
        assertThat(product.getVersion()).isEqualTo(3L);
    }

    @Test
    void 이미_조회한_사용자면_조회수를_올리지_않는다() {
        // given: 1시간 내 같은 IP로 이미 조회함 (setIfAbsent 실패)
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("VIEW:PRODUCT:1:IP:203.0.113.10"), eq("1"), anyLong(), eq(TimeUnit.HOURS)))
                .thenReturn(false);
        when(productRepository.findByIdWithImages(1L)).thenReturn(Optional.of(product(5)));

        // when
        productService.getDetail(1L, requestFrom("203.0.113.10"));

        // then
        verify(productRepository, never()).increaseViewCount(anyLong());
    }

    @Test
    void 비로그인_사용자는_X_Forwarded_For가_아니라_X_Real_IP로_식별된다() {
        // given: 공격자가 X-Forwarded-For를 바꿔가며 보내도 X-Real-IP(nginx가 덮어씀) 기준으로 같은 사람
        MockHttpServletRequest request = requestFrom("203.0.113.10");
        request.addHeader("X-Forwarded-For", "1.2.3.4");

        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.setIfAbsent(eq("VIEW:PRODUCT:1:IP:203.0.113.10"), eq("1"), anyLong(), eq(TimeUnit.HOURS)))
                .thenReturn(false);
        when(productRepository.findByIdWithImages(1L)).thenReturn(Optional.of(product(5)));

        // when
        productService.getDetail(1L, request);

        // then: 키에 조작된 1.2.3.4가 아니라 실제 IP가 들어감 → 조회수 증가 없음
        verify(valueOperations).setIfAbsent(eq("VIEW:PRODUCT:1:IP:203.0.113.10"), eq("1"), anyLong(), eq(TimeUnit.HOURS));
        verify(productRepository, never()).increaseViewCount(anyLong());
    }
}
