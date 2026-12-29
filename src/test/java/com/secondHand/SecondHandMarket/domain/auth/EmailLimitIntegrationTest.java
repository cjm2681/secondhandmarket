package com.secondHand.SecondHandMarket.domain.auth;

import com.secondHand.SecondHandMarket.domain.auth.repository.EmailSendLimiter;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailSendLimiter.Purpose;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailVerificationRedisRepository;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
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
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

// 그룹 2-B 통합 테스트 (실제 Redis + 실제 필터 체인)
//   - 발송 제한: 쿨다운 60초, 이메일당 하루 10통, IP당 하루 30통, 이메일 대소문자 정규화, 실패 시 쿨다운 해제
//   - 코드 5회 실패 폐기 (API 전체 흐름)
//   - 재설정 요청: 가입되지 않은 이메일도 같은 성공 응답 + 쿨다운 적용
// 실제 메일은 보내지 않는다 (가입되지 않은 이메일만 사용 / 코드는 Redis에 직접 저장)
@SpringBootTest
class EmailLimitIntegrationTest {

    @Autowired
    WebApplicationContext context;
    @Autowired
    EmailSendLimiter emailSendLimiter;
    @Autowired
    EmailVerificationRedisRepository verificationRepository;
    @Autowired
    RedisTemplate<String, String> redisTemplate;

    MockMvc mockMvc;
    final JsonMapper jsonMapper = JsonMapper.builder().build();

