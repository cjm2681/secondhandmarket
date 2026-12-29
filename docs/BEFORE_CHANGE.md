# 수정 예정 사항 (BEFORE_CHANGE)

> 최초 작성: 2026-12-17 / 개정: 2026-12-17 (Claude Code ↔ Claude Desktop 크로스체크 10회 반영 / 그룹 2 개정11: 2026-12-22, 개정12: 2026-12-29)
> 범위: 백엔드 전체 (프론트엔드는 이후 별도 진행 — 맨 아래 "프론트 후속 작업" 참고)
> 진행 방식: 그룹 1 → 2 → 3 → 4 순서로 수정하고, 그룹마다 테스트를 실행한 뒤 결과를 보고한다.
> 결정 사항: PAID 주문 취소 시 **토스 결제취소 API를 호출해 실제로 환불**한다.

각 항목은 **문제 → 발생 시나리오 → 수정 방향** 순서로 적었다. 크로스체크로 추가·변경된 내용에는 `[개정]` 표시를 붙였다.

## 공통 설계 원칙 [개정]
1. **DB 락과 외부 API(토스) 호출을 겹치지 않는다.**
   - 짧은 트랜잭션에서 상태를 검증하고 중간 상태(CONFIRMING / CANCELLING)로 바꾼 뒤 커밋한다.
   - 토스 호출은 트랜잭션 밖에서 한다.
   - 결과는 다시 짧은 트랜잭션으로 반영한다.
2. **상태 전이는 조건부로 한다.**
   - READY → CONFIRMING, READY → CANCELLED(만료) 같은 전이는 `UPDATE ... WHERE id = ? AND status = 'READY'`로 처리한다.
   - 영향 받은 row가 0이면 다른 쪽이 먼저 처리한 것이므로 아무것도 하지 않는다.
   - 이유: `Orders`에는 `@Version`이 없어서 엔티티 저장 방식이면 오래된 상태로 덮어쓰게 된다.
   - [개정3] **벌크 UPDATE는 `@LastModifiedDate`가 동작하지 않는다**(영속성 컨텍스트를 거치지 않음). 배치는 "N분 지난 CONFIRMING/CANCELLING"을 `updatedAt` 기준으로 판단하므로, **조건부 UPDATE 쿼리에 `o.updatedAt = :now`를 직접 넣는다.** 별도 `statusChangedAt` 컬럼은 두지 않는다. `Orders`는 상태 외에 나중에 바뀌는 필드가 없어서 `updatedAt`이 곧 상태 변경 시각이다.
     - 넣지 않으면 생기는 일: 13:00 생성 → 13:20 CONFIRMING 전환(`updatedAt`은 13:00 그대로) → 배치가 "20분 지난 CONFIRMING"으로 보고, 토스 승인이 진행 중인데 끼어든다.
   - [개정6] **CONFIRMING에서 나가는 전이도 조건부로 한다.** CONFIRMING 주문을 건드리는 곳이 사용자 요청, 웹훅, 배치 세 군데이고, 웹훅은 대기 시간 없이 바로 들어온다.
     - `CONFIRMING → PAID`, `CONFIRMING → CANCELLED`(`failPayment`)도 `WHERE status = 'CONFIRMING'` 조건부 UPDATE(+ `updatedAt = :now`)로 처리한다.
     - 영향 받은 row가 0이면 다른 경로가 이미 처리한 것이므로 결제·상품은 건드리지 않는다.
   - [개정4] `:now`는 DB의 `NOW()`가 아니라 **Java에서 `LocalDateTime.now()`로 넘긴다.** `@LastModifiedDate`도 Java 시간을 쓰므로 기준이 같아야 한다. 지금은 백엔드와 MySQL 컨테이너가 둘 다 `TZ=Asia/Seoul`이지만, 한쪽만 바뀌면 "N분 경과" 판단이 어긋난다.
   - 같은 트랜잭션에서 벌크 UPDATE 뒤에 엔티티를 다시 읽는 경우에는 `@Modifying(clearAutomatically = true)`도 함께 쓴다. 그래야 오래된 1차 캐시 값을 읽지 않는다.
3. **중간 상태에는 반드시 복구 배치가 있다.**
   - CONFIRMING: 기존에 있음.
   - CANCELLING: 신규.
   - 배치와 웹훅은 토스 조회 API 결과만 믿는다.
4. **결제 실패 처리는 `OrderStatusUpdater.failPayment()` 하나로 모은다.** [개정10 — 구현에 맞게 수정: 조건부 UPDATE가 필요해 엔티티 메서드가 아닌 `OrderStatusUpdater`에 둠]
   - 승인 실패 되돌리기, 웹훅 ABORTED/EXPIRED, 배치 실패 처리가 모두 이 메서드를 쓴다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 그룹 1. 결제 · 주문 · 포인트 (돈이 걸린 보안/버그 — 최우선)

### 1-1. 레거시 Mock 결제 API로 무료 구매 가능 🔴
- **문제**: `POST /api/orders`(`OrderService.create`)는 결제 없이 바로 PAID와 SOLD로 바꾼다.
- **시나리오**: 이 API를 직접 호출 → 결제 없이 판매 완료 → 구매 확정 → 판매자 포인트 적립 → 출금 신청으로 실제 돈이 나간다.
- **수정**: 프론트에서 이미 주석 처리되어 쓰이지 않으므로 `OrderController.create`, `OrderService.create`, `OrderRepository.existsByBuyerIdAndProductId`를 삭제한다.

### 1-2. 웹훅 위조로 결제 완료 처리 가능 🔴
- **문제**: `/api/webhook/toss`는 permitAll이고, payload의 `status`를 그대로 믿는다. `data`가 없으면 NPE가 난다.
- **시나리오**: CONFIRMING 주문에 `{"eventType":"PAYMENT_STATUS_CHANGED","data":{"orderId":"ORDER-...","status":"DONE"}}`를 보내면 결제 없이 PAID와 SOLD가 된다.
- **수정**:
  - 웹훅은 "상태가 바뀌었다는 알림"으로만 쓴다. orderId로 **토스 조회 API를 다시 호출**해서 나온 실제 상태로 처리한다.
  - 처리 로직은 서비스(`PaymentResultHandler`)로 옮겨 배치와 같은 코드를 쓰게 한다.
  - [개정] 토스 재조회가 실패하거나(UNKNOWN) 처리 중 예외가 나도 **항상 200을 반환**한다(토스의 무한 재전송 방지). 복구는 배치가 맡는다.

### 1-3. 취소된 주문도 결제 승인 가능 🔴
- **문제**: `confirmPayment`는 주문이 PAID인지만 확인한다.
- **시나리오**: 주문 취소(상품이 SALE로 돌아가 다른 사람이 구매 중) → 이전 결제창의 성공 콜백이 늦게 도착 → 토스 승인 + SOLD → **이중 판매**.
- **수정**:
  - PAID면 지금처럼 성공을 반환한다.
  - READY → CONFIRMING 전환은 **조건부 UPDATE**로 한다(공통 원칙 2). 실패하면 새 에러코드 `ORDER_INVALID_STATUS`를 던진다.
  - 그 외 상태(CANCELLED, CONFIRMED 등)도 `ORDER_INVALID_STATUS`로 거부한다.
  - [개정3] 이미 **CONFIRMING**인 주문에 승인 요청이 또 오면(더블클릭, 새로고침) `PAYMENT_IN_PROGRESS`(409, "결제 처리 중입니다")를 반환한다. "잘못된 상태"가 아니라 "처리 중"이라는 의미가 드러나게 하기 위해서다. (결과 불명일 때도 같은 409 — 2-13 참고)

### 1-4. 토스 승인 실패 처리 🔴 [개정]
- **문제**: 토스 승인이 실패해도 되돌리는 코드가 없어서, 주문은 CONFIRMING, 상품은 RESERVED로 잠긴다.
- **주의(크로스체크)**: 4xx를 모두 "실패"로 보면 안 된다. 같은 결제에 승인 요청이 두 번 가면 두 번째 응답은 `ALREADY_PROCESSED_PAYMENT` 계열 4xx인데, **실제로는 결제가 성공한 상태**다. 이걸 실패로 처리하면 돈은 빠졌는데 주문이 취소되고 상품이 재판매된다.
- **수정**:
  - 승인 요청이 **어떤 이유로든** 실패하면(4xx/5xx/타임아웃) 바로 실패 처리하지 않는다. **토스 조회 API로 실제 상태를 다시 확인**한 뒤 처리한다.
    - `DONE` → PAID/SOLD(성공 처리)
    - `ABORTED`/`EXPIRED`/`CANCELED` → `failPayment()`(CANCELLED, 상품 SALE)
    - 그 외 또는 조회 실패 → CONFIRMING으로 두고 배치에 맡긴다.
  - 조회 결과가 명확한 실패일 때만 되돌린다. 되돌리는 작업은 `OrderStatusUpdater`(REQUIRES_NEW)가 조건부로 처리한다.
  - **승인 전 결제의 조회 응답(404인지, `IN_PROGRESS`/`READY` 등 상태값인지)은 추측으로 정하지 않는다.** 구현 전에 토스 테스트 키로 실제 응답을 확인하고, 그 결과를 CHANGELOG에 남긴다. "N분 경과 + 특정 응답이면 실패" 규칙도 실측한 뒤에 정한다.

#### [실측 2026-12-18] 토스 테스트 키로 확인한 응답 + 공식 문서 → 1-4·1-7·1-17 판단 규칙 확정안

**직접 호출해서 확인한 것** (테스트 키, curl)

| 요청 | 응답 |
|---|---|
| 결제창을 거치지 않은 orderId 조회 `GET /v1/payments/orders/{orderId}` | **404 `NOT_FOUND_PAYMENT`** "존재하지 않는 결제 정보 입니다." |
| 존재하지 않는 paymentKey로 승인 `POST /v1/payments/confirm` | **404 `NOT_FOUND_PAYMENT`** |
| 존재하지 않는 paymentKey로 취소 `POST /v1/payments/{key}/cancel` (멱등키 포함) | **404 `NOT_FOUND_PAYMENT`** |

**공식 문서로 확인한 것** (docs.tosspayments.com — 오류 코드 / Payment 객체 / 멱등키)
- 결제 상태:
  - `READY`(인증 전), `IN_PROGRESS`(인증 완료, 승인 대기), `DONE`(승인 완료)
  - `CANCELED`(전액 취소), `PARTIAL_CANCELED`(부분 취소), `ABORTED`(승인 실패), `EXPIRED`(유효시간 경과)
  - `WAITING_FOR_DEPOSIT`(가상계좌 입금 대기)
- **인증 후 10분 안에 승인하지 않으면 `IN_PROGRESS` → `EXPIRED`**로 바뀐다.
- 승인 API 오류:
  - `400 ALREADY_PROCESSED_PAYMENT`(이미 처리된 결제), `400 PROVIDER_ERROR`(일시 오류, 재시도 권장)
  - `403 REJECT_CARD_PAYMENT`(한도 초과/잔액 부족)
  - 500대: `FAILED_PAYMENT_INTERNAL_SYSTEM_PROCESSING`, `FAILED_INTERNAL_SYSTEM_PROCESSING`, `FAILED_CARD_COMPANY_RESPONSE`, `UNKNOWN_PAYMENT_ERROR`
