package com.secondHand.SecondHandMarket.domain.auth.service;

import com.secondHand.SecondHandMarket.domain.auth.repository.EmailSendLimiter;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailSendLimiter.Purpose;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailVerificationRedisRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.mail.MailException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;

@Service
@RequiredArgsConstructor
@Slf4j
public class EmailService {

    private final JavaMailSender mailSender;
    private final EmailVerificationRedisRepository emailVerificationRedisRepository;

    private final UserRepository userRepository;
    private final EmailSendLimiter emailSendLimiter;

    // [2-B] 코드 입력 허용 횟수 — 이 횟수만큼 틀리면 코드를 폐기 (2-6)
    static final int MAX_CODE_ATTEMPTS = 5;

    // [2-B] 코드 생성용 난수 — SecureRandom (2-6)
    //   이전: new Random() → 시드를 추측할 수 있는 의사 난수라 보안 코드에 부적합
    //   SecureRandom은 스레드 안전 → 하나를 만들어 재사용
    private static final SecureRandom RANDOM = new SecureRandom();

    // 인증코드 발송
    // 인증코드는 Redis에 5분 TTL로 저장 (DB 사용 안 하는 이유: 임시 데이터, 자동 만료 필요)
    //
    // [2-B] 변경점
    //   1) 발송 제한(쿨다운 60초, 이메일당 하루 10통, IP당 하루 30통)을 가장 먼저 확인 — EmailSendLimiter
    //   2) 가입된 이메일 확인을 AuthController에서 이곳으로 옮김 (컨트롤러가 UserRepository를 직접 쓰지 않도록)
    //      제한을 "먼저" 세므로, 중복 체크로 가입 여부를 대량 조회하는 것도 IP당 하루 30번으로 제한됨
    //      (가입 화면 UX 때문에 DUPLICATE_EMAIL 응답 자체는 유지 — 알려진 제한, 개정12 ②)
    //   3) 새 코드를 저장하면 실패 카운터는 초기화됨 (EmailVerificationRedisRepository.save)
    public void sendVerificationEmail(String email, String clientIp) {
        emailSendLimiter.acquire(Purpose.VERIFY, email, clientIp);

        // 이미 가입된 이메일이면 거부
        if (userRepository.existsByEmail(email)) {
            throw new CustomException(ErrorCode.DUPLICATE_EMAIL);
        }

        String code = generateCode();

        // Redis에 저장 (5분 TTL)
        emailVerificationRedisRepository.save(email, code);

        // 이메일 발송 (실패하면 쿨다운을 풀어 바로 재시도 가능하게)
        sendOrReleaseCooldown(Purpose.VERIFY, email, "[SecondHandMarket] 이메일 인증코드", buildEmailContent(code));

        log.info("인증코드 발송 완료 - email: {}", email);
    }

    // 인증코드 검증
    //
    // [2-B] 5회 틀리면 코드 폐기 → 429 VERIFICATION_ATTEMPTS_EXCEEDED (2-6)
    //   이전에는 횟수 제한이 없어 6자리(100만 가지)를 5분 안에 대입해 남의 이메일로 가입할 수 있었음
    public void verifyCode(String email, String code) {

        // Redis에서 저장된 코드 조회 (5분 만료 시 키 없음 → VERIFICATION_CODE_NOT_FOUND)
        String savedCode = emailVerificationRedisRepository.find(email)
                .orElseThrow(() -> new CustomException(ErrorCode.VERIFICATION_CODE_NOT_FOUND));

        // 시도 횟수를 비교 "전에" 올림 (동시 요청으로 5번을 넘겨 비교하는 것 방지)
        long attempt = emailVerificationRedisRepository.incrementVerifyFailure(email);
        checkCode(savedCode, code, attempt, () -> emailVerificationRedisRepository.delete(email));

        // 검증 성공 시 Redis에서 삭제
        emailVerificationRedisRepository.delete(email);      // 인증코드 키 + 실패 카운터 삭제 (재사용 방지)
        emailVerificationRedisRepository.saveVerified(email);  // 인증 완료 표시 (30분 TTL)
    }

    // 6자리 랜덤 숫자 코드 생성
    // %06d: 6자리 0 패딩 → "000123" 형태
    // [2-B] new Random() → SecureRandom
    String generateCode() {
        return String.format("%06d", RANDOM.nextInt(1_000_000));
    }

    // [2-B] 코드 비교 공통 처리 (가입 인증 / 비밀번호 재설정)
    //   attempt: 이번 시도가 몇 번째인지 (비교 전에 INCR한 값)
    //   discard: 코드 폐기 동작 (코드 키 + 실패 카운터 삭제)
    //
    //   - 이미 허용 횟수를 넘은 시도(동시 요청) → 비교하지 않고 폐기 + 429
    //   - 틀렸고 이번이 마지막 기회였으면 → 폐기 + 429 (코드를 다시 요청해야 함)
    //   - 틀렸지만 기회가 남았으면 → 400 VERIFICATION_CODE_MISMATCH
    //   - 맞으면 그냥 반환 (마지막 5번째 시도에 맞혀도 성공)
    private void checkCode(String savedCode, String inputCode, long attempt, Runnable discard) {
        if (attempt > MAX_CODE_ATTEMPTS) {
            discard.run();
            throw new CustomException(ErrorCode.VERIFICATION_ATTEMPTS_EXCEEDED);
        }
        if (!matches(savedCode, inputCode)) {
            if (attempt >= MAX_CODE_ATTEMPTS) {
                discard.run();
                throw new CustomException(ErrorCode.VERIFICATION_ATTEMPTS_EXCEEDED);
            }
            throw new CustomException(ErrorCode.VERIFICATION_CODE_MISMATCH);
        }
    }

