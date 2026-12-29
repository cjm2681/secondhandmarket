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

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1-D] 2026-12-19 — 포인트 정산·락·보정 (1-8, 1-9, 1-17 자동 확정 쪽, 1-18)

설계 근거: BEFORE_CHANGE.md "[개정8] 1-D 확정 설계" (Desktop 크로스체크 반영)

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-9. 포인트 동시성 — 회원 "잠금 읽기" + 출금 신청 락

**수정한 부분**
- `PointService.lockUser(userId)` 추가: `findById` 다음에 **`entityManager.refresh(user, PESSIMISTIC_WRITE)`**(= `SELECT ... FOR UPDATE`로 다시 읽음)
  - 사용처: 판매 정산(판매자), 출금 신청, 출금 거절 환원
- `WithdrawalRepository.findByIdForUpdate`(`@Lock PESSIMISTIC_WRITE`)를 추가해 출금 승인·거절에 적용했다.
- `WithdrawalRepository.findUserIdById`, `OrderRepository.findSellerIdByOrderId`: User 엔티티를 미리 로딩하지 않도록 **ID만** 조회한다.
- 락 순서: 주문(조건부 UPDATE 행 락) 또는 출금 신청 → 회원. 회원은 마지막에, 한 명만 잠근다.
- 주문 락(`OrderRepository.findByIdForUpdate`)은 만들지 않았다. 확정·취소가 조건부 UPDATE라 필요 없어졌다(계획 변경).

**이유**
- 출금 신청을 동시에 2번 하거나, 판매 정산과 출금이 동시에 일어나면 point가 덮어써졌다(lost update). 잔액보다 많이 출금할 수 있었다.
- 출금 거절이 동시에 2번 들어오면 포인트가 2번 환원됐다.
- **`@Lock` 쿼리 대신 `refresh(PESSIMISTIC_WRITE)`를 쓴 이유**
  - Desktop 지적: 같은 트랜잭션에서 회원을 이미 로딩한 뒤 `@Lock` 쿼리를 부르면, DB 락은 걸리지만 Hibernate가 1차 캐시의 **예전 객체**를 돌려준다.
  - 추가로 확인한 점: 일반 `refresh()`로 다시 읽어도, InnoDB(REPEATABLE READ)는 트랜잭션의 첫 일반 SELECT 시점 스냅샷을 보여주므로 예전 값일 수 있다.
  - 잠금 읽기(`FOR UPDATE`)는 항상 최신 커밋 값을 읽으므로, 미리 로딩했든 안 했든 안전하다.

**결과**
- 실제 MySQL 테스트(`PointConcurrencyIntegrationTest`)
  - **판매자를 먼저 로딩한 트랜잭션에서, 그사이 다른 트랜잭션이 출금(10,000원)을 커밋한 뒤 정산** → 최종 48,500원(정답)
  - **변이 테스트**: `lockUser`를 `@Lock` 방식(`em.find(..., PESSIMISTIC_WRITE)`)으로 잠깐 바꿔 돌리면 **58,500원**이 나와 실패했다. 출금이 사라지는 lost update가 실제로 재현됐다. 원복 후 통과.
  - 잔액 5,000원에서 1,000원 출금을 10번 동시에 신청 → **정확히 5번만 성공**, 잔액 0원

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-8 / 1-17. 판매 정산 추출 + 자동 확정에도 적립 + 건별 트랜잭션

**수정한 부분**
- `PointService.earnSaleProceeds(orderId)`: 판매자 ID 조회 → **가장 먼저 판매자 잠금** → 주문 조회 → 적립 → `PointHistory`(order 포함) 저장
  - propagation은 REQUIRED라 호출자의 트랜잭션에 합류한다.
- `OrderStatusUpdater.confirmPurchase(orderId)`(REQUIRES_NEW): 조건부 `PAID → CONFIRMED`가 1건 성공했을 때만 같은 트랜잭션에서 정산한다.
  - **수동 확정과 자동 확정이 이 메서드 하나를 공유한다.**
- `OrderService.confirmOrder()`: NOT_SUPPORTED로 바꿨다. 흐름은 `checkBuyer` → `confirmPurchase`(false면 400 `ORDER_CANNOT_CONFIRM`) → 응답 생성이다. `PointHistoryRepository` 의존성을 제거했다.
- `PaymentSyncScheduler.autoConfirmOrders()`
  - `@Transactional`을 제거했다.
  - `findAutoConfirmTargets(now - 7일)`로 ID만 조회한 뒤, 건마다 `confirmPurchase`를 호출한다. 예외가 나면 로그만 남기고 다음 건으로 넘어간다.
- `OrderRepository.findIdsForAutoConfirm(cutoff)`: 기준 **`COALESCE(payment.paidAt, order.createdAt) < cutoff`**
  - 쓰이지 않게 된 `findByStatusAndCreatedAtBefore`를 제거했다.
- 수수료: `(int)(price * 0.03)`을 **`(int)((long) price * 3 / 100)`**으로 바꿨다(정수 연산, long으로 오버플로우 방지).
- 상품 가격 상한 `@Max(100_000_000)`을 `ProductCreateRequest`/`ProductUpdateRequest`에 추가했다.

**이유**
- 자동 확정 배치가 상태만 CONFIRMED로 바꾸고 **판매자 포인트를 적립하지 않았다**(판매 대금 미지급).
  - 로컬 DB에서도 실제로 확인했다: 2026-08-21 개발 중 자동 확정된 주문 5건에 EARN 내역이 없다.
- 기준이 주문 생성일이라 결제 시점과 맞지 않았다. paidAt이 NULL인 데이터가 있으면 영원히 확정되지 않을 수 있었다(Desktop 지적 — 코드상 PAID가 되는 모든 경로는 `Payment.confirm()`을 거쳐 paidAt이 채워지지만, 예전 데이터를 대비).
- 배치 전체가 한 트랜잭션이라 한 건이 실패하면 전부 롤백됐다.
- 수수료 계산 검증: 0원~1억 원 **전 구간에서 기존 식과 결과가 같음**을 전수 비교로 확인했다(불일치 0건). 기존 정산액과 호환된다.

