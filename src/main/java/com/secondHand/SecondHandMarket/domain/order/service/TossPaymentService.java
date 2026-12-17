package com.secondHand.SecondHandMarket.domain.order.service;

import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

@Service
@Slf4j
public class TossPaymentService {

    private static final String TOSS_API_BASE_URL = "https://api.tosspayments.com/v1/payments";

    // 타임아웃 설정
    //   CONNECT_TIMEOUT: 토스 서버와 TCP 연결을 맺을 때까지 기다리는 최대 시간
    //   REQUEST_TIMEOUT: 요청을 보낸 뒤 응답을 받을 때까지 기다리는 최대 시간
    //                    (결제 승인은 카드사 통신이 포함되어 수 초가 걸릴 수 있으므로 여유 있게 30초)
    // 이전에는 타임아웃이 없어서, 토스 응답이 지연되면 요청 스레드가 무한정 대기할 수 있었음
    // 타임아웃이 나면 결제 결과를 알 수 없는 상태 → 주문은 CONFIRMING으로 남고
    // PaymentSyncScheduler / 웹훅이 토스 조회로 실제 결과를 복구함
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    // HttpClient를 필드로 한 번만 생성해서 재사용
    //   이전에는 호출할 때마다 HttpClient.newHttpClient()로 새로 만들었음
    //   HttpClient는 내부에 커넥션 풀/스레드를 가지는 무거운 객체이고 thread-safe → 공유가 권장 방식
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(CONNECT_TIMEOUT)
            .build();

    // 토스 Basic 인증 헤더 값 ("Basic " + Base64(secretKey + ":"))
    // 생성자에서 한 번만 계산해서 재사용 (이전에는 메서드마다 같은 계산 코드가 중복되어 있었음)
    private final String authorizationHeader;

    // @Value 생성자 주입: 시크릿 키는 환경변수 TOSS_SECRET_KEY로 관리 → 코드에 노출 방지
    public TossPaymentService(@Value("${TOSS_SECRET_KEY}") String secretKey) {
        // 토스페이먼츠 Basic Auth 인증 방식
        // HTTP Basic Authentication: Base64(username:password) 형태
        // 토스는 비밀번호 없이 secretKey만 사용 → secretKey + ":" 뒤에 콜론만 붙임
        // getBytes(UTF-8): 어떤 OS 환경에서도 동일한 바이트 배열 보장 (기본값은 JVM에 따라 다름)
        String encodedKey = Base64.getEncoder()
                .encodeToString((secretKey + ":").getBytes(StandardCharsets.UTF_8));
        this.authorizationHeader = "Basic " + encodedKey;
    }

    // 토스 결제 최종 승인 요청
    // 이 메서드가 성공하면 실제 돈이 빠져나감 → 이전에 금액 위변조 검증 필수
    public void confirm(String paymentKey, String orderId, Long amount) {
        try {
            // Java 15+ Text Block: 여러 줄 문자열을 가독성 있게 작성
            // .formatted(): String.format()의 인스턴스 메서드 버전
            String requestBody = """
                {
                    "paymentKey": "%s",
                    "orderId": "%s",
                    "amount": %d
                }
                """.formatted(paymentKey, orderId, amount);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(TOSS_API_BASE_URL + "/confirm"))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", authorizationHeader)     // Basic Auth 헤더
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody))
                    .build();

            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString());

            // 토스 응답 200이 아니면 결제 실패 (400: 잘못된 요청, 500: 토스 서버 오류 등)
            if (response.statusCode() != 200) {
                log.error("토스 결제 승인 실패: {}", response.body());
                throw new CustomException(ErrorCode.PAYMENT_CONFIRM_FAILED);
            }

            log.info("토스 결제 승인 성공 - paymentKey: {}", paymentKey);

        } catch (CustomException e) {
            throw e;    // CustomException은 그대로 재던짐 (다른 예외로 감싸지 않기 위해)
        } catch (InterruptedException e) {
            // 스레드 인터럽트 상태를 복원해야 상위 코드(스레드 풀 등)가 인터럽트를 인지할 수 있음
            Thread.currentThread().interrupt();
            log.error("토스 결제 요청 중단: {}", e.getMessage());
            throw new CustomException(ErrorCode.PAYMENT_CONFIRM_FAILED);
        } catch (Exception e) {
            // IOException (네트워크 오류), HttpTimeoutException (타임아웃) 등 → 동일하게 결제 실패 처리
            log.error("토스 결제 요청 오류: {}", e.getMessage());
            throw new CustomException(ErrorCode.PAYMENT_CONFIRM_FAILED);
        }
    }

    // 토스 결제 상태 조회 (tossOrderId 기준)
    // 반환: "DONE", "ABORTED", "EXPIRED" 등 토스 결제 상태 / 조회 실패 시 "UNKNOWN"
    // TODO(1-B): 문자열 파싱 → Jackson 파싱 + paymentKey/금액 함께 반환(TossPaymentInfo)으로 교체 예정
    public String getPaymentStatus(String tossOrderId) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(TOSS_API_BASE_URL + "/orders/" + tossOrderId))
                    .timeout(REQUEST_TIMEOUT)
                    .header("Authorization", authorizationHeader)
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request,
                    HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 200) {
                // JSON에서 status 필드 파싱
                String body = response.body();
                int start = body.indexOf("\"status\":\"") + 10;
                int end = body.indexOf("\"", start);
                return body.substring(start, end);
            }

            return "UNKNOWN";

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("토스 결제 상태 조회 중단: {}", e.getMessage());
            return "UNKNOWN";
        } catch (Exception e) {
            log.error("토스 결제 상태 조회 실패: {}", e.getMessage());
            return "UNKNOWN";
        }
    }

}
