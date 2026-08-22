package com.secondHand.SecondHandMarket.domain.point.entity;

import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "withdrawal")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Builder
@AllArgsConstructor
public class Withdrawal extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(nullable = false)
    private int amount;          // 출금 신청 금액

    @Column(nullable = false)
    private String bankName;     // 은행명

    @Column(nullable = false)
    private String accountNumber; // 계좌번호

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(20)")
    @Builder.Default
    private WithdrawalStatus status = WithdrawalStatus.PENDING;

    // 승인
    public void complete() {
        this.status = WithdrawalStatus.COMPLETED;
    }

    // 거절
    public void reject() {
        this.status = WithdrawalStatus.REJECTED;
    }
}