**결과**
- 수동·자동 확정 모두 "확정 + 정산"이 한 트랜잭션이다. 정산이 실패하면 확정도 롤백되어 다음 배치에서 다시 시도한다.
- 실제 MySQL 테스트
  - 자동 확정이 결제일 기준이고, paidAt이 NULL이면 생성일로 판단한다.
  - 자동 확정 1회 → CONFIRMED, 48,500원 적립, order_id 기록. 두 번째 호출은 무시된다.
  - **이미 정산 기록이 있는 주문은 유니크 제약 위반으로 실패하고, 상태 전이까지 롤백된다**(주문은 PAID 유지, 포인트 변화 없음).
- 단위 테스트: 자동 확정 배치는 한 건이 예외로 실패해도 나머지 건을 계속 처리한다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-18. order_id 기록 + 이중 적립 DB 방어 + 보정 SQL

**수정한 부분**
- `PointHistory.order`(`order_id`, nullable FK)를 추가하고, `@Table(uniqueConstraints = uk_point_history_order_type (order_id, type))`를 붙였다.
  - 로컬 MySQL에서 `ddl-auto: update`로 컬럼과 유니크 인덱스가 자동 생성되는 것을 확인했다(`SHOW INDEX`).
- 신규 `docs/sql/1-18_point_backfill.sql`
  - STEP 1: paidAt NULL 확인
  - STEP 2: 유니크 제약 확인·추가
  - STEP 3: **보정 후보 조회**(개수 비교)
  - STEP 4: 건별 보정 트랜잭션 템플릿(주석 처리 — 검토 후에만 실행)
  - 실행 전 mysqldump 백업 안내를 포함했다.
- 보정 기준을 계획에서 바꿨다: 주문 **생성일**이 아니라 **확정 시각(updated_at)** 기준.
  - "8월 초 결제 → 8월 23일 이후 자동 확정"된 누락 건을 생성일 기준으로는 놓친다.

**결과 (로컬 DB로 STEP 3 검증)**
- `@since = 2026-08-22` → **0건**: 이후 확정된 주문 26·27이 기존 EARN 내역(120원·312원)과 정확히 짝지어졌다. 거짓 후보가 없다.
- `@since`를 과거로 넓히면 → 2026-08-21 개발 중 자동 확정된 5건이 후보로 나온다. 누락을 찾는 로직이 동작함을 확인했다(로컬 개발 데이터라 보정하지 않음).
- **운영 DB 실행은 사용자가 STEP 3 결과를 공유한 뒤 함께 판단한다.**

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-D 테스트 결과
- `./gradlew test`: **90개 전부 통과**(실제 MySQL·Redis)
- 추가: `PointConcurrencyIntegrationTest` 5개(실제 DB), `AutoConfirmSchedulerTest` 1개, `PointServiceTest`를 락 기반으로 다시 작성(5개: 거절 락 순서·중복 거절 차단·DTO·정산 락 순서·수수료 정수식 호환)
- 변이 테스트로 "선로딩 함정" 테스트가 실제로 버그를 잡는지 확인했다(위 1-9).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## [1-D E2E] 2026-12-19 — 구매 확정 정산 / 출금 신청·거절

(백엔드 재시작 후 사용자가 화면에서 실행, 결과는 로컬 DB에서 확인)

| 동작 | 로그 | DB 확인 |
|---|---|---|
| 구매 확정 (주문 142, 5,132원) | `[판매 정산] 적립 4979원 (수수료 153원), 잔액 5411원` | 주문 `CONFIRMED` / point_history **order_id=142**, EARN 4,979, balance_after 5,411 |
| 출금 신청 1,000원 | `[출금신청] 잔액 4411원` | WITHDRAW -1,000, balance_after 4,411 |
| 관리자 출금 거절 (withdrawal 17) | `[출금거절] 포인트 환원 1000원` | withdrawal `REJECTED` / **REFUND** +1,000, balance_after 5,411 / users.point 5,411 |

- 수수료: 5,132 × 3 / 100 = 153.96 → 153원(정수 내림). 기존 식 `(int)(5132 * 0.03)`과 같다.
- 판매 정산에 order_id가 기록되고, 거절 환원이 EARN이 아니라 REFUND로 기록되며, balance_after 흐름(5,411 → 4,411 → 5,411)이 users.point와 일치한다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1-E] 2026-12-19 — 상품 상태 (1-10 READY 만료·본인 재시도, 1-11 판매자/관리자 변경 제한)

설계 근거: BEFORE_CHANGE.md "[개정9] 1-E 확정 설계" (Desktop 크로스체크 + Claude Code 추가 발견)

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 사전 확인 (Desktop 요청)
- 상품 상태 변경은 모두 엔티티 `updateStatus()`(Dirty Checking)라서 `@Version`이 올라간다. 상품 벌크 UPDATE는 조회수뿐이고, 이건 의도적으로 version을 올리지 않는다(1-12).
- 소프트 삭제 필터(`@SQLRestriction`/`@Where`)는 없다. 정산 금액은 `order.getTotalPrice()`(주문 시점 스냅샷) 기준이다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-10. READY 만료 배치 + 본인 재시도

**수정한 부분**
- `PaymentSyncScheduler.expireReadyOrders()`(5분마다, 건별 트랜잭션): READY가 된 지 **30분** 지난 주문 → `OrderStatusUpdater.expireReady(orderId)`(REQUIRES_NEW)
- `OrderStatusUpdater.cancelReady(orderId, reason)`: 구매자 취소·만료·관리자 삭제가 공유한다. **조건부 UPDATE가 1건일 때만** 결제 CANCELLED, 상품 RESERVED → SALE.
- `OrderService.createReady()` 재작성
  - 상품이 RESERVED + 본인 READY 없음 → 409 **`PRODUCT_RESERVED`**(새 코드)
  - 상품이 RESERVED + 본인 READY 있음 → 기존 주문을 **DELETE 대신 조건부 `READY → CANCELLED`**
    - 1건이면 상품 RESERVED를 그대로 이어받아 새 주문을 만든다.
    - 0건이면 상태를 다시 읽는다. CANCELLED(만료 배치가 먼저 처리)면 상품을 다시 읽어 일반 흐름으로 진행하고, 그 외면 409 `PAYMENT_IN_PROGRESS`.
  - 구매자 조회를 상품 검증 이후로 옮겼다(조건부 UPDATE가 1차 캐시를 비운 뒤 분리된 엔티티를 쓰지 않도록).
- 쓰이지 않게 된 `OrderRepository.existsByBuyerIdAndProductIdAndStatus`를 제거했다.