- 취소 API 오류: `400 ALREADY_CANCELED_PAYMENT`(이미 취소됨), `404 NOT_FOUND_PAYMENT`
- 조회 API 오류: `404 NOT_FOUND_PAYMENT`, `404 NOT_FOUND_PAYMENT_SESSION`(세션 만료)
- **멱등키**:
  - 같은 키로 다시 요청하면 실제 처리를 하지 않고 **첫 요청과 같은 응답**을 준다. 첫 요청이 실패였다면 실패 응답이 그대로 다시 온다.
  - 키는 15일 동안 유효하다.
  - 첫 요청이 아직 처리 중이면 `409 IDEMPOTENT_REQUEST_PROCESSING`이 온다(다시 요청해서 확인하라고 안내됨).
  - 모든 POST API에서 쓸 수 있고, GET은 원래 멱등이다.
  - → Desktop의 지적이 맞다. **같은 키로 재시도해도 결과가 바뀌지 않으므로, 의미가 있는 것은 응답을 못 받았을 때(타임아웃)와 409 처리 중일 때뿐이다.**

**실측하지 못한 것**
- 실제 결제창 인증을 거친 `IN_PROGRESS` 결제의 조회 응답, 이중 승인 시 `ALREADY_PROCESSED_PAYMENT`, 이중 취소 시 `ALREADY_CANCELED_PAYMENT`는 브라우저 결제창이 필요해서 curl로는 재현할 수 없다.
- 위 내용은 공식 문서를 근거로 한다. 1-B 구현 후 로컬에서 결제창으로 **E2E 확인**을 권장한다(아래 확정안 마지막 줄).

**→ 판단 규칙 확정안 (승인 실패 시 / CONFIRMING 배치 / 웹훅 공통)**

승인 요청이 어떤 이유로든 실패하거나(4xx/5xx/타임아웃) 배치·웹훅이 CONFIRMING 주문을 점검할 때, `GET /v1/payments/orders/{tossOrderId}` 조회 결과로 결정한다.

| 조회 결과 | 처리 | 근거 |
|---|---|---|
| `DONE` + 금액 일치 | **성공** 처리(PAID/SOLD, 조회된 paymentKey 저장) | `ALREADY_PROCESSED_PAYMENT` 함정 해결 |
| `DONE` + 금액 불일치 | 처리하지 않음, `log.error`(관리자 확인) | 복구 경로 방어 |
| `ABORTED` / `EXPIRED` / `CANCELED` | `failPayment()` → CANCELLED, 상품 SALE | 확정된 실패 |
| `404 NOT_FOUND_PAYMENT` | **배치에서만** `failPayment()`. 사용자 요청 경로에서는 409 `PAYMENT_IN_PROGRESS`로 응답하고, 배치가 2분 뒤에 판정한다 [개정6] | 토스에 이 주문의 결제 자체가 없음 → 돈이 빠졌을 수 없음 (실측). 단, 404는 "우리가 조회에 쓰는 orderId가 결제창에 넘긴 값과 다를 때(형식 버그)"에도 나온다 → 즉시 실패 처리하지 않고, E2E ①에서 정상 결제 후 조회가 `DONE`인지 반드시 확인한다(404 규칙 전체의 전제) |
| `IN_PROGRESS` / `READY` | CONFIRMING 유지 → 배치가 다시 확인(10분 뒤 토스가 `EXPIRED`로 바꾸면 그때 실패 처리) | 일시 오류(`PROVIDER_ERROR` 등)로 승인만 안 된 상태 |
| 조회 자체 실패(타임아웃/5xx/`NOT_FOUND_PAYMENT_SESSION` 등) | CONFIRMING 유지 → 배치 | 판단 불가 |
| [개정6] **표에 없는 상태** (`WAITING_FOR_DEPOSIT`, `PARTIAL_CANCELED` 등) | CONFIRMING 유지 + `log.error`(관리자 확인) | 정의하지 않은 상태를 성공이나 실패로 추측하지 않는다 |

- [개정6] **승인 API가 200을 돌려줘도 응답 본문의 `status == DONE`이고 `totalAmount == totalPrice`일 때만 성공**으로 처리한다.
  - 가상계좌는 승인이 200이어도 `WAITING_FOR_DEPOSIT`(입금 전)이다. "200이면 성공"이면 입금 없이 PAID/SOLD가 된다.
  - 200이지만 DONE이 아니면 위 표의 해당 행대로 처리한다.
  - 프론트 확인 결과(`ProductDetailPage.jsx`): `requestPayment('카드', ...)`로 **카드만** 연다. 하지만 클라이언트 코드는 조작할 수 있으므로 백엔드 검증은 필수다.
- [개정6] 토스 승인 요청에 넘기는 `amount`는 클라이언트 값이 아니라 **DB의 `totalPrice`**로 한다(지금은 검증 후 `request.getAmount()`를 넘기고 있음 — 값은 같지만 출처를 서버로 고정).

- 배치는 `updatedAt`(CONFIRMING 전환 시각)에서 **2분 이상 지난** CONFIRMING만 점검한다. 사용자 요청이 아직 토스 승인을 기다리는 중(요청 타임아웃 30초)인 주문에 배치가 끼어들지 않게 하기 위해서다.
  - 404 판정도 이 대기 시간이 지난 뒤에만 적용한다.
- 사용자 응답:
  - 성공 → 200
  - 실패 확정 → 400 `PAYMENT_CONFIRM_FAILED`
  - CONFIRMING 유지 → 409 `PAYMENT_IN_PROGRESS`
- 취소(1-7, 1-C 단계)도 같은 표를 쓴다.
  - `CANCELED`면 완료.
  - `DONE`이면 PAID로 되돌리고 `log.error`.
  - 조회 실패면 CANCELLING 유지.
  - [개정6] **재시도는 하지 않는다**(1-17과 통일). 멱등키는 취소 시도마다 새로 만든다(1-7 참고). 그래서 사용자가 다시 취소를 누르는 것이 곧 재시도가 된다.
- 구현 후 E2E (결과는 CHANGELOG에 남긴다):
  - ① 정상 결제 → **조회 API가 `DONE`을 돌려주는지** 확인 (404 규칙의 전제)
  - ② 결제 중 실패 카드
  - ③ [개정6] 이중 승인: ①의 실제 paymentKey/orderId/amount로 confirm을 curl로 한 번 더 → `ALREADY_PROCESSED_PAYMENT` 확인. (새로고침은 우리 서버가 409/200으로 먼저 걸러서 토스까지 가지 않으므로 curl로 확인한다)
  - ④ [개정6] 이중 취소: 그 결제를 curl로 2번 취소 → `ALREADY_CANCELED_PAYMENT` 확인. 같은 키/다른 키로 멱등키 동작도 확인한다.
  - ⑤ [개정6] IN_PROGRESS: 결제창 인증까지만 하고 성공 URL에서 confirm 요청을 막는다(개발자도구 요청 차단). 그 상태로 조회 → `IN_PROGRESS`, 10분 뒤 → `EXPIRED` 확인.
- [개정6] 알려진 동작:
  - `IN_PROGRESS`로 CONFIRMING이 유지되면 사용자는 다시 승인할 수 없다(409). 토스가 10분 뒤 `EXPIRED`로 바꾸면 배치가 취소하고, 사용자는 처음부터 다시 구매하면 된다. 돈은 빠지지 않으므로 안전하고 드문 경우다.
  - 금액 불일치로 CONFIRMING이 남으면 배치가 5분마다 같은 `log.error`를 남긴다. 발생 가능성이 거의 없어 지금은 그대로 둔다.

### 1-5. 결제 실패 복구 코드가 항상 예외로 실패 🔴
- **문제**: `Orders.cancel()`은 PAID/READY만 허용하는데, 웹훅과 배치는 **CONFIRMING** 주문에 `cancel()`을 호출한다.
- **시나리오**: 토스 결과가 ABORTED/EXPIRED → `ORDER_CANNOT_CANCEL` 예외 → 웹훅은 500(토스 계속 재전송), 배치는 매번 실패 → 주문과 상품이 잠긴 채 남는다.
- **수정**:
  - [개정7 — 구현에 맞게 수정] 결제 실패 처리는 엔티티 메서드가 아니라 **`OrderStatusUpdater.failPayment()`**(조건부 UPDATE `CONFIRMING → CANCELLED`) 하나로 모았다. 1-4·웹훅·배치가 모두 이 메서드만 쓴다(공통 원칙 4). 조건부 UPDATE는 엔티티 메서드로 구현할 수 없기 때문이다.
  - 결제 상태는 `REFUNDED` 대신 `CANCELLED`로 둔다(그동안 쓰이지 않던 enum 값을 사용).

### 1-6. 배치 복구 시 paymentKey가 빈 문자열로 저장됨 🟠
- **문제**: `payment.confirm(payment.getPaymentKey())`를 호출하는데 저장된 값이 `""`다. 상태 파싱도 문자열 `indexOf`로 한다.
- **시나리오**: 복구된 주문은 paymentKey가 없어서 나중에 환불(취소 API)이 불가능하다.
- **수정**:
  - 토스 조회 응답에서 `status`와 `paymentKey`를 함께 받는다(`TossPaymentInfo` record).
  - [개정3] `TossPaymentInfo`에 **`totalAmount`**도 받는다. 웹훅과 배치가 DONE으로 복구하기 전에 `order.totalPrice`와 같은지 검증하고, 다르면 처리하지 않고 `log.error`로 관리자 확인 대상으로 남긴다. 복구 경로는 사람이 보지 않는 곳이라 방어 코드를 둔다.
  - [개정] JSON 파싱은 **`TossPaymentService` 안에서 자체 생성한 Jackson 3 `JsonMapper` 인스턴스**를 쓴다. `RedisConfig`의 Jackson2 `ObjectMapper` 빈은 주입받지 않는다(그룹 3에서 그 빈을 삭제해도 영향이 없게).

### 1-7. PAID 주문 취소 시 실제 환불이 되지 않음 🔴 [개정]
- **문제**: `cancel()`은 DB 상태만 REFUNDED로 바꾸고 토스에는 아무 요청도 보내지 않는다. READY 취소도 결제를 REFUNDED로 기록한다.
- **수정 (공통 원칙 1을 따름 — 락을 잡은 채 토스를 호출하지 않는다)**:
  1. 짧은 트랜잭션: 상태를 검증하고 **조건부 UPDATE `PAID → CANCELLING`**(+ 멱등키 저장)으로 바꾼 뒤 커밋한다. [개정10 — 구현에 맞게 수정: 주문 락을 따로 잡지 않고 조건부 UPDATE가 그 행을 커밋까지 잠금]
  2. 트랜잭션 밖: 토스 취소 API(`POST /v1/payments/{paymentKey}/cancel`)를 호출한다. **`Idempotency-Key` 헤더**를 붙여서, 같은 취소 시도 안에서 중복 요청이 생겨도 이중 취소가 되지 않게 한다.
     - [개정6] **멱등키를 주문마다 고정하면 안 된다.** 첫 취소가 확실한 실패(4xx)로 끝나 PAID로 되돌린 뒤 사용자가 다시 취소하면, 같은 키라서 **15일 동안 첫 실패 응답만 반복**되어 환불할 수 없게 된다.
     - → **CANCELLING으로 바꿀 때마다 새 키(UUID)를 만들어 주문에 저장**한다(`orders.cancel_idempotency_key` 컬럼, nullable — `ddl-auto: update`로 자동 추가). 같은 시도 안에서는 그 키를 다시 쓰고, PAID로 되돌린 뒤 새로 취소하면 새 키를 만든다.
     - [개정4] 멱등키는 보통 "같은 키로 다시 요청하면 **첫 요청의 응답을 그대로** 돌려주는" 방식이다. 그렇다면 첫 요청이 실패로 기록된 경우 같은 키로 재시도해도 같은 실패만 돌아온다. 재시도가 의미 있는 건 타임아웃처럼 응답을 못 받은 경우뿐이다.
     - **구현 전에 토스 공식 문서로 멱등키의 동작(키 유효기간, 첫 요청이 처리 중일 때의 응답 등)을 확인**하고 CHANGELOG에 남긴다.
  3. 짧은 트랜잭션:
     - 토스 취소 성공 → 주문 CANCELLED, 결제 REFUNDED, 상품 SALE.
     - [개정3] **취소 요청이 어떤 이유로든 실패하면(4xx/5xx/타임아웃) 바로 판단하지 않고 토스 조회로 확인한다.** 1-4와 같은 규칙이다. 토스 취소 API도 `ALREADY_CANCELED_PAYMENT` 같은 4xx가 실제로는 성공인 경우가 있다(재시도했는데 첫 요청이 이미 성공한 경우). 이걸 실패로 보고 PAID로 되돌리면 **환불은 됐는데 주문은 결제 완료 상태**로 남는다.
       - 조회 결과 `CANCELED` → 완료 처리(위와 동일)
       - 조회 결과 `DONE` → PAID로 되돌리고 에러(`PAYMENT_CANCEL_FAILED`)를 반환 (1-17 배치도 같은 규칙)
       - 판단 불가(조회 실패 등) → CANCELLING 유지 후 1-17 배치에 맡기고, 사용자에게는 "환불 처리 중"으로 응답
