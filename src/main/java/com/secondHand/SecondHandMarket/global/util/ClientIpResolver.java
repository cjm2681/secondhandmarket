package com.secondHand.SecondHandMarket.global.util;

import jakarta.servlet.http.HttpServletRequest;
import org.springframework.util.StringUtils;

// 요청을 보낸 실제 클라이언트 IP를 구하는 유틸
//
// 사용 위치:
//   - ProductService / BoardService: 비로그인 사용자의 조회수 중복 방지 키 ("IP:{ip}")
//   - (예정) 로그인 시도 횟수 제한
//
// X-Real-IP를 쓰고 X-Forwarded-For를 쓰지 않는 이유:
//   운영 서버는 nginx → backend 구조이고, nginx의 /api/ 블록에는
//     proxy_set_header X-Real-IP $remote_addr;
//   만 설정되어 있음 (X-Forwarded-For 설정은 없음).
//
//   1) X-Real-IP
//      nginx가 매 요청마다 "실제 접속한 클라이언트 IP"로 덮어씀
//      → 클라이언트가 이 헤더를 직접 넣어 보내도 nginx가 덮어쓰므로 조작 불가
//
//   2) X-Forwarded-For (이전 코드가 사용하던 헤더)
//      nginx가 설정하지 않으므로
//      - 정상 요청에는 헤더가 없음 → getRemoteAddr() = nginx 컨테이너 IP
//        → 비로그인 사용자 전원이 같은 IP로 잡혀 1시간에 조회수가 1만 증가하는 버그
//      - 클라이언트가 보낸 값을 nginx가 그대로 전달
//        → 값을 바꿔가며 보내면 조회수를 무한히 올릴 수 있는 조작 가능
//
// 전제: 모든 요청이 nginx를 거쳐야 함.
//   백엔드 8080 포트가 외부에 직접 열리면 누구나 X-Real-IP를 넣어 보낼 수 있으므로
//   서버 docker-compose의 포트 매핑은 닫아둘 것 (docs/BEFORE_CHANGE.md "배포 시 주의" 참고)
//
// 로컬 개발 환경(nginx 없음)에서는 헤더가 없으므로 getRemoteAddr()로 대체
public final class ClientIpResolver {

    private static final String REAL_IP_HEADER = "X-Real-IP";

    private ClientIpResolver() {
        // 유틸 클래스 → 인스턴스 생성 방지
    }

    public static String resolve(HttpServletRequest request) {
        String realIp = request.getHeader(REAL_IP_HEADER);
        if (StringUtils.hasText(realIp)) {
            return realIp.trim();
        }
        return request.getRemoteAddr();
    }
}
