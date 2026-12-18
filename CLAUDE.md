# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## 개요

중고거래 마켓 백엔드 — Spring Boot 4 (Java 17, Gradle). 상품, 커뮤니티 게시판, 1:1 채팅, 토스페이먼츠 결제, 판매자 포인트/출금, 관리자 기능을 제공한다. React/Vite 프론트엔드는 별도 저장소(`../secondhand-market-front`)에 있으며 `VITE_API_URL`, `@stomp/stompjs` + SockJS, 토스 클라이언트 키를 사용한다. 코드 주석과 사용자 노출 메시지는 한국어로 작성한다 — 이 관례를 유지할 것.

## 명령어

```bash
./gradlew bootRun                 # 실행 (src/main/resources/application.yaml 필요 — 설정 참고)
./gradlew build                   # 컴파일 + 테스트
./gradlew bootJar -x test         # CI에서 빌드하는 방식
./gradlew test                    # 전체 테스트
./gradlew test --tests "com.secondHand.SecondHandMarket.domain.order.OrderServiceTest"
./gradlew test --tests "*OrderServiceTest.메서드명"
```

Windows에서는 `gradlew.bat`을 쓰거나 Git Bash에서 `./gradlew`를 사용한다. Swagger UI: `/swagger-ui.html`.

⚠️ IntelliJ로 백엔드를 실행 중이면 그 프로세스가 `build/classes`를 클래스패스로 쓴다. 이때 터미널에서 `./gradlew clean`/`test`를 돌리면 서로 산출물을 덮어써 `NoClassDefFoundError`가 난다 — 백엔드를 끄거나 init 스크립트로 빌드 디렉터리를 분리해서(`layout.buildDirectory = file(...)`) 테스트한다.

## 설정

- `application.yaml`(및 `application-*.yaml`)은 시크릿이 들어 있어 **gitignore** 대상이다. 커밋된 템플릿은 `application.yaml.example`. `prod` 프로필 정의: MySQL `localhost:3307`, Redis `localhost:6379`, Gmail SMTP, JWT 시크릿, AWS S3(`secondhand-market-images`, ap-northeast-2), 토스 시크릿 키. 사용 환경변수: `DB_USERNAME`, `MAIL_USERNAME` 등.
- `applicationDev.yaml`은 `dev` 프로필 버전이다(H2 인메모리 MySQL 모드, `ddl-auto: create-drop`, `data.sql` 시딩, `/h2-console`). 파일명 규칙상 Spring이 자동으로 읽지 않으므로, 사용하려면 내용을 `application.yaml`에 옮겨 넣어야 한다.
- Redis는 모든 프로필에서 필수다(리프레시 토큰, 이메일 인증, 게시글 조회수 중복 방지, 채팅 Pub/Sub).
- `@SpringBootTest` 테스트(예: `OrderServiceConcurrencyTest`)는 현재 `application.yaml` 기준으로 전체 컨텍스트를 띄우므로 DB + Redis가 실행 중이어야 한다. `OrderServiceTest`는 순수 Mockito 단위 테스트다.

## 배포

`.github/workflows/deploy.yml`: `main` 푸시 → `bootJar -x test` → JAR를 서버로 scp → `docker compose up --build -d backend`. CI에서 테스트는 실행되지 않는다.

## 아키텍처

패키지 루트 `com.secondHand.SecondHandMarket`:
- `domain/<기능>/{controller,dto,entity,repository,service}` — 기능: `admin, auth, board, chat, order, point, product, user`. user의 리포지토리 패키지는 대문자 `domain.user.Repository`임에 주의.
- `global/` — `config`(Security, Redis, WebSocket, S3, Swagger, CORS), `jwt`, `exception`, `response`, `entity/BaseEntity`, `util/SecurityUtil`.