- READY 취소(결제 전)는 토스를 호출할 필요가 없다. 주문·결제를 CANCELLED, 상품을 SALE로 바꾼다(조건부 UPDATE).
- `OrderStatus`에 `CANCELLING`이 추가된다. `orders.status`는 `VARCHAR(20)`으로 명시되어 있어 DB 변경은 필요 없다.

#### [개정7] 1-C 확정 설계 (Desktop 검토 반영)

**상태별 취소 허용 범위**
- READY: 토스 호출 없이 조건부 `READY → CANCELLED`, 결제 CANCELLED(REFUNDED 아님), 상품 SALE
- PAID: 아래 환불 흐름
- CONFIRMING: 409 `PAYMENT_IN_PROGRESS`
- CANCELLING: 409 `REFUND_IN_PROGRESS`(새 코드 — 더블클릭은 "처리 중"이라는 의미)
- CONFIRMED: 400 `ORDER_ALREADY_CONFIRMED`(기존 코드)
- CANCELLED: 400 `ORDER_INVALID_STATUS`

**PAID 환불 흐름**
1. [짧은 트랜잭션] 본인 확인 후 조건부 `PAID → CANCELLING` + 새 UUID를 `cancel_idempotency_key`에 저장
2. [트랜잭션 없음] 토스 취소 API 호출(전액, `Idempotency-Key` 헤더)
3. 결과 판단(아래 표)

**취소 판단 규칙**

| 취소 API 결과 | 조회 `CANCELED` | 조회 `DONE` | 조회 404 | 조회 실패 / 표에 없는 상태 |
|---|---|---|---|---|
| 200 + 응답 status `CANCELED` | (조회 없이) **완료** | — | — | — |
| **확실한 4xx** (`409 IDEMPOTENT_REQUEST_PROCESSING` 제외) | 완료 (`ALREADY_CANCELED_PAYMENT` 등) | **PAID 복구** + 400 `PAYMENT_CANCEL_FAILED` | PAID 복구 + `log.error` (토스에 결제 없음 = 데이터 이상) | CANCELLING 유지 + 409 `REFUND_IN_PROGRESS` (표에 없는 상태는 `log.error`) |
| **무응답 / 5xx / 409 처리 중** | 완료 | **CANCELLING 유지 + 409** — 토스가 아직 취소를 처리하는 중일 수 있음. 바로 PAID로 되돌리면 잠시 뒤 환불이 끝나 "환불됐는데 PAID" → 구매 확정 시 포인트까지 적립되는 문제 | CANCELLING 유지 + `log.error` | CANCELLING 유지 + 409 |
| **배치** (CANCELLING이 된 지 10분 경과, 조회만) | 완료 | PAID 복구 + `log.error` (10분이면 토스 처리가 끝났다고 봄) | PAID 복구 + `log.error` | 유지 (표에 없는 상태는 `log.error`) |

- 완료 = 조건부 `CANCELLING → CANCELLED`, 결제 REFUNDED, 상품 SALE
- 재시도는 없다. 사용자가 다시 취소하면 새 멱등키로 새로 시도한다.
- 웹훅은 CONFIRMING만 처리하고 CANCELLING은 무시한다(배치 담당). 테스트로 확인한다.

**구매 확정과 환불의 경쟁 방지 (1-D에서 당겨옴)**
- 위험: 확정 요청이 PAID를 읽음 → 그 사이 취소 요청이 CANCELLING으로 바꾸고 환불 진행 → 확정 요청이 CONFIRMED를 덮어쓰고 포인트 적립 → **환불도 되고 판매자 포인트도 적립됨**
- `confirmOrder`(수동)와 `autoConfirmOrders`(자동 배치) 모두 조건부 `PAID → CONFIRMED`로 바꾼다.
  - 수동 확정: **1 row를 바꿨을 때만** 같은 트랜잭션에서 포인트를 적립한다. 0 row면 적립하지 않고 400 `ORDER_CANNOT_CONFIRM`(기존 코드)을 반환한다.
  - 자동 확정: 1-C에서는 조건부 UPDATE만 적용한다. 포인트 적립(1-8)과 건별 트랜잭션 분리(1-17)는 1-D에서 한다.
- 판매자 User 락(1-9)은 1-D에서 그대로 진행한다.

**알려진 제한(정책)**: 구매자는 구매 확정 전까지 일방적으로 취소(환불)할 수 있다. 실서비스라면 배송 시작 후 제한이나 판매자 동의가 필요하다. CHANGELOG에 기록한다.

### 1-8. 자동 구매확정 시 판매자 포인트가 적립되지 않음 🔴
- **문제**: `autoConfirmOrders`는 상태만 CONFIRMED로 바꾸고 포인트 적립과 `PointHistory` 기록을 하지 않는다. 기준 시간도 결제일이 아니라 주문 생성일이다.
- **시나리오**: 구매자가 확정을 누르지 않아 7일 뒤 자동 확정되면 판매자는 대금을 영영 받지 못한다.
- **수정**:
  - 정산 로직을 `PointService.earnSaleProceeds(order)`로 추출해서 수동/자동 확정이 같은 로직을 쓰게 한다.
  - 기준을 `Payment.paidAt`으로 바꾼다.
  - 주문 건마다 별도 트랜잭션으로 처리한다(1-17 참고).
  - 기존 피해 데이터는 1-18에서 보정한다.

### 1-9. 동시 요청 시 포인트 이중 적립 / 잔액 초과 출금 🔴 [개정]
- **문제**: 주문, 회원 포인트, 출금 신청에 락이 없다.
- **시나리오**:
  - 구매 확정을 두 번 누름 → 포인트 2번 적립.
  - 출금 신청을 동시에 2번 → 잔액 검사 우회.
  - [개정] **판매자의 구매 확정 적립과 출금 신청이 동시에** 일어남 → `user.point` lost update.
  - 출금 승인/거절이 동시에 들어옴 → 이중 처리.
- **수정**: `@Lock(PESSIMISTIC_WRITE)` 조회 메서드를 추가한다.
  - ~~`OrderRepository.findByIdForUpdate`: 구매 확정, 취소 1단계~~ → **[개정8로 대체]** 확정·취소가 조건부 UPDATE라 주문 락은 만들지 않음
  - `UserRepository.findByIdForUpdate`: **포인트가 바뀌는 모든 곳** — 구매 확정 시 **판매자**, 자동 확정 시 판매자, 출금 신청, 출금 거절 환원
  - `WithdrawalRepository.findByIdForUpdate`: 승인, 거절
  - 락을 거는 구간에서는 토스를 호출하지 않는다(공통 원칙 1).
  - [개정3] **락 순서 통일(데드락 방지)**: 항상 `주문 또는 출금 신청 → User` 순서로 잠근다. User는 항상 마지막에 잠그고, 한 트랜잭션에서 User를 두 명 이상 잠그지 않는다.
  - 이중 적립은 DB에서도 한 번 더 막는다(1-18의 유니크 제약).

#### [개정8] 1-D 확정 설계 (1-C 결과 + Desktop 검토 반영)

**(a) 락 범위**
- 주문 락(`OrderRepository.findByIdForUpdate`)은 **만들지 않는다**. 확정·취소가 조건부 UPDATE라 그 행에 커밋까지 InnoDB 락이 걸린다.
- 남기는 락
  - `UserRepository.findByIdForUpdate`: 포인트가 바뀌는 모든 곳 — 구매 확정·자동 확정의 판매자, 출금 신청, 출금 거절 환원
  - `WithdrawalRepository.findByIdForUpdate`: 출금 승인, 거절
- 락 순서: 주문 조건부 UPDATE(행 락) 또는 출금 신청 → User. User는 마지막에, 한 트랜잭션에서 한 명만 잠근다.
- ⚠️ **함정 (Desktop)**: 같은 트랜잭션에서 User 엔티티를 이미 로딩한 뒤 `findByIdForUpdate`를 부르면, DB 락은 걸리지만 Hibernate는 1차 캐시에 있던 **예전 값을 그대로 돌려준다**. 그러면 lost update가 남는다.
  - 대응: `PointService.earnSaleProceeds`는 **판매자 ID를 쿼리로 받아**(`OrderRepository.findSellerIdByOrderId`) **가장 먼저** `findByIdForUpdate`로 판매자를 잠그고 읽는다. 그 전에는 User 엔티티를 건드리지 않는다.
  - 출금 신청·거절도 User를 처음 읽을 때부터 `findByIdForUpdate`로 읽는다.
  - 테스트: 판매자 엔티티를 먼저 로딩한 상태에서 출금과 적립이 동시에 실행돼도 최종 point가 맞는지(실제 DB 동시성 테스트). 조건부 UPDATE의 `clearAutomatically`가 이 문제를 우연히 가리지 않는지도 함께 확인한다.

**(b) 자동 확정 단위**
- 주문마다 별도 빈의 REQUIRES_NEW 트랜잭션 하나에서 "조건부 `PAID → CONFIRMED` + 정산"을 함께 처리한다. 둘 중 하나만 커밋되면 안 된다.
- 스케줄러 메서드의 `@Transactional`은 제거한다(1-17).
- 기준 시각: `COALESCE(payment.paidAt, order.createdAt) < 7일 전`
  - `paidAt`이 NULL인 PAID 주문이 영원히 자동 확정되지 않는 문제를 막는다.
  - 코드 확인: PAID가 되는 모든 경로(사용자 승인, 웹훅, 배치 복구)는 `Payment.confirm()`을 거치므로 paidAt이 채워진다.
  - 로컬 DB 확인: PAID 0건, CONFIRMED 7건 모두 paid_at이 있다.
  - **운영 DB 확인 SQL** (사용자가 서버에서 실행):
    `SELECT o.status, COUNT(*) AS total, SUM(p.paid_at IS NULL) AS paid_at_null FROM orders o JOIN payment p ON p.order_id = o.id WHERE o.status IN ('PAID','CONFIRMED') GROUP BY o.status;`
- 자동 확정 중 유니크 제약 위반 등 예외가 나면 그 건만 롤백되고 다음 건을 진행한다(테스트로 확인).
- 수동 확정에서 위반이 나면 지금은 500이다. 2-9의 `DataIntegrityViolationException` 핸들러가 생기면 409가 된다.

**(c) 기존 데이터 보정 (개수 비교)**
- 조회: **확정 시각(`updated_at`)이** 2026-08-22 이후인 CONFIRMED 주문을 `(판매자, 상품 제목, 적립액)`별로 묶는다(생성일 기준이면 "8월 초 결제 → 8월 23일 이후 자동 확정" 누락 건을 놓침 — 1-D 구현 시 변경). 그리고 `type='EARN' AND description LIKE '판매 정산%' AND description NOT LIKE '%(보정)%'` 내역 수와 비교한다.
- 비교 금액은 **기존 적립 공식**으로 계산한다.
  - 기존 코드: `fee = (int)(price * 0.03); earn = price - fee` (수수료 기준)
  - 실측: 0원~1억 원 전 구간에서 정수식 `price * 3 / 100`과 결과가 **같았다**(불일치 0건, 2026-12-19 전수 비교) → SQL에서는 `total_price - FLOOR(total_price * 3 / 100)`을 쓴다.
