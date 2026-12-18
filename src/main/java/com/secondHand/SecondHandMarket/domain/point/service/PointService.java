package com.secondHand.SecondHandMarket.domain.point.service;

import com.secondHand.SecondHandMarket.domain.order.entity.Orders;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.point.dto.PointHistoryResponse;
import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalRequest;
import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalResponse;
import com.secondHand.SecondHandMarket.domain.point.entity.PointHistory;
import com.secondHand.SecondHandMarket.domain.point.entity.PointType;
import com.secondHand.SecondHandMarket.domain.point.entity.Withdrawal;
import com.secondHand.SecondHandMarket.domain.point.entity.WithdrawalStatus;
import com.secondHand.SecondHandMarket.domain.point.repository.PointHistoryRepository;
import com.secondHand.SecondHandMarket.domain.point.repository.WithdrawalRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)     // 기본 읽기 전용 (다른 서비스와 동일한 관례)
                                    // 조회 메서드(내역/목록)도 트랜잭션 안에서 LAZY 로딩이 안전하게 동작
                                    // 쓰기 메서드에만 @Transactional 개별 선언
@Slf4j
public class PointService {

    // 판매 수수료율 3% (정수 연산으로 계산: price * 3 / 100)
    private static final long FEE_PERCENT = 3;

    private final UserRepository userRepository;
    private final WithdrawalRepository withdrawalRepository;
    private final PointHistoryRepository pointHistoryRepository;
    private final OrderRepository orderRepository;
    private final EntityManager entityManager;

    // ───────────────────────── 포인트 변동 공통: 회원 잠금 ─────────────────────────