**이유**
- 결제창을 닫으면 취소 API가 호출되지 않아 상품이 **영원히 RESERVED(예약중)**로 남았다.
- 같은 구매자가 다시 시도해도 "SALE이 아니면 PRODUCT_ALREADY_SOLD"라서 막혔다. 기존 READY를 지우는 코드는 그 뒤에 있어 **실행될 수 없었다**.
- 다른 사람이 결제 중이어도 "이미 판매된 상품"이라는 틀린 안내가 나갔다.
- DELETE 방식은 같은 구매자가 다른 탭에서 결제 중인 주문을 지울 수 있었다.
- 만료 배치와 본인 재시도의 경쟁(Desktop 검토 (가)(나)): 배치가 지면 상품을 건드리면 안 되고, 재시도가 지면 409가 아니라 일반 흐름으로 가야 한다.

**결과**
- 결제창을 이탈해도 30~35분 안에 상품이 판매중으로 돌아온다. 본인은 언제든 다시 결제할 수 있다.
- 만료 후 결제를 완료하려 하면 400(취소된 주문)이고 토스 승인을 호출하지 않는다 → 결제창 인증만 된 결제는 토스가 10분 뒤 EXPIRED로 처리한다(돈이 빠지지 않음).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-11. 판매자 상태 변경·수정·삭제 제한 + 관리자 삭제 규칙

**수정한 부분**
- `OrderStatus.ACTIVE` = READY / CONFIRMING / PAID / CANCELLING("진행 중인 주문")
- `ProductService`
  - `updateStatus`: SOLD 상품이면 400 `PRODUCT_ALREADY_SOLD`, 진행 중인 주문이 있으면 409 **`PRODUCT_HAS_ACTIVE_ORDER`**(새 코드)
  - `update`(제목·가격·이미지): 진행 중인 주문이 있으면 409
  - `delete`: 판매자 본인이면 진행 중인 주문이 있을 때 409. 관리자(남의 글)면 관리자 규칙을 거쳐 삭제한다.
- `OrderStatusUpdater.prepareProductDeletionByAdmin(productId)`(REQUIRED — 삭제와 같은 트랜잭션)
  - CONFIRMING/CANCELLING이 하나라도 있으면 **먼저** 거부한다(409 `PAYMENT_IN_PROGRESS`, 아무것도 바꾸지 않음).
  - READY는 조건부 취소한다.
  - PAID는 `log.warn` 후 허용한다(환불은 **구매자가 직접 취소**).
- `AdminService.deleteProduct`도 같은 규칙을 쓴다.
- `OrderRepository.existsByProductIdAndStatusIn`, `findByProductIdAndStatusIn`을 추가했다.

**이유**
- 판매자가 SOLD → SALE로 되돌려 **같은 상품을 다시 팔 수 있었다**(이중 판매). 구매자가 결제 중인 RESERVED 상품도 SALE로 바꿔 다른 사람이 결제를 시작할 수 있었다.
- **[결정 변경 — Claude Code 발견] 제목·가격 수정도 막는다.** 원래는 주문이 금액을 스냅샷하므로 허용하기로 했다. 그런데 수정도 `@Version`을 올리므로, 구매자 결제 중에 판매자가 수정하면 토스 승인 뒤 `completePayment`의 상품 SOLD 처리가 version 충돌로 실패한다. 그러면 결제는 됐는데 주문이 CONFIRMING으로 남고 "다른 사용자가 먼저 구매했습니다"라는 틀린 안내가 나간다(1-12와 같은 종류의 문제).
- 관리자 삭제(Desktop 검토 ③): 사기 게시글은 지워야 하지만, READY를 그대로 두면 삭제 후에도 결제가 진행될 수 있다.

**결과**
- 판매자는 진행 중인 주문이 있는 상품을 바꾸거나 지울 수 없다. 판매자의 "확인 직후" 구매자가 먼저 예약하면, 판매자의 변경은 version 충돌(409 `PRODUCT_CONFLICT`)로 반영되지 않는다(실제 DB 테스트로 확인).
- 삭제된 상품이 걸린 PAID 주문도 구매 확정·정산과 환불이 정상 동작한다(소프트 삭제 필터가 없음을 실제 DB로 확인).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 1-E 테스트 결과
- `./gradlew test`: **107개 전부 통과**(실제 MySQL·Redis)
- 추가한 테스트
  - `ProductServiceRulesTest` (6개): SOLD 되돌리기 차단 / 결제 중 SALE 변경 차단 / 주문 없으면 수동 RESERVED 허용 / 진행 중 수정 차단 / 판매자 삭제 차단 / 관리자 삭제 경로
  - `OrderCreateReadyTest` (4개): 다른 구매자 결제 중이면 `PRODUCT_RESERVED` / 본인 재시도 시 RESERVED 이어받기(DELETE 안 함) / **(가) 만료 배치가 먼저면 일반 흐름** / 기존 주문이 결제 중이 됐으면 409
  - `ProductOrderStateIntegrationTest` (7개, 실제 DB): 만료 시 CANCELLED·SALE / **(나) 재시도가 먼저면 늦은 만료가 새 예약을 풀지 않음** / `PRODUCT_RESERVED` / **판매자 확인 직후 구매자 예약 → 판매자 변경 version 충돌** / 관리자 삭제 READY 취소 / CONFIRMING이면 삭제 거부 + 무변경 / PAID 상품 삭제 후 확정·환불 정상
- `OrderServiceTest` 2개: 구매자 조회가 상품 검증 뒤로 옮겨져, 쓰이지 않는 구매자 스텁을 제거했다.
- 참고: 테스트 중 증분 컴파일이 꼬여 `NoClassDefFoundError(OrderStatusUpdater)`가 났다. 코드 문제가 아니라 빌드 산출물 문제였고, `./gradlew clean` 후 해결됐다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## [1-E E2E] 2026-12-19 — 판매자 naver(id 1), 구매자 gmail(id 2), 다른 구매자 관리자 계정(id 3), 상품 "4321"(id 2)

