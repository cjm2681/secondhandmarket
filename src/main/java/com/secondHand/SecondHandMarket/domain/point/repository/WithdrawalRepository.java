package com.secondHand.SecondHandMarket.domain.point.repository;

import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import com.secondHand.SecondHandMarket.domain.point.entity.WithdrawalStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface WithdrawalRepository extends JpaRepository<Withdrawal, Long> {
    List<Withdrawal> findByUserIdOrderByCreatedAtDesc(Long userId);
    List<Withdrawal> findByStatusOrderByCreatedAtAsc(WithdrawalStatus status);
}