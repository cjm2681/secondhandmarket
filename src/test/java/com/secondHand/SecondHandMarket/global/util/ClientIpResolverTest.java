package com.secondHand.SecondHandMarket.global.util;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

// ClientIpResolver 단위 테스트
// 핵심: nginx가 덮어쓰는 X-Real-IP만 믿고, 클라이언트가 조작할 수 있는 X-Forwarded-For는 무시하는지
class ClientIpResolverTest {

    @Test
    void X_Real_IP가_있으면_그_값을_사용한다() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("172.18.0.5");          // nginx 컨테이너 IP라고 가정
        request.addHeader("X-Real-IP", "203.0.113.10");  // nginx가 넣어준 실제 클라이언트 IP

        assertThat(ClientIpResolver.resolve(request)).isEqualTo("203.0.113.10");
    }

    @Test
    void X_Forwarded_For는_조작될_수_있으므로_무시한다() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("172.18.0.5");
        request.addHeader("X-Real-IP", "203.0.113.10");
        request.addHeader("X-Forwarded-For", "1.2.3.4");   // 공격자가 임의로 넣은 값

        assertThat(ClientIpResolver.resolve(request)).isEqualTo("203.0.113.10");
    }

    @Test
    void X_Real_IP가_없으면_remoteAddr를_사용한다_로컬개발환경() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Forwarded-For", "1.2.3.4");   // 있어도 무시

        assertThat(ClientIpResolver.resolve(request)).isEqualTo("127.0.0.1");
    }

    @Test
    void X_Real_IP가_공백이면_remoteAddr를_사용한다() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setRemoteAddr("127.0.0.1");
        request.addHeader("X-Real-IP", "   ");

        assertThat(ClientIpResolver.resolve(request)).isEqualTo("127.0.0.1");
    }
}
