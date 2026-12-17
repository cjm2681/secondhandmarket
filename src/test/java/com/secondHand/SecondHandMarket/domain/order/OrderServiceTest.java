package com.secondHand.SecondHandMarket.domain.order;

import com.secondHand.SecondHandMarket.domain.auth.service.AuthService;
import com.secondHand.SecondHandMarket.domain.auth.dto.LoginRequest;
import com.secondHand.SecondHandMarket.domain.order.dto.OrderCreateRequest;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentRequest;
import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.repository.PaymentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderService;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.UserStatus;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    @Mock
    OrderRepository orderRepository;
    @Mock
    ProductRepository productRepository;
    @Mock
    UserRepository userRepository;
    @Mock
    PaymentRepository paymentRepository;
    @InjectMocks
    OrderService orderService;
    @InjectMocks
    AuthService authService;

    @Test
    void 금액_위변조_시_예외_발생() {
        // given
        Orders order = Orders.builder()
                .totalPrice(50000)  // DB에 저장된 실제 가격
                .buyer(User.builder().id(1L).build())
                .build();

        when(orderRepository.findByTossOrderId(any()))
                .thenReturn(Optional.of(order));

        TossPaymentRequest request = new TossPaymentRequest(
                "payKey", "ORDER-XXX", 1L);  // 조작된 금액 1원

        // when + then
        assertThatThrownBy(() ->
                orderService.confirmPayment(1L, request))
                .isInstanceOf(CustomException.class)
                .hasMessage("결제 금액이 일치하지 않습니다");
    }

    @Test
    void 본인_상품_구매_시_예외_발생() {
        // given
        Long sellerId = 1L;
        User seller = User.builder().id(sellerId).build();

        Product product = Product.builder()
                .seller(seller)
                .price(50000)
                .status(ProductStatus.SALE)
                .version(0L)
                .build();

        when(userRepository.findById(sellerId))
                .thenReturn(Optional.of(seller));
        when(productRepository.findByIdWithImages(any()))
                .thenReturn(Optional.of(product));

        OrderCreateRequest request = new OrderCreateRequest();
        // request에 productId 주입 필요 시 @AllArgsConstructor 추가

        // when + then
        assertThatThrownBy(() ->
                orderService.createReady(sellerId, request))
                .isInstanceOf(CustomException.class)
                .hasMessage("본인 상품은 구매할 수 없습니다");
    }

    @Test
    void 이미_판매된_상품_구매_시_예외_발생() {
        // given
        Long buyerId = 2L;
        User buyer = User.builder().id(buyerId).build();

        Product product = Product.builder()
                .seller(User.builder().id(1L).build())
                .price(50000)
                .status(ProductStatus.SOLD)  // 이미 판매됨
                .version(0L)
                .build();

        when(userRepository.findById(buyerId))
                .thenReturn(Optional.of(buyer));
        when(productRepository.findByIdWithImages(any()))
                .thenReturn(Optional.of(product));

        // when + then
        assertThatThrownBy(() ->
                orderService.createReady(buyerId, new OrderCreateRequest()))
                .isInstanceOf(CustomException.class)
                .hasMessage("이미 판매된 상품입니다");
    }


    @Test
    void 정지된_유저는_로그인_불가() {
        // given
        User bannedUser = User.builder()
                .id(1L)
                .email("banned@test.com")
                .password("encodedPassword")
                .nickname("정지유저")
                .status(UserStatus.BANNED)  // 정지 상태
                .build();

        LoginRequest request = new LoginRequest("banned@test.com", "password");

        when(userRepository.findByEmail(any()))
                .thenReturn(Optional.of(bannedUser));

        // when + then
        assertThatThrownBy(() ->
                authService.login(request))
                .isInstanceOf(CustomException.class)
                .hasMessage("정지된 계정입니다");
    }

}