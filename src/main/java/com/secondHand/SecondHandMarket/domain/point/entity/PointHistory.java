package com.secondHand.SecondHandMarket.domain.point.entity;

import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.entity.BaseEntity;
import jakarta.persistence.*;
import lombok.*;

@Entity
// (order_id, type) 유니크 제약 (1-18)
//   한 주문에 판매 정산(EARN)은 한 번만 → 락이 빠지는 경로가 생겨도 DB가 포인트 이중 적립을 막음
//   order_id가 NULL인 기록(출금·환원 등)은 MySQL 유니크 제약에서 중복이 허용되므로 충돌하지 않음
//   엔티티에도 선언하는 이유: 로컬/H2(create-drop)에서도 같은 제약이 생겨 테스트가 운영과 같아짐
//   운영 DB는 ddl-auto: update가 제약을 확실히 추가해 주지 않으므로 docs/sql의 수동 DDL로 확인·적용
@Table(name = "point_history",
        uniqueConstraints = @UniqueConstraint(
                name = "uk_point_history_order_type",
                columnNames = {"order_id", "type"}))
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

    // 이 포인트 변동을 만든 주문 (판매 정산 적립일 때만 값이 있음, 출금/환원은 NULL)
    // 추가 이유 (1-18): 이전에는 description에 상품 제목만 남아 "어느 주문의 정산인지" 알 수 없었음
    //   → 자동 확정 누락 건을 찾을 때 주문과 1:1로 맞출 수 없었고, 이중 적립을 DB에서 막을 수도 없었음
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "order_id")
    private Orders order;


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
