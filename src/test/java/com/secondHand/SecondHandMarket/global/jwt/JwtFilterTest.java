package com.secondHand.SecondHandMarket.global.jwt;

import com.secondHand.SecondHandMarket.global.response.ErrorResponseWriter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

// JwtFilter: Access Token만 인증, 실패는 401 + ApiResponse JSON(code 구분) (2-1, 2-2)
class JwtFilterTest {

    JwtProvider jwtProvider;
    JwtFilter jwtFilter;
    final JsonMapper jsonMapper = JsonMapper.builder().build();

    @BeforeEach
    void setUp() {
        JwtProperties props = new JwtProperties();
        props.setSecret(JwtProviderTest.SECRET);
        props.setAccessTokenExpiration(900_000);
        props.setRefreshTokenExpiration(604_800_000);
        jwtProvider = new JwtProvider(props);
        jwtProvider.init();
        jwtFilter = new JwtFilter(jwtProvider, new ErrorResponseWriter());
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    private MockHttpServletResponse run(String bearerToken, MockFilterChain chain) throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/api/users/me");
        if (bearerToken != null) {
            request.addHeader("Authorization", "Bearer " + bearerToken);
        }
        MockHttpServletResponse response = new MockHttpServletResponse();
        jwtFilter.doFilter(request, response, chain);
        return response;
    }

    private JsonNode body(MockHttpServletResponse response) throws Exception {
        return jsonMapper.readTree(response.getContentAsString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void Access_Token이면_인증하고_다음_필터로_넘긴다() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        run(jwtProvider.createAccessToken(7L, "USER"), chain);

        assertThat(chain.getRequest()).isNotNull();   // 다음 필터 호출됨
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertThat(auth.getPrincipal()).isEqualTo(7L);
        assertThat(auth.getAuthorities()).extracting(Object::toString).containsExactly("ROLE_USER");
    }

    @Test
    void Refresh_Token을_Bearer로_보내면_401_INVALID_TOKEN_JSON() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        MockHttpServletResponse response = run(jwtProvider.createRefreshToken(7L), chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();   // 다음 필터로 넘어가지 않음
        JsonNode json = body(response);
        assertThat(json.path("success").asBoolean()).isFalse();
        assertThat(json.path("code").asString()).isEqualTo("INVALID_TOKEN");
    }

    @Test
    void 만료_토큰은_401_EXPIRED_TOKEN_위조는_INVALID_TOKEN으로_구분() throws Exception {
        MockHttpServletResponse expired = run(JwtProviderTest.legacyToken(7L, "USER", -1_000), new MockFilterChain());
        MockHttpServletResponse tampered = run(JwtProviderTest.tamper(jwtProvider.createAccessToken(7L, "USER")), new MockFilterChain());

        assertThat(expired.getStatus()).isEqualTo(401);
        assertThat(body(expired).path("code").asString()).isEqualTo("EXPIRED_TOKEN");
        // 이전: 어떤 경우든 "토큰이 만료되었습니다"였음
        assertThat(body(tampered).path("code").asString()).isEqualTo("INVALID_TOKEN");
    }

    @Test
    void 배포전_type없는_Access_Token은_그대로_인증된다_호환() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        run(JwtProviderTest.legacyToken(7L, "ADMIN", 900_000), chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getAuthorities())
                .extracting(Object::toString).containsExactly("ROLE_ADMIN");
    }

    @Test
    void 토큰이_없으면_인증없이_다음_필터로_넘긴다() throws Exception {
        MockFilterChain chain = new MockFilterChain();
        run(null, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }
}
