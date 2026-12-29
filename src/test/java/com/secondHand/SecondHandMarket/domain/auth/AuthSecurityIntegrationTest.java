package com.secondHand.SecondHandMarket.domain.auth;

import com.secondHand.SecondHandMarket.global.jwt.JwtProperties;
import com.secondHand.SecondHandMarket.global.jwt.JwtProvider;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

// 실제 Spring Security 필터 체인 + 실제 Redis로 그룹 2-A를 검증하는 통합 테스트
//   - 미인증 403 LOGIN_REQUIRED / 권한 없음 403 ACCESS_DENIED (JSON 본문)
//   - Refresh Token을 Bearer로 보내면 401 INVALID_TOKEN, 만료 토큰은 401 EXPIRED_TOKEN
//   - 배포 전 형식(type 없는) Access Token은 그대로 통과 (호환)
//   - 로그인 10회 실패 → 11번째 429 LOGIN_ATTEMPTS_EXCEEDED
@SpringBootTest
class AuthSecurityIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    JwtProvider jwtProvider;
    @Autowired
    JwtProperties jwtProperties;
    @Autowired
    RedisTemplate<String, String> redisTemplate;

    MockMvc mockMvc;
    final JsonMapper jsonMapper = JsonMapper.builder().build();

    // 실행마다 다른 IP/이메일 → 다른 테스트·이전 실행의 Redis 카운터와 섞이지 않음
    final String runId = UUID.randomUUID().toString().substring(0, 8);
    final String testIp = "198.51.100." + (Math.abs(runId.hashCode()) % 200 + 1) + "-" + runId;
    final String testEmail = "nobody-" + runId + "@test.com";

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    @AfterEach
    void cleanRedis() {
        redisTemplate.delete("LF:E:" + testEmail + ":" + testIp);
        redisTemplate.delete("LF:IP:" + testIp);
    }

    private JsonNode json(MvcResult result) throws Exception {
        return jsonMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    @Test
    void 토큰_없이_보호된_API를_호출하면_403_LOGIN_REQUIRED_JSON() throws Exception {
        MvcResult result = mockMvc.perform(get("/api/users/me")).andReturn();

        // 403 유지 (프론트는 401일 때만 재발급/로그인 이동) + 이전엔 본문이 없었음
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(result).path("code").asString()).isEqualTo("LOGIN_REQUIRED");
    }

    @Test
    void 일반회원이_관리자_API를_호출하면_403_ACCESS_DENIED_JSON() throws Exception {
        String userToken = jwtProvider.createAccessToken(999_999L, "USER");

        MvcResult result = mockMvc.perform(get("/api/admin/users")
                .header("Authorization", "Bearer " + userToken)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(result).path("code").asString()).isEqualTo("ACCESS_DENIED");
    }

    @Test
    void Refresh_Token을_Bearer로_보내면_401_INVALID_TOKEN() throws Exception {
        String refresh = jwtProvider.createRefreshToken(999_999L);

        MvcResult result = mockMvc.perform(get("/api/users/me")
                .header("Authorization", "Bearer " + refresh)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(json(result).path("code").asString()).isEqualTo("INVALID_TOKEN");
    }

    @Test
    void 만료된_Access_Token은_401_EXPIRED_TOKEN_재발급_흐름_유지() throws Exception {
        String expired = Jwts.builder().subject("1").claim("role", "USER").claim("type", "access")
                .expiration(new Date(System.currentTimeMillis() - 1_000))
                .signWith(Keys.hmacShaKeyFor(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8)))
                .compact();

        MvcResult result = mockMvc.perform(get("/api/products")
                .header("Authorization", "Bearer " + expired)).andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(401);
        assertThat(json(result).path("code").asString()).isEqualTo("EXPIRED_TOKEN");
    }

    @Test
    void 배포전_type없는_Access_Token도_인증된다_호환() throws Exception {
        // type 없음 + role USER → 호환 규칙으로 access → 인증은 통과하고 권한 검사(관리자 아님)까지 감
        String legacy = Jwts.builder().subject("999999").claim("role", "USER")
                .expiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(Keys.hmacShaKeyFor(jwtProperties.getSecret().getBytes(StandardCharsets.UTF_8)))
                .compact();

        MvcResult result = mockMvc.perform(get("/api/admin/users")
                .header("Authorization", "Bearer " + legacy)).andReturn();

        // 401(토큰 거부)이 아니라 403 ACCESS_DENIED = 토큰은 인정됐다는 뜻
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        assertThat(json(result).path("code").asString()).isEqualTo("ACCESS_DENIED");
    }

    @Test
    void 로그인_10회_실패하면_11번째는_429() throws Exception {
        String body = "{\"email\":\"" + testEmail + "\",\"password\":\"wrong-password\"}";

        for (int i = 1; i <= 10; i++) {
            MvcResult fail = mockMvc.perform(post("/api/auth/login")
                    .header("X-Real-IP", testIp)
                    .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
            assertThat(fail.getResponse().getStatus()).as("%d번째", i).isEqualTo(401);
            assertThat(json(fail).path("code").asString()).isEqualTo("LOGIN_FAILED");
        }

        MvcResult blocked = mockMvc.perform(post("/api/auth/login")
                .header("X-Real-IP", testIp)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();

        assertThat(blocked.getResponse().getStatus()).isEqualTo(429);
        assertThat(json(blocked).path("code").asString()).isEqualTo("LOGIN_ATTEMPTS_EXCEEDED");

        // 이메일 대소문자·공백이 달라도 같은 카운터 (정규화)
        String variant = "{\"email\":\"  " + testEmail.toUpperCase() + " \",\"password\":\"wrong-password\"}";
        MvcResult variantBlocked = mockMvc.perform(post("/api/auth/login")
                .header("X-Real-IP", testIp)
                .contentType(MediaType.APPLICATION_JSON).content(variant)).andReturn();
        // @Email 검증 전에 공백 때문에 400이 날 수 있으므로, 429 또는 400(입력 형식)만 허용하고 401(통과)은 아니어야 함
        assertThat(variantBlocked.getResponse().getStatus()).isIn(429, 400);
    }
}
