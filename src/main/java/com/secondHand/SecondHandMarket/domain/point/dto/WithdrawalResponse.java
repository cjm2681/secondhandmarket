package com.secondHand.SecondHandMarket.domain.point.dto;

import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

@Getter
@Builder
public class WithdrawalResponse {
    private Long id;
    private String userNickname;
    private int amount;
    private String bankName;
    private String accountNumber;
    private String status;
    private LocalDateTime createdAt;

    public static WithdrawalResponse from(Withdrawal withdrawal) {
        return WithdrawalResponse.builder()
                .id(withdrawal.getId())
                .userNickname(withdrawal.getUser().getNickname())
                .amount(withdrawal.getAmount())
                .bankName(withdrawal.getBankName())
                .accountNumber(withdrawal.getAccountNumber())
                .status(withdrawal.getStatus().name())
                .createdAt(withdrawal.getCreatedAt())
                .build();
    }
}