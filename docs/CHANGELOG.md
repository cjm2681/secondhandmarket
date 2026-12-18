# CHANGELOG

코드 수정 이력. 항목마다 **수정한 부분 / 이유 / 결과**를 적는다. 근거가 된 분석은 `docs/BEFORE_CHANGE.md`의 항목 번호로 연결한다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1-A] 2026-12-17 — 결제·포인트 독립 항목 (1-1, 1-13, 1-12, 1-14, 1-15, 1-16)

## 테스트 환경 메모
- 이 작업 셸에는 `DB_USERNAME`, `JWT_SECRET` 등 환경변수가 없다. 그래서 `@SpringBootTest` 2개(contextLoads, 동시성 테스트)는 **수정 전부터** MySQL 인증 실패로 실패하고 있었다(IntelliJ 실행 설정에만 값이 있는 것으로 보임).
- 검증을 위해, 파일은 바꾸지 않고 **실행할 때만 환경변수로** H2 인메모리 DB와 더미 시크릿을 넣어 두 테스트를 따로 돌렸다.
  - 사용한 값: `SPRING_DATASOURCE_URL=jdbc:h2:mem:...;MODE=MySQL`, `SPRING_JPA_PROPERTIES_HIBERNATE_DIALECT=H2Dialect`, 더미 `JWT_SECRET`/`AWS_*`/`TOSS_SECRET_KEY`/`MAIL_*`
  - 컨텍스트가 뜰 때 Spring Data가 `@Query` JPQL 문법을 검증하므로, 새로 추가한 벌크 UPDATE 쿼리도 이 실행으로 검증된다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-1. 레거시 Mock 결제 API 삭제 (`POST /api/orders`)

**수정한 부분**
- `OrderController.create()`를 삭제하고, 그 자리에 삭제 이유를 주석으로 남겼다.
- `OrderService.create()`(Mock 결제: 결제 없이 PAID/SOLD 처리)를 삭제했다.
- `OrderRepository.existsByBuyerIdAndProductId()`를 삭제했다(`create()`에서만 쓰던 메서드).
- `OrderController`의 쓰지 않는 import `org.h2.expression.Variable`도 같이 지웠다. H2는 `runtimeOnly` 의존성이라 컴파일 클래스패스 구성에 따라 빌드가 깨질 수 있는 import였다.

**이유**
- 이 API를 직접 호출하면 **결제 없이 상품이 판매 완료**되고, 이어서 구매 확정 → 판매자 포인트 적립 → 출금 신청까지 가능했다. 실제 돈이 나갈 수 있는 보안 구멍이었다.
- 프론트(`ProductDetailPage.jsx`)에서는 이미 주석 처리되어 쓰이지 않는다.

**결과**
- 주문은 `POST /api/orders/ready` → 토스 결제창 → `POST /api/orders/confirm` 흐름으로만 만들어진다.
- `POST /api/orders`는 이제 매핑이 없다(405/404).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-13. 포인트 내역 API가 엔티티 대신 DTO 반환

**수정한 부분**
- 신규 `domain/point/dto/PointHistoryResponse.java`: `id, amount, type, description, balanceAfter, createdAt`
- `PointService.getMyPointHistory()`: 반환 타입을 `List<PointHistory>`에서 `List<PointHistoryResponse>`로 바꿨다.
- `PointController.getMyPointHistory()`: 응답 타입을 DTO로 바꿨다.

**이유**
- 엔티티를 그대로 JSON으로 만들면 연관된 `User`(비밀번호 해시, 이메일 등)가 노출되거나, Hibernate LAZY 프록시 직렬화 오류(500)가 날 수 있었다.

**결과**
- 응답에는 화면에 필요한 값만 담긴다.
- 프론트 `PointPage.jsx`가 쓰는 필드명(`id, amount, description, balanceAfter, createdAt`)은 그대로라 프론트 수정은 필요 없다.
- 새로 추가된 `type` 필드는 프론트가 무시해도 된다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-12. 조회수 처리 — @Version 충돌 제거, 원자적 증가, 비로그인 IP 식별 버그 수정

**수정한 부분**
- `ProductRepository.increaseViewCount(id)` / `BoardRepository.increaseViewCount(id)` 추가
  - `UPDATE ... SET viewCount = viewCount + 1 WHERE id = :id AND isDeleted = false` (JPQL 벌크 UPDATE)
- `ProductService.getDetail()` / `BoardService.getDetail()`
  1. Redis 중복 체크를 `hasKey()` + `set()` 두 명령에서 **`setIfAbsent(key, "1", 1시간)`** 한 명령으로 바꿨다.
  2. 첫 조회일 때만 벌크 UPDATE를 실행한다.
  3. 엔티티 조회를 **조회수 증가 이후**로 옮겼다. 벌크 UPDATE는 1차 캐시를 거치지 않으므로, 먼저 조회해 두면 증가 전 값이 응답에 담긴다.
- `Product.increaseViewCount()` / `Board.increaseViewCount()` 엔티티 메서드를 삭제했다. 잘못 다시 쓰이지 않도록 이유를 주석으로 남겼다.
- 신규 `global/util/ClientIpResolver.java`
  - 비로그인 사용자 IP를 `X-Real-IP` 헤더로 구한다(없으면 `getRemoteAddr()`).
  - Product/BoardService에 중복되어 있던 IP 추출 코드를 여기로 모았다.
- 상품 조회수 Redis 키 `"VIEW:PRODUCT" + id`에 빠져 있던 콜론을 넣었다 → `"VIEW:PRODUCT:" + id + ":" + viewer`

