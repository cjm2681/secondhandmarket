package com.secondHand.SecondHandMarket.domain.point.repository;

import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import com.secondHand.SecondHandMarket.domain.point.entity.WithdrawalStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface WithdrawalRepository extends JpaRepository<Withdrawal, Long> {
    List<Withdrawal> findByUserIdOrderByCreatedAtDesc(Long userId);
    List<Withdrawal> findByStatusOrderByCreatedAtAsc(WithdrawalStatus status);

    // 출금 신청을 비관적 락(SELECT ... FOR UPDATE)으로 조회 — 승인/거절 처리용 (1-9)
    //   관리자 두 명이 같은 신청을 동시에 거절하면 둘 다 PENDING을 보고 통과해 포인트가 2번 환원됐음
    //   → 먼저 잠근 쪽만 처리하고, 나중 쪽은 락이 풀린 뒤 이미 처리된 상태(REJECTED)를 보고 거부됨
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT w FROM Withdrawal w WHERE w.id = :id")
    Optional<Withdrawal> findByIdForUpdate(@Param("id") Long id);

    // 신청자 ID만 조회 (User 엔티티를 로딩하지 않기 위해)
    // 거절 환원 시 User는 PointService.lockUser()로 "잠그면서 최신값으로" 읽어야 하므로,
    // 그 전에 User 엔티티를 영속성 컨텍스트에 올리지 않도록 ID만 가져옴
    @Query("SELECT w.user.id FROM Withdrawal w WHERE w.id = :id")
    Optional<Long> findUserIdById(@Param("id") Long id);
}