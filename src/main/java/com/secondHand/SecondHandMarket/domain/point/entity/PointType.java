package com.secondHand.SecondHandMarket.domain.point.entity;

public enum PointType {
    EARN,      // 판매 정산 적립
    WITHDRAW,  // 출금 신청 차감
    REFUND     // 환원 적립 (출금 거절 시 차감했던 포인트를 돌려줌)
}