**이유**
1. **결제 실패 유발**: `product.increaseViewCount()`(Dirty Checking)는 `@Version`도 올린다. 구매자가 결제하는 도중에 다른 사람이 상품을 조회하기만 해도 `createReady`/`confirmPayment`가 커밋할 때 낙관적 락 충돌(`PRODUCT_CONFLICT`)이 났다. 최악의 경우 **토스 승인은 끝났는데 DB 반영만 실패**할 수 있었다.
   - 벌크 UPDATE는 version을 올리지 않는다(Hibernate는 `UPDATE VERSIONED`일 때만 증가시킨다).
2. **조회수 누락**: "읽고 +1 해서 저장" 방식이라 동시에 조회하면 증가분이 사라졌다(lost update).
3. **중복 증가**: `hasKey` → `set` 사이에 같은 사용자의 요청이 동시에 들어오면 둘 다 첫 조회로 판단됐다.
4. **비로그인 IP 식별 버그**: 운영 nginx는 `X-Real-IP`만 설정하고 `X-Forwarded-For`는 설정하지 않는다(Desktop이 서버 nginx.conf에서 확인).
   - 정상 요청에는 `X-Forwarded-For`가 없어서 `getRemoteAddr()` = nginx 컨테이너 IP가 쓰였다. 그래서 **비로그인 사용자 전원이 같은 사람**으로 잡혀 1시간에 조회수가 1만 올랐다.
   - 반대로 `X-Forwarded-For`를 바꿔가며 보내면 **조회수를 무한히 조작**할 수 있었다(nginx가 클라이언트 값을 그대로 넘김).
   - `X-Real-IP`는 nginx가 매번 덮어쓰므로 조작할 수 없다. 서버 설정도 바꿀 필요가 없다.

**결과**
- 조회수가 올라도 상품의 version과 updatedAt은 바뀌지 않는다.
- 비로그인 사용자는 실제 IP별로 1시간에 1회만 집계된다.
- 전제: 모든 요청이 nginx를 거쳐야 한다. 서버 docker-compose의 8080 포트 매핑은 닫는 것을 권장한다(BEFORE_CHANGE "배포 시 주의").
- 키 형식이 바뀌어서, 배포 직후 1시간 동안은 기존 키로 기록된 사용자가 한 번 더 집계될 수 있다(영향 미미).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-14. 포인트 관련 자잘한 오류

**수정한 부분**
- `PointService.rejectWithdrawal()`: 환원 내역 타입을 `PointType.EARN`에서 `PointType.REFUND`로 바꿨다.
- `WithdrawalRequest.amount`: `int`를 `Integer`로 바꾸고 `@NotNull`에 메시지를 붙였다.
- `PointService`: 클래스 단위 `@Transactional(readOnly = true)`를 추가했다(쓰기 메서드는 기존대로 `@Transactional`).
- `PointType.REFUND` 주석을 실제 용도(출금 거절 환원)에 맞게 고쳤다.

**이유**
- 출금 거절 환원이 판매 정산(EARN)과 같은 타입으로 기록되어 정산 집계에 섞였다. 1-18 보정 SQL에서도 이 때문에 `description` 조건으로 걸러야 한다.
- 원시 타입 `int`는 JSON에 값이 없으면 0이 되어 `@NotNull`이 의미가 없었다. `Integer`면 null이 되어 400으로 걸러진다.
- 조회 메서드에 트랜잭션이 없어서 LAZY 로딩이 OSIV에만 의존하고 있었다.

**결과**
- 앞으로 거절 환원은 REFUND로 기록된다. 기존에 EARN으로 기록된 환원 내역은 그대로 남는다(description이 `"출금 거절 - 포인트 환원"`이라 구분할 수 있다).
- 금액 없이 출금을 신청하면 400 "출금 금액을 입력해주세요"가 반환된다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-15. 동작하지 않는 낙관적 락 try/catch 제거

**수정한 부분**
- `OrderService.createReady()`: `product.updateStatus(RESERVED)`를 감싸던 try/catch와 관련 import 2개(`OptimisticLockException`, `ObjectOptimisticLockingFailureException`)를 제거했다. 동작 원리는 주석으로 남겼다.

**이유**
- version 충돌은 `updateStatus()`를 호출할 때가 아니라 트랜잭션 커밋(flush) 때 발생한다. 그래서 catch 블록은 절대 실행되지 않는 코드였다.

**결과**
- 동작은 그대로다. 커밋할 때 생기는 충돌은 기존처럼 `GlobalExceptionHandler.handleOptimisticLock()`이 409 `PRODUCT_CONFLICT`로 바꿔준다.
- `OrderServiceConcurrencyTest`(100명 동시 예약 → 1명만 성공)로 확인했다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-16. 토스 HTTP 클라이언트 — 공용 인스턴스 + 타임아웃

**수정한 부분** (`TossPaymentService`)
- `HttpClient`를 호출할 때마다 만들던 것을 필드 하나로 재사용하도록 바꿨다. 연결 타임아웃은 5초다.
- 요청마다 `timeout(30초)`를 지정했다.
- Basic 인증 헤더는 생성자에서 한 번만 계산한다(`@Value` 생성자 주입). 메서드마다 중복되던 코드를 없앴다.
- `InterruptedException`을 잡으면 스레드 인터럽트 상태를 복원한다(`Thread.currentThread().interrupt()`).
- URL은 `TOSS_API_BASE_URL` 상수 하나로 관리한다.

