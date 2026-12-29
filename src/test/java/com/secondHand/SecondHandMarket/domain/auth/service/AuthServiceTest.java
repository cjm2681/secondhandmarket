package com.secondHand.SecondHandMarket.domain.auth.service;

import com.secondHand.SecondHandMarket.domain.auth.dto.LoginRequest;
import com.secondHand.SecondHandMarket.domain.auth.dto.PasswordResetRequest;
import com.secondHand.SecondHandMarket.domain.auth.dto.TokenResponse;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailVerificationRedisRepository;
import com.secondHand.SecondHandMarket.domain.auth.repository.LoginAttemptLimiter;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.Role;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.domain.user.entity.UserStatus;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import com.secondHand.SecondHandMarket.global.jwt.JwtProperties;
import com.secondHand.SecondHandMarket.global.jwt.JwtProvider;
import com.secondHand.SecondHandMarket.global.jwt.RefreshTokenRepository;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 로그인 / 재발급 / 로그아웃 규칙 (그룹 2-A)
@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    static final String SECRET = "TestOnlySecretKeyForAuthServiceUnitTestMustBe256Bits!!";
    static final String IP = "203.0.113.10";

    @Mock
    UserRepository userRepository;
    @Mock
    PasswordEncoder passwordEncoder;
    @Mock
    RefreshTokenRepository refreshTokenRepository;
    @Mock
    LoginAttemptLimiter loginAttemptLimiter;
    @Mock
    EmailService emailService;
    @Mock
    EmailVerificationRedisRepository emailVerificationRedisRepository;

    JwtProvider jwtProvider;
    AuthService authService;

    @BeforeEach
    void setUp() {
        JwtProperties props = new JwtProperties();
        props.setSecret(SECRET);
        props.setAccessTokenExpiration(900_000);
        props.setRefreshTokenExpiration(604_800_000);
        jwtProvider = new JwtProvider(props);
        jwtProvider.init();

        // 더미 해시는 시작 시 encoder.encode()로 만들어짐 → 고정 값으로 확인
        lenient().when(passwordEncoder.encode(anyString())).thenReturn("DUMMY_HASH");
        authService = new AuthService(userRepository, passwordEncoder, jwtProvider, refreshTokenRepository,
                loginAttemptLimiter, emailService, emailVerificationRedisRepository);
        authService.initDummyHash();
    }

    private User user(UserStatus status) {
        return User.builder().id(1L).email("me@test.com").password("REAL_HASH").nickname("나")
                .role(Role.USER).status(status).build();
    }

    private ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    // ───────── 로그인 ─────────

    @Test
    void 없는_이메일과_틀린_비밀번호는_같은_LOGIN_FAILED_가입여부_비노출() {
        when(userRepository.findByEmail("none@test.com")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("me@test.com")).thenReturn(Optional.of(user(UserStatus.ACTIVE)));
        // 없는 이메일은 더미 해시와, 있는 이메일은 실제 해시와 비교 — 둘 다 불일치
        when(passwordEncoder.matches(anyString(), anyString())).thenReturn(false);

        ErrorCode noEmail = errorOf(() -> authService.login(new LoginRequest("none@test.com", "pw"), IP));
        ErrorCode wrongPw = errorOf(() -> authService.login(new LoginRequest("me@test.com", "wrong"), IP));

        assertThat(noEmail).isEqualTo(ErrorCode.LOGIN_FAILED).isEqualTo(wrongPw);
    }

    @Test
    void 없는_이메일이어도_더미_해시로_비밀번호_비교를_수행한다_응답시간_차이_제거() {
        when(userRepository.findByEmail("none@test.com")).thenReturn(Optional.empty());

        errorOf(() -> authService.login(new LoginRequest("none@test.com", "pw"), IP));

        verify(passwordEncoder).matches("pw", "DUMMY_HASH");
        verify(loginAttemptLimiter).recordFailure("none@test.com", IP);
    }

    @Test
    void 정지_여부는_비밀번호가_맞았을_때만_알려준다() {
        when(userRepository.findByEmail("me@test.com")).thenReturn(Optional.of(user(UserStatus.BANNED)));
        when(passwordEncoder.matches("wrong", "REAL_HASH")).thenReturn(false);
        when(passwordEncoder.matches("right", "REAL_HASH")).thenReturn(true);

        // 비밀번호가 틀리면 정지 계정이어도 일반 실패 (이전: 비밀번호 검사 전에 BANNED_USER 노출)
        assertThat(errorOf(() -> authService.login(new LoginRequest("me@test.com", "wrong"), IP)))
                .isEqualTo(ErrorCode.LOGIN_FAILED);
        // 비밀번호가 맞으면 그때 정지 안내 — 실패 횟수에는 넣지 않음
        assertThat(errorOf(() -> authService.login(new LoginRequest("me@test.com", "right"), IP)))
                .isEqualTo(ErrorCode.BANNED_USER);
        verify(refreshTokenRepository, never()).save(anyLong(), anyString());
    }

    @Test
    void 시도_상한에_걸리면_비밀번호를_검사하지_않고_429() {
        doThrow(new CustomException(ErrorCode.LOGIN_ATTEMPTS_EXCEEDED))
                .when(loginAttemptLimiter).checkAllowed("me@test.com", IP);

        assertThat(errorOf(() -> authService.login(new LoginRequest("me@test.com", "right"), IP)))
                .isEqualTo(ErrorCode.LOGIN_ATTEMPTS_EXCEEDED);
        verify(userRepository, never()).findByEmail(anyString());
        verify(passwordEncoder, never()).matches(any(), any());
    }

    @Test
    void 로그인_성공하면_실패_카운터를_초기화하고_type있는_토큰을_발급한다() {
        when(userRepository.findByEmail("me@test.com")).thenReturn(Optional.of(user(UserStatus.ACTIVE)));
        when(passwordEncoder.matches("right", "REAL_HASH")).thenReturn(true);

        TokenResponse tokens = authService.login(new LoginRequest("me@test.com", "right"), IP);

        verify(loginAttemptLimiter).reset("me@test.com", IP);
        verify(refreshTokenRepository).save(1L, tokens.getRefreshToken());
        assertThat(jwtProvider.getTokenType(jwtProvider.parseClaims(tokens.getAccessToken())))
                .isEqualTo(JwtProvider.TokenType.ACCESS);
        assertThat(jwtProvider.getTokenType(jwtProvider.parseClaims(tokens.getRefreshToken())))
                .isEqualTo(JwtProvider.TokenType.REFRESH);
    }

    // ───────── 재발급 ─────────

    @Test
    void Access_Token으로는_재발급할_수_없다() {
        String access = jwtProvider.createAccessToken(1L, "USER");

        assertThat(errorOf(() -> authService.reissue(access))).isEqualTo(ErrorCode.INVALID_TOKEN);
        verify(refreshTokenRepository, never()).find(anyLong());
    }

    @Test
    void 정지된_회원은_재발급이_거부되고_Refresh_Token이_삭제된다() {
        String refresh = jwtProvider.createRefreshToken(1L);
        when(refreshTokenRepository.find(1L)).thenReturn(Optional.of(refresh));
        when(userRepository.findById(1L)).thenReturn(Optional.of(user(UserStatus.BANNED)));

        assertThat(errorOf(() -> authService.reissue(refresh))).isEqualTo(ErrorCode.BANNED_USER);
        verify(refreshTokenRepository).delete(1L);
    }

    @Test
    void 배포전에_발급된_type없는_Refresh_Token으로도_재발급된다_호환() {
        String legacyRefresh = Jwts.builder().subject("1").issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        when(refreshTokenRepository.find(1L)).thenReturn(Optional.of(legacyRefresh));
        when(userRepository.findById(1L)).thenReturn(Optional.of(user(UserStatus.ACTIVE)));

        TokenResponse tokens = authService.reissue(legacyRefresh);

        // Refresh Token은 회전하지 않음 (프론트가 accessToken만 저장하므로)
        assertThat(tokens.getRefreshToken()).isEqualTo(legacyRefresh);
        assertThat(jwtProvider.getTokenType(jwtProvider.parseClaims(tokens.getAccessToken())))
                .isEqualTo(JwtProvider.TokenType.ACCESS);
    }

    // ───────── 비밀번호 재설정 (2-B) ─────────

    @Test
    void 비밀번호를_재설정하면_코드를_지우고_Refresh_Token을_삭제한다() {
        PasswordResetRequest request = new PasswordResetRequest();
        ReflectionTestUtils.setField(request, "email", "me@test.com");
        ReflectionTestUtils.setField(request, "code", "654321");
        ReflectionTestUtils.setField(request, "newPassword", "new-password");
        when(userRepository.findByEmail("me@test.com")).thenReturn(Optional.of(user(UserStatus.ACTIVE)));
        when(passwordEncoder.encode("new-password")).thenReturn("NEW_HASH");

        authService.resetPassword(request);

        verify(emailService).verifyResetCode("me@test.com", "654321");
        verify(emailVerificationRedisRepository).deleteResetCode("me@test.com");
        // 예전 비밀번호로 로그인해 둔 기기(공격자 포함)는 더 이상 재발급 불가
        verify(refreshTokenRepository).delete(1L);
    }

    @Test
    void 재설정_코드가_틀리면_비밀번호도_토큰도_바뀌지_않는다() {
        PasswordResetRequest request = new PasswordResetRequest();
        ReflectionTestUtils.setField(request, "email", "me@test.com");
        ReflectionTestUtils.setField(request, "code", "000000");
        ReflectionTestUtils.setField(request, "newPassword", "new-password");
        doThrow(new CustomException(ErrorCode.VERIFICATION_CODE_MISMATCH))
                .when(emailService).verifyResetCode("me@test.com", "000000");

        assertThat(errorOf(() -> authService.resetPassword(request)))
                .isEqualTo(ErrorCode.VERIFICATION_CODE_MISMATCH);
        verify(userRepository, never()).findByEmail(anyString());
        verify(refreshTokenRepository, never()).delete(any());
    }

    // ───────── 로그아웃 ─────────

    @Test
    void 토큰_없이_로그아웃하면_아무것도_삭제하지_않는다() {
        authService.logout(null);

        verify(refreshTokenRepository, never()).delete(any());
    }
}
