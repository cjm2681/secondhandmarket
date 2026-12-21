# 배포 점검 목록 — 그룹 1 (결제·주문·포인트·상품 상태)

> 작성: 2026-12-19 / Claude Code + Claude Desktop 크로스체크
> 대상: `feat/claude-code-work` → `main` (main push 시 GitHub Actions가 자동 배포 — CI에서 테스트는 돌지 않음, 테스트는 로컬에서 109개 통과)
> 서버 컨테이너 이름: MySQL = `secondhand-mysql` (로컬 Docker Desktop은 `mysql`)
> 원칙: **백엔드만 먼저 배포**한다. 프론트는 나중에 해도 안전하다(처리 중/실패 응답이 409·400이라 기존 프론트는 pending 화면으로 보냄).

---

## 1. 배포 전 — 서버에서 조회만 (아무것도 바꾸지 않음)

| # | 항목 | 명령 / 방법 | 확인할 것 |
|---|---|---|---|
| 1 | **DB 전체 백업** | `docker exec secondhand-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysqldump -uroot --single-transaction --routines --triggers --default-character-set=utf8mb4 secondhandmarket' > ~/backup_before_group1_$(date +%Y%m%d%H%M).sql && echo "백업 성공"` | `tail -n 1 <파일>`이 `-- Dump completed on ...`인지(실패해도 `>`는 빈/부분 파일을 만듦), `grep -c "CREATE TABLE" <파일>`로 테이블 수 확인. 비밀번호는 `-p` 대신 `MYSQL_PWD`(명령줄 경고·프로세스 목록 노출 방지). 보정용 3개 테이블 백업과는 별개 |
| 2 | **시간대** | MySQL: `docker exec secondhand-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot -e "SELECT NOW(), @@global.time_zone, @@session.time_zone;"'` / 백엔드 컨테이너: `docker exec <backend> date` | 둘 다 한국시간인지. 코드는 Java 시각만 쓰므로 달라도 배치 판단은 맞지만, 보정 SQL의 `NOW()`와 로그 해석에 필요. 로컬 Docker MySQL은 UTC였음 |
| 3 | **토스 키 짝** | 서버 `TOSS_SECRET_KEY` 앞부분, 프론트 빌드의 `VITE_TOSS_CLIENT_KEY` 앞부분 | `test_sk_` ↔ `test_ck_`(또는 둘 다 live). 짝이 다르면 결제 승인이 항상 실패 |
| 4 | **웹훅 URL** | 토스 개발자센터 → 웹훅 | `https://shmarket.kro.kr/api/webhook/toss`로 등록되어 있는지 |
| 5 | **주문 상태 분포** | `SELECT status, COUNT(*) FROM orders GROUP BY status;` | 오래된 READY·CONFIRMING이 있으면 배포 직후 첫 배치(5분 안)가 한꺼번에 처리함 → 미리 개수를 알아 둔다 |
| 6 | **paidAt NULL** | `SELECT o.status, COUNT(*), SUM(p.paid_at IS NULL) FROM orders o JOIN payment p ON p.order_id=o.id WHERE o.status IN ('PAID','CONFIRMED') GROUP BY o.status;` | 있어도 자동 확정은 `COALESCE(paidAt, createdAt)`로 동작. 개수만 기록 |
| 7 | **가격 1억 초과 상품** | `SELECT COUNT(*) FROM product WHERE price > 100000000;` | 있으면 그 상품은 판매자가 수정할 때 검증(`@Max`)에 걸림 |
| 8 | **직전 JAR 보관** | `cp ~/secondhandmarket/backend/prebuilt/*.jar ~/backup_prev.jar` | 롤백 시 빠르게 되돌리기용 |

## 2. 배포

1. 로컬에서 `main`으로 합치고 push한다(합치는 방법은 Claude Code가 안내).
2. GitHub Actions 완료 → `docker compose logs --tail=200 backend`로 기동 에러가 없는지 확인한다.
3. **스키마 확인** (`ddl-auto: update`가 추가해야 하는 것)
   - `SHOW COLUMNS FROM orders LIKE 'cancel_idempotency_key';` → VARCHAR(64), NULL 허용
   - `SHOW COLUMNS FROM point_history LIKE 'order_id';` → BIGINT, NULL 허용
