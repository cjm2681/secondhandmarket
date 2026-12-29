package com.secondHand.SecondHandMarket.domain.auth.controller;

import com.secondHand.SecondHandMarket.domain.auth.dto.*;
import com.secondHand.SecondHandMarket.domain.auth.service.AuthService;
import com.secondHand.SecondHandMarket.domain.auth.service.EmailService;
import com.secondHand.SecondHandMarket.global.response.ApiResponse;
import com.secondHand.SecondHandMarket.global.util.ClientIpResolver;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;


@Tag(name = "Auth", description = "인증 API")
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    private final EmailService emailService;


    // 로그인
    @PostMapping("/login")
    // [2-A] 로그인 실패 횟수 제한(이메일+IP)에 쓰기 위해 클라이언트 IP를 함께 전달
    //   IP는 nginx가 덮어쓰는 X-Real-IP 기준 (ClientIpResolver) — 클라이언트가 조작할 수 없음
    public ResponseEntity<ApiResponse<TokenResponse>> login(
            @Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest) {
        return ResponseEntity.ok(ApiResponse.ok("로그인 성공",
                authService.login(request, ClientIpResolver.resolve(httpRequest))));
    }

    // Access Token 재발급
    @PostMapping("/reissue")
    public ResponseEntity<ApiResponse<TokenResponse>> reissue(
            @RequestHeader("Refresh-Token") String refreshToken) {
        return ResponseEntity.ok(ApiResponse.ok("토큰 재발급 성공", authService.reissue(refreshToken)));
    }


    // 로그아웃
    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Void>> logout(
            @AuthenticationPrincipal Long userId) {
        authService.logout(userId);
        return ResponseEntity.ok(ApiResponse.ok("로그아웃 성공", null));
    }



    // 인증코드 발송
    // [2-B] 가입된 이메일 확인(DUPLICATE_EMAIL)은 EmailService로 옮김 — 컨트롤러가 UserRepository를 직접 쓰지 않도록
    //   발송 제한(쿨다운·일일 상한)에 IP가 필요해 ClientIpResolver(X-Real-IP)로 전달
    @PostMapping("/email")
    public ResponseEntity<ApiResponse<Void>> sendVerificationEmail(
            @Valid @RequestBody EmailRequest request,
            HttpServletRequest httpRequest) {

        emailService.sendVerificationEmail(request.getEmail(), ClientIpResolver.resolve(httpRequest));
        return ResponseEntity.ok(ApiResponse.ok("인증코드가 발송되었습니다", null));
    }

    // 인증코드 검증
    @PostMapping("/email/verify")
    public ResponseEntity<ApiResponse<Void>> verifyEmail(
            @Valid @RequestBody EmailVerifyRequest request) {

        emailService.verifyCode(request.getEmail(), request.getCode());
        return ResponseEntity.ok(ApiResponse.ok("이메일 인증이 완료되었습니다", null));
    }



    // 비밀번호 재설정 코드 발송
    // [2-B] 가입되지 않은 이메일이어도 같은 성공 메시지 (N2) — 메시지도 "가입된 이메일이라면"으로 바꿔 사실과 맞춤
    @PostMapping("/password/reset-request")
    public ResponseEntity<ApiResponse<Void>> sendPasswordResetEmail(
            @Valid @RequestBody EmailRequest request,
            HttpServletRequest httpRequest) {
        emailService.sendPasswordResetEmail(request.getEmail(), ClientIpResolver.resolve(httpRequest));
        return ResponseEntity.ok(ApiResponse.ok("가입된 이메일이라면 재설정 코드가 발송됩니다", null));
    }

    // 비밀번호 재설정
    @PostMapping("/password/reset")
    public ResponseEntity<ApiResponse<Void>> resetPassword(
            @Valid @RequestBody PasswordResetRequest request) {
        authService.resetPassword(request);
        return ResponseEntity.ok(ApiResponse.ok("비밀번호가 변경되었습니다", null));
    }


}