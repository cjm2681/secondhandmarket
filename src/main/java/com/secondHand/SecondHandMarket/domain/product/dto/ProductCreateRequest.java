package com.secondHand.SecondHandMarket.domain.product.dto;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@NoArgsConstructor
public class ProductCreateRequest {

    @NotBlank(message = "제목을 입력해주세요")
    @Size(max = 200, message = "제목은 200자 이하여야 합니다")
    private String title;

    private String description;

    // 가격 상한 1억 원 (1-D)
    //   판매 정산 수수료를 정수로 계산할 때(price * 3 / 100) 범위를 보장하고,
    //   비정상적으로 큰 금액(오입력 등)으로 결제가 진행되는 것을 막음
    @Min(value = 0, message = "가격은 0원 이상이어야 합니다")
    @Max(value = 100_000_000, message = "가격은 1억 원 이하여야 합니다")
    private int price;
}