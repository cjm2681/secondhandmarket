package com.secondHand.SecondHandMarket.global.jwt;

import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 토큰 type 클레임 + 배포 전 토큰 호환 규칙 (2-1)
class JwtProviderTest {

    static final String SECRET = "TestOnlySecretKeyForJwtProviderUnitTestMustBe256Bits!!";

    JwtProvider jwtProvider;

    @BeforeEach
    void setUp() {
        JwtProperties props = new JwtProperties();
        props.setSecret(SECRET);
        props.setAccessTokenExpiration(900_000);
        props.setRefreshTokenExpiration(604_800_000);
        jwtProvider = new JwtProvider(props);
        jwtProvider.init();
    }

    // 배포 전 코드가 만들던 형식 그대로 (type 클레임 없음)
    static String legacyToken(Long userId, String role, long expiresInMs) {
        var builder = Jwts.builder()
                .subject(String.valueOf(userId))
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + expiresInMs));
        if (role != null) {
            builder.claim("role", role);
        }
        return builder.signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }

    // 서명 첫 글자를 바꿔 위조 토큰을 만든다
    //   (끝에 문자를 덧붙이면 Base64url 디코더가 남는 비트를 버려 서명이 그대로 통과할 수 있음 — 실측)
    static String tamper(String token) {
        int sigStart = token.lastIndexOf('.') + 1;
        char c = token.charAt(sigStart);
        return token.substring(0, sigStart) + (c == 'A' ? 'B' : 'A') + token.substring(sigStart + 1);
    }

    private ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    @Test
    void 새로_만든_토큰에는_type이_들어간다() {
        Claims access = jwtProvider.parseClaims(jwtProvider.createAccessToken(1L, "USER"));
        Claims refresh = jwtProvider.parseClaims(jwtProvider.createRefreshToken(1L));

        assertThat(access.get("type", String.class)).isEqualTo("access");
        assertThat(refresh.get("type", String.class)).isEqualTo("refresh");
        assertThat(jwtProvider.getTokenType(access)).isEqualTo(JwtProvider.TokenType.ACCESS);
        assertThat(jwtProvider.getTokenType(refresh)).isEqualTo(JwtProvider.TokenType.REFRESH);
    }

    @Test
    void Refresh_Token을_Access_Token으로_쓸_수_없다() {
        String refresh = jwtProvider.createRefreshToken(1L);

        assertThat(errorOf(() -> jwtProvider.parseClaims(refresh, JwtProvider.TokenType.ACCESS)))
                .isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void Access_Token으로_재발급할_수_없다() {
        String access = jwtProvider.createAccessToken(1L, "USER");

        assertThat(errorOf(() -> jwtProvider.parseClaims(access, JwtProvider.TokenType.REFRESH)))
                .isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void 호환_배포전_Access_Token_type없음_role있음은_access로_인정() {
        String legacyAccess = legacyToken(1L, "USER", 900_000);

        Claims claims = jwtProvider.parseClaims(legacyAccess, JwtProvider.TokenType.ACCESS);
        assertThat(jwtProvider.getRole(claims)).isEqualTo("USER");
    }

    @Test
    void 호환_배포전_Refresh_Token_type없음_role없음은_refresh로_인정_access로는_거부() {
        String legacyRefresh = legacyToken(1L, null, 604_800_000);

        assertThat(jwtProvider.getUserId(jwtProvider.parseClaims(legacyRefresh, JwtProvider.TokenType.REFRESH)))
                .isEqualTo(1L);
        // 이전 버그: role 없는 토큰도 인증 처리되어 권한이 ROLE_null이 됐음
        assertThat(errorOf(() -> jwtProvider.parseClaims(legacyRefresh, JwtProvider.TokenType.ACCESS)))
                .isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void 알수없는_type값은_위조로_본다() {
        String weird = Jwts.builder().subject("1").claim("type", "admin").claim("role", "ADMIN")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();

        assertThat(errorOf(() -> jwtProvider.parseClaims(weird, JwtProvider.TokenType.ACCESS)))
                .isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void 만료와_위조를_구분한다() {
        String expired = legacyToken(1L, "USER", -1_000);
        String tampered = tamper(jwtProvider.createAccessToken(1L, "USER"));

        assertThat(errorOf(() -> jwtProvider.parseClaims(expired))).isEqualTo(ErrorCode.EXPIRED_TOKEN);
        assertThat(errorOf(() -> jwtProvider.parseClaims(tampered))).isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    @Test
    void 다른_키로_서명한_토큰은_위조() {
        String foreign = Jwts.builder().subject("1").claim("type", "access").claim("role", "ADMIN")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor("AnotherSecretKeyThatIsAlsoLongEnough256Bits!!!!!!".getBytes(StandardCharsets.UTF_8)))
                .compact();

        assertThatThrownBy(() -> jwtProvider.parseClaims(foreign))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_TOKEN);
    }
}
