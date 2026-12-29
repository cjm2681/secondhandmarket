package com.secondHand.SecondHandMarket.domain.auth.service;

import com.secondHand.SecondHandMarket.domain.auth.repository.EmailSendLimiter;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailSendLimiter.Purpose;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailVerificationRedisRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 이메일 인증·재설정 규칙 (그룹 2-B)
//   코드 5회 실패 폐기 / 발송 제한을 가입 여부 확인보다 먼저 / 재설정 요청은 가입 여부와 관계없이 같은 결과
//   발송 실패 시 쿨다운 해제 / SecureRandom 6자리
@ExtendWith(MockitoExtension.class)
class EmailServiceTest {

    static final String EMAIL = "me@test.com";
    static final String IP = "203.0.113.20";

    @Mock
    JavaMailSender mailSender;
    @Mock
    EmailVerificationRedisRepository repository;
    @Mock
    UserRepository userRepository;
    @Mock
    EmailSendLimiter emailSendLimiter;

    @InjectMocks
    EmailService emailService;

    private ErrorCode errorOf(Runnable call) {
        try {
            call.run();
        } catch (CustomException e) {
            return e.getErrorCode();
        }
        throw new AssertionError("예외가 발생하지 않음");
    }

    // ───────── 가입 인증코드 검증 ─────────

    @Test
    void 틀린_코드는_기회가_남아있으면_MISMATCH이고_코드를_유지한다() {
        when(repository.find(EMAIL)).thenReturn(Optional.of("123456"));
        when(repository.incrementVerifyFailure(EMAIL)).thenReturn(1L);

        assertThat(errorOf(() -> emailService.verifyCode(EMAIL, "000000")))
                .isEqualTo(ErrorCode.VERIFICATION_CODE_MISMATCH);
        verify(repository, never()).delete(anyString());
        verify(repository, never()).saveVerified(anyString());
    }

    @Test
    void 다섯번째도_틀리면_코드를_폐기하고_429() {
        when(repository.find(EMAIL)).thenReturn(Optional.of("123456"));
        when(repository.incrementVerifyFailure(EMAIL)).thenReturn(5L);

        assertThat(errorOf(() -> emailService.verifyCode(EMAIL, "000000")))
                .isEqualTo(ErrorCode.VERIFICATION_ATTEMPTS_EXCEEDED);
        verify(repository).delete(EMAIL);   // 코드 + 실패 카운터 폐기 → 다음 시도는 NOT_FOUND
    }

    @Test
    void 다섯번째_시도에_맞히면_성공한다() {
        when(repository.find(EMAIL)).thenReturn(Optional.of("123456"));
        when(repository.incrementVerifyFailure(EMAIL)).thenReturn(5L);

        emailService.verifyCode(EMAIL, "123456");

        verify(repository).delete(EMAIL);
        verify(repository).saveVerified(EMAIL);
    }

    @Test
    void 허용횟수를_넘긴_동시요청은_맞는_코드여도_비교하지_않고_거부() {
        // 동시에 여러 요청을 보내 5번을 넘겨 비교하려는 경우 — INCR 값이 6 이상이면 무조건 거부
        when(repository.find(EMAIL)).thenReturn(Optional.of("123456"));
        when(repository.incrementVerifyFailure(EMAIL)).thenReturn(6L);

        assertThat(errorOf(() -> emailService.verifyCode(EMAIL, "123456")))
                .isEqualTo(ErrorCode.VERIFICATION_ATTEMPTS_EXCEEDED);
        verify(repository, never()).saveVerified(anyString());
    }

    @Test
    void 코드가_없으면_시도횟수를_올리지_않고_NOT_FOUND() {
        when(repository.find(EMAIL)).thenReturn(Optional.empty());

        assertThat(errorOf(() -> emailService.verifyCode(EMAIL, "123456")))
                .isEqualTo(ErrorCode.VERIFICATION_CODE_NOT_FOUND);
        verify(repository, never()).incrementVerifyFailure(anyString());
    }

    // ───────── 재설정 코드 검증 ─────────