**이유**
- 타임아웃이 없어서 토스 응답이 지연되면 요청 스레드가 무한정 대기할 수 있었다.
- `HttpClient`는 커넥션 풀을 가진 무거운 객체이고 thread-safe라서 공유하는 것이 권장 방식이다.

**결과**
- 토스가 30초 안에 응답하지 않으면 `PAYMENT_CONFIRM_FAILED`가 반환된다. 이때 주문은 CONFIRMING으로 남고, 배치와 웹훅이 토스 조회로 실제 결과를 복구한다.
- 조회 응답 파싱(문자열 indexOf)은 이번 범위가 아니다. 1-B(1-6)에서 Jackson 파싱 + `TossPaymentInfo`로 바꾸고, 코드에 `TODO(1-B)`로 표시해 두었다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-A 테스트 결과

**추가한 테스트**
- `global/util/ClientIpResolverTest` (4개): X-Real-IP 우선 / X-Forwarded-For 무시 / 헤더가 없거나 공백이면 remoteAddr 사용
- `domain/point/PointServiceTest` (2개): 거절 시 REFUND 기록과 잔액 환원 / 포인트 내역이 DTO로 반환되고 user·password 필드가 없음
- `domain/product/ProductServiceViewCountTest` (3개): 첫 조회 시 "벌크 UPDATE → 조회" 순서와 version 유지 / 재조회 시 증가 없음 / X-Forwarded-For 조작 무시

**실행 결과**
- `./gradlew test`: 16개 중 **단위 테스트 14개 통과**.
  - `@SpringBootTest` 2개는 환경변수가 없어 MySQL 인증에 실패했다(수정 전과 같은 상태).
- 같은 2개를 H2 + 더미 환경변수로 따로 실행: **둘 다 통과**.
  - `contextLoads`: 새 JPQL 쿼리를 포함해 컨텍스트가 정상적으로 떴다.
  - `OrderServiceConcurrencyTest`: 100명 동시 예약 → 1명 성공, 99명 실패(낙관적 락 동작 유지).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## [1-A 후속] 2026-12-17 — 실제 MySQL로 재검증 + 동시성 테스트를 반복 실행 가능하게 수정

**배경**
- Windows 사용자 환경변수(`DB_USERNAME`, `JWT_SECRET`, `TOSS_SECRET_KEY` 등)를 등록한 뒤, 실제 MySQL(3307)과 Redis(6379)로 전체 테스트를 다시 실행했다.
  - 토스 키가 테스트 키(`test_sk_`로 시작)인지는 접두사만 확인했다. 값은 출력하지 않았다.

**1차 실행 결과**: 16개 중 15개 통과, 1개 실패
- `contextLoads`가 **실제 MySQL에서 통과**했다. 1-A의 JPQL 벌크 UPDATE 쿼리가 운영과 같은 DB에서도 정상 동작한다.
- `OrderServiceConcurrencyTest`가 `Duplicate entry 'seller@test.com'`으로 실패했다. **이번 수정과는 무관한 기존 테스트 결함**이다.
  - 이 테스트는 고정 이메일(`seller@test.com`, `buyer1~100@test.com`)로 회원을 저장하고 정리하지 않는다. 그래서 이전 실행 데이터가 로컬 DB에 남아, 두 번째 실행부터는 항상 실패했다.

**수정한 부분** (`src/test/.../domain/order/OrderServiceConcurrencyTest.java`)
- 실행마다 고유한 접미사(`runId`, UUID 8자리)를 이메일과 닉네임에 붙인다.
- `@AfterEach`에서 이 테스트가 만든 데이터만 FK 순서대로 삭제한다(`JdbcTemplate`).
  - 순서: payment → orders → product_image → product → users
- `ExecutorService.shutdown()`을 추가해 테스트 JVM에 스레드가 남지 않게 했다.
- 사용하지 않는 `OrderRepository` 주입을 제거했다.

**결과**
- `./gradlew test`: **16개 전부 통과**(단위 14개 + `@SpringBootTest` 2개, 실제 MySQL·Redis 사용).
- 동시성 테스트: 100명 동시 예약 → 1명 성공, 99명 실패.
- 동시성 테스트만 한 번 더 실행(`--rerun-tasks`)해도 통과했다. 이제 반복 실행할 수 있다.
- 참고: 수정 전 실행에서 남은 `seller@test.com`, `buyer1~100@test.com` 회원과 상품·주문 데이터는 로컬 DB에 그대로 있다. 사용자 DB라서 임의로 지우지 않았다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1-B] 2026-12-18 — 결제 승인 흐름 (2-13, 1-3, 1-5, 1-6, 1-2, 1-4, 1-17 CONFIRMING 쪽)

## 사전 실측 (토스 테스트 키 + 공식 문서)
- 결제창을 거치지 않은 주문을 조회·승인·취소하면 셋 다 `404 NOT_FOUND_PAYMENT`가 왔다(curl로 직접 확인).
- 공식 문서로 확인한 것
  - 결제 상태값과 의미: 인증 후 10분 안에 승인하지 않으면 `IN_PROGRESS → EXPIRED`
  - `400 ALREADY_PROCESSED_PAYMENT`(이미 처리된 결제), `400 ALREADY_CANCELED_PAYMENT`(이미 취소된 결제)
  - 멱등키: 같은 키로 재요청하면 첫 응답을 그대로 돌려주고, 키는 15일 동안 유효
