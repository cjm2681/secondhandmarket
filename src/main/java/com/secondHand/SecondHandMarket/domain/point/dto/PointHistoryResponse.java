package com.secondHand.SecondHandMarket.domain.point.dto;

import com.secondHand.SecondHandMarket.domain.point.entity.PointHistory;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

// 포인트 내역 응답 DTO
//
// 엔티티(PointHistory)를 그대로 반환하지 않는 이유:
//   PointHistory는 User와 연관관계(LAZY)를 가짐 → 엔티티를 그대로 JSON 직렬화하면
//   1. User 전체(비밀번호 해시, 이메일, 포인트 등)가 응답에 노출될 수 있음
//   2. Hibernate 프록시(LAZY) 객체 직렬화 오류(500)가 발생할 수 있음
//   → 화면에 필요한 값만 담는 DTO로 변환해서 반환
//
// 필드명은 프론트(PointPage.jsx)가 사용하는 이름(id, amount, description, balanceAfter, createdAt)을
// 그대로 유지 → 프론트 수정 없이 호환
@Getter
@Builder
public class PointHistoryResponse {

    private Long id;
    private int amount;            // 변동 금액 (+ 적립 / - 차감)
    private String type;           // EARN / WITHDRAW / REFUND
    private String description;    // "판매 정산 - 상품명", "출금 신청 - 은행명" 등
    private int balanceAfter;      // 변동 후 잔액
    private LocalDateTime createdAt;

    public static PointHistoryResponse from(PointHistory history) {
        return PointHistoryResponse.builder()
                .id(history.getId())
                .amount(history.getAmount())
                .type(history.getType().name())
                .description(history.getDescription())
                .balanceAfter(history.getBalanceAfter())
                .createdAt(history.getCreatedAt())
                .build();
    }
}
