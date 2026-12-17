package com.secondHand.SecondHandMarket.domain.point;

import com.secondHand.SecondHandMarket.domain.point.dto.PointHistoryResponse;
import com.secondHand.SecondHandMarket.domain.point.entity.PointHistory;
import com.secondHand.SecondHandMarket.domain.point.entity.PointType;
import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import com.secondHand.SecondHandMarket.domain.point.entity.WithdrawalStatus;
import com.secondHand.SecondHandMarket.domain.point.repository.PointHistoryRepository;
import com.secondHand.SecondHandMarket.domain.point.repository.WithdrawalRepository;
import com.secondHand.SecondHandMarket.domain.point.service.PointService;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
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
    @InjectMocks
    PointService pointService;

    @Test
    void 출금_거절_시_포인트가_환원되고_REFUND_타입으로_기록된다() {
        // given: 5,000원 출금 신청(이미 차감되어 잔액 0원)
        User user = User.builder().id(1L).nickname("판매자").point(0).build();
        Withdrawal withdrawal = Withdrawal.builder()
                .id(10L)
                .user(user)
                .amount(5000)
                .bankName("국민")
                .accountNumber("123")
                .build();
        when(withdrawalRepository.findById(10L)).thenReturn(Optional.of(withdrawal));

        // when
        pointService.rejectWithdrawal(10L);

        // then: 상태 REJECTED, 포인트 환원
        assertThat(withdrawal.getStatus()).isEqualTo(WithdrawalStatus.REJECTED);
        assertThat(user.getPoint()).isEqualTo(5000);

        // then: 내역은 EARN(판매 정산)이 아니라 REFUND(환원)로 기록
        ArgumentCaptor<PointHistory> captor = ArgumentCaptor.forClass(PointHistory.class);
        verify(pointHistoryRepository).save(captor.capture());
        PointHistory saved = captor.getValue();
        assertThat(saved.getType()).isEqualTo(PointType.REFUND);
        assertThat(saved.getAmount()).isEqualTo(5000);
        assertThat(saved.getBalanceAfter()).isEqualTo(5000);
    }

    @Test
    void 포인트_내역은_엔티티가_아니라_DTO로_반환된다() {
        // given
        User user = User.builder().id(1L).password("$2a$10$secretHash").build();
        PointHistory history = PointHistory.builder()
                .id(100L)
                .user(user)
                .amount(-3000)
                .type(PointType.WITHDRAW)
                .description("출금 신청 - 국민")
                .balanceAfter(7000)
                .build();
        when(pointHistoryRepository.findByUserIdOrderByCreatedAtDesc(1L))
                .thenReturn(List.of(history));

        // when
        List<PointHistoryResponse> result = pointService.getMyPointHistory(1L);

        // then: 프론트(PointPage.jsx)가 쓰는 필드가 그대로 담김
        assertThat(result).hasSize(1);
        PointHistoryResponse dto = result.get(0);
        assertThat(dto.getId()).isEqualTo(100L);
        assertThat(dto.getAmount()).isEqualTo(-3000);
        assertThat(dto.getType()).isEqualTo("WITHDRAW");
        assertThat(dto.getDescription()).isEqualTo("출금 신청 - 국민");
        assertThat(dto.getBalanceAfter()).isEqualTo(7000);

        // then: DTO에는 User(비밀번호 해시 등)를 담는 필드 자체가 없음
        assertThat(PointHistoryResponse.class.getDeclaredFields())
                .extracting(java.lang.reflect.Field::getName)
                .doesNotContain("user", "password", "email");
    }
}
