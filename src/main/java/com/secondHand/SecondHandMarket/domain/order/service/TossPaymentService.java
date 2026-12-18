package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.domain.order.dto.TossCancelResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossConfirmResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossLookupResult;
import com.secondHand.SecondHandMarket.domain.order.dto.TossPaymentInfo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

// 토스페이먼츠 API 호출 전담 (HTTP 통신 + 응답 파싱만 담당, 주문 상태 판단은 하지 않음)
//
// 예외를 던지지 않고 "결과 객체"를 반환하는 이유:
//   토스 응답은 성공/실패 두 가지로 나눌 수 없음
//   - 4xx인데 실제로는 결제 성공 (ALREADY_PROCESSED_PAYMENT)
//   - 200인데 아직 결제 완료 아님 (가상계좌 WAITING_FOR_DEPOSIT)
//   - 응답을 못 받음 (타임아웃) → 승인 여부 알 수 없음
//   → 판단은 호출하는 쪽(PaymentResultHandler)이 토스 조회 결과까지 보고 결정
@Service
@Slf4j
public class TossPaymentService {

    private static final String TOSS_API_BASE_URL = "https://api.tosspayments.com/v1/payments";

    // 타임아웃 설정
    //   CONNECT_TIMEOUT: 토스 서버와 TCP 연결을 맺을 때까지 기다리는 최대 시간
    //   REQUEST_TIMEOUT: 요청을 보낸 뒤 응답을 받을 때까지 기다리는 최대 시간
    //                    (결제 승인은 카드사 통신이 포함되어 수 초가 걸릴 수 있으므로 여유 있게 30초)
    // 타임아웃이 나면 결제 결과를 알 수 없는 상태 → 주문은 CONFIRMING으로 남고
    // PaymentSyncScheduler / 웹훅이 토스 조회로 실제 결과를 복구함
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    // HttpClient는 내부에 커넥션 풀/스레드를 가지는 무거운 객체이고 thread-safe → 한 번 만들어 재사용
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    // 토스 응답 JSON 파싱용 Jackson 3 매퍼 (이 클래스 전용 인스턴스)
    // 스프링 빈(RedisConfig의 Jackson2 ObjectMapper 등)을 주입받지 않는 이유:
    //   그 빈은 그룹 3에서 정리(삭제) 예정 → 의존하면 정리 시 서버가 뜨지 않을 수 있음
    //   JsonMapper는 thread-safe → 필드 하나로 공유
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    // 토스 Basic 인증 헤더 값 ("Basic " + Base64(secretKey + ":"))
    private final String authorizationHeader;

    // @Value 생성자 주입: 시크릿 키는 환경변수 TOSS_SECRET_KEY로 관리 → 코드에 노출 방지
    public TossPaymentService(@Value("${TOSS_SECRET_KEY}") String secretKey) {
        // 토스는 비밀번호 없이 secretKey만 사용 → "secretKey:" 형태를 Base64 인코딩
        String encodedKey = Base64.getEncoder()
                .encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        this.authorizationHeader = "Basic " + encodedKey;
    }

    // 토스 결제 최종 승인 요청 (POST /v1/payments/confirm)
    // 이 요청이 성공하면 실제 돈이 빠져나감 → 호출 전에 금액 검증 필수
    //
    // amount는 클라이언트가 보낸 값이 아니라 DB에 저장된 totalPrice를 넘겨야 함 (OrderService에서 보장)
    public TossConfirmResult confirm(String paymentKey, String orderId, long amount) {
        // Jackson으로 요청 본문 생성 → paymentKey 등에 따옴표 같은 특수문자가 있어도 JSON이 깨지지 않음
        // (이전에는 문자열 포맷팅으로 만들어 이스케이프가 안 됐음)
        String requestBody = jsonMapper.createObjectNode()
                .put("paymentKey", paymentKey)
                .put("orderId", orderId)
                .put("amount", amount)
                .toString();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(TOSS_API_BASE_URL + "/confirm"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", authorizationHeader)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = jsonMapper.readTree(response.body());

            if (response.statusCode() == 200) {
                TossPaymentInfo payment = TossPaymentInfo.from(body);
                log.info("[토스 승인] 응답 200 - orderId: {}, status: {}", orderId, payment.status());
                return TossConfirmResult.approved(payment);
            }

            // 오류 응답: { "code": "REJECT_CARD_PAYMENT", "message": "..." }
            // 응답 본문 전체는 로그에 남기지 않음 (결제 정보가 포함될 수 있음) → code/message만 기록
            String code = body.path("code").asString(null);
            log.warn("[토스 승인] 오류 응답 - orderId: {}, http: {}, code: {}, message: {}",
                    orderId, response.statusCode(), code, body.path("message").asString(null));
            return TossConfirmResult.rejected(response.statusCode(), code);

        } catch (InterruptedException e) {
            // 스레드 인터럽트 상태를 복원해야 상위 코드(스레드 풀 등)가 인터럽트를 인지할 수 있음
            Thread.currentThread().interrupt();
            log.error("[토스 승인] 요청 중단 - orderId: {}", orderId);
            return TossConfirmResult.noResponse();
        } catch (Exception e) {
            // 타임아웃(HttpTimeoutException), 네트워크 오류, 응답 파싱 실패 등
            // → 토스에서 승인이 됐는지 알 수 없음 → 호출하는 쪽이 조회로 확인
            log.error("[토스 승인] 응답 수신 실패 - orderId: {}, error: {}", orderId, e.toString());
            return TossConfirmResult.noResponse();
        }
    }