| 확인 | 결과 |
|---|---|
| 결제창에서 X로 닫기 | 프론트가 `USER_CANCEL`을 받아 바로 취소 API 호출 → `결제 전 주문 취소(구매자 취소)` (주문 241~246, 248). 결제는 **CANCELLED**(REFUNDED 아님), 상품은 바로 판매중 |
| 다른 구매자가 결제창을 연 상태에서 구매 시도 | **409 "다른 구매자가 결제를 진행하고 있습니다"**(이전: "이미 판매된 상품입니다") |
| 결제창이 열린 상태(READY)에서 판매자가 상태 변경 | **409 "진행 중인 주문이 있어 변경하거나 삭제할 수 없습니다"** |
| 결제창이 떠 있을 때 **브라우저 탭 자체를 닫기**(취소 API 미호출) | 주문 249 **READY 유지**, 상품 **RESERVED** → 예전 코드에서는 이 상태로 영원히 묶였던 상황 재현 |
| 주문 249의 updated_at을 30분 이전으로 당긴 뒤 만료 배치 대기 | **02:58:56 배치 처리 → 주문 CANCELLED / 결제 CANCELLED / 상품 SALE** |

**확인하지 못한 것 (프론트 제약)**
- 본인 재시도(상품이 RESERVED이고 내 READY 주문이 있을 때 다시 구매): 프론트가 판매중이 아닌 상품의 구매 버튼을 숨겨서 화면에서는 시도할 수 없다.
- 백엔드는 단위 테스트(`OrderCreateReadyTest`)와 실제 DB 통합 테스트(`ProductOrderStateIntegrationTest`)로 검증했다.
- 화면 지원은 프론트 후속 작업이다(아래 BEFORE_CHANGE 항목).

**덧붙여 발견한 것 — 로컬 MySQL 컨테이너 시간대가 UTC**
- 시각을 당길 때 MySQL `NOW()`가 `2026-12-18 17:24`(UTC)로 나왔다. 앱은 `serverTimezone=Asia/Seoul`로 한국시간을 기록한다.
- 1-B에서 조건부 UPDATE의 시각을 DB `NOW()`가 아니라 **Java `LocalDateTime.now()`**로 넣기로 한 결정(Desktop 개정4)이 실제로 맞았다. DB `NOW()`였다면 로컬에서 "N분 경과" 판단이 9시간 어긋났다.
- 운영은 앱과 MySQL 모두 `Asia/Seoul`(사용자 확인). `docs/sql/1-18_point_backfill.sql` STEP 4의 `NOW()`에 대해서는 실행 전 시간대 확인 문구를 추가했다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1 마무리] 2026-12-19 — Desktop 최종 검토 반영 (배포 전)

## 결제·환불 후 상품 처리를 조건부 UPDATE로 (두 번째 방어선)

**수정한 부분**
- 신규 `ProductRepository.updateStatusForOrder(orderId, from, to)`
  - `UPDATE Product SET status = :to, version = version + 1 WHERE id = (그 주문의 상품) AND status IN :from`
- `OrderStatusUpdater`의 상품 상태 변경 4곳을 엔티티 `updateStatus()`에서 이 메서드로 바꿨다.
  - `completePayment`: RESERVED → SOLD
  - `failPayment`, `cancelReady`(구매자 취소·만료·관리자 삭제): RESERVED → SALE
  - `completeCancel`: SOLD/RESERVED → SALE
  - 0건이면 경고 로그만 남기고 주문 처리는 계속한다.

**이유 (Desktop 최종 검토 (a))**
- 판매자 수정 차단(1-11)은 "상품 version을 올리는 모든 경로가 규칙을 지킨다"는 전제에 기댄다. 상품을 수정하는 기능(찜, 끌어올리기 등)이 하나만 새로 생겨도, **토스 승인·환불이 끝난 뒤** 상품 처리가 version 충돌로 실패할 수 있다(돈이 빠진 뒤의 실패라 비용이 크다).
- 결제·환불 뒤의 상품 처리는 "지금 상태가 예상 상태인가"만 보면 된다. version을 직접 +1 해서, 겹친 엔티티 방식 변경(예약·판매자 변경)은 여전히 충돌을 감지한다.
- 같은 이유로 결제 완료뿐 아니라 환불 완료·실패·만료에도 같은 방식으로 통일했다. 엔티티 낙관적 락은 `createReady`의 예약(동시 구매 방지)에만 남는다.

**결과**
- 실제 DB 테스트: 결제 진행 중 상품 version이 바뀌어도(+5) `completePayment`가 성공한다 → 주문 PAID, 상품 SOLD, version은 +6
- 단위 테스트 `OrderStatusUpdaterTest`가 메모리 객체 대신 저장소 호출(`updateStatusForOrder`)을 검증하도록 바꿨다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 빠졌던 통합 테스트 추가: 만료 배치 vs 결제 승인
- BEFORE_CHANGE 테스트 계획에 있었는데 1-E에서 빠뜨렸다(Desktop 확인 요청으로 발견).
- `ProductOrderStateIntegrationTest`: 같은 READY 주문에 `expireReady`와 `startConfirming`을 동시에 실행 → **정확히 한쪽만 이긴다**
  - 승인이 이기면 CONFIRMING + 상품 RESERVED 유지
  - 만료가 이기면 CANCELLED + 상품 SALE, 승인은 토스 호출 전에 거부

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## Desktop 확인 요청에 대한 답
- 쿼리의 DB 시각 함수: JPQL·네이티브 쿼리에 `NOW()`/`CURRENT_TIMESTAMP`가 **없다**. 시각 비교는 전부 Java `LocalDateTime.now()`로 넘긴다. DB `NOW()`는 `data.sql`의 관리자 시드 시각 두 곳뿐이다.
- `OrderServiceConcurrencyTest`: 1-E 재작성 후에도 통과(100명 동시 → 1명 성공).
- 게시판 조회수: 1-12 적용됨(`setIfAbsent` + 벌크 UPDATE).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 문서 정리
- BEFORE_CHANGE.md에서 구현과 어긋났던 4곳을 고쳤다: 공통 원칙 4(`OrderStatusUpdater.failPayment`), 1-7 1단계(조건부 `PAID → CANCELLING`), 1-9(주문 락은 개정8로 대체), 1-18 조회 조건(확정 시각 기준, 개정8과 일치)
- 신규 `docs/DEPLOY_CHECKLIST.md`: 배포 전 조회, 배포, 스모크 테스트, **롤백 계획**(CANCELLING 주문이 남아 있으면 예전 코드에서 enum 매핑 500 → 롤백 전 0건 확인)
- BEFORE_CHANGE 2-14(신규): 어드민 기본 계정 비밀번호가 `data.sql` 주석에 공개됨 → 그룹 2에서 처리

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 테스트 환경 문제 기록
- 전체 테스트 중 클래스 대부분이 `NoClassDefFoundError`/"Mockito cannot mock"으로 실패했다.
  - 원인: IntelliJ로 실행 중인 백엔드가 `build/classes`를 클래스패스로 쓰고 있었다. 그 상태에서 `./gradlew clean`을 실행해 서로 산출물을 덮어썼다(1-E 때의 `NoClassDefFoundError`도 같은 원인).
  - 해결: init 스크립트로 Claude Code의 빌드 출력을 별도 디렉터리로 분리했다 → **109개 전부 통과**. CLAUDE.md 명령어 절에 주의 문구를 추가했다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## [그룹 1 마무리 E2E] 2026-12-19 — 조건부 상품 처리로 바꾼 뒤 결제·환불 재확인

