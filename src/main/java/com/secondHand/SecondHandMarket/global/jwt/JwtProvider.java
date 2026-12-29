package com.secondHand.SecondHandMarket.global.jwt;

import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;

@Component
@RequiredArgsConstructor
public class JwtProvider {

    // 토큰 종류 클레임 (2-1)
    //   이전에는 Access/Refresh를 구분하는 값이 없어서, 서명만 맞으면 둘 다 같은 토큰으로 취급됐음
    //   → 7일짜리 Refresh Token을 Authorization: Bearer에 넣으면 15분 만료 정책을 우회해 API를 쓸 수 있었음
    //   → 토큰을 만들 때 type을 넣고, 쓰는 곳마다 기대한 종류인지 확인
    static final String TYPE_CLAIM = "type";
    static final String ROLE_CLAIM = "role";

    public enum TokenType {
        ACCESS("access"),
        REFRESH("refresh");

        private final String claimValue;

        TokenType(String claimValue) {
            this.claimValue = claimValue;
        }

        public String claimValue() {
            return claimValue;
        }
    }

    private final JwtProperties jwtProperties;

    // SecretKey를 필드로 분리한 이유:
    //   Keys.hmacShaKeyFor()는 매번 호출하면 비용 발생
    //   @PostConstruct로 애플리케이션 시작 시 1회만 생성 후 재사용
    private SecretKey secretKey;

    // @PostConstruct: Spring Bean 초기화 완료 후 한 번만 실행
    // 생성자 대신 사용하는 이유:
    //   @RequiredArgsConstructor 생성자 실행 시점에는 jwtProperties 주입이 안 됐을 수 있음
    //   @PostConstruct는 주입 완료 후 실행 → 안전하게 값 사용 가능
    @PostConstruct
    public void init() {
        // HMAC-SHA256 알고리즘용 SecretKey 생성
        // JWT 서명에 사용 → 서버만 알고 있는 키로 서명 → 위변조 감지 가능
        // 256bit(32바이트) 이상의 시크릿 키 필요 (HS256 스펙)
        this.secretKey = Keys.hmacShaKeyFor(
                jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8)
        );
    }

    // Access Token 생성
    // subject: 토큰 주인 식별자 (userId를 String으로 저장)
    // claim("role"): 권한 정보 (USER / ADMIN) → Spring Security 인가에 활용
    // claim("type", "access"): 토큰 종류 → JwtFilter/StompAuthInterceptor가 access만 받음
    // signWith(secretKey): HMAC-SHA256으로 서명 → 서버에서 서명 검증 가능
    public String createAccessToken(Long userId, String role) {
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim(ROLE_CLAIM, role)
                .claim(TYPE_CLAIM, TokenType.ACCESS.claimValue())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + jwtProperties.getAccessTokenExpiration()))
                .signWith(secretKey)
                .compact();     // 최종 JWT 문자열 생성 (Header.Payload.Signature)
    }

    // Refresh Token 생성
    // Access Token과 달리 role 클레임 없음 (재발급 용도로만 사용)
    // claim("type", "refresh"): AuthService.reissue만 이 종류를 받음
    public String createRefreshToken(Long userId) {
        return Jwts.builder()
                .subject(String.valueOf(userId))
                .claim(TYPE_CLAIM, TokenType.REFRESH.claimValue())
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + jwtProperties.getRefreshTokenExpiration()))
                .signWith(secretKey)
                .compact();
    }

    // 토큰 검증 + 파싱 (서명·만료 확인 후 클레임 반환)
    //
    // 이전에는 validateToken → getUserId → getRole이 각각 토큰을 다시 파싱했음(같은 토큰을 3번 검증)
    // → 한 번 파싱한 Claims를 꺼내 쓰도록 변경
    //
    // 만료 예외를 분리하는 이유:
    //   만료 → 클라이언트가 Refresh Token으로 재발급 시도 가능 → EXPIRED_TOKEN
    //   위변조/형식 오류 → 재발급 불가 → INVALID_TOKEN
    public Claims parseClaims(String token) {
        try {
            return Jwts.parser()
                    .verifyWith(secretKey)
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();  // Header와 Signature를 제외한 실제 데이터 부분
        } catch (ExpiredJwtException e) {
            throw new CustomException(ErrorCode.EXPIRED_TOKEN);
        } catch (Exception e) {
            throw new CustomException(ErrorCode.INVALID_TOKEN);
        }
    }

    // 토큰 종류 판정
    //
    // type 클레임이 있으면 그 값을 따른다.
    //
    // TODO(제거 예정): 그룹 2 배포일 + 7일(Refresh Token 최대 수명)이 지난 뒤의 배포에서
    //   아래 "type 없음" 호환 분기를 지우고, type이 없으면 INVALID_TOKEN으로 처리할 것.
    //   제거 날짜는 docs/DEPLOY_CHECKLIST.md 그룹 2 절에 달력 날짜로 기록.
    //   호환이 필요한 이유: 배포 전에 발급된 토큰에는 type이 없음 → 바로 거부하면 배포 직후 전 사용자가 401
    //     - type 없음 + role 있음 = 예전 Access Token (최대 15분 뒤 만료되므로 영향이 짧음)
    //     - type 없음 + role 없음 = 예전 Refresh Token (Redis에 저장된 값과 비교하므로 재발급 계속 가능)
    public TokenType getTokenType(Claims claims) {
        String type = claims.get(TYPE_CLAIM, String.class);
        if (TokenType.ACCESS.claimValue().equals(type)) {
            return TokenType.ACCESS;
        }
        if (TokenType.REFRESH.claimValue().equals(type)) {
            return TokenType.REFRESH;
        }
        if (type != null) {
            // 알 수 없는 type 값 → 위조로 간주
            throw new CustomException(ErrorCode.INVALID_TOKEN);
        }
        // ── 호환 분기 (제거 예정) ──
        return claims.get(ROLE_CLAIM, String.class) != null ? TokenType.ACCESS : TokenType.REFRESH;
    }

    // 기대한 종류의 토큰인지 확인하고 클레임 반환
    //   예) JwtFilter는 ACCESS만, reissue는 REFRESH만
    //   다른 종류면 INVALID_TOKEN (401) — Refresh Token을 Access Token처럼 쓰는 것을 차단
    public Claims parseClaims(String token, TokenType expected) {
        Claims claims = parseClaims(token);
        if (getTokenType(claims) != expected) {
            throw new CustomException(ErrorCode.INVALID_TOKEN);
        }
        // Access Token인데 role이 없으면 권한을 만들 수 없음 ("ROLE_null" 방지)
        if (expected == TokenType.ACCESS && claims.get(ROLE_CLAIM, String.class) == null) {
            throw new CustomException(ErrorCode.INVALID_TOKEN);
        }
        return claims;
    }

    // 클레임에서 userId 추출
    public Long getUserId(Claims claims) {
        return Long.parseLong(claims.getSubject());
    }

    // 클레임에서 role 추출 (Access Token만 값이 있음)
    public String getRole(Claims claims) {
        return claims.get(ROLE_CLAIM, String.class);
    }
}