### 공통 규칙
- **응답**: 컨트롤러는 `ApiResponse.ok(data)` / `ApiResponse.ok(message, data)`로 `ResponseEntity<ApiResponse<T>>`를 반환한다.
- **예외**: `new CustomException(ErrorCode.X)`를 던진다. 새 에러는 `ErrorCode` enum에 추가(HttpStatus + 한국어 메시지). `GlobalExceptionHandler`가 `CustomException`, `@Valid` 실패(첫 번째 필드 메시지, 400), 낙관적 락 실패(409 `PRODUCT_CONFLICT`)를 처리한다.
- **인증**: Stateless JWT. `JwtFilter`가 `userId`(Long)를 principal로, `ROLE_<role>`을 권한으로 설정한다. 컨트롤러에서는 `@AuthenticationPrincipal Long userId`로 꺼낸다. 본인 또는 관리자 권한 확인에는 `SecurityUtil.getCurrentUserRole()`(`"ADMIN"`/`"USER"` 반환)을 쓴다. 리프레시 토큰은 Redis `RT:{userId}`에 저장된다. URL 접근 규칙은 `SecurityConfig`에 모여 있으므로 새 공개/관리자 엔드포인트는 반드시 여기에 등록한다(`/api/admin/**`, `/api/point/admin/**`는 ADMIN 필요).
- **CORS**는 `SecurityConfig`와 `WebMvcConfig` 양쪽에 설정되어 있다. 허용 Origin 추가 시 둘 다 수정할 것.
- 엔티티는 `BaseEntity`를 상속한다(JPA Auditing `createdAt`/`updatedAt`, 메인 클래스에 `@EnableJpaAuditing`). 상태 변경은 명시적 `save()`보다 엔티티 메서드 + Dirty Checking으로 처리한다.
- Redis 키 prefix: `RT:` 리프레시 토큰, `EV:` 이메일 인증, `chat:{roomId}` Pub/Sub 채널.

### 채팅 (WebSocket + Redis Pub/Sub)
STOMP 엔드포인트 `/ws-chat`(SockJS). 클라이언트는 `/pub/chat/{roomId}`로 전송하고 `/sub/chat/{roomId}`를 구독한다. `StompAuthInterceptor`가 STOMP `CONNECT` 시점에 JWT를 검증한다(HTTP `/ws-chat/**`는 permitAll). 흐름: `ChatController` → `ChatService` 저장 → `ChatPublisher`가 Redis `chat:{roomId}`에 발행 → `ChatSubscriber`(`chat:*` 구독) → `SimpMessagingTemplate`으로 `/sub/chat/{roomId}`에 브로드캐스트. 이 구조로 여러 서버 인스턴스 간 채팅이 공유된다.

