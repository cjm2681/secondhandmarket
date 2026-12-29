package com.secondHand.SecondHandMarket.domain.auth.repository;

import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Locale;

// 로그인 실패 횟수 제한 (2-12, Desktop 검토 ③ 반영)
//
// 왜 필요한가:
//   로그인 API에 시도 횟수 제한이 없어서, 자동화 스크립트로 비밀번호를 무한히 대입할 수 있었음
//
// 제한 기준 (Redis 카운터, 첫 실패부터 15분 고정 창)
//   1) 이메일 + IP   : 10회 실패 → 15분 차단
//      이메일만으로 세면 남의 이메일로 일부러 10번 틀려서 그 사람을 로그인 못 하게 만들 수 있음
//      → 이메일+IP 조합이면 공격자 IP만 막히고, 본인은 다른 곳(다른 IP)에서 로그인 가능
//   2) IP 단독      : 50회 실패 → 15분 차단
//      한 IP에서 여러 이메일을 돌아가며 대입하는 것(credential stuffing)을 막음
//   - 성공하면 "이메일+IP" 카운터만 초기화 (IP 단독 카운터는 유지 → 성공 한 번으로 대량 대입 우회 방지)
//
// 키의 이메일은 trim + 소문자로 정규화 → " A@b.com"과 "a@b.com"을 같은 카운터로 셈
// IP는 ClientIpResolver(nginx가 덮어쓰는 X-Real-IP) 값 — 클라이언트가 조작할 수 없음
//
// 알려진 제한: 학교·회사처럼 여러 명이 같은 공인 IP를 쓰면 IP 단독 상한(50회)에 함께 걸릴 수 있음
@Repository
@RequiredArgsConstructor
public class LoginAttemptLimiter {

    static final int MAX_FAILURES_PER_EMAIL_IP = 10;
    static final int MAX_FAILURES_PER_IP = 50;
    static final Duration WINDOW = Duration.ofMinutes(15);

    private static final String EMAIL_IP_PREFIX = "LF:E:";   // "LF:E:{email}:{ip}"
    private static final String IP_PREFIX = "LF:IP:";        // "LF:IP:{ip}"

    private final RedisTemplate<String, String> redisTemplate;

    // 로그인 시도 전에 확인 — 상한에 도달했으면 비밀번호를 검사하지 않고 바로 429
    public void checkAllowed(String email, String ip) {
        if (count(emailIpKey(email, ip)) >= MAX_FAILURES_PER_EMAIL_IP
                || count(ipKey(ip)) >= MAX_FAILURES_PER_IP) {
            throw new CustomException(ErrorCode.LOGIN_ATTEMPTS_EXCEEDED);
        }
    }

    // 로그인 실패 기록 (두 카운터 모두 +1)
    public void recordFailure(String email, String ip) {
        increment(emailIpKey(email, ip));
        increment(ipKey(ip));
    }

    // 로그인 성공 → 이메일+IP 카운터 초기화
    public void reset(String email, String ip) {
        redisTemplate.delete(emailIpKey(email, ip));
    }

    // 이메일 정규화 (앞뒤 공백 제거 + 소문자) — 다른 Redis 카운터에서도 재사용
    public static String normalizeEmail(String email) {
        return email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
    }

    private String emailIpKey(String email, String ip) {
        return EMAIL_IP_PREFIX + normalizeEmail(email) + ":" + ip;
    }

    private String ipKey(String ip) {
        return IP_PREFIX + ip;
    }

    private long count(String key) {
        String value = redisTemplate.opsForValue().get(key);
        return value == null ? 0 : Long.parseLong(value);
    }

    // INCR은 원자적 → 동시 실패도 누락 없이 셈
    // 첫 실패(값이 1)일 때만 만료 시간을 걸어 "첫 실패부터 15분" 창을 만듦
    private void increment(String key) {
        Long value = redisTemplate.opsForValue().increment(key);
        if (value != null && value == 1L) {
            redisTemplate.expire(key, WINDOW);
        }
    }
}
