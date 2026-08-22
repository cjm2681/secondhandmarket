package com.secondHand.SecondHandMarket.domain.point.entity;

import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "point_history")
@Getter
@Builder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
public class PointHistory extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;


    @Column(nullable = false)
    private int amount;          // 변동 금액 (+ 적립 / - 차감)

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(20)")
    private PointType type;      // EARN, WITHDRAW, REFUND

    @Column(nullable = false)
    private String description;  // "판매 정산", "출금 신청", "환불"

    @Column(nullable = false)
    private int balanceAfter;    // 변동 후 잔액 (내역 추적용)
}
