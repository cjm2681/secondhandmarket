package com.secondHand.SecondHandMarket.domain.point.service;

import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalRequest;
import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalResponse;
import com.secondHand.SecondHandMarket.domain.point.entity.PointHistory;
import com.secondHand.SecondHandMarket.domain.point.entity.PointType;
import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import com.secondHand.SecondHandMarket.domain.point.entity.WithdrawalStatus;
import com.secondHand.SecondHandMarket.domain.point.repository.PointHistoryRepository;
import com.secondHand.SecondHandMarket.domain.point.repository.WithdrawalRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Slf4j
public class PointService {

    private final UserRepository userRepository;
    private final WithdrawalRepository withdrawalRepository;
    private final PointHistoryRepository pointHistoryRepository;

    // 출금 신청
    @Transactional
    public WithdrawalResponse requestWithdrawal(Long userId, WithdrawalRequest request) {

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        // 포인트 잔액 확인 + 차감
        user.deductPoint(request.getAmount());

        // 출금 신청 생성
        Withdrawal withdrawal = Withdrawal.builder()
                .user(user)
                .amount(request.getAmount())
                .bankName(request.getBankName())
                .accountNumber(request.getAccountNumber())
                .build();
        withdrawalRepository.save(withdrawal);

        // 포인트 내역 기록
        PointHistory history = PointHistory.builder()
                .user(user)
                .amount(-request.getAmount())  // 차감이라 음수
                .type(PointType.WITHDRAW)
                .description("출금 신청 - " + request.getBankName())
                .balanceAfter(user.getPoint())
                .build();
        pointHistoryRepository.save(history);

        log.info("[출금신청] userId: {}, amount: {}원, 잔액: {}원",
                userId, request.getAmount(), user.getPoint());

        return WithdrawalResponse.from(withdrawal);
    }

    // 내 출금 내역 조회
    public List<WithdrawalResponse> getMyWithdrawals(Long userId) {
        return withdrawalRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(WithdrawalResponse::from)
                .toList();
    }

    // 내 포인트 내역 조회
    public List<PointHistory> getMyPointHistory(Long userId) {
        return pointHistoryRepository.findByUserIdOrderByCreatedAtDesc(userId);
    }





    // 관리자 - 전체 출금 신청 목록 조회
    public List<WithdrawalResponse> getAllWithdrawals() {
        return withdrawalRepository.findAll().stream()
                .map(WithdrawalResponse::from)
                .toList();
    }

    // 관리자 - 출금 승인
    @Transactional
    public WithdrawalResponse approveWithdrawal(Long withdrawalId) {

        Withdrawal withdrawal = withdrawalRepository.findById(withdrawalId)
                .orElseThrow(() -> new CustomException(ErrorCode.WITHDRAWAL_NOT_FOUND));

        if (withdrawal.getStatus() != WithdrawalStatus.PENDING) {
            throw new CustomException(ErrorCode.WITHDRAWAL_ALREADY_PROCESSED);
        }

        withdrawal.complete();

        log.info("[출금승인] withdrawalId: {}, userId: {}, amount: {}원",
                withdrawalId, withdrawal.getUser().getId(), withdrawal.getAmount());

        return WithdrawalResponse.from(withdrawal);
    }

    // 관리자 - 출금 거절 (포인트 환원)
    @Transactional
    public WithdrawalResponse rejectWithdrawal(Long withdrawalId) {

        Withdrawal withdrawal = withdrawalRepository.findById(withdrawalId)
                .orElseThrow(() -> new CustomException(ErrorCode.WITHDRAWAL_NOT_FOUND));

        if (withdrawal.getStatus() != WithdrawalStatus.PENDING) {
            throw new CustomException(ErrorCode.WITHDRAWAL_ALREADY_PROCESSED);
        }

        withdrawal.reject();

        // 거절 시 포인트 환원
        User user = withdrawal.getUser();
        user.addPoint(withdrawal.getAmount());

        // 포인트 내역 기록
        PointHistory history = PointHistory.builder()
                .user(user)
                .amount(withdrawal.getAmount())  // 환원이라 양수
                .type(PointType.EARN)
                .description("출금 거절 - 포인트 환원")
                .balanceAfter(user.getPoint())
                .build();
        pointHistoryRepository.save(history);

        log.info("[출금거절] withdrawalId: {}, userId: {}, 포인트 환원: {}원",
                withdrawalId, user.getId(), withdrawal.getAmount());

        return WithdrawalResponse.from(withdrawal);
    }





}