package com.secondHand.SecondHandMarket.domain.order.entity;

import com.secondHand.SecondHandMarket.global.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.*;

import java.time.LocalDateTime;

@Entity
@Table(name = "payment")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@Builder
@AllArgsConstructor
public class Payment extends BaseEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id", nullable = false, unique = true)
    private Orders order;

    @Column(nullable = false)
    private String paymentKey;  // Mock: "MOCK_{UUID}", 실제 PG 연동 시 PG사 키

    @Column(nullable = false)
    private int amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, columnDefinition = "VARCHAR(20)")
    @Builder.Default
    private PaymentStatus status = PaymentStatus.READY;

    private LocalDateTime paidAt;

    // 환불 처리 (PAID 결제를 토스에서 취소한 경우)
    public void refund() {
        this.status = PaymentStatus.REFUNDED;
    }


    // 결제 승인 완료 처리
    // paymentKey: 토스가 발급한 결제 고유 키 → 나중에 환불(취소 API)에 반드시 필요하므로 저장
    public void confirm(String paymentKey) {
        this.paymentKey = paymentKey;
        this.status = PaymentStatus.PAID;
        this.paidAt = LocalDateTime.now();
    }

    // 토스 승인 요청 직전 상태 변경
    public void confirming() {
        this.status = PaymentStatus.CONFIRMING;
    }

    // 결제 실패/미완료로 종료 (돈이 빠져나가지 않은 경우)
    // REFUNDED(환불)와 구분하는 이유: 승인되지 않은 결제를 "환불"로 기록하면 정산/통계가 왜곡됨
    //   사용처: 토스 결과가 ABORTED/EXPIRED/CANCELED/결제 없음 → OrderStatusUpdater.failPayment()
    public void fail() {
        this.status = PaymentStatus.CANCELLED;
    }

}