    // 상수 시간 비교 — 몇 번째 글자에서 달라졌는지가 응답 시간에 드러나지 않도록
    private boolean matches(String savedCode, String inputCode) {
        if (inputCode == null) {
            return false;
        }
        return MessageDigest.isEqual(
                savedCode.getBytes(StandardCharsets.UTF_8),
                inputCode.getBytes(StandardCharsets.UTF_8));
    }

    // [2-B] 발송 실패 시 쿨다운 해제 후 그대로 예외 전달 (일일 횟수는 유지 — 개정13 ④)
    private void sendOrReleaseCooldown(Purpose purpose, String to, String subject, String content) {
        try {
            send(to, subject, content);
        } catch (CustomException e) {
            emailSendLimiter.releaseCooldown(purpose, to);
            throw e;
        }
    }

    // MimeMessage: HTML 형식 이메일 발송을 위해 사용
    // SimpleMailMessage는 HTML 미지원 → 스타일 적용 불가
    private void send(String to, String subject, String content) {
        MimeMessage message = mailSender.createMimeMessage();
        try {
            MimeMessageHelper helper = new MimeMessageHelper(message, false, "UTF-8");
            helper.setTo(to);
            helper.setSubject(subject);
            helper.setText(content, true);  // true = HTML 형식
            mailSender.send(message);
        } catch (MessagingException | MailException e) {
            // [2-B] MailException도 처리 (2-6)
            //   이전에는 MessagingException(메시지 작성 오류)만 잡았음 → 실제 SMTP 실패(인증 오류, 연결 실패 등)는
            //   mailSender.send()가 던지는 MailException(RuntimeException)이라 처리되지 않고 그대로 500이 됐음
            log.error("메일 발송 실패 - to: {}, reason: {}", to, e.getMessage());
            throw new CustomException(ErrorCode.EMAIL_SEND_FAILED);
        }
    }

    // 이메일 HTML 내용
    private String buildEmailContent(String code) {
        return """
                <div style="font-family: Arial, sans-serif; max-width: 500px; margin: 0 auto;">
                    <h2 style="color: #333;">이메일 인증코드</h2>
                    <p>아래 인증코드를 입력해주세요. <strong>5분</strong> 안에 입력해야 합니다.</p>
                    <div style="background: #f5f5f5; padding: 20px; text-align: center;
                                font-size: 32px; font-weight: bold; letter-spacing: 8px;
                                border-radius: 8px; color: #4A90E2;">
                        %s
                    </div>
                </div>
                """.formatted(code);
    }


    // 비밀번호 찾기, 재설정 메일 부분
    //
    // [2-B] 변경점
    //   1) 발송 제한을 가장 먼저 확인 (가입 여부와 관계없이 똑같이 셈)
    //   2) 가입되지 않은 이메일이어도 같은 성공 응답 (메일만 보내지 않음) — N2
    //      이전에는 404 USER_NOT_FOUND → 이 API로 가입 여부를 알 수 있었음
    //      알려진 제한: 메일 발송(SMTP)이 1~3초 걸려서, 가입된 이메일은 응답이 느림 → 시간으로는 구분 가능 (개정13 ①)
    public void sendPasswordResetEmail(String email, String clientIp) {
        emailSendLimiter.acquire(Purpose.RESET, email, clientIp);

        // 가입된 이메일인지 확인 — 없으면 조용히 끝냄 (컨트롤러는 같은 성공 메시지를 반환)
        if (!userRepository.existsByEmail(email)) {
            log.info("재설정 요청 - 가입되지 않은 이메일 (메일 발송 안 함)");
            return;
        }

        String code = generateCode();
        emailVerificationRedisRepository.saveResetCode(email, code);   // 새 코드 → 실패 카운터 초기화
        sendOrReleaseCooldown(Purpose.RESET, email, "[SecondHandMarket] 비밀번호 재설정 코드", buildResetEmailContent(code));
    }

    // 재설정 코드 검증 (AuthService.resetPassword에서 새 비밀번호 저장 직전에 호출)
    //   프론트는 코드 + 새 비밀번호를 한 번에 보냄 → 실패 카운터는 이 한 곳에만 적용됨 (개정13)
    // [2-B] 5회 틀리면 코드 폐기 → 429 VERIFICATION_ATTEMPTS_EXCEEDED
    //   이전에는 횟수 제한이 없어 10분 안에 코드를 대입해 남의 비밀번호를 바꿀 수 있었음 (계정 탈취)
    public void verifyResetCode(String email, String code) {
        String savedCode = emailVerificationRedisRepository.findResetCode(email)
                .orElseThrow(() -> new CustomException(ErrorCode.VERIFICATION_CODE_NOT_FOUND));

        long attempt = emailVerificationRedisRepository.incrementResetFailure(email);
        checkCode(savedCode, code, attempt, () -> emailVerificationRedisRepository.deleteResetCode(email));
        // 코드 유지 (비밀번호 변경이 끝나면 AuthService가 삭제)
    }

    private String buildResetEmailContent(String code) {
        return """
            <div style="font-family: Arial, sans-serif; max-width: 500px; margin: 0 auto;">
                <h2 style="color: #333;">비밀번호 재설정</h2>
                <p>아래 코드를 입력하고 새 비밀번호를 설정해주세요. <strong>10분</strong> 안에 입력해야 합니다.</p>
                <div style="background: #f5f5f5; padding: 20px; text-align: center;
                            font-size: 32px; font-weight: bold; letter-spacing: 8px;
                            border-radius: 8px; color: #E24B4A;">
                    %s
                </div>
            </div>
            """.formatted(code);
    }

}