- 상품 제목이 판매 뒤에 바뀌었다면 거짓 후보가 나올 수 있다. 사람이 결과를 보고 판단한다.
- 보정 INSERT
  - **order_id를 채워서** 넣는다(두 번 실행해도 유니크 제약이 막는다).
  - `users.point` 증가와 `balance_after` 계산을 같은 트랜잭션에서 한다.
  - description은 `판매 정산(보정) - 상품명`으로 구분한다.
- 실행 전에 `mysqldump`로 `orders`, `point_history`, `users`를 백업한다. **운영 DB에서는 조회 결과를 먼저 확인받은 뒤에만 실행한다.**
- 기존 EARN 내역에 order_id를 다시 채우지 않는다(1:1로 대응시킬 수 없음 → 불확실한 연결보다 NULL이 낫다).

**(d) 수수료 정수 연산**
- `fee = (int) ((long) price * 3 / 100)`: long으로 계산해 int 오버플로우를 막는다.
- 상품 가격 상한 `@Max(100_000_000)`(1억 원)을 `ProductCreateRequest`/`ProductUpdateRequest`에 추가한다. 지금은 `@Min(0)`만 있다.
  - 위 전수 비교 범위(0~1억)와 일치한다.
  - 중고거래 서비스로서 충분한 상한이다.

### 1-10. 결제창을 닫으면 상품이 영원히 "예약중" 🔴 [개정]
- **문제**: READY 주문에 만료 처리가 없다. 같은 구매자가 다시 시도해도 `PRODUCT_ALREADY_SOLD`로 막힌다.
- **수정**:
  - 배치 `expireReadyOrders`: 30분 지난 READY 주문을 CANCELLED, 상품을 SALE로 바꾼다.
  - [개정] **만료는 반드시 조건부 UPDATE로 처리한다**(`WHERE status = 'READY'`). 영향 받은 row가 있을 때만 결제 CANCELLED, 상품 SALE로 바꾼다.
    - 막으려는 경쟁 상황: 배치가 READY 주문을 읽음 → 그 사이 사용자가 `confirmPayment`로 CONFIRMING 커밋 → 토스 승인 → 배치가 읽어 둔 오래된 상태로 CANCELLED를 덮어씀 → **결제는 됐는데 주문 취소 + 상품 재판매**.
    - 조건부 UPDATE를 쓰면 결제 쪽이 항상 이긴다.
  - `createReady`: 상품이 RESERVED라도 **본인의 READY 주문 때문이면** 기존 주문을 조건부로 정리하고 다시 진행한다.

### 1-11. 판매자가 상품 상태를 되돌려 이중 판매 가능 🔴
- **문제**: `PATCH /api/products/{id}/status`는 "SOLD로 변경"만 막는다. SOLD → SALE, 진행 중인 주문이 있을 때 RESERVED → SALE이 가능하다. 삭제도 마찬가지다.
- **수정**: SOLD 상품은 상태를 바꿀 수 없게 한다. READY/CONFIRMING/PAID/CANCELLING 주문이 있으면 상태 변경과 삭제를 막는다(새 에러코드 `PRODUCT_HAS_ACTIVE_ORDER`).

#### [개정9] 1-E 확정 설계 (Desktop 검토 + Claude Code 추가 발견 반영)

**사전 확인 (코드 grep, 2026-12-19)**
- 상품 상태 변경은 **모두 엔티티 `updateStatus()` + Dirty Checking** → `@Version`이 자동으로 올라간다.
  - Product를 바꾸는 JPQL 벌크 UPDATE는 조회수 하나뿐이고, 이것은 의도적으로 version을 올리지 않는다(1-12).
  - → "상품 상태를 바꾸는 벌크 UPDATE에는 version + 1" 규칙은 현재 해당하는 곳이 없다. 앞으로 생기면 지킨다.
  - [개정10 — Desktop 최종 검토 (a)] 주문 처리 경로(결제 완료·실패, 환불 완료, READY 취소·만료)의 상품 상태 변경은 **조건부 UPDATE(`status IN (:from)`일 때만, `version = version + 1`)**로 바꿨다(`ProductRepository.updateStatusForOrder`). 토스 승인·환불이 끝난 뒤의 처리가 version 충돌로 실패하지 않게 하는 두 번째 방어선이다(첫 번째는 판매자 수정 차단). 엔티티 낙관적 락은 `createReady`의 예약(동시 구매 방지)에만 남긴다.
- `@SQLRestriction` / `@Where` 같은 소프트 삭제 필터는 없다 → 삭제된 상품이 걸린 주문도 `order.getProduct()`가 정상 동작한다(테스트로 확인).
- 정산 금액은 `order.getTotalPrice()`(주문 시점 스냅샷) 기준이다.

**1-10. READY 만료 + 본인 재시도**
- 만료 배치 `expireReadyOrders`(5분 주기, `@Transactional` 없음): READY가 된 지 30분 지난 주문마다 `OrderStatusUpdater.expireReady(orderId)`(REQUIRES_NEW)를 호출한다.
  - 조건부 `READY → CANCELLED`가 **1건일 때만** 결제 CANCELLED, 상품 RESERVED → SALE.
  - 0건이면(그사이 결제 시작, 본인 재시도로 취소 등) 상품을 건드리지 않는다.
- `createReady` 재작성
  - 상품이 SALE이면 일반 흐름(주문 생성 + RESERVED, `@Version`으로 동시 예약 1명만 성공)
  - 상품이 RESERVED면
    - 본인의 READY 주문이 없음 → 409 `PRODUCT_RESERVED`(새 코드, "다른 구매자가 결제를 진행하고 있습니다")
    - 본인의 READY 주문이 있음 → 기존 주문을 **DELETE 대신 조건부 `READY → CANCELLED`**(결제 CANCELLED)
      - 1건: 상품 **RESERVED 유지**(SALE로 풀었다 다시 잡지 않음 → 다른 사람이 끼어들 틈 없음), 새 주문 생성
      - 0건 → 기존 주문 상태를 다시 읽음
        - CANCELLED(만료 배치가 먼저 취소, 상품은 SALE로 복구됨) → 상품을 다시 읽어 **일반 흐름으로 진행**(409 아님 — Desktop 지적)
        - 그 외(CONFIRMING 등) → 409 `PAYMENT_IN_PROGRESS`
  - 상품이 SOLD → 400 `PRODUCT_ALREADY_SOLD`

**1-11. 판매자 변경/삭제 제한**
- 진행 중인 주문 = READY / CONFIRMING / PAID / CANCELLING
- 판매자 상태 변경
  - SOLD 상품은 변경 불가(`PRODUCT_ALREADY_SOLD`)
  - SOLD로의 직접 변경 불가(기존 `CANNOT_SET_SOLD_DIRECTLY`)
  - 진행 중인 주문이 있으면 409 `PRODUCT_HAS_ACTIVE_ORDER`
- 판매자 삭제: 진행 중인 주문이 있으면 409 `PRODUCT_HAS_ACTIVE_ORDER`
- **[개정9 — 결정 변경] 판매자의 제목·가격·이미지 수정도 진행 중인 주문이 있으면 막는다**
  - 이전 결정: 주문은 금액을 스냅샷하므로 수정을 허용한다.
  - 변경 이유(Claude Code 발견): 수정도 상품 `@Version`을 올린다. 구매자 결제 중(CONFIRMING)에 판매자가 제목을 고치면, 토스 승인이 끝난 뒤 `completePayment`의 상품 SOLD 처리가 **version 충돌로 실패**한다. 그러면 주문은 CONFIRMING으로 남고(배치가 몇 분 뒤 복구), 구매자는 "다른 사용자가 먼저 구매했습니다"라는 **틀린 메시지**를 받는다. 1-12(조회수)와 같은 종류의 문제가 다른 경로로 생기는 것이다.
  - 결제가 진행 중인 게시글은 수정할 수 없는 것이 서비스 동작으로도 자연스럽다.
- 경쟁: 판매자가 "진행 중 주문 없음"을 확인한 직후 구매자 `createReady`가 먼저 커밋하면, 판매자의 상품 UPDATE는 version 불일치로 409가 된다(REPEATABLE READ 스냅샷 + `@Version`). 동시성 테스트로 확인한다.

**관리자 삭제 (주문 상태별 — Desktop 제안)**

| 진행 중 주문 | 처리 |
|---|---|
| READY | 삭제할 때 조건부 `READY → CANCELLED`(결제 CANCELLED). 0건이면 다시 확인 |
| CONFIRMING / CANCELLING | 삭제 거부, 409 `PAYMENT_IN_PROGRESS`("결제 처리 중, 잠시 후 다시") |
| PAID | 삭제 허용 + `log.warn`. 환불은 **구매자가 직접 취소**한다(관리자 대리 환불 기능은 없음) |

- 관리자 삭제 경로 두 곳(`AdminService.deleteProduct`, `ProductService.delete`의 ADMIN 분기)이 같은 규칙(`OrderStatusUpdater.prepareProductDeletionByAdmin`)을 쓴다.
- 테스트: 삭제된 상품이 걸린 PAID 주문도 취소·확정이 정상 동작한다.

### 1-12. 상품 조회만 해도 결제가 실패할 수 있음 🟠
- **문제**: 조회수 증가가 Dirty Checking 방식이라 `@Version`도 올라간다.
- **시나리오**: 결제 진행 중에 다른 사람이 조회 → version 충돌 → 토스 승인은 끝났는데 DB 반영 실패. `createReady`도 "다른 사용자가 먼저 구매"로 잘못 실패한다. 동시 조회 시 조회수 누락도 생긴다.
- **수정**:
  - 벌크 쿼리 `UPDATE Product p SET p.viewCount = p.viewCount + 1`로 바꾼다(version은 그대로, 원자적 증가).
  - Redis 중복 체크는 `setIfAbsent` 한 번으로 처리한다.
  - 게시판 조회수도 같은 방식으로 바꾼다.
- [개정4·신규 발견] **비로그인 조회수 중복 방지가 실제로는 동작하지 않는다.**
  - 서버 nginx `/api/` 블록에는 `proxy_set_header X-Real-IP $remote_addr;`만 있고 `X-Forwarded-For` 설정은 없다(Desktop이 서버 nginx.conf에서 확인한 내용이다. nginx.conf는 저장소에 없어서 Claude Code가 직접 확인하지는 못했다).
  - 그런데 `getViewerIdentifier`(`ProductService`, `BoardService`)는 `X-Forwarded-For`를 먼저 읽고, 없으면 `getRemoteAddr()`를 쓴다. 그래서 두 가지 문제가 생긴다.
    - 정상 요청에는 이 헤더가 없다 → `getRemoteAddr()`가 nginx(컨테이너) IP를 돌려준다 → **비로그인 사용자 전원이 같은 사람**으로 잡혀 1시간에 조회수가 1만 오른다.
    - nginx는 클라이언트가 보낸 `X-Forwarded-For`를 그대로 넘긴다 → 값을 바꿔가며 보내면 **조회수를 무한히 올릴 수 있다**.
  - **수정**: 백엔드는 **`X-Real-IP`**를 읽는다. nginx가 `proxy_set_header`로 이 값을 매번 `$remote_addr`로 덮어쓰므로 클라이언트가 조작할 수 없고, **서버 nginx 설정을 바꾸지 않아도 된다**. 헤더가 없으면(로컬 개발 환경) `getRemoteAddr()`를 쓴다.
    - 대안으로 Desktop이 제안한 `proxy_set_header X-Forwarded-For $remote_addr;`(덮어쓰기)도 된다. 다만 서버 설정을 바꿔야 해서, 이미 덮어쓰기가 되어 있는 `X-Real-IP`를 쓰는 쪽을 택한다.
    - 두 서비스에 중복된 IP 추출 로직은 `global/util/ClientIpResolver` 하나로 모은다. 2-12 로그인 제한도 같은 값을 쓴다.
  - nginx 앞에 또 다른 프록시(CDN, 로드밸런서)가 생기면 `$remote_addr`가 그 프록시 IP가 되므로 다시 확인해야 한다 → "배포 시 주의"에 기록한다.

