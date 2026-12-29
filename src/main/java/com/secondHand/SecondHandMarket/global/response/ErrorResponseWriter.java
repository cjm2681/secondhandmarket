package com.secondHand.SecondHandMarket.global.response;

import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

// 서블릿 필터/Security 핸들러에서 실패 응답을 직접 쓸 때 사용하는 공용 도구 (2-2, N3)
//
// 왜 필요한가:
//   GlobalExceptionHandler(@RestControllerAdvice)는 컨트롤러 안에서 난 예외만 처리함
//   JwtFilter, Spring Security의 인증 실패/권한 없음은 컨트롤러에 도달하기 전에 일어나므로
//   응답을 직접 써야 함 → 이전에는 각자 문자열로 {"message":"..."}를 써서 형식이 달랐고 code도 없었음
//   → 여기서 ApiResponse.fail(ErrorCode)를 JSON으로 직렬화해 모든 실패 응답 형식을 통일
//     { "success": false, "code": "EXPIRED_TOKEN", "message": "만료된 토큰입니다", "data": null }
@Component
public class ErrorResponseWriter {

    // Jackson 3 매퍼 (이 클래스 전용 인스턴스, thread-safe)
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    // HTTP 상태는 ErrorCode에 정의된 값을 그대로 사용
    public void write(HttpServletResponse response, ErrorCode errorCode) throws IOException {
        response.setStatus(errorCode.getHttpStatus().value());
        response.setContentType("application/json");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(jsonMapper.writeValueAsString(ApiResponse.fail(errorCode)));
    }
}