    // 포인트를 바꾸기 전에 회원을 "잠그면서 최신값으로" 읽는다 (1-9)
    //
    // 왜 필요한가 (lost update)
    //   판매 정산 적립과 출금 신청이 동시에 같은 회원의 point를 "읽고 → 더하고/빼고 → 저장"하면
    //   한쪽 변경이 다른 쪽에 덮어써져 사라짐 (예: 잔액 검사를 우회해 잔액보다 많이 출금)
    //   → SELECT ... FOR UPDATE로 행을 잠가, 한 번에 한 트랜잭션만 point를 바꾸게 함
    //
    // 왜 @Lock 쿼리(findByIdForUpdate)가 아니라 refresh(PESSIMISTIC_WRITE)인가
    //   1) 같은 트랜잭션에서 이 회원을 이미 로딩했다면(예: order.getProduct().getSeller()),
    //      @Lock 쿼리는 DB 락은 걸지만 Hibernate가 1차 캐시의 "예전 객체"를 그대로 돌려줌
    //      → 락은 잡았는데 예전 point로 계산 → lost update가 그대로 남음 (Desktop 검토 지적)
    //   2) 그렇다고 일반 refresh()로 다시 읽으면, MySQL InnoDB(REPEATABLE READ)는
    //      트랜잭션의 첫 일반 SELECT 시점 스냅샷을 계속 보여주므로 여전히 예전 값일 수 있음
    //   → refresh(user, PESSIMISTIC_WRITE)는 "SELECT ... FOR UPDATE"(잠금 읽기)로 다시 읽어
    //     항상 최신 커밋 값을 가져오고 1차 캐시 값도 덮어씀 → 미리 로딩했든 안 했든 안전
    //
    // 락 순서 규칙 (데드락 방지): 주문(조건부 UPDATE로 이미 행 락) 또는 출금 신청 → 회원
    //   회원은 항상 마지막에, 한 트랜잭션에서 한 명만 잠근다
    private User lockUser(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));
        entityManager.refresh(user, LockModeType.PESSIMISTIC_WRITE);
        return user;
    }

    // 판매 수수료 (정수 연산)
    //   이전 코드: (int)(price * 0.03) — 부동소수 연산이라 금액에 따라 오차 가능성이 있었음
    //   (int)((long) price * 3 / 100): long으로 곱해 int 오버플로우(약 7억 원 이상)도 방지
    //   0원 ~ 1억 원(상품 가격 상한) 전 구간에서 이전 식과 결과가 같음을 전수 비교로 확인 (CHANGELOG 1-D)
    static int calculateFee(int price) {
        return (int) ((long) price * FEE_PERCENT / 100);
    }

    // ───────────────────────── 판매 정산 (1-8) ─────────────────────────

    // 구매 확정된 주문의 판매 대금을 판매자 포인트로 적립 (수수료 3% 차감)
    //
    // 호출하는 쪽: OrderStatusUpdater.confirmPurchase() — 수동 확정과 자동 확정이 같은 로직을 공유
    //   이전에는 수동 확정(OrderService)에만 적립 코드가 있고 자동 확정 배치에는 없어서,
    //   7일 뒤 자동 확정된 주문의 판매자는 대금을 영영 받지 못했음
    //
    // 반드시 "PAID → CONFIRMED 조건부 UPDATE가 1건 성공한" 같은 트랜잭션 안에서 호출해야 함
    //   (전이에 실패했는데 적립하면 환불된 주문에 포인트가 쌓이는 사고)
    //   → propagation 기본값(REQUIRED)으로 호출자의 트랜잭션에 합류
    //
    // 이중 적립 방어
    //   1차: 조건부 UPDATE (같은 주문은 한 번만 CONFIRMED가 됨)
    //   2차: point_history (order_id, type) 유니크 제약 → 혹시 두 번 호출돼도 INSERT가 실패해 롤백
    @Transactional
    public int earnSaleProceeds(Long orderId) {
        // 1) 판매자 ID만 쿼리로 조회 → 판매자 User 엔티티를 잠그기 전에 로딩하지 않음
        Long sellerId = orderRepository.findSellerIdByOrderId(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        // 2) 가장 먼저 판매자를 잠그면서 최신 point로 읽음
        User seller = lockUser(sellerId);

        // 3) 주문 정보 (금액 스냅샷, 상품 제목)
        Orders order = orderRepository.findById(orderId)
                .orElseThrow(() -> new CustomException(ErrorCode.ORDER_NOT_FOUND));

        int fee = calculateFee(order.getTotalPrice());
        int earnAmount = order.getTotalPrice() - fee;

        seller.addPoint(earnAmount);   // Dirty Checking → 커밋 시 UPDATE

        pointHistoryRepository.save(PointHistory.builder()
                .user(seller)
                .order(order)            // 어느 주문의 정산인지 기록 (+ 유니크 제약으로 이중 적립 차단)
                .amount(earnAmount)
                .type(PointType.EARN)
                .description("판매 정산 - " + order.getProduct().getTitle())
                .balanceAfter(seller.getPoint())
                .build());

        log.info("[판매 정산] orderId: {}, sellerId: {}, 적립: {}원 (수수료 {}원), 잔액: {}원",
                orderId, sellerId, earnAmount, fee, seller.getPoint());
        return earnAmount;
    }

    // ───────────────────────── 출금 ─────────────────────────

    // 출금 신청
    @Transactional
    public WithdrawalResponse requestWithdrawal(Long userId, WithdrawalRequest request) {

        // 회원을 잠그고 최신 잔액으로 읽음 (1-9)
        //   이전: findById → 잔액 10,000원에서 10,000원 출금을 동시에 2번 신청하면
        //         둘 다 잔액 검사를 통과해 20,000원이 출금 신청됨 (lost update)
        //   지금: 두 번째 요청은 첫 요청이 커밋될 때까지 기다린 뒤 잔액 0원을 보고 INSUFFICIENT_POINT
        User user = lockUser(userId);

        // 포인트 잔액 확인 + 차감
        user.deductPoint(request.getAmount());

        // 출금 신청 생성
        Withdrawal withdrawal = Withdrawal.builder()
                .user(user)
                .amount(request.getAmount())
                .bankName(request.getBankName())
                .accountNumber(request.getAccountNumber())
                .build();
        withdrawalRepository.save(withdrawal);

        // 포인트 내역 기록
        PointHistory history = PointHistory.builder()
                .user(user)
                .amount(-request.getAmount())  // 차감이라 음수
                .type(PointType.WITHDRAW)
                .description("출금 신청 - " + request.getBankName())
                .balanceAfter(user.getPoint())
                .build();
        pointHistoryRepository.save(history);

        log.info("[출금신청] userId: {}, amount: {}원, 잔액: {}원",
                userId, request.getAmount(), user.getPoint());

        return WithdrawalResponse.from(withdrawal);
    }

    // 내 출금 내역 조회
    public List<WithdrawalResponse> getMyWithdrawals(Long userId) {
        return withdrawalRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(WithdrawalResponse::from)
                .toList();
    }

    // 내 포인트 내역 조회
    // 엔티티를 그대로 반환하지 않고 DTO로 변환 (User 연관관계 직렬화 → 민감정보 노출/프록시 오류 방지)
    public List<PointHistoryResponse> getMyPointHistory(Long userId) {
        return pointHistoryRepository.findByUserIdOrderByCreatedAtDesc(userId)
                .stream()
                .map(PointHistoryResponse::from)
                .toList();
    }

    // 관리자 - 전체 출금 신청 목록 조회
    public List<WithdrawalResponse> getAllWithdrawals() {
        return withdrawalRepository.findAll().stream()
                .map(WithdrawalResponse::from)
                .toList();
    }

    // 관리자 - 출금 승인
    @Transactional
    public WithdrawalResponse approveWithdrawal(Long withdrawalId) {

        // 출금 신청을 잠그고 읽음 → 승인/거절이 동시에 와도 한쪽만 PENDING을 봄 (1-9)
        Withdrawal withdrawal = withdrawalRepository.findByIdForUpdate(withdrawalId)
                .orElseThrow(() -> new CustomException(ErrorCode.WITHDRAWAL_NOT_FOUND));

        if (withdrawal.getStatus() != WithdrawalStatus.PENDING) {
            throw new CustomException(ErrorCode.WITHDRAWAL_ALREADY_PROCESSED);
        }

        withdrawal.complete();

        log.info("[출금승인] withdrawalId: {}, userId: {}, amount: {}원",
                withdrawalId, withdrawal.getUser().getId(), withdrawal.getAmount());

        return WithdrawalResponse.from(withdrawal);
    }

    // 관리자 - 출금 거절 (포인트 환원)
    @Transactional
    public WithdrawalResponse rejectWithdrawal(Long withdrawalId) {

        // 락 순서: 출금 신청 → 회원 (규칙과 동일)
        //   이전: 관리자 두 명이 동시에 거절하면 둘 다 PENDING을 보고 통과 → 포인트가 2번 환원됐음
        Withdrawal withdrawal = withdrawalRepository.findByIdForUpdate(withdrawalId)
                .orElseThrow(() -> new CustomException(ErrorCode.WITHDRAWAL_NOT_FOUND));

        if (withdrawal.getStatus() != WithdrawalStatus.PENDING) {
            throw new CustomException(ErrorCode.WITHDRAWAL_ALREADY_PROCESSED);
        }

        withdrawal.reject();

        // 신청자 ID만 쿼리로 가져온 뒤, 잠그면서 최신 잔액으로 읽음
        Long userId = withdrawalRepository.findUserIdById(withdrawalId)
                .orElseThrow(() -> new CustomException(ErrorCode.WITHDRAWAL_NOT_FOUND));
        User user = lockUser(userId);
        user.addPoint(withdrawal.getAmount());

        // 포인트 내역 기록
        // type = REFUND: 출금 거절로 돌려받은 포인트
        //   (이전에는 EARN으로 기록되어 "판매 정산 적립"과 구분되지 않았음 → 정산 내역 집계 시 섞이는 문제)
        PointHistory history = PointHistory.builder()
                .user(user)
                .amount(withdrawal.getAmount())  // 환원이라 양수
                .type(PointType.REFUND)
                .description("출금 거절 - 포인트 환원")
                .balanceAfter(user.getPoint())
                .build();
        pointHistoryRepository.save(history);

        log.info("[출금거절] withdrawalId: {}, userId: {}, 포인트 환원: {}원",
                withdrawalId, user.getId(), withdrawal.getAmount());

        return WithdrawalResponse.from(withdrawal);
    }
}
