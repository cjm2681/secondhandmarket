package com.secondHand.SecondHandMarket.domain.product;

import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.product.dto.ProductStatusRequest;
import com.secondHand.SecondHandMarket.domain.product.dto.ProductUpdateRequest;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductImageRepository;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.product.service.ImageService;
import com.secondHand.SecondHandMarket.domain.product.service.ProductService;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import tools.jackson.databind.json.JsonMapper;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 판매자 상품 변경/수정/삭제 제한 (1-11) + 관리자 삭제 경로 (1-E)
@ExtendWith(MockitoExtension.class)
class ProductServiceRulesTest {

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
    OrderRepository orderRepository;
    @Mock
    OrderStatusUpdater orderStatusUpdater;
    @InjectMocks
    ProductService productService;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    private Product product(ProductStatus status) {
        return Product.builder()
                .id(5L).seller(User.builder().id(9L).build())
                .title("자전거").price(10000).status(status).version(0L).build();
    }

    private ProductStatusRequest statusRequest(ProductStatus status) {
        return jsonMapper.readValue("{\"status\":\"" + status + "\"}", ProductStatusRequest.class);
    }

    private ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    @Test
    void 판매완료된_상품은_판매중으로_되돌릴_수_없다_이중판매_방지() {
        Product sold = product(ProductStatus.SOLD);
        when(productRepository.findById(5L)).thenReturn(Optional.of(sold));

        assertThat(errorOf(() -> productService.updateStatus(5L, 9L, statusRequest(ProductStatus.SALE))))
                .isEqualTo(ErrorCode.PRODUCT_ALREADY_SOLD);
        assertThat(sold.getStatus()).isEqualTo(ProductStatus.SOLD);
    }

    @Test
    void 구매자가_결제중인_예약상품을_판매자가_판매중으로_바꿀_수_없다() {
        Product reserved = product(ProductStatus.RESERVED);
        when(productRepository.findById(5L)).thenReturn(Optional.of(reserved));
        when(orderRepository.existsByProductIdAndStatusIn(5L, OrderStatus.ACTIVE)).thenReturn(true);

        assertThat(errorOf(() -> productService.updateStatus(5L, 9L, statusRequest(ProductStatus.SALE))))
                .isEqualTo(ErrorCode.PRODUCT_HAS_ACTIVE_ORDER);
        assertThat(reserved.getStatus()).isEqualTo(ProductStatus.RESERVED);
    }

    @Test
    void 진행중인_주문이_없으면_판매자가_예약중으로_직접_바꿀_수_있다() {
        // 오프라인 거래 약속 등 — 주문 없이 판매자가 수동으로 RESERVED
        Product sale = product(ProductStatus.SALE);
        when(productRepository.findById(5L)).thenReturn(Optional.of(sale));
        when(orderRepository.existsByProductIdAndStatusIn(5L, OrderStatus.ACTIVE)).thenReturn(false);

        productService.updateStatus(5L, 9L, statusRequest(ProductStatus.RESERVED));

        assertThat(sale.getStatus()).isEqualTo(ProductStatus.RESERVED);
    }

    @Test
    void 진행중인_주문이_있으면_제목_가격_수정도_막는다() {
        // 수정도 @Version을 올려, 결제 중이면 토스 승인 후 상품 SOLD 처리가 충돌로 실패할 수 있음
        Product reserved = product(ProductStatus.RESERVED);
        when(productRepository.findById(5L)).thenReturn(Optional.of(reserved));
        when(orderRepository.existsByProductIdAndStatusIn(5L, OrderStatus.ACTIVE)).thenReturn(true);
        ProductUpdateRequest request = jsonMapper.readValue(
                "{\"title\":\"바꾼 제목\",\"price\":1}", ProductUpdateRequest.class);

        assertThat(errorOf(() -> productService.update(5L, 9L, request, null)))
                .isEqualTo(ErrorCode.PRODUCT_HAS_ACTIVE_ORDER);
        assertThat(reserved.getTitle()).isEqualTo("자전거");
    }

    @Test
    void 판매자는_진행중인_주문이_있으면_삭제할_수_없다() {
        Product product = product(ProductStatus.SOLD);
        when(productRepository.findById(5L)).thenReturn(Optional.of(product));
        when(orderRepository.existsByProductIdAndStatusIn(5L, OrderStatus.ACTIVE)).thenReturn(true);

        assertThat(errorOf(() -> productService.delete(5L, 9L, "USER")))
                .isEqualTo(ErrorCode.PRODUCT_HAS_ACTIVE_ORDER);
        assertThat(product.isDeleted()).isFalse();
        verify(orderStatusUpdater, never()).prepareProductDeletionByAdmin(anyLong());
    }

    @Test
    void 관리자가_남의_상품을_삭제하면_주문_정리_규칙을_거친_뒤_삭제한다() {
        Product product = product(ProductStatus.RESERVED);
        when(productRepository.findById(5L)).thenReturn(Optional.of(product));

        productService.delete(5L, 1L, "ADMIN");   // 관리자 id=1, 판매자 id=9

        verify(orderStatusUpdater).prepareProductDeletionByAdmin(5L);
        assertThat(product.isDeleted()).isTrue();
    }
}