(사용자가 백엔드 재시작 후 gmail 계정으로 실행)

| 동작 | 로그 | DB |
|---|---|---|
| 테스트 결제 (주문 398) | `[토스 승인] 응답 200 - status: DONE` → `[결제 완료] orderId: 398` | (결제 직후) 상품 SOLD |
| 같은 주문 환불 | `[토스 취소] 응답 200 - status: CANCELED` → `[환불 완료] orderId: 398` | 주문 **CANCELLED** / 결제 **REFUNDED**(paymentKey 24자 저장) / 상품 **SALE** |

- `[상품 상태] 예상 상태가 아니어서...` 경고가 없다 → `updateStatusForOrder`가 결제 완료(RESERVED → SOLD)와 환불 완료(SOLD → SALE)에서 각각 1건씩 적용됐다.

**실측하지 못한 것 (배포를 막지 않음 — 둘 다 "판단 불가면 CONFIRMING 유지 → 배치"로 안전하게 처리됨)**
- E2E ② 결제 거절 카드 직후 토스 조회 상태(ABORTED인지 IN_PROGRESS인지)
- E2E ⑤ IN_PROGRESS → 10분 뒤 EXPIRED (결제창 인증 후 승인 요청 차단 필요)
- 근거: 토스 공식 문서. IN_PROGRESS면 사용자는 409를 받고, EXPIRED가 되면 CONFIRMING 배치가 취소 처리한다.

**그룹 1 최종**: 테스트 **109개 전부 통과**(실제 MySQL·Redis, 동시성 통합 테스트 3회 반복). 배포 점검은 `docs/DEPLOY_CHECKLIST.md`.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [배포 전 점검] 2026-12-21 — 운영 서버 (DEPLOY_CHECKLIST "1. 배포 전")

| # | 항목 | 결과 |
|---|---|---|
| 1 | DB 전체 백업 | `~/backup_before_group1_202612210758.sql` (18K), 마지막 줄 `-- Dump completed`, 권한 600 ✅ |
| 2 | 시간대 | 백엔드 컨테이너 **KST**, MySQL **KST**(`@@time_zone = SYSTEM`), 서버 OS는 UTC였다가 사용자가 KST로 변경 ✅ (앱과 DB가 같은 시간대) |
| 3 | 토스 키 짝 | 백엔드 `test_sk_`, 서버 `.env`와 배포된 프론트 빌드 `test_ck_` ✅ |
| 4 | 웹훅 URL | 토스 개발자센터에 `https://shmarket.kro.kr/api/webhook/toss`(PAYMENT_STATUS_CHANGED) 등록, 전송 기록 전부 성공 ✅ |
| 5 | 주문 상태 분포 | CANCELLED 3 / CONFIRMED 4, READY·CONFIRMING·PAID 없음 → 배포 직후 첫 배치에서 처리할 대상 없음 ✅ |
| 6 | paidAt NULL | CONFIRMED 4건 모두 0 ✅ |
| 7 | 가격 1억 원 초과 | 0 ✅ |

**참고 — 로컬 E2E 웹훅이 운영 서버로 감 (Desktop 지적)**
- 로컬과 운영이 같은 테스트 키를 쓰므로, 로컬 테스트 결제의 웹훅도 토스는 등록된 운영 URL로 보낸다(웹훅 기록 시각이 로컬 E2E 시간 12/19 00:32~03:46과 일치).
- 새 코드는 운영 DB에 없는 주문(또는 CONFIRMING이 아닌 주문)이면 `log.info("처리 대상 아님")`만 남기고 토스 조회 없이 200을 반환한다(`PaymentResultHandler.handleWebhook`, `WebhookController`). 로컬에서 테스트할 때마다 운영에 ERROR가 쌓이거나 재전송이 반복되지 않는다.
- 로컬 서버는 웹훅을 받을 수 없으므로, 로컬 E2E의 복구는 5분 배치가 담당한다.

**발견 — 자동 확정 포인트 누락 버그(1-8)가 운영에서 실제로 2건 발생**

| 주문 | 확정 시각 | 판매 정산 내역 | 판단 |
|---|---|---|---|
| 16 | 2026-08-23 02:58:16 | 1 | 수동 확정 |
| **17** | 2026-08-23 **03:00:02** | **0** | 03:00 자동 확정 배치 → 누락 (적립했어야 할 금액 123 − 3 = **120원**) |
| 18 | 2026-08-23 03:03:43 | 1 | 수동 확정 |
| **19** | 2026-08-31 **03:00:01** | **0** | 03:00 자동 확정 배치 → 누락 (30,000 − 900 = **29,100원**) |

- 확정 시각이 배치 cron(`0 0 3 * * *`) 직후인 2건에만 정산 내역이 없다 → 버그 흔적이 운영 데이터에서 확인됐다(판매자 seller 1).
- 보정은 **배포 후**에 한다: 보정 INSERT는 `point_history.order_id`(이번 배포에서 생기는 컬럼)를 채워 유니크 제약으로 이중 보정을 막기 때문이다. 순서는 배포 → 컬럼·유니크 제약 확인 → `docs/sql/1-18_point_backfill.sql` STEP 4로 주문 17·19 보정(사용자 결정).
- 문서 수정: `DEPLOY_CHECKLIST.md`의 MySQL 컨테이너 이름을 서버 기준(`secondhand-mysql`)으로 바꾸고, 백업 명령에 `MYSQL_PWD`, `utf8mb4`, 완료 확인을 추가했다. 롤백 절에 DB 복구 명령을 추가했다(최후 수단).

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 1 운영 배포] 2026-12-21 ~ 22

