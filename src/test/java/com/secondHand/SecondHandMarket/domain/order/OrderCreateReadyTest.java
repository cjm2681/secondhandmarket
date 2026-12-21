package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.order.dto.OrderCreateRequest;
import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderService;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// createReady 재작성 (1-10) — 본인 재시도 / 다른 구매자 결제 중 / 만료 배치와의 경쟁
@ExtendWith(MockitoExtension.class)
class OrderCreateReadyTest {

    @Mock
    OrderRepository orderRepository;
    @Mock
    PaymentRepository paymentRepository;
    @Mock
    ProductRepository productRepository;
    @Mock
    UserRepository userRepository;
    @InjectMocks
    OrderService orderService;

    private final Long buyerId = 2L;

    private Product product(ProductStatus status) {
        return Product.builder().id(5L).seller(User.builder().id(9L).build())
                .title("자전거").price(10000).status(status).version(0L).build();
    }

    private Orders myReady() {
        return Orders.builder().id(70L).status(OrderStatus.READY).totalPrice(10000).tossOrderId("ORDER-OLD").build();
    }

    @Test
    void 다른_구매자가_결제중인_상품은_PRODUCT_RESERVED_이미판매됨이_아님() {
        when(productRepository.findByIdWithImages(5L)).thenReturn(Optional.of(product(ProductStatus.RESERVED)));
        when(orderRepository.findByBuyerIdAndProductIdAndStatus(buyerId, 5L, OrderStatus.READY))
                .thenReturn(Optional.empty());

        assertThatThrownBy(() -> orderService.createReady(buyerId, new OrderCreateRequest(5L)))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PRODUCT_RESERVED);
    }

    @Test
    void 본인_재시도는_기존_READY를_조건부_취소하고_상품_RESERVED를_그대로_이어받는다() {
        Product reserved = product(ProductStatus.RESERVED);
        when(productRepository.findByIdWithImages(5L)).thenReturn(Optional.of(reserved));
        when(orderRepository.findByBuyerIdAndProductIdAndStatus(buyerId, 5L, OrderStatus.READY))
                .thenReturn(Optional.of(myReady()));
        when(orderRepository.updateStatusIf(eq(70L), eq(OrderStatus.READY), eq(OrderStatus.CANCELLED), any()))
                .thenReturn(1);
        when(userRepository.findById(buyerId)).thenReturn(Optional.of(User.builder().id(buyerId).build()));

        orderService.createReady(buyerId, new OrderCreateRequest(5L));

        verify(orderRepository).save(any(Orders.class));        // 새 주문 생성
        verify(orderRepository, never()).delete(any());           // DELETE 하지 않음
        assertThat(reserved.getStatus()).isEqualTo(ProductStatus.RESERVED);
    }

    @Test
    void 만료배치가_먼저_기존주문을_취소했으면_409가_아니라_일반_구매흐름으로_진행한다() {
        // (가) 상품을 RESERVED로 읽은 직후 만료 배치가 기존 주문 CANCELLED + 상품 SALE로 복구
        Product nowSale = product(ProductStatus.SALE);
        when(productRepository.findByIdWithImages(5L))
                .thenReturn(Optional.of(product(ProductStatus.RESERVED)))   // 처음 읽을 때
                .thenReturn(Optional.of(nowSale));                          // 다시 읽을 때
        when(orderRepository.findByBuyerIdAndProductIdAndStatus(buyerId, 5L, OrderStatus.READY))
                .thenReturn(Optional.of(myReady()));
        when(orderRepository.updateStatusIf(eq(70L), eq(OrderStatus.READY), eq(OrderStatus.CANCELLED), any()))
                .thenReturn(0);   // 배치가 이미 취소함
        Orders cancelledByBatch = Orders.builder().id(70L).status(OrderStatus.CANCELLED).build();
        when(orderRepository.findById(70L)).thenReturn(Optional.of(cancelledByBatch));
        when(userRepository.findById(buyerId)).thenReturn(Optional.of(User.builder().id(buyerId).build()));

        orderService.createReady(buyerId, new OrderCreateRequest(5L));

        verify(orderRepository).save(any(Orders.class));
        assertThat(nowSale.getStatus()).isEqualTo(ProductStatus.RESERVED);   // 일반 흐름으로 다시 예약
    }

    @Test
    void 기존_주문이_그사이_결제중이_됐으면_새_주문을_만들지_않고_409() {
        when(productRepository.findByIdWithImages(5L)).thenReturn(Optional.of(product(ProductStatus.RESERVED)));
        when(orderRepository.findByBuyerIdAndProductIdAndStatus(buyerId, 5L, OrderStatus.READY))
                .thenReturn(Optional.of(myReady()));
        when(orderRepository.updateStatusIf(eq(70L), eq(OrderStatus.READY), eq(OrderStatus.CANCELLED), any()))
                .thenReturn(0);
        when(orderRepository.findById(70L))
                .thenReturn(Optional.of(Orders.builder().id(70L).status(OrderStatus.CONFIRMING).build()));

        assertThatThrownBy(() -> orderService.createReady(buyerId, new OrderCreateRequest(5L)))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS);
        verify(orderRepository, never()).save(any(Orders.class));
    }
}