- 위 결과로 판단 규칙 표를 확정했다(BEFORE_CHANGE.md 1-4 "[실측 2026-12-18]"). Desktop 크로스체크(개정6)도 반영했다.
- 결제창 인증이 필요한 경우(IN_PROGRESS, 이중 승인/이중 취소)는 curl로 재현할 수 없다. 공식 문서를 근거로 구현했고, E2E로 확인할 예정이다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 2-13. 실패 응답에 `code` 필드 추가

**수정한 부분**
- `ApiResponse`: `code` 필드를 추가했다(`@JsonInclude(NON_NULL)`). `fail(ErrorCode)`와 `fail(ErrorCode, message)`를 추가하고, 기존 `fail(String)`은 제거했다.
- `GlobalExceptionHandler`: CustomException, @Valid 실패, 낙관적 락 핸들러가 모두 `code`를 담도록 했다. @Valid 실패는 code `INVALID_INPUT`, message는 필드 오류 문구다.
- `ErrorCode`: `INVALID_INPUT`(400), `ORDER_INVALID_STATUS`(400), `PAYMENT_IN_PROGRESS`(409)를 추가했다.

**이유**
- 프론트가 에러 종류를 구분할 근거가 한국어 메시지 문자열밖에 없었다. 특히 결제의 "확실한 실패"와 "처리 중"을 구분할 수 없었다.
- "처리 중"을 409로 정한 이유: 2xx(202)로 보내면 axios가 성공으로 처리해서 프론트가 "결제가 완료되었습니다!"를 띄운다. 409면 지금 프론트의 catch → `/payment/pending` 흐름이 그대로 맞게 동작하므로, 백엔드만 먼저 배포해도 안전하다.

**결과**
- 실패 응답 예: `{"success":false,"code":"PAYMENT_IN_PROGRESS","message":"...","data":null}`
- 성공 응답에는 `code`가 없다(기존 형식 그대로).
- `JwtFilter`의 직접 응답과 그룹 2에서 추가할 예외 핸들러에도 `code`를 넣을 예정이다(그룹 2).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-3 / 1-4 / 1-5 / 1-6. 결제 승인 흐름 재구성

**수정한 부분**
- `OrderService.confirmPayment()`: `@Transactional(propagation = NOT_SUPPORTED)`로 바꿨다. 흐름은 다음과 같다.
  1. `OrderStatusUpdater.startConfirming()` [짧은 트랜잭션]
     - 본인 주문 / 금액(DB `totalPrice` 기준) / 상태를 검증한다.
     - 조건부 UPDATE로 READY → CONFIRMING 전환한다.
  2. `TossPaymentService.confirm()` [트랜잭션 없음]
     - 금액은 클라이언트 값이 아니라 **DB `totalPrice`**를 보낸다.
  3. 결과 판단
     - 승인 응답 200 → `PaymentResultHandler.applyPaymentInfo()`(status·금액 확인)
     - 오류 응답 / 응답 없음 → `resolveByLookup()`(토스 조회 후 판단)
  4. `OrderStatusUpdater.completePayment()` / `failPayment()` [짧은 트랜잭션, 조건부 UPDATE]
  - 응답: 성공 200 / 실패 확정 400 `PAYMENT_CONFIRM_FAILED` / 보류 409 `PAYMENT_IN_PROGRESS`
- 신규 `PaymentResultHandler`: 판단 규칙 표를 그대로 구현했다.
  - 사용자 요청·웹훅·배치가 이 판단 로직 하나를 공유한다.
  - 404는 `failIfNotFound`가 true(배치)일 때만 실패로 처리한다.
- `OrderStatusUpdater` 재작성: 상태 전이 메서드 `startConfirming`, `completePayment`, `failPayment`를 두었다.
  - 모두 REQUIRES_NEW이고 `OrderRepository.updateStatusIf()` 조건부 UPDATE를 쓴다.
  - 0건 갱신이면 다른 경로가 이미 처리한 것이므로 결제·상품을 건드리지 않는다.
  - 조회용 메서드도 추가했다: `currentStatus`, `findConfirmingBefore`, `findConfirming`, `buildResponse`
- `OrderRepository.updateStatusIf(id, from, to, now)` 추가
  - `UPDATE ... SET status = :to, updatedAt = :now WHERE id = :id AND status = :from`
  - `@Modifying(clearAutomatically = true, flushAutomatically = true)`
  - `now`는 Java `LocalDateTime.now()`로 넘긴다(`@LastModifiedDate`와 기준 통일).
- `OrderRepository`: `findByStatus`(fetch join, 배치 전용)를 `findByStatusAndUpdatedAtBefore`로 교체했다.
- `TossPaymentService` 재작성
  - `confirm()`은 `TossConfirmResult`(APPROVED / REJECTED / NO_RESPONSE)를 반환한다.
  - `getPayment()`는 `TossLookupResult`(FOUND / NOT_FOUND / UNAVAILABLE)를 반환한다. 404 중에서도 `NOT_FOUND_PAYMENT` 코드일 때만 NOT_FOUND로 본다.
  - JSON은 자체 생성한 **Jackson 3 `JsonMapper`**로 파싱하고 생성한다. 문자열 `indexOf` 파싱과 문자열 포맷팅 요청 본문을 없앴다.
  - 오류 시 로그에는 code/message만 남긴다(응답 본문 전체는 남기지 않음).
- 신규 DTO
  - `TossPaymentInfo`(status, paymentKey, totalAmount, orderId)
  - `TossConfirmResult`, `TossLookupResult`
  - `PaymentTarget`(트랜잭션 밖으로 전달하는 주문 스냅샷)
