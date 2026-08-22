package com.secondHand.SecondHandMarket.domain.point.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;

@Getter
public class WithdrawalRequest {
    @NotNull
    @Min(value = 1000, message = "최소 출금 금액은 1,000원입니다")
    private int amount;

    @NotBlank
    private String bankName;

    @NotBlank
    private String accountNumber;
}
