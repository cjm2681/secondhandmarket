package com.secondHand.SecondHandMarket.domain.auth.repository;

import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;

// [2-B] 메일 발송 횟수 제한 (2-6, 개정12 ③ · 개정13 ④)
//
// 막으려는 것
//   1) 메일 폭탄: 남의 이메일로 인증·재설정 메일을 계속 보내게 하는 것
//   2) 코드 무차별 대입 우회: 5회 실패로 코드가 폐기돼도 새 코드를 무한히 받아 계속 시도하는 것
//   3) 가입 여부 대량 조회: 가입 인증메일 API는 가입된 이메일이면 409 DUPLICATE_EMAIL을 알려줌 → IP당 상한으로 조회량 제한
//
// 규칙
//   - 쿨다운: 같은 용도(가입 인증/재설정) + 같은 이메일은 60초에 한 번 → 429 EMAIL_SEND_TOO_FREQUENT
//   - 일일 상한: 이메일당 10통, IP당 30통 (두 용도 합산, 첫 발송부터 24시간) → 429 EMAIL_DAILY_LIMIT_EXCEEDED
//   - 발송 "전에" 센다 → 발송 실패를 반복시켜 상한을 피할 수 없음
//     발송이 실패하면 쿨다운만 풀어준다(releaseCooldown) → 사용자가 바로 다시 시도 가능, 일일 횟수는 유지
//   - 가입 여부를 확인하기 "전에" 센다 → 있는 이메일/없는 이메일이 상한에 똑같이 걸림 (응답으로 구분 불가)
//
// Redis 키
//   "EV:COOL:{email}" / "PW:COOL:{email}"   쿨다운 (60초 TTL)
//   "MAIL:DAY:E:{email}"                    이메일별 일일 횟수 (24시간 TTL)
//   "MAIL:DAY:IP:{ip}"                      IP별 일일 횟수 (24시간 TTL)
//   이메일은 정규화(trim + 소문자) — 대소문자로 우회 불가
//
// 알려진 제한: 학교·회사처럼 같은 공인 IP를 쓰는 사용자들은 IP 상한(30통)을 함께 쓴다
@Repository
@RequiredArgsConstructor
public class EmailSendLimiter {

    static final Duration COOLDOWN = Duration.ofSeconds(60);
    static final Duration DAILY_WINDOW = Duration.ofHours(24);
    static final int MAX_PER_EMAIL_PER_DAY = 10;
    static final int MAX_PER_IP_PER_DAY = 30;

    private static final String DAILY_EMAIL_PREFIX = "MAIL:DAY:E:";
    private static final String DAILY_IP_PREFIX = "MAIL:DAY:IP:";

    // 메일 용도 — 쿨다운 키를 나눔 (가입 인증메일을 보낸 직후에 재설정 메일을 막지 않도록)
    public enum Purpose {
        VERIFY("EV:COOL:"),
        RESET("PW:COOL:");

        private final String cooldownPrefix;

        Purpose(String cooldownPrefix) {
            this.cooldownPrefix = cooldownPrefix;
        }
    }

    private final RedisTemplate<String, String> redisTemplate;

    // 발송 허가 받기 — 통과하면 쿨다운을 잡고 일일 횟수를 1 올린 상태가 됨
    public void acquire(Purpose purpose, String email, String ip) {
        // 1. 쿨다운: setIfAbsent(SET NX) → 이미 키가 있으면(60초 안에 보냄) 거부
        //    원자적이라 동시에 두 번 눌러도 한 번만 통과
        Boolean first = redisTemplate.opsForValue().setIfAbsent(cooldownKey(purpose, email), "1", COOLDOWN);
        if (!Boolean.TRUE.equals(first)) {
            throw new CustomException(ErrorCode.EMAIL_SEND_TOO_FREQUENT);
        }

        // 2. 일일 상한: 쿨다운을 통과한 요청만 센다 (쿨다운에 막힌 요청이 일일 횟수를 깎지 않도록)
        long byEmail = increment(DAILY_EMAIL_PREFIX + LoginAttemptLimiter.normalizeEmail(email));
        long byIp = increment(DAILY_IP_PREFIX + ip);
        if (byEmail > MAX_PER_EMAIL_PER_DAY || byIp > MAX_PER_IP_PER_DAY) {
            throw new CustomException(ErrorCode.EMAIL_DAILY_LIMIT_EXCEEDED);
        }
    }

    // 메일 발송 실패 시 쿨다운 해제 (일일 횟수는 그대로 — 개정13 ④)
    public void releaseCooldown(Purpose purpose, String email) {
        redisTemplate.delete(cooldownKey(purpose, email));
    }

    private String cooldownKey(Purpose purpose, String email) {
        return purpose.cooldownPrefix + LoginAttemptLimiter.normalizeEmail(email);
    }

    // INCR + 처음 만들어질 때(값 1)만 24시간 TTL → 첫 발송 기준 24시간 창
    private long increment(String key) {
        Long value = redisTemplate.opsForValue().increment(key);
        if (value != null && value == 1L) {
            redisTemplate.expire(key, DAILY_WINDOW);
        }
        return value == null ? 0L : value;
    }
}