### 1-13. 포인트 내역 API가 엔티티를 그대로 반환 🔴
- **문제**: `GET /api/point/history`가 `List<PointHistory>` 엔티티를 그대로 내보낸다.
- **시나리오**: 연관된 User가 직렬화되면 비밀번호 해시와 이메일이 노출되거나, 프록시 직렬화 오류(500)가 난다.
- **수정**: `PointHistoryResponse` DTO(`id, amount, type, description, balanceAfter, createdAt`)를 만든다. 프론트 `PointPage.jsx`가 쓰는 필드명을 유지한다.

### 1-14. 포인트 관련 자잘한 오류 🟡
- 출금 거절 환원이 `PointType.EARN`으로 기록된다 → `REFUND`로 바꾼다. (이 버그 때문에 1-18 보정 SQL에서 EARN 합계를 그대로 쓰면 안 된다.)
- `WithdrawalRequest.amount`가 원시 타입 `int`라 `@NotNull`이 의미가 없다 → `Integer`로 바꾼다.
- `PointService`에 클래스 단위 `@Transactional(readOnly = true)`를 추가한다.

### 1-15. 동작하지 않는 낙관적 락 try/catch 🟡
- `createReady`의 try/catch는 실행되지 않는 코드다(version 충돌은 커밋 시점에 발생). 제거하고, `GlobalExceptionHandler`가 409로 처리한다는 주석을 남긴다.

### 1-16. 토스 HTTP 클라이언트에 타임아웃 없음 🟠
- 호출마다 `HttpClient`를 새로 만들고 타임아웃이 없다 → 공용 인스턴스 하나에 연결 5초, 요청 30초 타임아웃을 설정한다. 인증 헤더 생성을 공통 메서드로 뺀다.

### 1-17. [개정·신규] 배치 트랜잭션을 건별로 분리 + 멈춘 CANCELLING 복구 🔴
- **문제**:
  - `syncConfirmingOrders`와 `autoConfirmOrders`는 메서드 전체가 `@Transactional` 하나로 묶여 있다.
  - `syncConfirmingOrders`는 토스 호출 동안 트랜잭션을 계속 열어 둔다. 한 건에서 JPA 예외가 나면 트랜잭션이 rollback-only가 되어 **정상 처리된 다른 건까지 같이 롤백**된다.
- **수정**:
  - 스케줄러 메서드에서 `@Transactional`을 **제거**한다. 남겨두면 안쪽 메서드가 바깥 트랜잭션에 합류해서 분리 효과가 사라진다.
  - 대상 ID 목록만 조회한 뒤, 건마다 별도 빈의 `@Transactional` 메서드(또는 REQUIRES_NEW)를 호출한다. 토스 조회는 트랜잭션 밖에서 한다.
  - 한 건이 실패하면 로그만 남기고 다음 건을 진행한다.
- **[신규] 멈춘 CANCELLING 복구 배치**: CANCELLING도 CONFIRMING처럼 중간에 멈출 수 있다(토스 취소는 성공했는데 DB 반영 실패, 응답이 애매한 경우 등). 일정 시간(예: 10분)이 지난 CANCELLING 주문은 토스 조회로 확인한다.
  - `CANCELED` → CANCELLED / REFUNDED / 상품 SALE
  - (CONFIRMING 복구에서 `DONE`으로 처리할 때는 1-6의 금액 검증을 거친다.)
  - [개정4·6] 아직 `DONE` → **1-7과 같은 규칙으로 PAID로 되돌리고 `log.error`**(관리자 확인 대상)로 남긴다. 자동 재시도는 하지 않는다(멱등키는 첫 응답을 반복할 수 있어 재시도해도 결과가 바뀌지 않고, 무한 재시도 위험도 있다).
    - 사용자에게는 "취소가 처리되지 않았다"는 결과가 되므로, 관리자가 로그로 확인할 수 있어야 한다.
  - 판단 불가 → `log.error`로 관리자 확인 대상으로 남긴다.

### 1-18. [개정·신규] 기존 자동확정 건 포인트 보정 + 이중 적립 DB 방어 🟠
- **배경**: 포인트 기능 커밋 77ad0ad(2026-08-22) 이후 자동확정 배치가 매일 돌았다. 그동안 7일 넘게 PAID로 둔 주문이 있었다면 **포인트 없이 CONFIRMED된 주문**이 존재할 수 있다.
- **어려운 점**:
  - `PointHistory`에 주문 ID가 없고 description에 상품 제목만 있다.
  - 출금 거절 환원도 `EARN` 타입으로 기록되어 있다(1-14 버그).
- **수정**:
  1. `PointHistory`에 `order_id`(nullable, FK) 컬럼을 추가한다. 앞으로 판매 정산 적립에는 주문 ID를 기록한다.
  2. `(order_id, type)` **유니크 제약**을 추가한다. 락이 빠지는 경로가 있어도 DB가 이중 적립을 막는다. MySQL 유니크 제약은 NULL 중복을 허용하므로 출금·환원 기록(`order_id` NULL)과는 충돌하지 않는다.
     - `ddl-auto: update`는 기존 테이블에 유니크 제약을 확실히 추가해 주지 않으므로, **운영 DB에서 실행할 DDL을 따로 작성**한다.
     - [개정3] 엔티티에도 `@Table(uniqueConstraints = @UniqueConstraint(columnNames = {"order_id", "type"}))`를 붙인다. 그래야 로컬/H2(`create-drop`)에서도 같은 제약이 생겨 로컬 테스트가 운영과 같아진다.
  3. 보정 대상을 찾는 **조회 SQL**을 작성한다.
     - [개정10 — 개정8과 일치시킴] 확정 시각(`updated_at`) 기준 CONFIRMED 주문 중 order_id로 연결된 EARN이 없는 것을 `(판매자, 제목, 적립액)`별로 묶어, `type = 'EARN' AND order_id IS NULL AND description LIKE '판매 정산 - %'`(거절 환원·보정 건 제외) 내역 수와 개수 비교한다. 실제 SQL: `docs/sql/1-18_point_backfill.sql` STEP 3.
  4. 보정 INSERT/UPDATE SQL도 함께 작성한다. **운영 DB에는 직접 실행하지 않고**, 조회 결과를 먼저 보여드린 뒤 확인을 받는다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 그룹 2. 인증 · 채팅 보안

#### [개정11] 그룹 2 재점검 (2026-12-22, 그룹 1 운영 배포 후 코드 재확인)

**프론트 제약 (코드 확인 — 설계를 이에 맞춤)**
- `api/axios.js`
  - 응답이 **401일 때만** `Refresh-Token` 헤더로 `/api/auth/reissue`를 호출하고 원래 요청을 재시도한다. 403은 아무 처리도 하지 않는다.
  - `/api/auth/login`과 `/api/auth/reissue`는 재시도 대상에서 제외한다.
- 재발급 응답에서 **accessToken만 저장**한다(refreshToken은 무시).
  - → **Refresh Token 회전(rotation)은 하지 않는다.** 새 RT를 발급하면 프론트가 저장하지 않아 다음 재발급에서 불일치가 나고, 전원 로그아웃된다.
- `pages/ChatPage.jsx`: STOMP `connectHeaders`를 Client를 만들 때 한 번 읽고, `reconnectDelay: 5000`으로 같은 토큰으로 재연결한다.
  - 액세스 토큰(15분)이 만료되면 재연결이 계속 실패한다(지금도 그렇다). 백엔드로는 고칠 수 없으므로 **프론트 후속 작업**이다(`beforeConnect`에서 최신 토큰을 읽거나 재발급).

**새로 찾은 문제**
- **N1 로그인 계정 열거** 🟠
  - 없는 이메일이면 `USER_NOT_FOUND`, 틀린 비밀번호면 `INVALID_PASSWORD`로 메시지가 달라 가입 여부가 드러난다.
  - 또 **비밀번호 검사 전에** BANNED 여부를 알려준다(비밀번호를 몰라도 정지 계정인지 알 수 있음).
  - → 순서를 "조회 → 비밀번호 → 정지"로 바꾸고, 없는 이메일과 틀린 비밀번호는 같은 `LOGIN_FAILED`(401)로 응답한다.
- **N2 비밀번호 재설정 요청의 계정 존재 노출** 🟡
  - 없는 이메일이면 `USER_NOT_FOUND`를 반환한다.
  - → 같은 성공 응답을 주고 메일만 보내지 않는다(UX와 트레이드오프 — 확인 필요).
- **N3 인증 실패·권한 없음 응답에 본문이 없음** 🟡
  - 토큰 없이 보호된 API를 호출하면 Spring 기본 403(본문 없음), 관리자 API에 일반 사용자가 접근해도 403(본문 없음)이다.
  - → JSON `ApiResponse` + `code`(`LOGIN_REQUIRED`, `ACCESS_DENIED`)로 응답한다. 상태코드는 **403 유지**를 제안한다. 401로 바꾸면 프론트가 비로그인 사용자도 재발급·로그인 페이지로 보낼 수 있다(확인 필요).
- **N4 토큰 없는 로그아웃** 🟡: `refreshTokenRepository.delete(null)` → `RT:null` 삭제 시도 → userId가 null이면 아무것도 하지 않는다.
- **N5 WebSocket 허용 출처 `*`** 🟡: CORS 허용 출처 목록과 맞춘다(토큰을 헤더로 보내므로 위험은 낮지만 일관성을 위해). 목록은 한 곳(상수)에서 공유한다.
- **N6 STOMP 예외 처리기 없음 + 메시지 길이 제한 없음** 🟡
  - `@MessageMapping`에서 난 `CustomException`(참여자가 아님 등)이 Spring ERROR 로그로 쌓인다 → `@MessageExceptionHandler`로 warn만 남긴다.
  - 메시지는 1,000자로 제한한다.
- **N7 정지 후 Access Token 잔존 (알려진 제한)**: 정지해도 이미 발급된 Access Token은 최대 15분 동안 유효하다. 매 요청마다 DB나 Redis를 조회하지 않는 한 남는 문제라 기록만 한다(RT 삭제 + 재발급 거부로 15분 뒤 차단).

**구현 단계 (그룹 1처럼 단계마다 테스트 → E2E → 커밋)**

| 단계 | 항목 | 비고 |
|---|---|---|
| 2-A 토큰·로그인 | 2-1, 2-2, N3, 2-5, N1, 2-12, N4 | 가장 위험 — 전 사용자 로그인에 영향 |
| 2-B 이메일·비밀번호 | 2-6, N2, 비밀번호 재설정·변경 시 RT 삭제, 이메일 중복 체크 이동 | |
| 2-C 채팅 | 2-3, 2-4, N5, N6 | |
| 2-D 나머지 API | 2-7, 2-8, 2-9, 2-10, 2-11, 2-14 | |

