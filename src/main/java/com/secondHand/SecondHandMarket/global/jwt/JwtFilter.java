package com.secondHand.SecondHandMarket.global.jwt;

import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import com.secondHand.SecondHandMarket.global.response.ErrorResponseWriter;
import io.jsonwebtoken.Claims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.List;


// OncePerRequestFilter: HTTP 요청당 정확히 한 번만 실행 보장
// 일반 Filter는 서블릿 포워딩(forward) 시 중복 실행될 수 있음
// Spring Security 필터 체인에 등록되어 모든 요청을 가로챔
@Component
@RequiredArgsConstructor
public class JwtFilter extends OncePerRequestFilter {  // 요청당 한 번만 실행

    private final JwtProvider jwtProvider;
    private final ErrorResponseWriter errorResponseWriter;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {

        String token = resolveToken(request);

        // 토큰이 없는 요청 → SecurityContext에 인증 정보 미설정 → 익명 사용자로 처리
        // 이후 SecurityConfig의 authorizeHttpRequests에서 접근 허용/차단 판단
        //   (보호된 API면 authenticationEntryPoint가 403 LOGIN_REQUIRED JSON으로 응답)
        if (token != null) {
            try {
                // Access Token만 인증에 사용 (2-1)
                //   Refresh Token(type=refresh)이 오면 INVALID_TOKEN → 401
                //   이전에는 서명만 확인해서 Refresh Token으로도 인증됐고 권한이 "ROLE_null"이 됐음
                Claims claims = jwtProvider.parseClaims(token, JwtProvider.TokenType.ACCESS);
                Long userId = jwtProvider.getUserId(claims);
                String role = jwtProvider.getRole(claims);

                // Spring Security가 인식하는 Authentication 객체 생성
                // principal = userId → 컨트롤러에서 @AuthenticationPrincipal Long userId 로 꺼냄
                // credentials = null → 이미 JWT로 인증했으므로 비밀번호 불필요
                // authorities = ROLE_USER 또는 ROLE_ADMIN → hasRole() 등에서 사용
                UsernamePasswordAuthenticationToken authentication =
                        new UsernamePasswordAuthenticationToken(
                                userId,
                                null,
                                List.of(new SimpleGrantedAuthority("ROLE_" + role))
                        );

                // SecurityContext에 저장 → 이후 컨트롤러까지 인증 정보 전달 (ThreadLocal, 요청이 끝나면 초기화)
                SecurityContextHolder.getContext().setAuthentication(authentication);

            } catch (CustomException e) {
                // 토큰이 있는데 쓸 수 없음 → 401 + ErrorCode JSON (2-2)
                //   만료 → EXPIRED_TOKEN, 위조/형식 오류/Refresh Token → INVALID_TOKEN
                //   이전에는 어떤 경우든 "토큰이 만료되었습니다"를 보냈고 ApiResponse 형식도 아니었음
                // 401 상태는 유지: 프론트(axios)가 401일 때 Refresh Token으로 재발급을 시도하는 흐름
                errorResponseWriter.write(response, e.getErrorCode());
                return;
            } catch (Exception e) {
                // 예상치 못한 파싱 오류(subject가 숫자가 아님 등)도 위조 토큰으로 처리
                errorResponseWriter.write(response, ErrorCode.INVALID_TOKEN);
                return;
            }
        }
        // 다음 필터로 요청 전달 (필터 체인 계속 진행)
        filterChain.doFilter(request, response);
    }

    // Authorization 헤더에서 "Bearer {token}" 파싱
    // "Bearer " (7글자) 이후의 토큰 문자열만 반환
    // StringUtils.hasText(): null + 빈 문자열 + 공백 문자열 모두 걸러냄
    private String resolveToken(HttpServletRequest request) {
        String bearer = request.getHeader("Authorization");
        if (StringUtils.hasText(bearer) && bearer.startsWith("Bearer ")) {
            return bearer.substring(7);
        }
        return null;
    }
}
