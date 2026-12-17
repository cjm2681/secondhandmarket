package com.secondHand.SecondHandMarket.domain.point.controller;

import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalRequest;
import com.secondHand.SecondHandMarket.domain.point.dto.WithdrawalResponse;
import com.secondHand.SecondHandMarket.domain.point.dto.PointHistoryResponse;
import com.secondHand.SecondHandMarket.domain.point.service.PointService;
import com.secondHand.SecondHandMarket.global.response.ApiResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/point")
@RequiredArgsConstructor
public class PointController {

    private final PointService pointService;

    // 출금 신청
    @PostMapping("/withdrawal")
    public ResponseEntity<ApiResponse<WithdrawalResponse>> requestWithdrawal(
            @AuthenticationPrincipal Long userId,
            @Valid @RequestBody WithdrawalRequest request) {
        return ResponseEntity.ok(ApiResponse.ok("출금 신청 완료",
                pointService.requestWithdrawal(userId, request)));
    }

    // 내 출금 내역
    @GetMapping("/withdrawals")
    public ResponseEntity<ApiResponse<List<WithdrawalResponse>>> getMyWithdrawals(
            @AuthenticationPrincipal Long userId) {
        return ResponseEntity.ok(ApiResponse.ok(
                pointService.getMyWithdrawals(userId)));
    }

    // 내 포인트 내역
    // 엔티티(PointHistory) 대신 DTO(PointHistoryResponse)로 반환 → User 정보(비밀번호 해시 등) 노출 방지
    @GetMapping("/history")
    public ResponseEntity<ApiResponse<List<PointHistoryResponse>>> getMyPointHistory(
            @AuthenticationPrincipal Long userId) {
        return ResponseEntity.ok(ApiResponse.ok(
                pointService.getMyPointHistory(userId)));
    }



    // 관리자 - 전체 출금 신청 목록
    @GetMapping("/admin/withdrawals")
    public ResponseEntity<ApiResponse<List<WithdrawalResponse>>> getAllWithdrawals() {
        return ResponseEntity.ok(ApiResponse.ok(
                pointService.getAllWithdrawals()));
    }

    // 관리자 - 출금 승인
    @PatchMapping("/admin/withdrawals/{withdrawalId}/approve")
    public ResponseEntity<ApiResponse<WithdrawalResponse>> approveWithdrawal(
            @PathVariable("withdrawalId") Long withdrawalId) {
        return ResponseEntity.ok(ApiResponse.ok("출금 승인 완료",
                pointService.approveWithdrawal(withdrawalId)));
    }

    // 관리자 - 출금 거절
    @PatchMapping("/admin/withdrawals/{withdrawalId}/reject")
    public ResponseEntity<ApiResponse<WithdrawalResponse>> rejectWithdrawal(
            @PathVariable("withdrawalId") Long withdrawalId) {
        return ResponseEntity.ok(ApiResponse.ok("출금 거절 완료",
                pointService.rejectWithdrawal(withdrawalId)));
    }




}