### 주문 & 결제 (토스)
주문 상태 `READY → CONFIRMING → PAID → CONFIRMED`(또는 `CANCELLED`, 환불 중 `CANCELLING`), 상품 상태 `SALE → RESERVED → SOLD`.
1. `OrderService.createReady` — 생성한 `tossOrderId`로 READY 주문/결제를 만들고, 가격을 스냅샷하며, 상품을 `RESERVED`로 바꾼다. `Product`에 `@Version`이 있어 동시 예약 시 `PRODUCT_CONFLICT`로 실패한다(`OrderServiceConcurrencyTest` 참고). 상품이 RESERVED일 때: 본인 READY 주문이 있으면 그 주문을 조건부 `READY → CANCELLED`(삭제 아님)하고 예약을 이어받아 새 주문을 만들며, 없으면 409 `PRODUCT_RESERVED`. `expireReadyOrders` 배치가 30분 지난 READY를 취소하고 상품을 SALE로 되돌린다(주문 UPDATE가 1건일 때만). 진행 중인 주문(`OrderStatus.ACTIVE` = READY/CONFIRMING/PAID/CANCELLING)이 있으면 판매자는 상품 상태 변경·수정·삭제를 할 수 없고(409 `PRODUCT_HAS_ACTIVE_ORDER`, SOLD는 되돌릴 수 없음), 관리자 삭제는 `prepareProductDeletionByAdmin` 규칙(READY 취소 / CONFIRMING·CANCELLING이면 거부 / PAID는 경고 후 허용)을 따른다. 상품 상태 변경 규칙: 주문 처리 경로(결제 완료·실패, 환불 완료, READY 취소·만료)는 `ProductRepository.updateStatusForOrder`(조건부 `status IN (:from)` + `version = version + 1`)로 바꿔 토스 처리 후 version 충돌로 실패하지 않게 하고, 예약(`createReady`)과 판매자 변경은 엔티티 `updateStatus()`(낙관적 락)를 쓴다. 상품을 바꾸는 벌크 UPDATE는 반드시 version을 올린다(조회수만 예외).
2. `OrderService.confirmPayment` — 트랜잭션 없이(`NOT_SUPPORTED`) 실행되며 DB 트랜잭션과 토스 호출을 겹치지 않는다. ① `OrderStatusUpdater.startConfirming`(REQUIRES_NEW)이 본인·금액(DB `totalPrice`)·상태를 검증하고 조건부 UPDATE로 READY→CONFIRMING 커밋 ② `TossPaymentService.confirm`(DB 금액 전송) ③ `PaymentResultHandler`가 판단: 승인 200이어도 `status==DONE`+금액 일치일 때만 성공, 오류/무응답이면 토스 조회 결과로 판단(4xx `ALREADY_PROCESSED_PAYMENT`도 조회가 DONE이면 성공) ④ `completePayment`/`failPayment`(조건부 UPDATE). 응답: 성공 200, 실패 확정 400 `PAYMENT_CONFIRM_FAILED`, 판단 보류 409 `PAYMENT_IN_PROGRESS`(CONFIRMING 유지). 판단 규칙 표는 `docs/BEFORE_CHANGE.md` 1-4 "[실측 2026-12-18]".
3. 정합성 복구: 주문 상태 전이는 모두 `OrderRepository.updateStatusIf`(조건부 UPDATE + `updatedAt = :now`)로만 한다 — 사용자 요청·웹훅·배치가 동시에 처리해도 한쪽만 이긴다. `WebhookController`(`/api/webhook`, permitAll)는 payload의 status를 믿지 않고 토스 조회로 재확인하며 항상 200을 반환한다. `PaymentSyncScheduler.syncConfirmingOrders`는 5분마다 CONFIRMING이 된 지 2분 지난 주문을 건별 트랜잭션으로 토스 조회해 확정한다(토스 404 "결제 없음"을 실패로 보는 것은 배치에서만).
4. 취소(`OrderService.cancel`, `NOT_SUPPORTED`): READY는 토스 호출 없이 CANCELLED(결제 CANCELLED). PAID는 조건부 `PAID → CANCELLING`(+ 시도마다 새 `cancelIdempotencyKey`) → 토스 취소 API(`Idempotency-Key`) → 판단: 200 CANCELED면 완료(CANCELLED/REFUNDED/SALE), 확실한 4xx면 조회해서 DONE이면 PAID 복구, 무응답/5xx/409 처리 중이면 DONE이어도 CANCELLING 유지(409 `REFUND_IN_PROGRESS`). `syncCancellingOrders` 배치가 10분 지난 CANCELLING을 토스 조회로 확정. 구매 확정(`confirmOrder`, 자동 확정 배치)도 조건부 `PAID → CONFIRMED`라 환불과 동시에 와도 한쪽만 이긴다. 취소/실패 시 상품은 `SALE`로 복구된다.
5. 구매 확정: 수동(`confirmOrder`)과 자동(`autoConfirmOrders`, 매일 03:00, 결제일 `COALESCE(paidAt, createdAt)` 기준 7일)이 모두 `OrderStatusUpdater.confirmPurchase`(REQUIRES_NEW)를 쓴다 — 조건부 `PAID → CONFIRMED`가 성공했을 때만 같은 트랜잭션에서 `PointService.earnSaleProceeds`로 판매자에게 수수료 3%(`price * 3 / 100` 정수 연산)를 뺀 포인트를 적립하고 `PointHistory`(order_id 포함)를 기록한다. `point_history (order_id, type)` 유니크 제약이 이중 적립을 막는다.
6. `PointService`: 포인트가 바뀌는 곳(정산·출금 신청·거절 환원)은 `lockUser()`로 회원을 잠금 읽기(`refresh(PESSIMISTIC_WRITE)`)한다 — `@Lock` 쿼리는 1차 캐시에 이미 있는 엔티티의 예전 값을 돌려줄 수 있어 쓰지 않는다. 출금 승인/거절은 `WithdrawalRepository.findByIdForUpdate`로 잠근다. 락 순서는 주문/출금 신청 → 회원. 모든 변동은 `PointHistory`에 기록된다(차감은 음수, 거절 환원은 REFUND). 기존 누락 정산 보정 SQL: `docs/sql/1-18_point_backfill.sql`.

레거시 Mock 결제 경로(`POST /api/orders`, `OrderService.create`)는 결제 없이 PAID 처리되는 보안 구멍이라 삭제됐다(docs/CHANGELOG.md 1-1). 주문은 반드시 `createReady` → 토스 결제창 → `confirmPayment` 흐름을 거친다.

### 이미지
`ImageService`는 S3의 `products/{uuid}.확장자`에 업로드하고 S3 공개 URL을 저장한다. 예전 로컬 디스크(`uploads/`) 구현은 주석 처리되어 있다.



### 지침
깃허브 커밋메세지는 한글로 한다.
수정해야할 사항들 먼저 docs/BEFORE_CHANGE.md에 내가 먼저 볼 수 있게 적어줘.

코드 수정 시 docs/CHANGELOG.md에 빠짐없이 기록해줘. 수정한 부분, 이유, 결과 자세히 적어줘. 
수정할 것들이 여러개라 주제나 기능이 다르다면 구분선을 ㅡㅡㅡㅡ이걸로 해서 구분해서 적어줘.
그리고 항상 수정 후에는 무조건 테스트를 돌려봐서 문제가 없는지 체크해.
주석 자세히 달아줘.