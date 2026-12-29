package com.secondHand.SecondHandMarket.domain.user.service;

import com.secondHand.SecondHandMarket.domain.auth.dto.TokenResponse;
import com.secondHand.SecondHandMarket.domain.auth.repository.EmailVerificationRedisRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.dto.UpdatePasswordRequest;
import com.secondHand.SecondHandMarket.domain.user.entity.Role;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.domain.user.entity.UserStatus;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import com.secondHand.SecondHandMarket.global.jwt.JwtProperties;
import com.secondHand.SecondHandMarket.global.jwt.JwtProvider;
import com.secondHand.SecondHandMarket.global.jwt.RefreshTokenRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 비밀번호 변경 → 새 토큰 쌍 발급 + 기존 Refresh Token 무효화 (그룹 2-B, 개정13 ②)
@ExtendWith(MockitoExtension.class)
class UserServicePasswordTest {

    @Mock
    UserRepository userRepository;
    @Mock
    PasswordEncoder passwordEncoder;
    @Mock
    EmailVerificationRedisRepository emailVerificationRedisRepository;
    @Mock
    RefreshTokenRepository refreshTokenRepository;

    JwtProvider jwtProvider;
    UserService userService;

    @BeforeEach
    void setUp() {
        JwtProperties props = new JwtProperties();
        props.setSecret("TestOnlySecretKeyForUserServiceUnitTestMustBe256Bits!!");
        props.setAccessTokenExpiration(900_000);
        props.setRefreshTokenExpiration(604_800_000);
        jwtProvider = new JwtProvider(props);
        jwtProvider.init();
        userService = new UserService(userRepository, passwordEncoder, emailVerificationRedisRepository,
                jwtProvider, refreshTokenRepository);
    }

    private UpdatePasswordRequest request(String current, String next) {
        UpdatePasswordRequest r = new UpdatePasswordRequest();
        ReflectionTestUtils.setField(r, "currentPassword", current);
        ReflectionTestUtils.setField(r, "newPassword", next);
        return r;
    }

    private User user() {
        return User.builder().id(1L).email("me@test.com").password("OLD_HASH").nickname("나")
                .role(Role.USER).status(UserStatus.ACTIVE).build();
    }

    @Test
    void 비밀번호를_바꾸면_새_토큰쌍을_발급하고_Redis의_Refresh_Token을_덮어쓴다() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(user()));
        when(passwordEncoder.matches("old-password", "OLD_HASH")).thenReturn(true);
        when(passwordEncoder.matches("new-password", "OLD_HASH")).thenReturn(false);
        when(passwordEncoder.encode("new-password")).thenReturn("NEW_HASH");

        TokenResponse tokens = userService.updatePassword(1L, request("old-password", "new-password"));

        // 새 RT로 덮어씀 → 다른 기기가 가진 예전 RT는 재발급 시 REFRESH_TOKEN_MISMATCH
        verify(refreshTokenRepository).save(1L, tokens.getRefreshToken());
        assertThat(jwtProvider.getTokenType(jwtProvider.parseClaims(tokens.getAccessToken())))
                .isEqualTo(JwtProvider.TokenType.ACCESS);
        assertThat(jwtProvider.getTokenType(jwtProvider.parseClaims(tokens.getRefreshToken())))
                .isEqualTo(JwtProvider.TokenType.REFRESH);
    }

    @Test
    void 현재_비밀번호가_틀리면_토큰을_건드리지_않는다() {
        when(userRepository.findById(1L)).thenReturn(Optional.of(user()));
        when(passwordEncoder.matches("wrong", "OLD_HASH")).thenReturn(false);

        assertThatThrownBy(() -> userService.updatePassword(1L, request("wrong", "new-password")))
                .isInstanceOf(CustomException.class)
                .extracting(e -> ((CustomException) e).getErrorCode())
                .isEqualTo(ErrorCode.INVALID_PASSWORD);
        verify(refreshTokenRepository, never()).save(anyLong(), anyString());
    }
}