- `Payment.fail()`(→ CANCELLED)을 추가하고, 쓰이지 않던 `Payment.paid()`를 제거했다.
- `Orders.paid()` / `confirming()`을 제거했다. 상태 전이는 조건부 UPDATE로만 한다는 주석을 남겼다. 쓰지 않던 import `org.hibernate.query.Order`도 제거했다.
- 계획 변경: 1-5에서 계획한 "`Orders.failPayment()` 엔티티 메서드" 대신, 결제 실패 처리를 **`OrderStatusUpdater.failPayment()` 하나**로 모았다. 조건부 UPDATE가 필요해서(공통 원칙 2·개정6) 엔티티 메서드로는 구현할 수 없었다.

**이유**
- 1-3: 상태를 PAID인지만 확인해서, 취소된 주문에도 토스 승인과 SOLD 처리가 진행됐다(이중 판매).
- 1-4: 토스 승인이 실패해도 되돌리는 코드가 없었다. 또 4xx를 실패로 단정하면 `ALREADY_PROCESSED_PAYMENT`(실제로는 성공)를 취소하는 함정이 있었다.
- 1-5: `Orders.cancel()`이 CONFIRMING을 허용하지 않아서 웹훅·배치의 실패 복구가 **한 번도 동작하지 않았다**.
- 1-6: 배치가 DONE을 복구할 때 `payment.confirm(payment.getPaymentKey())`로 **빈 paymentKey**를 저장했다. 이렇게 복구된 주문은 환불할 수 없었다.
- 승인 응답이 200이어도 가상계좌는 `WAITING_FOR_DEPOSIT`(입금 전)이다. "200이면 성공"이면 입금 없이 SOLD가 된다(Desktop 개정6).
- 토스 호출(최대 30초) 동안 DB 트랜잭션을 잡고 있었다.

**결과**
- 결제 결과는 "토스가 실제로 확정한 상태"로만 결정된다. 판단할 수 없으면 CONFIRMING으로 두고 웹훅·배치가 확정한다.
- 사용자 요청·웹훅·배치가 동시에 같은 주문을 처리해도 한 곳만 전이에 성공한다. 주문·결제·상품 상태가 어긋나지 않는다(통합 테스트로 확인).
- 알려진 동작: 결제가 `IN_PROGRESS`로 남으면 사용자는 409를 받는다. 토스가 10분 뒤 EXPIRED로 바꾸면 배치가 취소하고, 사용자는 다시 구매하면 된다(돈은 빠지지 않음).
- 프론트 영향: 승인 실패 응답이 400 `PAYMENT_CONFIRM_FAILED`이거나 409 `PAYMENT_IN_PROGRESS`다. 지금 프론트는 둘 다 pending 페이지로 보낸다(기존과 동일). 실패를 구분하는 처리는 프론트 후속 작업이다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-2. 웹훅 — payload를 믿지 않고 토스 조회로 처리

**수정한 부분** (`WebhookController`)
- 컨트롤러의 `@Transactional`과 비즈니스 로직을 제거했다. `PaymentResultHandler.handleWebhook(tossOrderId)`에 위임한다.
- 처리 대상은 CONFIRMING 주문뿐이다. payload의 `status`는 쓰지 않고, 토스 조회 결과로만 판단한다(404는 보류).
- 본문·data·orderId가 null이면 무시한다. 어떤 예외가 나도 로그만 남기고 **항상 200**을 반환한다.

**이유**
- 인증 없는 엔드포인트라 누구나 `"status":"DONE"`을 보내 결제 없이 PAID를 만들 수 있었다.
- `data`가 null이면 NPE(500)가 났다. ABORTED 처리 중 예외(500)가 나면 토스가 재전송을 반복했다.

**결과**
- 위조 웹훅으로 상태를 바꿀 수 없다.
- 웹훅 처리가 실패해도 5분 주기 배치가 복구한다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-17 (CONFIRMING 쪽). 복구 배치를 건별 트랜잭션으로 분리

**수정한 부분** (`PaymentSyncScheduler.syncConfirmingOrders`)
- 메서드의 `@Transactional`을 제거했다.
- `OrderStatusUpdater.findConfirmingBefore(now - 2분)`로 대상 스냅샷만 조회한 뒤, 건마다 `resolveByLookup(target, true)`를 호출한다. 각 DB 변경은 독립 트랜잭션이다.
- CONFIRMING이 된 지 **2분이 지난** 주문만 점검한다(`updatedAt` 기준). 사용자 요청이 토스 응답을 기다리는 중(최대 30초)인 주문에 끼어들지 않기 위해서다.
- `autoConfirmOrders`(자동 확정)는 1-D 범위라 그대로 두었다.

**이유**
- 메서드 전체를 묶은 트랜잭션은 토스 호출 동안 커넥션을 붙잡았다. 또 한 건에서 JPA 예외가 나면 rollback-only가 되어 정상 처리된 건까지 롤백됐다.

**결과**
- 한 건이 실패해도 다른 건은 각자 커밋된다. 토스 호출 중에는 DB 트랜잭션을 잡지 않는다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-B 테스트 결과

**추가·수정한 테스트**
- `OrderStatusUpdaterTest` (10개): 금액 위변조 / 타인 주문 / 취소 주문 승인 거부 / CONFIRMING 중복 요청 409 / PAID면 토스 미호출 / READY 전환 시 updatedAt 전달 / 경쟁에서 졌을 때 409 / 완료 시 토스 paymentKey 저장·SOLD / 0건 갱신 시 무변경 / 실패 시 CANCELLED·SALE
- `PaymentResultHandlerTest` (13개): 판단 규칙 표의 각 행
  - DONE 금액 일치·불일치·주문번호 불일치 / ABORTED·EXPIRED·CANCELED / IN_PROGRESS / WAITING_FOR_DEPOSIT·PARTIAL_CANCELED 보류 / 404 사용자·배치 / 조회 실패 / 전이에서 졌을 때 / 웹훅 3종