    // 실행마다 다른 이메일·IP → 이전 실행/다른 테스트의 카운터와 섞이지 않음
    final String runId = UUID.randomUUID().toString().substring(0, 8);
    final String ip = "198.51.100.77-" + runId;
    final List<String> usedEmails = new ArrayList<>();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.webAppContextSetup(context).apply(springSecurity()).build();
    }

    // 이 테스트가 만든 키 전부 삭제
    @AfterEach
    void cleanRedis() {
        List<String> keys = new ArrayList<>();
        for (String e : usedEmails) {
            for (String prefix : List.of("EV:", "EV:DONE:", "EV:FAIL:", "EV:COOL:",
                    "PW:RESET:", "PW:FAIL:", "PW:COOL:", "MAIL:DAY:E:")) {
                keys.add(prefix + e);
            }
        }
        keys.add("MAIL:DAY:IP:" + ip);
        redisTemplate.delete(keys);
    }

    // 정규화된(소문자) 테스트 이메일
    private String email(String tag) {
        String e = "nobody-" + tag + "-" + runId + "@test.com";
        usedEmails.add(e);
        return e;
    }

    private ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        return null;
    }

    private MvcResult postJson(String url, String body) throws Exception {
        return mockMvc.perform(post(url).header("X-Real-IP", ip)
                .contentType(MediaType.APPLICATION_JSON).content(body)).andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        return jsonMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    // ───────── 발송 제한 (EmailSendLimiter + Redis) ─────────

    @Test
    void 같은_이메일은_60초_안에_다시_보낼_수_없고_대소문자를_바꿔도_같다() {
        String e = email("cool");
        emailSendLimiter.acquire(Purpose.VERIFY, e, ip);

        assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.VERIFY, e, ip)))
                .isEqualTo(ErrorCode.EMAIL_SEND_TOO_FREQUENT);
        assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.VERIFY, "  " + e.toUpperCase() + " ", ip)))
                .isEqualTo(ErrorCode.EMAIL_SEND_TOO_FREQUENT);

        // 용도가 다르면(재설정) 쿨다운은 따로
        assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.RESET, e, ip))).isNull();
        // TTL이 60초 이하로 걸려 있음
        assertThat(redisTemplate.getExpire("EV:COOL:" + e)).isBetween(1L, 60L);
    }

    @Test
    void 발송_실패로_쿨다운을_풀면_바로_다시_보낼_수_있다() {
        String e = email("release");
        emailSendLimiter.acquire(Purpose.VERIFY, e, ip);
        emailSendLimiter.releaseCooldown(Purpose.VERIFY, e);

        assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.VERIFY, e, ip))).isNull();
        // 일일 횟수는 유지 (2회로 셈)
        assertThat(redisTemplate.opsForValue().get("MAIL:DAY:E:" + e)).isEqualTo("2");
    }

    @Test
    void 이메일당_하루_10통을_넘기면_429() {
        String e = email("daily");
        for (int i = 1; i <= 10; i++) {
            assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.VERIFY, e, ip))).as("%d번째", i).isNull();
            emailSendLimiter.releaseCooldown(Purpose.VERIFY, e);   // 쿨다운을 건너뛰어 일일 상한만 확인
        }
        assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.VERIFY, e, ip)))
                .isEqualTo(ErrorCode.EMAIL_DAILY_LIMIT_EXCEEDED);
        assertThat(redisTemplate.getExpire("MAIL:DAY:E:" + e)).isGreaterThan(23 * 3600L);
    }

    @Test
    void IP당_하루_30통을_넘기면_이메일을_바꿔도_429() {
        for (int i = 1; i <= 30; i++) {
            String e = email("ip" + i);
            assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.RESET, e, ip))).as("%d번째", i).isNull();
        }
        String another = email("ip31");
        assertThat(errorOf(() -> emailSendLimiter.acquire(Purpose.RESET, another, ip)))
                .isEqualTo(ErrorCode.EMAIL_DAILY_LIMIT_EXCEEDED);
    }

    // ───────── API 흐름 ─────────

    @Test
    void 가입되지_않은_이메일의_재설정_요청도_같은_성공응답이고_두번째는_쿨다운_429() throws Exception {
        String e = email("reset");
        String body = "{\"email\":\"" + e + "\"}";

        MvcResult first = postJson("/api/auth/password/reset-request", body);
        // 이전: 404 USER_NOT_FOUND → 가입 여부 노출
        assertThat(first.getResponse().getStatus()).isEqualTo(200);
        assertThat(json(first).path("message").asString()).isEqualTo("가입된 이메일이라면 재설정 코드가 발송됩니다");

        MvcResult second = postJson("/api/auth/password/reset-request", body);
        assertThat(second.getResponse().getStatus()).isEqualTo(429);
        assertThat(json(second).path("code").asString()).isEqualTo("EMAIL_SEND_TOO_FREQUENT");

        // 메일을 보내지 않았으므로 재설정 코드도 없음
        assertThat(verificationRepository.findResetCode(e)).isEmpty();
    }

    @Test
    void 인증코드를_5번_틀리면_폐기되어_맞는_코드도_통하지_않는다() throws Exception {
        String e = email("verify");
        verificationRepository.save(e, "123456");   // 메일 발송 대신 Redis에 직접 저장
        String wrong = "{\"email\":\"" + e + "\",\"code\":\"000000\"}";

        for (int i = 1; i <= 4; i++) {
            MvcResult r = postJson("/api/auth/email/verify", wrong);
            assertThat(r.getResponse().getStatus()).as("%d번째", i).isEqualTo(400);
            assertThat(json(r).path("code").asString()).isEqualTo("VERIFICATION_CODE_MISMATCH");
        }
        MvcResult fifth = postJson("/api/auth/email/verify", wrong);
        assertThat(fifth.getResponse().getStatus()).isEqualTo(429);
        assertThat(json(fifth).path("code").asString()).isEqualTo("VERIFICATION_ATTEMPTS_EXCEEDED");

        // 폐기됨 → 맞는 코드를 넣어도 "코드 없음" (다시 요청해야 함)
        MvcResult after = postJson("/api/auth/email/verify", "{\"email\":\"" + e + "\",\"code\":\"123456\"}");
        assertThat(after.getResponse().getStatus()).isEqualTo(404);
        assertThat(json(after).path("code").asString()).isEqualTo("VERIFICATION_CODE_NOT_FOUND");
        assertThat(verificationRepository.isVerified(e)).isFalse();
    }

    @Test
    void 새_코드를_받으면_실패횟수가_초기화되고_대문자_이메일로도_인증된다() throws Exception {
        String e = email("renew");
        verificationRepository.save(e, "111111");
        for (int i = 0; i < 4; i++) {
            postJson("/api/auth/email/verify", "{\"email\":\"" + e + "\",\"code\":\"000000\"}");
        }
        verificationRepository.save(e, "222222");   // 재발송 → 실패 카운터 초기화
        assertThat(redisTemplate.hasKey("EV:FAIL:" + e)).isFalse();

        MvcResult ok = postJson("/api/auth/email/verify",
                "{\"email\":\"" + e.toUpperCase() + "\",\"code\":\"222222\"}");
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        assertThat(verificationRepository.isVerified(e)).isTrue();   // 정규화된 같은 키
    }
}
