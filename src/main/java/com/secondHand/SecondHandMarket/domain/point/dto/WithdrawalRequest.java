package com.secondHand.SecondHandMarket.domain.point.dto;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;

@Getter
public class WithdrawalRequest {
    // Integer(래퍼 타입)를 쓰는 이유:
    //   원시 타입 int는 JSON에 값이 없으면 0으로 채워져 @NotNull 검사가 의미 없음
    //   Integer는 값이 없으면 null → @NotNull이 정상 동작해 "금액 누락"을 400으로 걸러냄
    @NotNull(message = "출금 금액을 입력해주세요")
    @Min(value = 1000, message = "최소 출금 금액은 1,000원입니다")
    private Integer amount;

    @NotBlank
    private String bankName;

    @NotBlank
    private String accountNumber;
}