- `OrderConfirmPaymentTest` (6개): 실제 판단 로직을 연결한 승인 흐름
  - **`ALREADY_PROCESSED_PAYMENT`여도 조회가 DONE이면 취소하지 않음**
  - 200 + 가상계좌 입금대기 → 409, 결제 완료 아님
  - 토스에 DB 금액 전송 / 거절 + ABORTED → 400 / 응답 없음 + 404 → 409(취소 안 함) / 이미 PAID면 토스 미호출
- `ApiResponseTest` (4개): 실패 응답 `code` / 성공 응답에 code 없음 / 처리 중은 409
- `OrderStatusTransitionIntegrationTest` (3개, **실제 MySQL**)
  - **결제 완료와 결제 실패가 동시에 와도 한쪽만 이기고 주문·결제·상품 상태가 일관됨**
  - 조건부 UPDATE가 updatedAt을 갱신함
  - 이미 PAID인 주문에 늦은 실패 처리 → 무변경
- `OrderServiceTest`: 금액 위변조 테스트를 `OrderStatusUpdaterTest`로 옮겼다(검증 위치가 바뀜).

**실행 결과**
- 첫 실행에서는 MySQL·Redis가 꺼져 있어 `@SpringBootTest` 5개가 `Connection refused`로 실패했다(Docker Desktop 미실행). 단위 테스트 46개는 통과했다.
  - 이때 테스트 1개가 Mockito 불필요 스텁 경고로 실패했다. 테스트 코드 실수였고, `lenient()`로 고쳤다.
- Docker 재기동 후 `./gradlew test`: **51개 전부 통과**(실제 MySQL·Redis).
- 동시 전이 통합 테스트를 `--rerun-tasks`로 3번 더 반복해도 모두 통과했다(우연히 통과한 것이 아님을 확인).

**남은 확인 (E2E, 로컬 결제창 필요)**
- ① 정상 결제 후 조회 API가 `DONE`인지(404 규칙의 전제)
- ② 실패 카드
- ③ 이중 승인 curl → `ALREADY_PROCESSED_PAYMENT`
- ④ 이중 취소 curl → `ALREADY_CANCELED_PAYMENT`와 멱등키 동작
- ⑤ IN_PROGRESS → 10분 뒤 EXPIRED

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## [1-B E2E] 2026-12-18 — 실제 테스트 결제로 확인

**① 정상 결제** (사용자가 로컬 프론트 결제창에서 테스트 결제, 주문 id 70, 1,112원, 결제수단 "간편결제")
- 서버 로그: `[토스 승인] 응답 200 - status: DONE` → `[결제 완료] orderId: 70`
- 토스 조회 `GET /v1/payments/orders/ORDER-24093839-1797595585047` → **200, status `DONE`, totalAmount 1112**
  - **우리 tossOrderId로 조회하면 실제 결제가 정상으로 잡힌다** → "404 = 결제 없음" 규칙의 전제(형식 버그 없음)가 확인됐다.
- DB 확인(`docker exec mysql`)
  - orders: `PAID`, updated_at = 승인 시각(조건부 UPDATE가 updatedAt 갱신)
  - payment: `PAID`, paymentKey 저장됨(24자), paid_at 기록
  - product: `SOLD`

**③ 이중 승인** (위 결제의 실제 paymentKey/orderId/amount로 confirm을 curl로 한 번 더 호출)
- → **400 `ALREADY_PROCESSED_PAYMENT`**
- 문서 내용이 실측으로 확인됐다. 이 응답을 실패로 처리하면 안 되며, 지금 코드는 토스 조회(DONE)로 성공 처리한다(`OrderConfirmPaymentTest`로 검증).

**남은 E2E**: ② 실패 카드, ④ 이중 취소·멱등키(1-C 구현 후), ⑤ IN_PROGRESS → EXPIRED

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1-C] 2026-12-18 — 결제 취소 = 실제 환불 (1-7, 1-17 CANCELLING 쪽, 구매 확정 조건부 UPDATE)

설계 근거: BEFORE_CHANGE.md "[개정7] 1-C 확정 설계" (Desktop 크로스체크 반영)

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-7. 주문 취소 — PAID는 토스 결제취소 API로 실제 환불

**수정한 부분**
- `OrderStatus.CANCELLING`(환불 진행 중)을 추가했다. `orders.status`는 `VARCHAR(20)`이라 DB 변경이 필요 없다.
- `Orders.cancelIdempotencyKey` 컬럼을 추가했다(`cancel_idempotency_key`, VARCHAR(64), nullable — `ddl-auto: update`로 자동 추가되는 것을 로컬에서 확인).
- `Orders.cancel()` / `confirm()` 엔티티 메서드를 제거했다. 주문 상태 전이는 모두 조건부 UPDATE로만 한다.
- `OrderRepository.startCancelling(id, key, now)`: `PAID → CANCELLING`과 멱등키 저장을 한 문장으로 처리하는 조건부 UPDATE
- `OrderStatusUpdater`
  - `startCancelling(orderId, userId)`: 본인 확인 후 상태별로 처리한다.
    - READY → 조건부 `READY → CANCELLED`, 결제 **CANCELLED**, 상품 SALE (토스 호출 없음)
    - PAID → 새 UUID 멱등키로 `CANCELLING`
    - CONFIRMING → 409 `PAYMENT_IN_PROGRESS`
    - CANCELLING → 409 `REFUND_IN_PROGRESS`
    - CONFIRMED → 400 `ORDER_ALREADY_CONFIRMED`
    - CANCELLED → 400 `ORDER_INVALID_STATUS`
  - `completeCancel`: `CANCELLING → CANCELLED`, 결제 REFUNDED, 상품 SALE
  - `revertCancel`: `CANCELLING → PAID`
  - `findConfirmingBefore`를 `findStatusBefore(status, time)`로 일반화했다.