## 배포
- 직전 운영 JAR(2026-08-22 빌드)를 `~/backup_prev.jar`로 보관했다(롤백 방법 B).
- `feat/claude-code-work`를 `main`에 `--no-ff`로 합치고 push → GitHub Actions 배포
- 기동: `Started SecondHandMarketApplication in 127.093 seconds`, ERROR·Exception 없음

## 스키마 (`ddl-auto: update`가 자동 적용 — 수동 DDL 불필요했음)

| 대상 | 결과 |
|---|---|
| `orders.cancel_idempotency_key` | VARCHAR(64), NULL 허용 |
| `point_history.order_id` | BIGINT, NULL 허용, 인덱스 |
| 유니크 `uk_point_history_order_type (order_id, type)` | 생성됨 (`Non_unique = 0`) |

## 스모크 테스트 (운영)
- 테스트 결제(운영 주문 20): `[토스 승인] 응답 200 - status: DONE` → `[결제 완료]`
- 같은 주문 환불: `[토스 취소] 응답 200 - status: CANCELED` → `[환불 완료]`
- 30분간 ERROR·WARN 없음
- 남은 확인: 비로그인 조회수(X-Real-IP), 자동 확정 배치 첫 실행(다음 날 03:00)

## 자동 확정 포인트 누락 보정 (1-18, 운영 DB)
- 대상: 2026-08-23·08-31 새벽 3시 자동 확정 배치로 CONFIRMED가 됐지만 판매 정산 내역이 없던 주문 17·19(판매자 1)
- 방법: 주문마다 한 트랜잭션에서 판매자 행 `FOR UPDATE` → `point_history`에 **order_id를 채워** INSERT(유니크 제약이 이중 보정을 막음) → `users.point` 증가. description은 `판매 정산(보정) - 상품명`

| 확인 | 보정 전 | 보정 후 |
|---|---|---|
| 판매자 1 포인트 | 96,820 | **126,040** (+120 +29,100) |
| 주문 17 정산 | 없음 | EARN 120, balance_after 96,940 |
| 주문 19 정산 | 없음 | EARN 29,100, balance_after 126,040 |

- 버그를 코드에서 찾고 → 운영 데이터에서 실제 피해 2건을 확인하고 → 이중 실행에도 안전한 방식으로 보정까지 마쳤다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 2-A] 2026-12-29 — 토큰 type·로그인 열거 방지·로그인 시도 제한·정지 시 재발급 차단

계획: `docs/BEFORE_CHANGE.md` 개정11·개정12 (Desktop 검토 반영). 범위 제외: 2-14(관리자 비밀번호), JWT 시크릿/키 관리.

## 1. 토큰 `type` 클레임 (2-1) — `JwtProvider`
- **수정**: Access Token에 `type=access`, Refresh Token에 `type=refresh`를 넣는다. `parseClaims(token, 기대타입)`이 타입이 다르면 `INVALID_TOKEN`을 던진다. `JwtFilter`·`StompAuthInterceptor`는 ACCESS만, `AuthService.reissue`는 REFRESH만 받는다. 기존 `validateToken`/`getUserId(String)`/`getRole(String)`(토큰을 매번 다시 파싱)은 `Claims`를 한 번만 파싱해 쓰는 방식으로 바꿨다.
- **이유**: 둘 다 같은 키로 서명되고 구분 정보가 없어서, 7일짜리 Refresh Token을 `Authorization: Bearer`로 보내도 인증됐다(role이 없어 `ROLE_null` 권한으로). 반대로 Access Token으로 재발급을 시도하는 것도 막을 수 없었다.
- **호환**: 배포 전에 발급된 토큰은 type이 없다 → role이 있으면 access, 없으면 refresh로 본다. 이 덕분에 배포 직후에도 로그인한 사용자가 튕기지 않는다. 이 코드에는 `TODO(제거 예정)`을 달았고, 제거 날짜는 그룹 2 배포 때 DEPLOY_CHECKLIST에 달력 날짜로 적는다(배포일 + 7일 이후 배포).
- 알 수 없는 type 값(예: `"admin"`)은 위조로 본다.

## 2. JwtFilter 응답 (2-2) — `JwtFilter`, `ErrorResponseWriter`(신규)
- **수정**: 만료면 401 `EXPIRED_TOKEN`, 위조·형식 오류·refresh 타입이면 401 `INVALID_TOKEN`. 둘 다 `ApiResponse.fail(code)` JSON으로 응답한다. 필터·Security 핸들러에서 같은 형식으로 쓰도록 `ErrorResponseWriter`를 만들었다.
- **이유**: 예전에는 어떤 실패든 "토큰이 만료되었습니다"였다. **401은 유지**했다(프론트 axios가 401일 때만 재발급하므로).

## 3. 미인증·권한 없음 JSON (N3) — `SecurityConfig`
- **수정**: 토큰 없이 보호된 API를 호출하면 403 `LOGIN_REQUIRED`, 일반 회원이 관리자 API를 호출하면 403 `ACCESS_DENIED`를 반환한다(JSON).
- **이유**: 예전에는 Spring 기본 403에 본문이 없어서 프론트가 이유를 구분할 수 없었다. 403을 유지한 이유: 401로 바꾸면 axios가 RT 없이 재발급을 시도하거나 비로그인 사용자를 로그인 화면으로 보낼 수 있다(Desktop 결정 ①).

## 4. 로그인 계정 열거 방지 (N1) — `AuthService.login`
- **수정**:
  - 없는 이메일과 틀린 비밀번호는 같은 401 `LOGIN_FAILED`("이메일 또는 비밀번호가 올바르지 않습니다")로 응답한다.
  - 없는 이메일이어도 **더미 BCrypt 해시**로 `matches()`를 돌려 응답 시간 차이를 없앤다.
  - 정지 여부(`BANNED_USER`)는 비밀번호가 맞았을 때만 알려준다.
- **이유**: 예전에는 `USER_NOT_FOUND`/`INVALID_PASSWORD` 메시지가 달라 가입 여부가 드러났다. BCrypt 비교를 건너뛰는 경로는 응답이 빨라 시간으로도 구분됐다. 비밀번호 검사 전에 정지 여부도 노출했다.

