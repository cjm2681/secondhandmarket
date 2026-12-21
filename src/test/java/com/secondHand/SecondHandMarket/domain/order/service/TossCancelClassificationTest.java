package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.domain.order.dto.TossCancelResult.Type;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

// 토스 취소 API 오류 응답 분류 테스트
//   REJECTED(확실한 거절)일 때만 조회 DONE → PAID 복구가 허용되므로, 분류가 틀리면 "환불됐는데 PAID" 사고로 이어짐
class TossCancelClassificationTest {

    @Test
    void 이미_취소됨_400은_확실한_거절로_분류_조회하면_CANCELED라_완료처리됨() {
        assertThat(TossPaymentService.classifyCancelError(400, "ALREADY_CANCELED_PAYMENT").type())
                .isEqualTo(Type.REJECTED);
    }

    @Test
    void 일반_4xx는_확실한_거절() {
        assertThat(TossPaymentService.classifyCancelError(403, "FORBIDDEN_REQUEST").type()).isEqualTo(Type.REJECTED);
        assertThat(TossPaymentService.classifyCancelError(404, "NOT_FOUND_PAYMENT").type()).isEqualTo(Type.REJECTED);
    }

    @Test
    void 멱등키_첫요청_처리중_409는_결과불명() {
        // 토스가 아직 취소를 처리하는 중 → DONE이 보여도 되돌리면 안 됨
        assertThat(TossPaymentService.classifyCancelError(409, "IDEMPOTENT_REQUEST_PROCESSING").type())
                .isEqualTo(Type.UNCERTAIN);
    }

    @Test
    void 다른_409는_확실한_거절() {
        assertThat(TossPaymentService.classifyCancelError(409, "SOMETHING_ELSE").type()).isEqualTo(Type.REJECTED);
    }

    @Test
    void 토스_5xx는_결과불명() {
        assertThat(TossPaymentService.classifyCancelError(500, "FAILED_INTERNAL_SYSTEM_PROCESSING").type())
                .isEqualTo(Type.UNCERTAIN);
        assertThat(TossPaymentService.classifyCancelError(503, null).type()).isEqualTo(Type.UNCERTAIN);
    }
}