**세부 결정 (제안 — Desktop 확인 대상 표시 ❓)**
- 2-1 토큰 type 호환 규칙
  - `type`이 있으면 그 값을 따른다.
  - 없으면 `role`이 있을 때 access, 없을 때 refresh로 본다.
  - 배포 전 Access는 최대 15분이면 만료되고, 기존 Refresh는 Redis 값과 비교하므로 계속 쓸 수 있다.
  - ❓ 호환 코드는 **그룹 2 배포일 + 7일 이후의 배포**에서 제거한다(코드 TODO와 DEPLOY_CHECKLIST에 날짜 기록).
- 2-12 ❓ 로그인 실패: `email + IP`당 **10회** 실패하면 **15분** 차단(429 `LOGIN_ATTEMPTS_EXCEEDED`). 성공하면 초기화한다.
- 2-6 ❓ 인증·재설정 코드: **5회** 실패하면 폐기(429 `VERIFICATION_ATTEMPTS_EXCEEDED`). 재발송 쿨다운 **60초**(429 `EMAIL_SEND_TOO_FREQUENT`).
- N3 ❓ 미인증 응답은 403 유지 + JSON(`LOGIN_REQUIRED`). 401로 바꾸지 않는다.
- N2 ❓ 재설정 요청 시 계정 존재를 숨긴다.

#### [개정12] Desktop 검토 + 사용자 결정 반영 (2026-12-29) — 그룹 2 확정안

**범위 결정 (사용자)**
- **제외**: 2-14(관리자 기본 비밀번호), JWT **시크릿·키 관리**(시크릿 교체, `applicationDev.yaml`의 하드코딩 시크릿, RT를 localStorage에 저장하는 방식)
  - 이유: 공부용 서버이므로. 알려진 제한으로만 기록한다.
- **유지**: 2-1(토큰 `type` 클레임 — Refresh Token을 Access Token처럼 쓰는 구멍)은 실제 취약점이라 계획대로 고친다.

**확인 항목 결론**
- ① 토큰이 없는 경우(미인증)는 403 + JSON `LOGIN_REQUIRED`, 권한이 없는 경우는 403 + JSON `ACCESS_DENIED`. **만료·위조·refresh 타입 토큰은 401 유지**(프론트 재발급 흐름).
- ② 비밀번호 재설정 요청은 계정 존재를 숨긴다(없는 이메일도 같은 성공 응답, 메일은 보내지 않음).
  - **한계(기록)**: 회원가입 인증메일 요청(`/api/auth/email`)이 이미 가입된 이메일이면 `DUPLICATE_EMAIL`을 주므로, 가입 여부는 그쪽으로 알 수 있다. 가입 UX에 필요해서 유지하고, 대신 아래 발송 제한으로 대량 조회를 막는다.
- **N1 보완 — 응답 시간 차이 제거**: 없는 이메일이어도 **더미 BCrypt 해시로 `matches()`를 한 번 실행**한다. BCrypt는 수십~100ms가 걸려서, 없는 이메일일 때만 검사를 건너뛰면 응답 속도로 가입 여부가 드러난다.
- ③ 횟수 제한 (승인 + 보완)
  - 키의 이메일은 **trim + 소문자로 정규화**한다(`A@b.com `과 `a@b.com`을 같은 카운터로).
  - 로그인
    - `이메일+IP` 10회 실패 → 15분 차단
    - **IP 단독 50회/15분 상한** 추가(여러 이메일로 돌아가며 대입하는 것을 막음)
    - 429 `LOGIN_ATTEMPTS_EXCEEDED`, 성공하면 `이메일+IP` 카운터 초기화
  - 인증·재설정 코드
    - 5회 실패하면 폐기(429 `VERIFICATION_ATTEMPTS_EXCEEDED`)
    - 재설정은 새 비밀번호를 저장할 때 코드를 확인하는 한 단계뿐이라 **그 확인에 같은 카운터**를 쓴다.
  - 메일 발송
    - 재발송 쿨다운 60초
    - **일일 상한: 이메일당 10통, IP당 30통**(429 `EMAIL_SEND_TOO_FREQUENT`/`EMAIL_DAILY_LIMIT_EXCEEDED`)
    - 인증메일과 재설정 메일 모두 적용 — 중복 체크 API를 통한 가입 여부 대량 조회와 메일 폭탄을 함께 막는다.
  - **알려진 제한**: 학교·회사처럼 여러 명이 같은 공인 IP를 쓰면 IP 상한(로그인 50회, 메일 30통)에 함께 걸릴 수 있다.
- ④ 토큰 `type` 호환 승인. `JwtFilter`에 refresh 토큰이 오면 401 `INVALID_TOKEN`. **호환 코드 제거 날짜는 그룹 2 배포 후 DEPLOY_CHECKLIST에 달력 날짜로 기록**한다(배포일 + 7일).
- ⑤ 추가 항목 (2-D)
  - ~~운영 Swagger 비활성화~~ → **제외 (사용자 결정 2026-12-29: Swagger는 그대로 둔다)**. 공부용 서버이고 API 문서를 계속 볼 수 있어야 하기 때문이다. 알려진 제한: 운영에서도 `/swagger-ui.html`, `/v3/api-docs`로 엔드포인트 목록이 공개된다(인증이 필요한 API는 여전히 토큰을 요구한다).
  - **H2 콘솔 운영 노출 확인**: 운영 설정 `spring.h2.console.enabled: false`인지 서버에서 확인한다(배포 점검 목록). `/h2-console/**` permitAll은 콘솔이 꺼져 있으면 404라서 그대로 둔다.
  - **CORS 운영 출처 정리**: 허용 출처를 한 곳의 상수로 모아 `SecurityConfig` CORS와 WebSocket(N5)이 함께 쓴다. 남아 있는 `WebMvcConfig.addCorsMappings` 중복도 이때 제거한다(그룹 3 항목을 당겨옴).
  - **알려진 제한 기록**: Refresh Token을 localStorage에 저장(XSS 시 탈취 가능), 정지 후 Access Token 최대 15분 유효(N7).
- **그룹 2 배포 스모크 테스트 추가**
  - **배포 전에 로그인해 둔 세션이 15분 뒤 자동 재발급되는지**(type 없는 기존 토큰 호환)
  - 채팅 연결과 송수신
  - 로그인 11회 실패 → 429

### [개정13] 2-B 착수 전 재점검 + Desktop 확인 (2026-12-29) — 2-A는 커밋 b5b0cd5로 완료
코드를 다시 읽고 확인한 사실과 결정:
- ① **재설정 요청의 가입 여부 숨김(N2)은 응답만 같게 한다.** 메일 발송은 동기 SMTP(1~3초)라, 가입된 이메일은 느리고 없는 이메일은 바로 응답한다 → 응답 시간으로는 여전히 구분된다. 비동기 발송은 하지 않고 **알려진 제한**으로 기록한다.
  - 이유: 가입 인증메일 API(`/api/auth/email`)가 가입 화면 UX 때문에 409 `DUPLICATE_EMAIL`을 어차피 알려준다. 비동기로 바꾸면 발송에 실패해도 사용자는 "발송됨"을 보게 된다. 대량 조회는 IP당 하루 30통 상한이 막는다.
  - 발송 상한(쿨다운·일일)은 **가입 여부를 확인하기 전에** 센다 → 있는 이메일과 없는 이메일이 상한에 똑같이 걸린다.
- ② **비밀번호 변경 시 새 토큰 쌍을 발급한다.** RT는 회원당 키 하나(`RT:{userId}`)라서 "다른 기기만 로그아웃"이 불가능하다. 새 RT로 덮어쓰면(= 기존 RT 무효화) 다른 기기는 최대 15분 뒤 로그아웃된다. 응답 `data`로 새 `TokenResponse`를 준다.
  - 프론트는 아직 응답 토큰을 저장하지 않는다 → 프론트를 고치기 전까지는 변경한 본인도 15분 뒤 재로그인해야 한다(보안상 문제는 없고 불편만 있음. 프론트 후속 작업).
  - 비밀번호 **재설정**(비로그인 상태)은 RT를 삭제만 한다.
- ③ **Redis 키의 이메일을 정규화한다**(trim + 소문자, `LoginAttemptLimiter.normalizeEmail` 재사용). 대상: 인증 코드, 인증 완료, 재설정 코드, 실패 카운터, 쿨다운, 일일 상한 키. 대소문자를 바꿔 상한을 우회하는 것을 막는다. DB에 저장된 이메일은 건드리지 않는다(기존 회원 영향 없음).
- ④ 쿨다운·일일 횟수는 **발송 전에** 센다(실패를 반복시켜 우회하는 것을 막음). 발송에 실패하면 **쿨다운만 풀고** 일일 횟수는 유지한다(사용자가 바로 다시 시도할 수 있게).
- 확인된 동작(결정 불필요):
  - 재설정은 한 번의 호출(`/password/reset`에 코드 + 새 비밀번호)이다 → 실패 카운터는 그 한 곳에만 적용된다. 프론트에 코드만 따로 검증하는 호출은 없다.
  - 코드를 새로 받으면 실패 카운터를 초기화한다. 이메일당 하루 최대 10통 × 5회 = 50번 추측(100만 가지 중).
  - 실패 카운터는 **비교 전에 INCR**한다 → 동시에 여러 요청을 보내도 5번을 넘겨 비교할 수 없다(원자적).
- 새로 발견한 알려진 제한(이번 범위 아님): RT 키가 회원당 하나라 **두 기기에 동시에 로그인할 수 없다**. 다른 기기에서 로그인하면 이전 기기는 15분 뒤 재발급 불일치로 로그아웃된다(현재 동작).

### 2-1. Refresh Token을 Access Token처럼 사용 가능 🔴 [개정]
- **문제**: `JwtFilter`는 서명만 확인하고, role 클레임이 없는 Refresh Token도 인증 처리한다(`ROLE_null`).
- **시나리오**: 7일짜리 Refresh Token을 `Authorization: Bearer`에 넣으면 15분 만료 정책을 우회한다.
- **수정**:
  - 토큰을 만들 때 `type` 클레임(`access` / `refresh`)을 넣는다. `JwtFilter`와 `StompAuthInterceptor`는 `type = access`만 허용하고, `reissue`는 `type = refresh`만 허용한다.
  - **배포 전환 호환 처리**:
    - 배포 전에 발급된 토큰에는 `type`이 없다. 바로 거부하면 배포 직후 전체 사용자가 401을 받는다.
    - 그래서 "type이 없으면 role이 있으면 access로 본다"는 호환 처리를 `JwtFilter`와 `StompAuthInterceptor` **둘 다**에 둔다.
    - `reissue`는 Redis에 저장된 값과 비교하므로 type이 없는 기존 Refresh Token도 그대로 허용한다.
  - **호환 코드 제거 시점**: 이번 배포 후 **7일(Refresh Token 최대 수명)이 지난 다음 배포**에서 제거한다. 코드에 `// TODO(제거 예정)` 주석과 이 문서의 날짜를 함께 남긴다.

### 2-2. JwtFilter 에러 응답 형식 불일치 🟡
- 위조된 토큰에도 "만료" 메시지를 보내고, 형식도 `ApiResponse`가 아니다 → ErrorCode에 맞는 메시지를 `{"success":false,"message":...}`로 보낸다. 401은 유지한다(프론트 재발급 흐름 유지).

### 2-3. 남의 채팅방 도청 가능 / 토큰 없이 연결 가능 🔴 [개정]
- **문제**: STOMP CONNECT에 토큰이 없어도 연결된다. SUBSCRIBE에 권한 검사가 없다.
- **시나리오**: 아무나 `/sub/chat/{roomId}`를 구독해서 남의 대화를 실시간으로 볼 수 있다. 토큰 없이 연결해 메시지를 보내면 principal이 null이라 NPE가 난다.
- **수정**:
  - 토큰이 없으면 CONNECT를 거부한다.
  - SUBSCRIBE 시 roomId의 참여자인지 검사한다.
  - `@Component` + `@Bean` 중복 등록 구조를 정리한다.