    // 토스 결제 전액 취소 (POST /v1/payments/{paymentKey}/cancel) — PAID 주문 환불
    //
    // idempotencyKey: Idempotency-Key 헤더 값 (주문의 cancelIdempotencyKey — 취소 시도마다 새로 생성)
    //   같은 키로 다시 요청하면 토스는 실제로 다시 취소하지 않고 첫 응답을 돌려줌 → 이중 취소 방지
    //   첫 요청이 아직 처리 중이면 409 IDEMPOTENT_REQUEST_PROCESSING
    //
    // 반환: APPROVED(200) / REJECTED(확실한 4xx) / UNCERTAIN(무응답·5xx·409 처리 중)
    //   판단(완료/복구/보류)은 PaymentResultHandler가 토스 조회까지 보고 결정
    public TossCancelResult cancel(String paymentKey, String cancelReason, String idempotencyKey) {
        String requestBody = jsonMapper.createObjectNode()
                .put("cancelReason", cancelReason)   // cancelAmount 생략 = 전액 취소
                .toString();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(TOSS_API_BASE_URL + "/"
                        + URLEncoder.encode(paymentKey, StandardCharsets.UTF_8) + "/cancel"))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", authorizationHeader)
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", idempotencyKey)
                .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = jsonMapper.readTree(response.body());
            int http = response.statusCode();

            if (http == 200) {
                TossPaymentInfo payment = TossPaymentInfo.from(body);
                log.info("[토스 취소] 응답 200 - orderId: {}, status: {}", payment.orderId(), payment.status());
                return TossCancelResult.approved(payment);
            }

            String code = body.path("code").asString(null);
            log.warn("[토스 취소] 오류 응답 - http: {}, code: {}, message: {}",
                    http, code, body.path("message").asString(null));

            return classifyCancelError(http, code);

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[토스 취소] 요청 중단 - paymentKey 앞 10자: {}", abbreviate(paymentKey));
            return TossCancelResult.uncertain(0, null);
        } catch (Exception e) {
            // 타임아웃/네트워크 오류 → 토스가 취소를 처리했는지 알 수 없음
            log.error("[토스 취소] 응답 수신 실패 - paymentKey 앞 10자: {}, error: {}", abbreviate(paymentKey), e.toString());
            return TossCancelResult.uncertain(0, null);
        }
    }

    // 취소 API 오류 응답 분류 (단위 테스트를 위해 static으로 분리)
    //   5xx                                → UNCERTAIN: 토스 내부 오류, 취소가 됐는지 알 수 없음
    //   409 IDEMPOTENT_REQUEST_PROCESSING  → UNCERTAIN: 같은 멱등키의 첫 요청이 아직 처리 중
    //   그 외 4xx                           → REJECTED : 토스가 확실히 거절
    //                                        (400 ALREADY_CANCELED_PAYMENT 포함 — 조회로 최종 확인하면 CANCELED)
    static TossCancelResult classifyCancelError(int http, String code) {
        if (http >= 500 || (http == 409 && "IDEMPOTENT_REQUEST_PROCESSING".equals(code))) {
            return TossCancelResult.uncertain(http, code);
        }
        return TossCancelResult.rejected(http, code);
    }

    // 로그에 결제키 전체를 남기지 않기 위한 축약
    private static String abbreviate(String value) {
        return value == null ? null : value.substring(0, Math.min(10, value.length()));
    }

    // 토스 결제 조회 (GET /v1/payments/orders/{orderId})
    // 사용처: 승인 실패 후 실제 상태 확인, 웹훅 수신 시 재확인, CONFIRMING 복구 배치
    //
    // 웹훅 payload를 믿지 않고 이 조회 결과만 믿는 이유:
    //   웹훅 엔드포인트는 인증 없이 열려 있어 누구나 "DONE"이라고 보낼 수 있음
    //   GET 조회는 우리 시크릿 키로 토스 서버에 직접 묻는 것이므로 위조 불가
    public TossLookupResult getPayment(String tossOrderId) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(TOSS_API_BASE_URL + "/orders/"
                        + URLEncoder.encode(tossOrderId, StandardCharsets.UTF_8)))
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", authorizationHeader)
                .GET()
                .build();

        try {
            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode body = jsonMapper.readTree(response.body());

            if (response.statusCode() == 200) {
                return TossLookupResult.found(TossPaymentInfo.from(body));
            }

            String code = body.path("code").asString(null);

            // 404 NOT_FOUND_PAYMENT: 토스에 이 주문번호의 결제가 없음 (실측 확인)
            // ※ 같은 404라도 NOT_FOUND_PAYMENT_SESSION(세션 만료)은 의미가 달라 판단 보류(UNAVAILABLE)
            if (response.statusCode() == 404 && "NOT_FOUND_PAYMENT".equals(code)) {
                return TossLookupResult.notFound();
            }

            log.warn("[토스 조회] 오류 응답 - orderId: {}, http: {}, code: {}",
                    tossOrderId, response.statusCode(), code);
            return TossLookupResult.unavailable();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("[토스 조회] 요청 중단 - orderId: {}", tossOrderId);
            return TossLookupResult.unavailable();
        } catch (Exception e) {
            log.error("[토스 조회] 실패 - orderId: {}, error: {}", tossOrderId, e.toString());
            return TossLookupResult.unavailable();
        }
    }
}