## 5. 로그인 시도 제한 (2-12) — `LoginAttemptLimiter`(신규)
- **수정**: Redis 카운터를 둔다.
  - `LF:E:{정규화 이메일}:{IP}`가 10회 실패하면 429 `LOGIN_ATTEMPTS_EXCEEDED`.
  - `LF:IP:{IP}`가 50회 실패하면 같은 429. 이메일을 바꿔 가며 대입하는 것을 막는다.
  - 창은 15분(첫 실패 시 TTL). 성공하면 이메일+IP 카운터만 초기화한다.
  - 이메일은 trim + 소문자로 정규화한다(대소문자로 우회 불가). IP는 `ClientIpResolver`(X-Real-IP)로 얻는다.
  - 상한에 걸리면 DB 조회·비밀번호 비교를 하지 않는다.
- **알려진 제한**: 같은 공인 IP(학교·회사)를 쓰는 사용자들은 IP 상한을 공유한다.

## 6. 정지 시 재발급 차단 (2-5) — `AdminService.toggleBan`, `AuthService.reissue`
- **수정**: 정지하면 즉시 `RT:{userId}`를 삭제한다. 재발급할 때 회원이 BANNED면 RT를 삭제하고 `BANNED_USER`를 반환한다.
- **이유**: 예전에는 정지돼도 Refresh Token으로 7일 동안 Access Token을 다시 받을 수 있었다.
- **알려진 제한(N7)**: 이미 발급된 Access Token은 만료(최대 15분)까지 유효하다. 요청마다 DB를 조회하지 않는 구조라서다.
- Refresh Token 회전은 하지 않는다. 프론트가 재발급 응답에서 accessToken만 저장하므로, 회전하면 다음 재발급에서 불일치가 나 전원이 로그아웃된다.

## 7. 토큰 없는 로그아웃 (N4) — `AuthService.logout`
- userId가 null이면 아무것도 하지 않는다. 예전에는 `RT:null` 키를 삭제하려 했다.

## 테스트
- 단위(신규):
  - `JwtProviderTest`(8): type, 교차 사용 거부, 호환 규칙, 알 수 없는 type, 만료/위조 구분, 다른 키
  - `JwtFilterTest`(5): access 인증, refresh 401 + 체인 중단, 만료/위조 code, 호환, 토큰 없음
  - `AuthServiceTest`(9): 같은 LOGIN_FAILED, 더미 해시 비교, 정지 노출 순서, 429 시 조회 안 함, 성공 시 초기화·type 토큰, access로 재발급 불가, 정지 회원 재발급 거부 + RT 삭제, 배포 전 RT 재발급(회전 없음), null 로그아웃
- 통합(신규) `AuthSecurityIntegrationTest`(실제 필터 체인 + Redis, 6):
  - 미인증 403 LOGIN_REQUIRED, USER가 관리자 API 호출 시 403 ACCESS_DENIED
  - refresh Bearer 401 INVALID_TOKEN, 만료 401 EXPIRED_TOKEN, 배포 전 access 통과
  - 10회 실패 후 11번째 429 + 대소문자 다른 이메일도 차단
- `OrderServiceTest`의 정지 회원 로그인 테스트는 `AuthServiceTest`로 옮겼다(시그니처 변경).
- 테스트를 고치며 발견한 점: 위조 토큰을 `토큰 + "x"`로 만들면 Base64url 디코더가 남는 비트를 버려 **서명이 그대로 통과**했다. 그래서 서명 첫 글자를 바꾸는 `tamper()`로 바꿨다(테스트 입력 문제이고 코드 버그는 아니다).
- 전체 테스트: 136개 통과(실패 0, 그룹 1 통합 테스트 포함)

## E2E (로컬, 사용자 확인 2026-12-29)
- 로그인 정상. 틀린 비밀번호와 없는 이메일에 같은 메시지가 나온다.
- 재발급: accessToken의 서명 한 글자를 바꾼 뒤 → 401 `INVALID_TOKEN` → `/api/auth/reissue` 200 → 원래 요청 재시도 200. 화면 정상.
- 정지된 계정: 재발급에 실패하고 로그아웃된다.
- 관리자 페이지 정상
- 로그인 11회 실패 → 429는 통합 테스트로만 확인했다(E2E 생략).
- 발견(프론트, 2-A와 무관한 기존 문제): accessToken을 JWT 형식이 아닌 값으로 바꾸면 `Navbar`의 토큰 디코딩 예외로 흰 화면이 된다 → BEFORE_CHANGE "프론트 후속 작업"에 기록했다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

# [그룹 2-B] 2026-12-29 — 이메일 인증·비밀번호 재설정 보안

계획: `docs/BEFORE_CHANGE.md` 2-6, N2, 개정12 ③, 개정13 (Desktop 확인: 추천안 그대로 진행)

## 1. 인증·재설정 코드 5회 실패 시 폐기 (2-6) — `EmailService`, `EmailVerificationRedisRepository`
- **수정**:
  - 가입 인증코드와 재설정 코드 모두 시도 횟수를 센다(`EV:FAIL:{email}`, `PW:FAIL:{email}`, TTL은 코드 TTL과 같음).
  - 1~4번째로 틀리면 400 `VERIFICATION_CODE_MISMATCH`, 5번째로 틀리면 **코드를 폐기**하고 429 `VERIFICATION_ATTEMPTS_EXCEEDED`를 반환한다. 폐기 뒤에는 맞는 코드를 넣어도 404 `VERIFICATION_CODE_NOT_FOUND`라서 코드를 다시 받아야 한다.
  - 시도 횟수는 **비교 전에** INCR한다 → 요청을 동시에 여러 개 보내도 5번을 넘겨 비교할 수 없다(6번째 이상은 맞는 코드여도 거부).
  - 새 코드를 저장하면 실패 카운터를 초기화한다.
  - 코드 비교는 `MessageDigest.isEqual`(상수 시간)로 한다.
- **이유**: 예전에는 횟수 제한이 없었다. 6자리 코드(100만 가지)를 대입하면 남의 이메일로 가입할 수 있었고, 재설정 코드로는 **남의 비밀번호를 바꿔 계정을 탈취**할 수 있었다.
- **결과**: 아래 쿨다운·일일 상한과 합치면 이메일당 하루 최대 50번(10통 × 5회)만 추측할 수 있다.

## 2. 메일 발송 제한 — `EmailSendLimiter`(신규)
- **수정**:
  - 쿨다운: 같은 용도와 같은 이메일은 60초에 한 번만 보낸다(`EV:COOL:`/`PW:COOL:`, SET NX) → 429 `EMAIL_SEND_TOO_FREQUENT`.
  - 일일 상한: 이메일당 10통, IP당 30통(두 용도 합산, 첫 발송부터 24시간) → 429 `EMAIL_DAILY_LIMIT_EXCEEDED`.
  - **발송 전에, 그리고 가입 여부를 확인하기 전에** 센다. 발송에 실패하면 쿨다운만 풀고 일일 횟수는 유지한다(개정13 ④).