- `TossPaymentService.cancel(paymentKey, reason, idempotencyKey)`
  - 전액 취소, `Idempotency-Key` 헤더 포함
  - 결과는 `TossCancelResult`로 나눈다: APPROVED(200) / REJECTED(확실한 4xx) / UNCERTAIN(무응답·5xx·`409 IDEMPOTENT_REQUEST_PROCESSING`)
  - 분류 로직은 `classifyCancelError`로 분리해 단위 테스트한다.
  - 로그에는 결제키 앞 10자만 남긴다.
- `PaymentResultHandler.applyCancelResult` / `resolveCancelByLookup`: 취소 판단 규칙 표를 구현했다.
  - **응답을 못 받았을 때(UNCERTAIN)는 조회가 DONE이어도 PAID로 되돌리지 않고 보류한다.**
  - PAID 복구는 확실한 4xx이거나 배치(10분 경과)일 때만 한다.
  - 표에 없는 상태는 보류하고 `log.error`를 남긴다.
- `OrderService.cancel()`: `NOT_SUPPORTED`로 바꿨다. 흐름은 startCancelling → (READY면 종료) → 토스 취소 → 판단이다.
  - 응답: 200 / 400 `PAYMENT_CANCEL_FAILED` / 409 `REFUND_IN_PROGRESS`
- `ErrorCode`: `REFUND_IN_PROGRESS`(409), `PAYMENT_CANCEL_FAILED`(400)를 추가하고, 쓰이지 않게 된 `ORDER_CANNOT_CANCEL`을 제거했다.

**이유**
- PAID 취소가 DB만 REFUNDED로 바꾸고 **토스에는 요청을 보내지 않아 실제 환불이 되지 않았다**.
- 결제 전(READY) 취소도 결제를 "REFUNDED(환불)"로 기록했다.
- 멱등키를 주문마다 고정하면, 첫 취소 실패 후 다시 취소해도 15일 동안 첫 실패 응답만 돌아와 환불할 수 없게 된다(Desktop 개정6). 그래서 시도마다 새로 만든다.
- 토스 응답을 못 받았을 때 조회가 DONE이라고 바로 되돌리면, 토스가 아직 처리 중이었을 경우 "환불됐는데 PAID"가 되고 구매 확정 시 포인트까지 적립된다(Desktop 개정7).

**결과**
- PAID 주문을 취소하면 실제로 환불된다. 결과가 불명확하면 CANCELLING으로 남고 배치가 확정한다.
- 멈춘 CANCELLING 상태는 아래 배치가 복구한다.
- **알려진 제한(정책)**: 구매자는 구매 확정 전까지 일방적으로 취소(환불)할 수 있다. 실서비스라면 배송 시작 후 제한이나 판매자 동의가 필요하다.
- 프론트 영향: 취소 응답으로 409 `REFUND_IN_PROGRESS`가 새로 올 수 있다. "환불 처리 중" 안내와 주문 상태 `CANCELLING` 표시는 프론트 후속 작업이다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-17 (CANCELLING 쪽). 멈춘 환불 복구 배치

**수정한 부분**
- `PaymentSyncScheduler.syncCancellingOrders()`(5분마다, `@Transactional` 없음, 건별 처리)
  - 대상: CANCELLING이 된 지 **10분이 지난** 주문
  - 토스 조회 결과: CANCELED → 완료 / DONE·404 → PAID 복구 + `log.error`(관리자 확인) / 그 외 → 유지
- 재시도(같은 멱등키로 다시 취소 요청)는 하지 않는다. 사용자가 다시 누르면 새 키로 새로 시도한다.

**이유**
- CANCELLING도 CONFIRMING처럼 중간에 멈출 수 있다(응답을 못 받음, 환불 후 DB 반영 실패).
- 10분으로 잡은 이유: 토스 취소는 만료 시간이 없고, 응답을 못 받은 경우 토스 처리가 끝날 때까지 넉넉히 기다려야 안전하다.

**결과**
- 응답을 못 받은 환불도 10~15분 안에 확정된다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 구매 확정과 환불의 경쟁 방지 (1-D에서 당겨옴)

**수정한 부분**
- `OrderService.confirmOrder()`: 엔티티 `order.confirm()` 대신 조건부 UPDATE `PAID → CONFIRMED`로 바꿨다.
  - **1건이 바뀌었을 때만** 같은 트랜잭션에서 포인트를 적립한다.
  - 0건이면 400 `ORDER_CANNOT_CONFIRM`을 반환하고 적립하지 않는다.
  - UPDATE가 1차 캐시를 비우므로 주문을 다시 조회한 뒤 적립한다.
- `PaymentSyncScheduler.autoConfirmOrders()`: 같은 조건부 UPDATE로 바꿨다. 상태가 바뀐 건은 건너뛴다.
  - 포인트 적립(1-8)과 건별 트랜잭션(1-17)은 1-D에서 한다(코드에 `TODO(1-D)` 표시).

