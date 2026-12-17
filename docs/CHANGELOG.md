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
