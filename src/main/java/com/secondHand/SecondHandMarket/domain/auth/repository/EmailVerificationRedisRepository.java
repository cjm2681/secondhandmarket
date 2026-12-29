package com.secondHand.SecondHandMarket.domain.auth.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Repository;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Repository
@RequiredArgsConstructor
public class EmailVerificationRedisRepository {

    // Redis 키 구조 설계
    // 접두사로 데이터 종류를 구분 → 키 충돌 방지 + 용도 파악 쉬움
    private static final String KEY_PREFIX = "EV:";   // 인증코드: "EV:{email}"

    private static final long EXPIRATION = 300L;       // 인증코드 TTL: 5분(초 단위)
                                                        // 짧은 이유: 코드 노출 위험 시간 최소화

    private static final String VERIFIED_PREFIX = "EV:DONE:";   // 인증 완료: "EV:DONE:{email}"

    private static final String RESET_PREFIX = "PW:RESET:";   // 비밀번호 재설정: "PW:RESET:{email}"
    private static final Duration RESET_EXPIRATION = Duration.ofMinutes(10);

    // [2-B] 코드 입력 실패 카운터 (2-6) — 5회 실패하면 코드 폐기
    //   "EV:FAIL:{email}" (가입 인증코드), "PW:FAIL:{email}" (재설정 코드)
    //   TTL은 코드 TTL과 같게 → 코드가 만료되면 카운터도 함께 사라짐
    private static final String VERIFY_FAIL_PREFIX = "EV:FAIL:";
    private static final String RESET_FAIL_PREFIX = "PW:FAIL:";


    private final RedisTemplate<String, String> redisTemplate;

    // [2-B] 모든 키의 이메일은 정규화(trim + 소문자)해서 사용 (개정13 ③)
    //   이전에는 원문 그대로 써서 "A@x.com"과 "a@x.com"이 서로 다른 키였음
    //   → 대소문자만 바꿔 실패 카운터·쿨다운·일일 상한을 우회할 수 있었음
    //   DB에 저장된 이메일은 그대로 둔다 (Redis 키에만 적용)
    private static String norm(String email) {
        return LoginAttemptLimiter.normalizeEmail(email);
    }

    // 인증코드 저장 (5분 TTL)
    // TTL 만료 시 Redis가 자동 삭제 → 별도 삭제 로직 불필요
    // [2-B] 새 코드를 저장하면 이전 코드의 실패 카운터는 초기화 (새 코드는 다시 5번 기회)
    public void save(String email, String code) {
        redisTemplate.opsForValue().set(
                KEY_PREFIX + norm(email),
                code,
                EXPIRATION,
                TimeUnit.SECONDS
        );
        redisTemplate.delete(VERIFY_FAIL_PREFIX + norm(email));
    }

    // 인증코드 조회
    public Optional<String> find(String email) {
        return Optional.ofNullable(
                redisTemplate.opsForValue().get(KEY_PREFIX + norm(email))
        );
    }

    // 인증 완료 후 삭제 (또는 5회 실패로 폐기) — 실패 카운터도 함께 삭제
    public void delete(String email) {
        redisTemplate.delete(KEY_PREFIX + norm(email));
        redisTemplate.delete(VERIFY_FAIL_PREFIX + norm(email));
    }

    // [2-B] 인증코드 입력 시도 횟수 +1 후 현재 값 반환
    //   비교 "전에" 올린다 → 동시에 여러 요청을 보내도 INCR이 원자적이라 5번을 넘겨 비교할 수 없음
    public long incrementVerifyFailure(String email) {
        return increment(VERIFY_FAIL_PREFIX + norm(email), Duration.ofSeconds(EXPIRATION));
    }



    // 인증 완료 표시 저장 (verifyCode 성공 후 호출)
    // TTL: 30분 → 이 시간 내에 회원가입을 완료해야 함
    // 만료 시 isVerified() = false → 회원가입 불가 → 재인증 필요
    public void saveVerified(String email) {
        redisTemplate.opsForValue().set(
                VERIFIED_PREFIX + norm(email),
                "true",
                30L,            // 30분 안에 회원가입 완료해야 함
                TimeUnit.MINUTES
        );
    }

    // 인증 완료 여부 확인
    // hasKey(): 키 존재 여부만 확인 → 값 조회보다 빠름
    // Boolean.TRUE.equals(): hasKey()가 null 반환 가능 → NullPointerException 방지
    public boolean isVerified(String email) {
        return Boolean.TRUE.equals(
                redisTemplate.hasKey(VERIFIED_PREFIX + norm(email))
        );
    }

    // 회원가입 완료 후 삭제
    public void deleteVerified(String email) {
        redisTemplate.delete(VERIFIED_PREFIX + norm(email));
    }


    // 재설정 코드 저장 (10분 TTL) — 새 코드면 실패 카운터 초기화
    public void saveResetCode(String email, String code) {
        redisTemplate.opsForValue().set(RESET_PREFIX + norm(email), code, RESET_EXPIRATION);
        redisTemplate.delete(RESET_FAIL_PREFIX + norm(email));
    }

    public Optional<String> findResetCode(String email) {
        return Optional.ofNullable(
                redisTemplate.opsForValue().get(RESET_PREFIX + norm(email))
        );
    }

    // 재설정 완료 후 삭제 (또는 5회 실패로 폐기) — 실패 카운터도 함께 삭제
    public void deleteResetCode(String email) {
        redisTemplate.delete(RESET_PREFIX + norm(email));
        redisTemplate.delete(RESET_FAIL_PREFIX + norm(email));
    }

    // [2-B] 재설정 코드 입력 시도 횟수 +1 후 현재 값 반환 (incrementVerifyFailure와 같은 방식)
    public long incrementResetFailure(String email) {
        return increment(RESET_FAIL_PREFIX + norm(email), RESET_EXPIRATION);
    }


    // INCR + 처음 만들어질 때(값 1)만 TTL 설정
    private long increment(String key, Duration ttl) {
        Long value = redisTemplate.opsForValue().increment(key);
        if (value != null && value == 1L) {
            redisTemplate.expire(key, ttl);
        }
        return value == null ? 0L : value;
    }
}
