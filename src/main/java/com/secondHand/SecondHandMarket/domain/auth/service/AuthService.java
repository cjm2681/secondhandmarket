package com.secondHand.SecondHandMarket.domain.auth.service;

import com.secondHand.SecondHandMarket.domain.auth.dto.LoginRequest;
import com.secondHand.SecondHandMarket.domain.auth.dto.PasswordResetRequest;
import com.secondHand.SecondHandMarket.domain.auth.dto.TokenResponse;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailVerificationRedisRepository;
import com.secondHand.SecondHandMarket.domain.auth.repository.LoginAttemptLimiter;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.domain.user.entity.UserStatus;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import com.secondHand.SecondHandMarket.global.jwt.JwtProvider;
import com.secondHand.SecondHandMarket.global.jwt.RefreshTokenRepository;
import io.jsonwebtoken.Claims;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtProvider jwtProvider;
    private final RefreshTokenRepository refreshTokenRepository;
    private final LoginAttemptLimiter loginAttemptLimiter;

    private final EmailService emailService;
    private final EmailVerificationRedisRepository emailVerificationRedisRepository;

    // 없는 이메일로 로그인할 때 비교할 더미 BCrypt 해시 (N1, Desktop 검토 보완)
    //   BCrypt 비교는 수십~100ms가 걸림 → 없는 이메일일 때만 비교를 건너뛰면 응답이 눈에 띄게 빨라서
    //   응답 시간만으로 가입 여부를 알 수 있음 → 없는 이메일이어도 더미 해시로 같은 비교를 한 번 수행
    //   애플리케이션 시작 시 한 번만 만들어 재사용 (같은 PasswordEncoder 설정 = 같은 연산 비용)
    private String dummyPasswordHash;

    @PostConstruct
    void initDummyHash() {
        this.dummyPasswordHash = passwordEncoder.encode("timing-equalizer-not-a-real-password");
    }

    // 로그인
    //
    // [2-A] 변경점
    //   1) 실패 횟수 제한 (LoginAttemptLimiter: 이메일+IP 10회 / IP 50회 / 15분)
    //   2) 순서: 조회 → 비밀번호 검사 → 정지 확인
    //      이전에는 비밀번호 검사 "전에" 정지 여부를 알려줘서, 비밀번호를 몰라도 정지 계정인지 알 수 있었음
    //   3) 없는 이메일 / 틀린 비밀번호 → 같은 LOGIN_FAILED (이전: USER_NOT_FOUND / INVALID_PASSWORD로 달라 가입 여부 노출)
    //   4) 없는 이메일도 더미 해시로 비교 → 응답 시간 차이 제거
    //
    // clientIp: AuthController가 ClientIpResolver(X-Real-IP)로 구해서 전달
    @Transactional
    public TokenResponse login(LoginRequest request, String clientIp) {
        String email = request.getEmail();

        // 1. 상한에 걸렸으면 비밀번호 검사 없이 바로 429
        loginAttemptLimiter.checkAllowed(email, clientIp);

        // 2. 조회 + 비밀번호 비교 (없는 이메일이어도 비교는 항상 한 번 수행)
        // passwordEncoder.matches(rawPassword, encodedPassword)
        // BCrypt는 같은 값이어도 salt 때문에 매번 해시 결과가 다름 → == 비교 불가, matches 필수
        Optional<User> found = userRepository.findByEmail(email);
        String hashToCompare = found.map(User::getPassword).orElse(dummyPasswordHash);
        boolean passwordMatches = passwordEncoder.matches(request.getPassword(), hashToCompare);

        if (found.isEmpty() || !passwordMatches) {
            loginAttemptLimiter.recordFailure(email, clientIp);
            throw new CustomException(ErrorCode.LOGIN_FAILED);
        }

        User user = found.get();

        // 3. 정지 계정 → 비밀번호가 맞은 사람에게만 알려줌
        //    (비밀번호가 맞았으므로 실패 횟수에는 넣지 않음)
        if (user.getStatus() == UserStatus.BANNED) {
            throw new CustomException(ErrorCode.BANNED_USER);
        }

        loginAttemptLimiter.reset(email, clientIp);

        // 4. 토큰 발급
        // Access Token: 짧은 유효기간 (실제 API 호출에 사용)
        // Refresh Token: 긴 유효기간 (Access Token 재발급용)
        String accessToken = jwtProvider.createAccessToken(user.getId(), user.getRole().name());
        String refreshToken = jwtProvider.createRefreshToken(user.getId());

        // 5. Redis에 Refresh Token 저장
        // 저장 이유: 로그아웃·정지·비밀번호 변경 시 서버에서 토큰을 무효화하기 위해
        refreshTokenRepository.save(user.getId(), refreshToken);

        return TokenResponse.of(accessToken, refreshToken);
    }

    // Access Token 재발급
    //
    // Refresh Token은 회전(rotation)하지 않고 그대로 돌려줌
    //   프론트(axios)는 재발급 응답에서 accessToken만 저장함 → 새 Refresh Token을 주면 저장되지 않아
    //   다음 재발급에서 Redis 값과 달라져(REFRESH_TOKEN_MISMATCH) 전원 로그아웃됨
    @Transactional
    public TokenResponse reissue(String refreshToken) {

        // 1. Refresh Token 검증 — type이 refresh가 아니면(Access Token 등) INVALID_TOKEN (2-1)
        //    배포 전에 발급된 type 없는 Refresh Token은 JwtProvider 호환 규칙으로 refresh로 판정됨
        Claims claims = jwtProvider.parseClaims(refreshToken, JwtProvider.TokenType.REFRESH);
        Long userId = jwtProvider.getUserId(claims);

        // 2. Redis에 저장된 토큰과 비교
        // 로그아웃·정지·비밀번호 변경 시 Redis에서 삭제했으므로 find() 결과가 없음 → 재발급 차단
        String savedToken = refreshTokenRepository.find(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.REFRESH_TOKEN_NOT_FOUND));

        if (!savedToken.equals(refreshToken)) {
            throw new CustomException(ErrorCode.REFRESH_TOKEN_MISMATCH);
        }

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        // 3. 정지된 회원은 재발급 거부 (2-5)
        //   이전에는 정지돼도 Refresh Token으로 7일 동안 계속 Access Token을 받을 수 있었음
        //   정지 시 Redis의 Refresh Token도 지우지만(AdminService.toggleBan), 그 전에 저장된 경우를 위해 한 번 더 확인
        if (user.getStatus() == UserStatus.BANNED) {
            refreshTokenRepository.delete(userId);
            throw new CustomException(ErrorCode.BANNED_USER);
        }

        String newAccessToken = jwtProvider.createAccessToken(user.getId(), user.getRole().name());

        return TokenResponse.of(newAccessToken, refreshToken);  // Refresh Token 재사용
    }

    // 로그아웃
    // /api/auth/** 는 permitAll이라 토큰 없이도 호출될 수 있음 → userId가 null이면 아무것도 하지 않음 (N4)
    //   이전에는 refreshTokenRepository.delete(null) → "RT:null" 키 삭제를 시도했음
    @Transactional
    public void logout(Long userId) {
        if (userId == null) {
            return;
        }
        refreshTokenRepository.delete(userId);
    }


    @Transactional
    public void resetPassword(PasswordResetRequest request) {
        // 1. 코드 검증
        emailService.verifyResetCode(request.getEmail(), request.getCode());

        // 2. 유저 조회 후 비밀번호 변경
        User user = userRepository.findByEmail(request.getEmail())
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        user.updatePassword(passwordEncoder.encode(request.getNewPassword()));

        // 3. 사용한 코드 삭제 (실패 카운터도 함께)
        emailVerificationRedisRepository.deleteResetCode(request.getEmail());

        // 4. [2-B] Refresh Token 삭제 — 기존 로그인 세션 무효화
        //   비밀번호를 재설정하는 이유는 대개 "비밀번호를 잊었거나 유출됐을 때" → 예전 비밀번호로 로그인해 둔 기기(공격자 포함)가
        //   계속 재발급받지 못하게 함. 재설정은 비로그인 상태에서 하므로 본인 화면에는 영향 없음
        //   알려진 제한: 이미 발급된 Access Token은 최대 15분 유효 (N7)
        refreshTokenRepository.delete(user.getId());
    }
}