- **이유**: 메일 폭탄, 코드 폐기 후 무한 재발급으로 하는 대입, 가입 인증메일 API(`DUPLICATE_EMAIL`)를 이용한 가입 여부 대량 조회를 막는다.
- **알려진 제한**: 같은 공인 IP를 쓰는 사용자들은 IP 상한을 공유한다.

## 3. Redis 키 이메일 정규화 (개정13 ③)
- **수정**: 인증 코드, 인증 완료, 재설정 코드, 실패 카운터, 쿨다운, 일일 상한 키의 이메일을 모두 trim + 소문자로 맞춘다(`LoginAttemptLimiter.normalizeEmail` 재사용). DB에 저장된 이메일은 그대로 둔다.
- **이유**: 대소문자만 바꿔 실패 카운터·쿨다운·상한을 우회할 수 있었다.
- 배포 영향: 배포 직전에 대문자가 섞인 이메일로 받은 코드(최대 5~10분 유효)는 찾지 못할 수 있다 → 다시 요청하면 된다.

## 4. SecureRandom + MailException 처리 (2-6) — `EmailService`
- 코드 생성을 `new Random()`(추측 가능한 의사 난수)에서 `SecureRandom`으로 바꿨다.
- `mailSender.send()`가 던지는 `MailException`(SMTP 인증·연결 실패)도 `EMAIL_SEND_FAILED`로 처리하고 error 로그를 남긴다. 예전에는 `MessagingException`만 잡아서 실제 SMTP 실패는 처리되지 않은 500이었다.

## 5. 재설정 요청에서 가입 여부 숨김 (N2) — `EmailService.sendPasswordResetEmail`, `AuthController`
- **수정**: 가입되지 않은 이메일이어도 같은 200 응답을 주고, 메일만 보내지 않는다. 메시지는 "가입된 이메일이라면 재설정 코드가 발송됩니다"로 바꿔 사실과 맞췄다.
- **이유**: 예전에는 404 `USER_NOT_FOUND`라서 가입 여부를 알 수 있었다.
- **알려진 제한**(개정13 ①): SMTP 발송이 1~3초 걸려서 가입된 이메일만 응답이 느리다. 가입 인증메일 API가 `DUPLICATE_EMAIL`을 어차피 알려주므로 비동기 발송까지는 하지 않았다.

## 6. 비밀번호 재설정·변경 시 기존 세션 무효화
- **재설정**(`AuthService.resetPassword`): 비밀번호를 저장한 뒤 `RT:{userId}`를 삭제한다. 예전 비밀번호로 로그인해 둔 기기(공격자 포함)는 더 이상 재발급할 수 없다.
- **변경**(`UserService.updatePassword`, `PATCH /api/users/me/password`): 새 토큰 쌍을 발급하고, 새 RT로 덮어써 기존 RT를 무효화한다. 응답 `data`에 `TokenResponse`가 들어간다.
  - RT가 회원당 하나라 "다른 기기만 로그아웃"은 할 수 없어서 이렇게 했다(개정13 ②).
  - **알려진 제한**: 프론트가 아직 응답 토큰을 저장하지 않는다 → 프론트를 고치기 전까지는 변경한 본인도 15분 뒤 재로그인해야 한다(프론트 후속 작업에 기록).

## 7. 정리 — `AuthController`
- 가입 인증메일 API의 중복 이메일 확인을 `EmailService`로 옮겼다. 컨트롤러에서 `UserRepository`, `CustomException`, `ErrorCode` 의존을 제거했다.
- 두 발송 API에 `ClientIpResolver`(X-Real-IP)로 구한 IP를 전달한다.

## 테스트
- 단위(신규):
  - `EmailServiceTest`(12): 틀린 코드 유지, 5번째 실패 시 폐기, 5번째에 맞히면 성공, 허용 횟수를 넘긴 동시 요청 거부, 코드 없으면 횟수를 세지 않음, 재설정 코드 폐기·유지, 제한 → 중복 체크 순서, 제한에 걸리면 조회 안 함, 없는 이메일 재설정은 예외 없이 메일 미발송, MailException → `EMAIL_SEND_FAILED` + 쿨다운 해제, 6자리 난수
  - `UserServicePasswordTest`(2): 변경 시 새 토큰 쌍 발급 + RT 덮어쓰기, 현재 비밀번호가 틀리면 토큰 유지
  - `AuthServiceTest`(+2): 재설정 시 코드 삭제 + RT 삭제, 코드가 틀리면 아무것도 바뀌지 않음
- 통합(신규) `EmailLimitIntegrationTest`(실제 Redis + 필터 체인, 7):
  - 쿨다운(대소문자 무관, 용도별 분리, TTL), 실패 시 쿨다운 해제 + 일일 횟수 유지
  - 이메일 10통 / IP 30통 상한
  - 없는 이메일 재설정 요청 200 + 두 번째 429
  - 인증코드 5회 실패 폐기 후 맞는 코드도 404
  - 재발송 시 실패 횟수 초기화 + 대문자 이메일로 인증
- 전체 159개 통과(실패 0)

## E2E (로컬, 사용자 확인 2026-12-29)
- 회원가입: 인증메일 수신 → 코드 확인 → 가입 정상
- 재발송 60초 제한 메시지, 코드 5회 오입력 후 폐기(맞는 코드도 거부)
- 비밀번호 찾기: 가입된 이메일은 코드 수신 → 재설정 → 새 비밀번호로 로그인 정상. 없는 이메일은 에러 없이 다음 단계로 넘어감
- 내 정보 → 비밀번호 변경 정상
- 확인된 알려진 제한: 없는 이메일은 응답이 즉시 오고 가입된 이메일은 SMTP 발송 시간만큼 느리다 → **고치지 않기로 재확인**(사용자 결정, 개정13 ①)
- 발견(프론트): 코드 5회 실패 후 다시 받아도 가입 화면에 이전 에러 창이 남음, 비밀번호 찾기 화면에 "코드 다시 받기" 버튼 없음 → BEFORE_CHANGE "프론트 후속 작업"에 기록