4. **유니크 제약**
   - `SHOW INDEX FROM point_history WHERE Key_name='uk_point_history_order_type';` → 2행(order_id, type)이 나오면 끝
   - 0행이면: 먼저 중복 확인 `SELECT order_id, type, COUNT(*) FROM point_history WHERE order_id IS NOT NULL GROUP BY order_id, type HAVING COUNT(*) > 1;` → 0행이면 `docs/sql/1-18_point_backfill.sql` STEP 2의 ALTER 실행
5. (선택) 누락 정산 보정: `docs/sql/1-18_point_backfill.sql` STEP 1·3 조회 → 결과 공유·검토 → 승인 후 STEP 4

## 3. 배포 직후 확인 (스모크 테스트)

- [ ] 로그인 / 상품 목록·상세 조회
- [ ] 비로그인 상태로 상품 상세를 두 번 조회 → 조회수 1만 오르는지, 다른 네트워크(휴대폰 LTE 등)에서 조회하면 다시 오르는지 → **X-Real-IP가 동작하는지** 확인
- [ ] 테스트 결제 1건 → 주문 내역 PAID, 상품 판매완료
- [ ] 그 주문 환불 1건 → 주문 취소, 상품 판매중 (토스 개발자센터 결제 내역에서도 취소 확인)
- [ ] 배치 로그: `docker compose logs backend | grep -E "\[배치\]|\[자동확정|ERROR|WARN"` — 첫 하루는 하루 한 번 확인
- [ ] (선택) 결제창 띄운 채 탭 닫기 → 30~35분 뒤 상품이 판매중으로 돌아오는지

## 4. ⚠️ 롤백 계획

**언제**: 기동 실패, 결제/환불 스모크 테스트 실패, 배치 ERROR가 반복될 때

**먼저 확인 (중요)**
- `SELECT COUNT(*) FROM orders WHERE status = 'CANCELLING';` → **0이어야 함**
  - 예전 코드의 `OrderStatus` enum에는 `CANCELLING`이 없음 → 이 값이 있는 주문을 읽는 조회(주문 목록 등)가 **전부 500**
  - 0이 아니면: 새 코드가 떠 있는 동안 환불 배치(10분 경과 후)가 처리하게 기다리거나, 토스 결제 내역을 확인해 CANCELLED 또는 PAID로 수동 정리한 뒤 롤백
- 나머지 DB 변경은 되돌릴 필요 없음: 새 컬럼은 NULL 허용이고 예전 코드가 무시함, 유니크 인덱스도 예전 코드와 충돌하지 않음

**방법 (둘 중 하나)**
- A. `main`에서 합친 커밋을 `git revert -m 1 <merge커밋>` → push → Actions가 예전 코드로 다시 배포
- DB까지 되돌려야 할 때(데이터가 망가진 경우만): `docker exec -i secondhand-mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot --default-character-set=utf8mb4 secondhandmarket' < ~/backup_before_group1_XXXX.sql` — 백업 이후에 생긴 주문/결제가 사라지므로 최후 수단
- B. 급할 때: 보관한 직전 JAR(`~/backup_prev.jar`)를 `prebuilt/`에 되돌리고 `docker compose up --build -d backend` → 이후 A로 main도 맞춰 둔다

## 5. 그룹 2와 함께 할 것

- 토큰 `type` 클레임 + 기존 토큰 호환 처리 → **배포 후 7일 지나 다음 배포에서 호환 코드 제거** (일정 기록)
- **어드민 기본 계정 비밀번호 변경**(BEFORE_CHANGE 2-14): `data.sql` 주석에 비밀번호가 공개되어 있음. 배포 서버에 이 계정이 있으면 비밀번호를 바꾸고 주석을 지운다. 출금 승인 권한이 있는 계정

## 6. 배포 후 별도 작업

- 서버 포트 정리: backend 8080·redis 6379 매핑 제거, MySQL `127.0.0.1:3307:3306` (서비스가 안정된 것을 확인한 다음 날) — BEFORE_CHANGE "배포 시 주의"
- 프론트 후속 작업: CANCELLING("환불 처리 중") 표시, 결제 실패/처리 중 구분(`code`), 주문번호 표시, 본인 결제 이어하기, 레거시 `createOrder` 제거
- 미실측 E2E 기록 유지: 결제 거절 카드 직후 토스 상태, IN_PROGRESS → EXPIRED
