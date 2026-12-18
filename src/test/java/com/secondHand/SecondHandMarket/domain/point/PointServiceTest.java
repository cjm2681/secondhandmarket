package com.secondHand.SecondHandMarket.domain.point;

import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.point.dto.PointHistoryResponse;
import com.secondHand.SecondHandMarket.domain.point.entity.PointHistory;
import com.secondHand.SecondHandMarket.domain.point.entity.PointType;
import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import com.secondHand.SecondHandMarket.domain.point.entity.WithdrawalStatus;
import com.secondHand.SecondHandMarket.domain.point.repository.PointHistoryRepository;
import com.secondHand.SecondHandMarket.domain.point.repository.WithdrawalRepository;
import com.secondHand.SecondHandMarket.domain.point.service.PointService;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PointServiceTest {

    @Mock
    UserRepository userRepository;
    @Mock
    WithdrawalRepository withdrawalRepository;
    @Mock
    PointHistoryRepository pointHistoryRepository;
    @Mock
    OrderRepository orderRepository;
    @Mock
    EntityManager entityManager;
    @InjectMocks
    PointService pointService;

    // ───────── 출금 ─────────

    @Test
    void 출금_거절_시_출금신청과_회원을_잠그고_포인트를_REFUND로_환원한다() {
        // given: 5,000원 출금 신청(이미 차감되어 잔액 0원)
        User user = User.builder().id(1L).nickname("판매자").point(0).build();
        Withdrawal withdrawal = Withdrawal.builder()
                .id(10L).user(user).amount(5000).bankName("국민").accountNumber("123").build();
        when(withdrawalRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(withdrawal));
        when(withdrawalRepository.findUserIdById(10L)).thenReturn(Optional.of(1L));
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));

        // when
        pointService.rejectWithdrawal(10L);

        // then: 락 순서 = 출금 신청 → 회원, 회원은 잠금 읽기(refresh PESSIMISTIC_WRITE)
        InOrder order = inOrder(withdrawalRepository, entityManager);
        order.verify(withdrawalRepository).findByIdForUpdate(10L);
        order.verify(entityManager).refresh(user, LockModeType.PESSIMISTIC_WRITE);

        assertThat(withdrawal.getStatus()).isEqualTo(WithdrawalStatus.REJECTED);
        assertThat(user.getPoint()).isEqualTo(5000);

        ArgumentCaptor<PointHistory> captor = ArgumentCaptor.forClass(PointHistory.class);
        verify(pointHistoryRepository).save(captor.capture());
        assertThat(captor.getValue().getType()).isEqualTo(PointType.REFUND);   // EARN 아님
        assertThat(captor.getValue().getBalanceAfter()).isEqualTo(5000);
    }

    @Test
    void 이미_처리된_출금은_다시_거절할_수_없어_포인트가_두번_환원되지_않는다() {
        User user = User.builder().id(1L).point(0).build();
        Withdrawal rejected = Withdrawal.builder().id(10L).user(user).amount(5000)
                .bankName("국민").accountNumber("123").status(WithdrawalStatus.REJECTED).build();
        when(withdrawalRepository.findByIdForUpdate(10L)).thenReturn(Optional.of(rejected));

        assertThatThrownBy(() -> pointService.rejectWithdrawal(10L))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.WITHDRAWAL_ALREADY_PROCESSED);
        verify(entityManager, never()).refresh(user, LockModeType.PESSIMISTIC_WRITE);
        assertThat(user.getPoint()).isZero();
    }

    @Test
    void 포인트_내역은_엔티티가_아니라_DTO로_반환된다() {
        User user = User.builder().id(1L).password("$2a$10$secretHash").build();
        PointHistory history = PointHistory.builder()
                .id(100L).user(user).amount(-3000).type(PointType.WITHDRAW)
                .description("출금 신청 - 국민").balanceAfter(7000).build();
        when(pointHistoryRepository.findByUserIdOrderByCreatedAtDesc(1L)).thenReturn(List.of(history));

        List<PointHistoryResponse> result = pointService.getMyPointHistory(1L);

        assertThat(result).hasSize(1);
        PointHistoryResponse dto = result.get(0);
        assertThat(dto.getId()).isEqualTo(100L);
        assertThat(dto.getAmount()).isEqualTo(-3000);
        assertThat(dto.getType()).isEqualTo("WITHDRAW");
        assertThat(dto.getBalanceAfter()).isEqualTo(7000);
        // DTO에는 User(비밀번호 해시 등)를 담는 필드 자체가 없음
        assertThat(PointHistoryResponse.class.getDeclaredFields())
                .extracting(java.lang.reflect.Field::getName)
                .doesNotContain("user", "password", "email");
    }

    // ───────── 판매 정산 (1-8) ─────────

    @Test
    void 정산은_판매자ID만_조회해서_가장_먼저_판매자를_잠근_뒤_주문을_읽는다() {
        User seller = User.builder().id(9L).point(1000).build();
        Orders order = Orders.builder()
                .id(70L).totalPrice(50000)
                .product(Product.builder().id(5L).title("자전거").seller(seller).build())
                .build();
        when(orderRepository.findSellerIdByOrderId(70L)).thenReturn(Optional.of(9L));
        when(userRepository.findById(9L)).thenReturn(Optional.of(seller));
        when(orderRepository.findById(70L)).thenReturn(Optional.of(order));

        int earned = pointService.earnSaleProceeds(70L);

        // 락(refresh PESSIMISTIC_WRITE)이 주문 조회보다 먼저
        InOrder inOrder = inOrder(orderRepository, entityManager);
        inOrder.verify(orderRepository).findSellerIdByOrderId(70L);
        inOrder.verify(entityManager).refresh(seller, LockModeType.PESSIMISTIC_WRITE);
        inOrder.verify(orderRepository).findById(70L);

        // 50,000원 - 수수료 3%(1,500원) = 48,500원
        assertThat(earned).isEqualTo(48500);
        assertThat(seller.getPoint()).isEqualTo(1000 + 48500);

        ArgumentCaptor<PointHistory> captor = ArgumentCaptor.forClass(PointHistory.class);
        verify(pointHistoryRepository).save(captor.capture());
        PointHistory saved = captor.getValue();
        assertThat(saved.getType()).isEqualTo(PointType.EARN);
        assertThat(saved.getOrder()).isSameAs(order);   // order_id 기록 → 유니크 제약으로 이중 적립 차단
        assertThat(saved.getDescription()).isEqualTo("판매 정산 - 자전거");
        assertThat(saved.getBalanceAfter()).isEqualTo(49500);
    }

    @Test
    void 수수료는_정수_연산이며_기존_부동소수_식과_결과가_같다() throws Exception {
        java.lang.reflect.Method fee = PointService.class.getDeclaredMethod("calculateFee", int.class);
        fee.setAccessible(true);

        for (int price : new int[]{0, 1, 33, 100, 1001, 1112, 50000, 99_999_999, 100_000_000}) {
            int expectedOld = (int) (price * 0.03);   // 기존 식
            assertThat((int) fee.invoke(null, price)).as("price=%d", price).isEqualTo(expectedOld);
        }
        // int로 곱하면 넘치는 금액도 long 계산이라 정상 (int 최대값 근처)
        assertThat((int) fee.invoke(null, Integer.MAX_VALUE)).isEqualTo((int) ((long) Integer.MAX_VALUE * 3 / 100));
    }
}