    @Test
    void 재설정_코드도_5회_틀리면_폐기() {
        when(repository.findResetCode(EMAIL)).thenReturn(Optional.of("654321"));
        when(repository.incrementResetFailure(EMAIL)).thenReturn(5L);

        assertThat(errorOf(() -> emailService.verifyResetCode(EMAIL, "000000")))
                .isEqualTo(ErrorCode.VERIFICATION_ATTEMPTS_EXCEEDED);
        verify(repository).deleteResetCode(EMAIL);
    }

    @Test
    void 재설정_코드가_맞으면_코드는_유지한다_비밀번호_저장_후_삭제() {
        when(repository.findResetCode(EMAIL)).thenReturn(Optional.of("654321"));
        when(repository.incrementResetFailure(EMAIL)).thenReturn(1L);

        emailService.verifyResetCode(EMAIL, "654321");

        verify(repository, never()).deleteResetCode(anyString());
    }

    // ───────── 발송 ─────────

    @Test
    void 가입_인증메일은_발송제한을_가입여부_확인보다_먼저_센다() {
        when(userRepository.existsByEmail(EMAIL)).thenReturn(true);

        assertThat(errorOf(() -> emailService.sendVerificationEmail(EMAIL, IP)))
                .isEqualTo(ErrorCode.DUPLICATE_EMAIL);

        // 순서: 제한 → 중복 체크 (중복 체크로 가입 여부를 대량 조회하는 것도 IP 상한에 걸림)
        InOrder order = inOrder(emailSendLimiter, userRepository);
        order.verify(emailSendLimiter).acquire(Purpose.VERIFY, EMAIL, IP);
        order.verify(userRepository).existsByEmail(EMAIL);
        verify(mailSender, never()).send(any(MimeMessage.class));
    }

    @Test
    void 발송제한에_걸리면_조회도_발송도_하지_않는다() {
        doThrow(new CustomException(ErrorCode.EMAIL_SEND_TOO_FREQUENT))
                .when(emailSendLimiter).acquire(Purpose.VERIFY, EMAIL, IP);

        assertThat(errorOf(() -> emailService.sendVerificationEmail(EMAIL, IP)))
                .isEqualTo(ErrorCode.EMAIL_SEND_TOO_FREQUENT);
        verify(userRepository, never()).existsByEmail(anyString());
        verify(repository, never()).save(anyString(), anyString());
    }

    @Test
    void 가입되지_않은_이메일의_재설정_요청은_예외없이_끝나고_메일을_보내지_않는다() {
        when(userRepository.existsByEmail("none@test.com")).thenReturn(false);

        emailService.sendPasswordResetEmail("none@test.com", IP);   // 예외 없음 = 가입된 경우와 같은 성공 응답

        verify(emailSendLimiter).acquire(Purpose.RESET, "none@test.com", IP);   // 상한은 똑같이 셈
        verify(repository, never()).saveResetCode(anyString(), anyString());
        verify(mailSender, never()).send(any(MimeMessage.class));
    }

    @Test
    void SMTP_발송_실패_MailException은_EMAIL_SEND_FAILED이고_쿨다운을_풀어준다() {
        when(userRepository.existsByEmail(EMAIL)).thenReturn(true);
        when(mailSender.createMimeMessage()).thenReturn(new MimeMessage((Session) null));
        doThrow(new MailSendException("SMTP 연결 실패")).when(mailSender).send(any(MimeMessage.class));

        // 이전: MailException을 잡지 않아 처리되지 않은 500
        assertThat(errorOf(() -> emailService.sendPasswordResetEmail(EMAIL, IP)))
                .isEqualTo(ErrorCode.EMAIL_SEND_FAILED);
        verify(emailSendLimiter).releaseCooldown(Purpose.RESET, EMAIL);
    }

    @Test
    void 인증코드는_6자리_숫자다() {
        Set<String> codes = new HashSet<>();
        for (int i = 0; i < 1_000; i++) {
            String code = emailService.generateCode();
            assertThat(code).matches("\\d{6}");
            codes.add(code);
        }
        // 100만 가지 중 1000개 → 거의 겹치지 않아야 함 (고정값·짧은 주기 난수가 아님을 대략 확인)
        assertThat(codes.size()).isGreaterThan(990);
    }
}