- **확인 결과**: SEND(`/pub/chat/{roomId}`)는 `ChatService.sendMessage`에 **이미 참여자 검사가 있다**(구매자/판매자가 아니면 `CHAT_ROOM_FORBIDDEN`). principal null 문제는 위의 "CONNECT 시 토큰 필수"로 해결된다.

### 2-4. 채팅 API 검증 누락 🟠
- `PATCH /api/chat/rooms/{id}/read`에 참여자 검사를 추가한다.
- 빈 메시지/null 메시지는 무시하고 길이를 제한한다(지금은 NOT NULL 위반 예외).
- 삭제된 상품에는 채팅방을 만들 수 없게 한다.

### 2-5. 정지된 회원이 계속 토큰 재발급 가능 🟠
- `reissue`에서 BANNED면 거부한다. 정지하면 Redis의 Refresh Token을 즉시 삭제한다.

### 2-6. 인증코드 무차별 대입으로 계정 탈취 가능 🔴
- **문제**: 6자리 코드에 시도 횟수 제한이 없고(재설정 코드는 틀려도 10분 유지), 재발송 제한이 없다. `new Random()`을 쓴다. `MailException`은 잡지 않는다.
- **수정**:
  - Redis에 실패 횟수를 저장하고 5회 실패하면 코드를 폐기한다(`VERIFICATION_ATTEMPTS_EXCEEDED`).
  - 재발송 쿨다운 60초(`EMAIL_SEND_TOO_FREQUENT`).
  - `SecureRandom`을 쓴다.
  - `MailException`도 `EMAIL_SEND_FAILED`로 처리한다.
  - 비밀번호를 재설정하거나 변경하면 Refresh Token을 삭제한다.

### 2-7. 다른 회원의 이메일·포인트 조회 가능 🟠
- `GET /api/users/{userId}`는 공개용 DTO(`id, nickname, createdAt`)만 반환하게 한다(프론트에서 쓰지 않음).

### 2-8. Clickjacking 방어 비활성화 🟡
- `X-Frame-Options`를 전역 disable에서 `sameOrigin`으로 바꾼다(H2 콘솔은 같은 출처라 계속 동작).

### 2-9. 예외 처리 누락으로 500 + 형식 불일치 🟠
- 업로드 용량 초과, JSON 파싱 오류, 헤더/파라미터 누락, 타입 불일치, DB 제약 위반 → 400/409 `ApiResponse.fail`.
- 없는 경로 → 404.
- 그 외 예상치 못한 예외 → 로그를 남기고 500으로 응답한다.

### 2-14. [개정10·신규] 어드민 기본 계정 비밀번호 공개 🔴 — **[개정12] 이번 범위에서 제외**(공부용 서버, 사용자 결정)
- **문제**: `src/main/resources/data.sql`에 관리자 계정(`admin@market.com`)의 비밀번호가 주석으로 공개되어 있다. 이 계정은 출금 승인까지 할 수 있다.
- **수정**: 배포 서버에 이 계정이 있으면 비밀번호를 바꾸고, 저장소의 주석과 평문 비밀번호 흔적을 지운다. dev 시딩용 해시도 개발 전용임을 명시한다. (git 기록에는 남아 있으므로 비밀번호 변경이 핵심)

### 2-13. [개정3·신규] 에러 응답에 기계가 읽을 수 있는 코드 추가 🟡
- **문제**: 실패 응답이 `{success, message, data}`뿐이라, 프론트는 HTTP 상태코드와 한국어 메시지 외에는 에러 종류를 구분할 수 없다.
  - 예: 결제 승인의 "확실한 실패"와 "결과 불명(처리 중)"을 구분해야 하는데(프론트 후속 작업 참고) 근거가 없다.
- **수정**: `ApiResponse`의 실패 응답에 `code` 필드(ErrorCode 이름, 예: `"PAYMENT_CONFIRM_FAILED"`, `"PAYMENT_IN_PROGRESS"`)를 추가한다. 필드를 하나 더하는 것뿐이라 기존 프론트 코드는 깨지지 않는다. 결제 관련이라 **그룹 1과 함께 진행**한다.
  - [개정4] `code`는 **모든 실패 응답에 빠짐없이** 넣는다. 대상: `CustomException` 핸들러, 낙관적 락 핸들러(`PRODUCT_CONFLICT`), 2-9의 새 핸들러들(`INVALID_INPUT`, `INTERNAL_SERVER_ERROR` 등 새 ErrorCode 추가), 2-2의 `JwtFilter` 직접 응답. 그래야 응답 형식이 하나로 통일된다.
- 결제 승인 응답 규칙:
  - 성공 → 200
  - 확실한 실패(조회 결과 ABORTED/EXPIRED, 금액 불일치 등) → 400 + `code`
  - [개정4] 결과 불명(CONFIRMING 유지) → **409** + `code: PAYMENT_IN_PROGRESS` (1-3의 중복 승인과 같은 상태코드로 통일)
    - **202를 쓰면 안 되는 이유**: 2xx라서 axios가 성공으로 처리하고, 지금 `PaymentSuccessPage`는 `alert('결제가 완료되었습니다!')`를 띄운다. 백엔드를 먼저 배포하고 프론트는 나중에 고치므로, 그 사이에 처리 중인 결제를 "완료"로 안내하게 된다.
    - 409로 하면 지금 프론트의 catch → `/payment/pending` 동작이 그대로 맞게 돌아가서, 프론트를 고치기 전에도 안전하다.

### 2-10. 댓글 수정 검증 없음 🟡
- `Map<String,String>` 대신 `CommentUpdateRequest`(`@NotBlank content`)를 쓴다. 요청 JSON은 그대로다.

### 2-11. 삭제된 댓글에도 수정/삭제 버튼이 보임 (확인 후 수정) 🟡
- `boolean isDeleted`가 JSON에 `deleted`로 나갈 가능성이 높다(프론트는 `isDeleted`를 읽음). 단위 테스트로 먼저 확인하고, 맞으면 `@JsonProperty("isDeleted")`를 붙인다.

### 2-12. [개정·신규] 로그인 무차별 대입 제한 없음 🟡 (우선순위 낮음)
- `/api/auth/login`에 시도 횟수 제한이 없다.
- [개정3] **이메일 기준으로만 잠그면 악용된다.** 남의 이메일로 일부러 10번 틀려서 그 사람을 계속 로그인 못 하게 만들 수 있다. 그래서:
  - 실패 횟수는 **"이메일 + IP" 조합**으로 센다(예: 10회 실패 → 해당 조합만 15분 차단). 공격자 IP만 막히고 본인은 다른 곳에서 로그인할 수 있다.
  - [개정4] IP는 1-12에서 만드는 `ClientIpResolver`(nginx가 덮어쓰는 `X-Real-IP` 기준)를 쓴다. `X-Forwarded-For`는 조작될 수 있으므로 쓰지 않는다.
  - 대안: 잠금 대신 실패할수록 응답을 늦추는 방식. 구현할 때 둘 중 하나로 정한다.
  - 성공하면 카운터를 초기화한다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 그룹 3. 불필요한 코드 정리 (동작 변경 없음)
- **쓰지 않는 import 제거**: `OrderController`(`org.h2.expression.Variable` — runtimeOnly 의존성), `Orders`, `User`, `SignupRequest`, `GlobalExceptionHandler`, `ErrorCode`, `ImageService`, `WebMvcConfig`.
- **주석 처리된 레거시 코드 삭제**: `ImageService` 로컬 디스크 구현, `WebMvcConfig.addResourceHandlers`, `OrderService` 테스트용 강제 예외 블록.
- **CORS 이중 설정 제거**: `WebMvcConfig.addCorsMappings`를 제거하고 `SecurityConfig` 한 곳에서 관리한다. CLAUDE.md 문구도 고친다.
  - ⚠️ [개정] **`WebMvcConfig` 클래스와 `@EnableSpringDataWebSupport(pageSerializationMode = VIA_DTO)` 어노테이션은 반드시 유지한다.** 이걸 지우면 페이지 응답 구조(`res.data.data.page.totalPages`)가 바뀌어 프론트 페이지네이션이 전부 깨진다.
- **쓰지 않는 메서드/필드 제거**: `ProductImageRepository.deleteByProductId`, `ChatMessageRequest.roomId`.
- **계층 정리**: `AuthController`의 이메일 중복 체크를 `EmailService`로 옮긴다.
- **채팅 직렬화 통일 + Jackson2 ObjectMapper 빈 제거** [개정 — 순서 중요]:
  1. 지금 Jackson2 `ObjectMapper` 빈(RedisConfig)은 **`ChatPublisher`와 `ChatSubscriber` 둘 다** 주입받고 있다.
  2. 먼저 `ChatPublisher`에서 로그용 재직렬화를 제거한다(메시지 본문 전체를 info 로그에 남기는 문제도 해결).
  3. 다음으로 `ChatSubscriber`를 `chatRedisTemplate` 값 직렬화기로 역직렬화하도록 바꾼다(`new String(bytes)` 플랫폼 인코딩 문제도 해결).
  4. **두 곳을 모두 전환하고 빈을 쓰는 곳이 없는지 grep으로 확인한 뒤에** 빈을 삭제한다. 순서가 바뀌면 서버가 뜨지 않는다.
  5. 삭제 전후로 날짜 형식(`"2026-04-29T12:00:00"` 문자열)이 그대로인지 **REST 응답(주문/상품/게시글 등)과 STOMP 채팅 메시지의 `createdAt` 둘 다** 비교한다.
- **오타/주석 오류**: "12개" 주석, 조회수 키 콜론, "10장" 오타를 고친다. 음수 page는 0으로 보정한다.
- **이미지 수정 순서**: 새 이미지 업로드에 **성공한 다음** 기존 S3 이미지를 삭제한다.
- **테스트 정리**: `generatePassword.java`를 삭제한다. 로그인 정지 테스트는 `AuthServiceTest`로 분리한다.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 그룹 4. 성능 (N+1 쿼리)
- `ChatService.getMyRooms`: 방마다 모든 메시지를 불러온다 → 마지막 메시지 1건만 조회한다.
- `OrderService.getMyOrders/getMySales`: 주문마다 Payment를 조회한다 → `findByOrderIdIn`으로 한 번에 조회한다.
- `BoardListResponse.commentCount`: 게시글마다 댓글 전체를 로딩한다 → COUNT를 GROUP BY해서 한 번에 조회한다.
- `Product.images`, `Board.comments`에 `@BatchSize(size = 100)`을 추가한다.
- `PointService` 출금 목록 → User fetch join.

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 테스트 계획
- 그룹마다 `./gradlew test`를 실행한다. `@SpringBootTest`는 MySQL(3307)과 Redis(6379)가 실행 중이어야 한다.
- 추가할 단위 테스트(Mockito):
  - 주문: READY가 아닌 주문 승인 거부 / CONFIRMING 중복 승인 시 `PAYMENT_IN_PROGRESS` / PAID 취소 시 CANCELLING → 토스 cancel(Idempotency-Key) → REFUNDED
  - [개정3] 취소 요청이 `ALREADY_CANCELED_PAYMENT`로 실패해도 토스 조회가 CANCELED면 **완료 처리**(PAID로 되돌리지 않음)
  - [개정3] 복구 시 토스 금액과 `totalPrice`가 다르면 처리하지 않음
  - [개정3] 조건부 UPDATE가 `updatedAt`을 갱신하는지
  - [개정] 승인 요청이 `ALREADY_PROCESSED_PAYMENT`로 실패해도 토스 조회가 DONE이면 **취소되지 않고 PAID로 처리**됨
  - [개정] 조회 결과가 ABORTED일 때만 `failPayment()`로 되돌림
  - 배치: 자동 확정 시 포인트 적립(order_id 기록), 건별 실패 격리, 멈춘 CANCELLING 복구
  - 웹훅: 토스 재조회 결과 기준으로 처리 / 재조회 실패해도 200
  - 포인트: 거절 시 REFUND 타입
  - 상품: SOLD 변경 차단, 진행 중 주문이 있을 때 변경 차단
  - JWT: refresh 타입 토큰 거부, type이 없는 기존 access 토큰 호환
  - 이메일: 5회 실패 시 코드 폐기
  - 댓글 응답 JSON 필드명
