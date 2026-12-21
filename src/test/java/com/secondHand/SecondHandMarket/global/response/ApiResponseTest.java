package com.secondHand.SecondHandMarket.global.response;

import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

// ApiResponse JSON 형식 테스트 (2-13: 실패 응답에 code 추가)
// 실제 API 응답과 같은 Jackson 3으로 직렬화해서 확인
class ApiResponseTest {

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test
    void 실패_응답에는_ErrorCode_이름이_code로_담긴다() {
        JsonNode json = jsonMapper.valueToTree(ApiResponse.fail(ErrorCode.PAYMENT_IN_PROGRESS));

        assertThat(json.path("success").asBoolean()).isFalse();
        assertThat(json.path("code").asString()).isEqualTo("PAYMENT_IN_PROGRESS");
        assertThat(json.path("message").asString()).isEqualTo(ErrorCode.PAYMENT_IN_PROGRESS.getMessage());
    }

    @Test
    void 메시지를_직접_지정해도_code는_유지된다() {
        JsonNode json = jsonMapper.valueToTree(ApiResponse.fail(ErrorCode.INVALID_INPUT, "이메일 형식이 아닙니다"));

        assertThat(json.path("code").asString()).isEqualTo("INVALID_INPUT");
        assertThat(json.path("message").asString()).isEqualTo("이메일 형식이 아닙니다");
    }

    @Test
    void 성공_응답에는_code_필드가_아예_없다_기존_형식_유지() {
        JsonNode json = jsonMapper.valueToTree(ApiResponse.ok("주문 완료", "data"));

        assertThat(json.has("code")).isFalse();
        assertThat(json.path("success").asBoolean()).isTrue();
    }

    @Test
    void 처리중_응답은_409라서_프론트_axios가_성공으로_오인하지_않는다() {
        // 202(2xx)였다면 프론트가 "결제 완료" alert를 띄우는 문제가 있었음
        assertThat(ErrorCode.PAYMENT_IN_PROGRESS.getHttpStatus().value()).isEqualTo(409);
    }
}