**이유**
- 1-C에서 CANCELLING이 생기면서 경쟁 상황이 실제로 생긴다: 확정 요청이 PAID를 읽음 → 그 사이 취소가 CANCELLING으로 바꾸고 환불 → 확정 요청이 오래된 PAID를 보고 CONFIRMED를 덮어쓰고 포인트 적립 → **환불도 되고 판매자 포인트도 적립**
- 자동 확정 배치에도 같은 위험이 있다.

**결과**
- 확정과 환불 중 한쪽만 성공한다(실제 MySQL 통합 테스트로 확인). 환불이 이기면 포인트는 적립되지 않는다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-C 테스트 결과

**추가한 테스트**
- `OrderCancelTest` (13개): 취소 판단 규칙 표의 각 행
  - READY는 토스를 호출하지 않음 / 200 CANCELED(멱등키 전달) / `ALREADY_CANCELED` 4xx + 조회 CANCELED → 완료
  - 확실한 거절 + DONE → PAID 복구·400
  - **무응답 + DONE → 되돌리지 않고 409** / 5xx + DONE → 되돌리지 않음
  - 409 처리 중 + CANCELED → 완료 / 200 PARTIAL_CANCELED → 보류 / 거절 + 404 → 복구 / 무응답 + 조회 실패 → 보류
  - 배치: DONE → 복구, CANCELED → 완료 / 전이에서 졌을 때 현재 상태 기준 결과
- `OrderStatusUpdaterTest` (+9개): 상태별 취소 허용 범위 6종
  - READY 취소 시 결제 CANCELLED·상품 SALE
  - **PAID 취소는 시도마다 다른 멱등키**
  - 확정에 진 취소는 거부
  - 웹훅 조회가 CANCELLING을 무시함
- `TossCancelClassificationTest` (5개): 400 ALREADY_CANCELED·일반 4xx·다른 409 → REJECTED / 409 IDEMPOTENT_REQUEST_PROCESSING·5xx → UNCERTAIN
- `OrderStatusTransitionIntegrationTest` (+3개, **실제 MySQL**)
  - **구매 확정과 환불 시작이 동시에 와도 한쪽만 이기고, 환불이 이기면 포인트 적립 0건**(확정이 이기면 48,500원 1건)
  - CANCELLING 주문은 확정되지 않고 포인트도 적립되지 않음
  - 환불 완료와 PAID 복구가 동시에 와도 한쪽만 이김

**실행 결과**
- `./gradlew test`: **81개 전부 통과**(실제 MySQL·Redis).
- 동시성 통합 테스트를 `--rerun-tasks`로 3번 더 반복: 모두 통과.

**남은 E2E (백엔드 재시작 후)**
- 주문 70을 화면에서 취소 → 토스 조회 CANCELED, DB CANCELLED/REFUNDED/SALE
- 같은 paymentKey로 curl 이중 취소 → `ALREADY_CANCELED_PAYMENT`
- 결제창 취소 → 결제 CANCELLED(REFUNDED 아님)
- 실패 카드 / IN_PROGRESS → EXPIRED

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## [1-C E2E] 2026-12-19 — 실제 환불 / 결제 전 취소 / 이중 취소·멱등키 확인

**① PAID 주문 환불** (사용자가 백엔드 재시작 후 주문 내역에서 주문 70 취소)
- 서버 로그: `[토스 취소] 응답 200 - status: CANCELED` → `[환불 완료] orderId: 70`
- 토스 조회 → status **`CANCELED`**, totalAmount 1112, **balanceAmount 0**(전액 환불)
- DB: 주문 `CANCELLED` / 결제 `REFUNDED`(paymentKey 유지) / 상품 `SALE`, `cancel_idempotency_key`에 UUID(36자) 저장

**② 결제 전(READY) 취소** (새 상품 결제창에서 "취소" → 프론트 실패 페이지가 취소 API 호출, 주문 112)
- 서버 로그: `[주문 취소] 결제 전 주문 취소 - orderId: 112`
- DB: 주문 `CANCELLED` / 결제 **`CANCELLED`**(이전 버그: REFUNDED로 기록) / 상품 `SALE`

**③ 이중 취소와 멱등키** (주문 70의 실제 paymentKey로 curl)

| 요청 | 응답 |
|---|---|
| 새 멱등키로 다시 취소 | **400 `ALREADY_CANCELED_PAYMENT`** |
| 멱등키 없이 다시 취소 | **400 `ALREADY_CANCELED_PAYMENT`** |
| **서버가 썼던 같은 멱등키**로 다시 취소 | **200, status `CANCELED`** — 실제로 다시 취소하지 않고 **첫 응답을 그대로 돌려줌** |

- `ALREADY_CANCELED_PAYMENT`가 실측으로 확인됐다. 코드는 이 응답을 REJECTED로 분류한 뒤 조회(CANCELED)로 완료 처리한다(`OrderCancelTest`).
- 멱등키는 "같은 키 = 첫 응답 재생"이라는 공식 문서 내용이 실측으로 확인됐다. 같은 시도 안에서 같은 키로 중복 요청해도 이중 취소가 되지 않는다.
- 반대로 첫 응답이 실패였다면 같은 키로는 계속 실패가 돌아온다. 그래서 "취소 시도마다 새 키" 설계가 맞다.

**아직 남은 E2E**: 실패 카드로 승인 거절(거절 직후 조회가 ABORTED인지), IN_PROGRESS → 10분 뒤 EXPIRED. 둘 다 결제창 조작이 필요해서 나중에 따로 진행한다.