- [개정] 통합 테스트(`@SpringBootTest`, DB 필요):
  - **만료 배치와 결제 승인이 동시에 실행되면 결제 쪽이 이긴다**(조건부 UPDATE 검증)
  - `(order_id, type)` 유니크 제약으로 이중 적립이 막힌다
- 기존 `OrderServiceConcurrencyTest`(100명 동시 구매 → 1명만 성공)가 계속 통과하는지 확인한다.
- `./gradlew bootJar -x test`(CI 방식)로 빌드를 확인한다.
- [개정] 토스 테스트 키로 승인 전/실패/중복 승인 시 조회·승인 API의 실제 응답을 확인한다(1-4의 판단 규칙 확정용).
- [개정4] 토스 문서와 테스트 키로 취소 API의 `Idempotency-Key` 동작(같은 키로 재요청했을 때의 응답)을 확인한다(1-7, 1-17).
- [개정4] 단위 테스트: `ClientIpResolver`가 `X-Real-IP`를 우선 쓰고 `X-Forwarded-For`는 무시하는지 / 결과 불명 승인이 409 + `PAYMENT_IN_PROGRESS`인지 / 모든 실패 응답에 `code`가 있는지

ㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡㅡ

## 배포 시 주의
- 새 컬럼: `point_history.order_id`. `ddl-auto: update`로 컬럼은 자동 추가되지만, **유니크 제약은 수동 DDL로 실행**한다(1-18).
- 새 enum 값: `OrderStatus.CANCELLING`. `orders.status`는 `VARCHAR(20)`이라 문제없다.
- [개정6] 새 컬럼: `orders.cancel_idempotency_key`(nullable, 1-C). `ddl-auto: update`로 자동 추가된다.
- 토큰 `type` 호환 코드: 배포 후 7일이 지난 다음 배포에서 제거한다(2-1).
- 보정 SQL: 운영 DB에서 조회 결과를 먼저 확인받은 뒤 실행한다(1-18).
- [개정4] 클라이언트 IP: 백엔드는 nginx가 덮어쓰는 `X-Real-IP`에 의존한다(1-12). 서버 nginx.conf의 `proxy_set_header X-Real-IP $remote_addr;`를 지우지 않는다. nginx 앞에 CDN이나 로드밸런서를 추가하면 IP 추출 방식을 다시 검토한다. (nginx.conf는 저장소에 없고 서버에만 있다.)

- [개정5] **서버 포트 노출 정리 (코드와 별개, 이번 작업 후 서버에서 진행)**
  - `X-Real-IP`를 믿을 수 있는 건 **모든 요청이 nginx를 거칠 때뿐**이다.
  - 그런데 서버 `docker-compose.yml`은 backend `8080`, mysql `3307`, redis `6379`를 모두 `0.0.0.0`으로 열어 둔 상태다(Desktop이 확인한 내용이다. 저장소에 없는 파일이라 Claude Code는 직접 확인하지 못했다).
  - 지금은 오라클 보안 목록이 80/443만 허용해서 막혀 있을 뿐이다. Docker는 방화벽 규칙을 직접 만들기 때문에 firewalld 설정만으로는 막히지 않을 수 있다.
  - 보안 목록이 열리면 생기는 일: 백엔드에 직접 붙어 `X-Real-IP`를 조작할 수 있고, 비밀번호 없는 Redis에 있는 토큰과 인증코드가 노출된다.
  - **조치**:
    - backend `8080`, redis `6379` 포트 매핑을 제거한다(컨테이너끼리는 `secondhand-net` 내부 네트워크로 통신한다).
    - MySQL은 필요하면 `"127.0.0.1:3307:3306"`처럼 서버 안에서만 열리게 바꾼다.
  - ⚠️ **매핑을 지우기 전에 확인할 것**:
    - nginx의 `proxy_pass`가 컨테이너 이름(예: `http://backend:8080`)을 쓰는지 확인한다. `localhost:8080`이나 서버 IP를 쓰고 있다면 매핑을 지우는 순간 서비스가 끊긴다.
    - 배포 스크립트나 헬스체크가 `localhost:8080`을 호출하는지도 확인한다.

## 그룹 1 진행 순서 (개정5)
그룹 1은 항목이 많아서 한 번에 하면 테스트가 실패했을 때 원인을 찾기 어렵다. 아래 단계로 나누고, **단계마다 `./gradlew test` 통과 → CHANGELOG 기록 → 커밋(한글 메시지)** 순서로 진행한다. push는 그룹 1 전체가 끝난 뒤 한 번만 한다(현재 브랜치 `feat/claude-code-work` — main 배포와는 무관).

| 단계 | 항목 | 이유 / 선행 조건 |
|---|---|---|
| 1-A | 1-1, 1-13, 1-12(+`ClientIpResolver`), 1-14, 1-15, 1-16 | 서로 독립적이고 빠르다. 무료 구매와 비밀번호 노출부터 막는다. |
| 1-B | 2-13(`code` 필드) → 1-3, 1-5, 1-6, 1-2, 1-4, 1-17(CONFIRMING 쪽) | 결제 승인 흐름. **시작 전에 토스 테스트 키로 실측** |
| 1-C | 1-7, 1-17(CANCELLING 쪽) | 환불. **시작 전에 멱등키 문서 확인** |
| 1-D | 1-9, 1-8, 1-17(자동확정 건별 분리), 1-18 | 포인트. 락이 먼저 있어야 정산 로직을 안전하게 추출할 수 있다. |
| 1-E | 1-10, 1-11 | 상품 상태. 1-B의 조건부 UPDATE를 재사용한다. |

- 1-18 운영 DB 보정 SQL은 조회 결과를 사용자(와 Desktop)에게 먼저 보여준 뒤에만 실행한다.

## 프론트 후속 작업 (이번 범위 아님, 기록용)
- 주문 상태 `CANCELLING`("환불 처리 중")을 표시한다.
- 새 에러코드 메시지(`ORDER_INVALID_STATUS`, `PRODUCT_HAS_ACTIVE_ORDER`, 인증 시도 초과, 재발송 쿨다운, 로그인 잠금)를 처리한다.
- 2-11을 수정한 뒤 댓글 삭제 버튼 표시가 맞는지 확인한다.
- [개정3] `PaymentSuccessPage.jsx`의 catch는 지금 어떤 에러든 `/payment/pending`(처리 중)으로 보낸다(36~38번 줄 확인함). 2-13의 `code`/상태코드로 구분해서, 확실한 실패는 실패 페이지로, `PAYMENT_IN_PROGRESS`만 pending 페이지로 보낸다.
- [개정11] **채팅 STOMP 재연결 시 최신 토큰 사용**: `ChatPage.jsx`가 처음 만든 토큰으로만 재연결해서, 액세스 토큰(15분)이 만료되면 채팅 재연결이 계속 실패한다 → `beforeConnect`에서 localStorage의 최신 토큰을 읽고, 필요하면 재발급한다.
- [개정11] 새 에러코드(`LOGIN_FAILED`, `LOGIN_ATTEMPTS_EXCEEDED`, `VERIFICATION_ATTEMPTS_EXCEEDED`, `EMAIL_SEND_TOO_FREQUENT`, `LOGIN_REQUIRED`, `ACCESS_DENIED`) 메시지 표시를 확인한다(대부분 `message`를 그대로 보여주면 된다).
- [2026-12-19] **본인 결제 이어하기**: 상품이 RESERVED면 구매 버튼이 숨겨져, 결제 도중 탭을 닫은 구매자가 30분 동안 다시 결제할 수 없다(백엔드는 본인 READY가 있으면 재시도를 허용함). 상품 상세 응답에 "내 진행 중 주문이 있는지"(예: `myReadyOrderId`)를 추가하고, 본인에게는 "결제 이어하기" 버튼을 보여준다. → 백엔드 응답 필드 추가가 필요하므로 프론트 작업 때 함께 진행한다.
- [2026-12-19] 주문 내역 화면에 **주문번호가 표시되지 않는다**. 백엔드 응답(`OrderResponse`)에는 이미 `orderId`와 `tossOrderId`가 있고, 프론트(`MyOrdersPage.jsx`)는 `order.orderId`를 key와 버튼 동작에만 쓴다 → 카드에 주문번호(`tossOrderId` 권장, 고객 문의 시 토스 결제 내역과 맞춰 볼 수 있음)를 표시한다.
- [개정3] 주문 취소가 CANCELLING을 거치므로, 취소 버튼을 누른 뒤 "환불 처리 중" 안내를 보여주고 버튼을 비활성화한다(`MyOrdersPage.jsx`).
- [개정13] 비밀번호 변경 응답(`PATCH /api/users/me/password`)의 `data.accessToken`/`refreshToken`을 저장한다(지금은 무시 → 15분 뒤 재로그인).
- [2026-12-29 2-B E2E 중 발견] **가입 화면의 지난 에러 메시지가 남음**(`SignupPage.jsx`): 에러는 `handleChange`(입력)에서만 지워진다. "이메일 재입력" 버튼(`setSuccess('')`만 함)과 "인증코드 발송" 성공 시에는 지워지지 않는다. → 코드를 5번 틀린 뒤 코드를 다시 받아도 "인증코드 입력 횟수를 초과했습니다" 빨간 창이 남아 있다가 번호를 입력해야 사라지고, 초록 "발송되었습니다" 창과 함께 보인다. 입력창에도 예전에 틀린 코드가 남아 있다. → 단계를 바꿀 때와 발송에 성공했을 때 `setError('')`를 하고 `form.code`를 비운다. `PasswordResetPage.jsx`도 같은 구조라 함께 고친다.
- [2026-12-29 2-B E2E 중 발견] **비밀번호 찾기(`PasswordResetPage.jsx`) 코드 입력 단계에 "코드 다시 받기/이메일 재입력" 버튼이 없다.** 2-B부터는 재설정 코드를 5번 틀리면 폐기되는데(429 `VERIFICATION_ATTEMPTS_EXCEEDED`), 새로고침하지 않으면 새 코드를 요청할 수 없다. → 가입 화면처럼 1단계로 돌아가는 버튼을 추가한다(60초 쿨다운 안내 포함). 성공 문구도 화면에 고정된 "재설정 코드가 발송되었습니다" 대신 서버 메시지("가입된 이메일이라면 재설정 코드가 발송됩니다")를 보여준다.
- [2026-12-29 2-A E2E 중 발견] **토큰 디코딩 예외로 흰 화면**: `Navbar.jsx`(16~20번 줄), `BoardDetailPage`, `ChatPage`, `ProductDetailPage`가 `JSON.parse(atob(token.split('.')[1]))`를 try/catch 없이 렌더링 중에 실행한다. localStorage의 accessToken이 JWT 형식이 아니면 예외가 나서 앱 전체가 흰 화면이 되고, axios 재발급까지 가지 못한다(정상 만료 토큰은 형식이 유지돼 문제없음). → 안전한 디코딩 공통 함수(예: `utils/token.js`의 `getTokenPayload()`, 실패하면 null + 토큰 삭제)로 모은다.
- `ProductDetailPage.jsx`에 남아 있는 레거시 `createOrder` import와 `api/order.js`의 `createOrder`를 제거한다.

**범례**: 🔴 즉시 수정 필요(돈/보안) · 🟠 장애 가능 · 🟡 정리/개선
