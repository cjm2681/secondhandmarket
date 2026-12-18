-- =====================================================================
-- [1-18] 자동 확정으로 포인트가 누락된 판매 정산 보정 + 이중 적립 방지 제약
-- 작성: 2026-12-19 (그룹 1-D)  /  근거: docs/BEFORE_CHANGE.md "[개정8] 1-D 확정 설계 (c)"
--
-- 배경
--   1-D 이전의 자동 확정 배치(PaymentSyncScheduler.autoConfirmOrders)는 주문 상태만 CONFIRMED로 바꾸고
--   판매자 포인트를 적립하지 않았다. 포인트 기능 배포(커밋 77ad0ad, 2026-08-22) 이후 자동 확정된 주문은
--   판매자가 대금을 받지 못했을 수 있다.
--
-- ⚠️ 운영 DB 실행 순서 (반드시 지킬 것)
--   0) 백업:   mysqldump -u <user> -p secondhandmarket orders point_history users > backup_1-18_$(date +%Y%m%d%H%M).sql
--   1) [STEP 1] paidAt 비어 있는 주문 확인 (자동 확정 기준 COALESCE 영향 확인용, 조회만)
--   2) [STEP 2] 유니크 제약 확인 → 없으면 추가
--   3) [STEP 3] 보정 후보 조회 → 결과를 사람이 검토 (Claude Code / Desktop과 같이 확인)
--   4) [STEP 4] 검토가 끝난 주문 ID만 하나씩 보정 (트랜잭션)
--   STEP 3까지는 조회/제약 추가뿐이고, 포인트를 바꾸는 것은 STEP 4뿐이다.
--   ※ STEP 4는 created_at/updated_at에 MySQL NOW()를 쓴다. 실행 전 SELECT NOW();로 서버 MySQL 시간이
--     한국시간인지 확인할 것 (로컬 Docker MySQL은 UTC였음 — 앱은 Asia/Seoul로 기록).
-- =====================================================================


-- ---------------------------------------------------------------------
-- [STEP 1] PAID / CONFIRMED 주문 중 paid_at이 비어 있는 건수 (조회만)
--   자동 확정은 COALESCE(paid_at, created_at) 기준이라 NULL이어도 확정은 되지만, 데이터 상태를 알아둔다.
-- ---------------------------------------------------------------------
SELECT o.status, COUNT(*) AS total, SUM(p.paid_at IS NULL) AS paid_at_null
FROM orders o
JOIN payment p ON p.order_id = o.id
WHERE o.status IN ('PAID', 'CONFIRMED')
GROUP BY o.status;


-- ---------------------------------------------------------------------
-- [STEP 2] (order_id, type) 유니크 제약
--   서버의 ddl-auto: update가 이미 만들었을 수 있다 (로컬에서는 자동 생성됨을 확인).
--   먼저 확인하고, 결과가 0행이면 아래 ALTER를 실행한다.
--   기존 데이터는 order_id가 모두 NULL이므로 제약 추가 시 충돌이 없다 (MySQL 유니크는 NULL 중복 허용).
-- ---------------------------------------------------------------------
SHOW INDEX FROM point_history WHERE Key_name = 'uk_point_history_order_type';

-- (위 결과가 0행일 때만)
-- ALTER TABLE point_history
--     ADD CONSTRAINT uk_point_history_order_type UNIQUE (order_id, type);


-- ---------------------------------------------------------------------
-- [STEP 3] 보정 후보 조회 (조회만)
--
-- 방식: 1:1로 맞출 수 없으므로 "개수 비교"
--   (판매자, 상품 제목, 적립액) 묶음마다
--     확정된 주문 수  vs  그 판매자의 "판매 정산" EARN 내역 수
--   를 비교해서, 주문 수가 더 많은 묶음 = 적립이 빠진 주문이 있는 묶음
--
-- 세부 기준
--   - 대상 주문: CONFIRMED이고, 확정 시각(updated_at)이 @since 이후
--       ※ 생성일(created_at)로 거르면 "8월 초 결제 → 8월 23일 이후 자동 확정"된 누락 건을 놓친다
--   - 이미 order_id로 정확히 연결된 EARN 내역이 있는 주문은 제외 (1-D 이후 정산된 주문, 보정 완료 주문)
--   - 비교할 EARN 내역: order_id가 NULL인 예전 내역 중 description이 '판매 정산 - '으로 시작하는 것
--       ※ '출금 거절 - 포인트 환원'도 예전에는 type이 EARN이었으므로 description으로 반드시 거른다
--   - 적립액: total_price - FLOOR(total_price * 3 / 100)
--       ※ 예전 코드 (int)(price * 0.03)과 0원~1억 원 전 구간에서 같은 값임을 전수 비교로 확인함
--
-- 결과 해석 시 주의
--   - 판매 후 상품 제목을 바꿨다면, description의 제목과 지금 product.title이 달라 "거짓 후보"가 나올 수 있다.
--   - missing_cnt만큼 order_ids 중 몇 건이 누락인지는 알 수 있지만, "정확히 어느 주문"인지는 알 수 없다
--     (같은 제목·금액이 여러 건이면). 보정할 주문 ID는 사람이 확정 시각 등을 보고 고른다.
-- ---------------------------------------------------------------------
SET @since = '2026-08-22 00:00:00';

SELECT c.seller_id,
       c.title,
       c.earn_amount,
       c.confirmed_cnt,
       COALESCE(e.earn_cnt, 0)                  AS earn_cnt,
       c.confirmed_cnt - COALESCE(e.earn_cnt, 0) AS missing_cnt,
       c.order_ids,
       c.confirmed_at_list
FROM (
    SELECT pr.seller_id,
           pr.title,
           o.total_price - FLOOR(o.total_price * 3 / 100)    AS earn_amount,
           COUNT(*)                                          AS confirmed_cnt,
           GROUP_CONCAT(o.id ORDER BY o.id)                  AS order_ids,
           GROUP_CONCAT(o.updated_at ORDER BY o.id)          AS confirmed_at_list
    FROM orders o
    JOIN product pr ON pr.id = o.product_id
    WHERE o.status = 'CONFIRMED'
      AND o.updated_at >= @since
      AND NOT EXISTS (SELECT 1 FROM point_history x
                      WHERE x.order_id = o.id AND x.type = 'EARN')
    GROUP BY pr.seller_id, pr.title, earn_amount
) c
LEFT JOIN (
    SELECT ph.user_id,
           SUBSTRING(ph.description, CHAR_LENGTH('판매 정산 - ') + 1) AS title,
           ph.amount,
           COUNT(*) AS earn_cnt
    FROM point_history ph
    WHERE ph.type = 'EARN'
      AND ph.order_id IS NULL
      AND ph.description LIKE '판매 정산 - %'
    GROUP BY ph.user_id, title, ph.amount
) e ON e.user_id = c.seller_id
   AND e.title = c.title
   AND e.amount = c.earn_amount
WHERE c.confirmed_cnt > COALESCE(e.earn_cnt, 0)
ORDER BY c.seller_id, c.title;


-- ---------------------------------------------------------------------
-- [STEP 4] 보정 — 검토가 끝난 주문 ID 하나씩 (STEP 3 결과를 확인받은 뒤에만!)
--
--   - order_id를 채워서 INSERT → 같은 주문을 실수로 두 번 실행해도 유니크 제약이 막는다
--   - 판매자 행을 FOR UPDATE로 잠그고, 내역 INSERT와 포인트 증가를 같은 트랜잭션에서 처리
--   - description은 '판매 정산(보정) - 상품명'으로 일반 정산과 구분
--   - INSERT가 실패(Duplicate entry)하면 그 자리에서 ROLLBACK 하고 멈출 것
--     (MySQL 클라이언트는 오류가 나도 다음 문장을 계속 실행할 수 있으므로 한 문장씩 확인하며 실행)
-- ---------------------------------------------------------------------
-- SET @order_id = <검토한 주문 ID>;
--
-- START TRANSACTION;
--
-- -- (1) 대상 확인 + 판매자 행 잠금
-- SELECT o.id, o.status, o.total_price,
--        o.total_price - FLOOR(o.total_price * 3 / 100) AS earn_amount,
--        pr.seller_id, pr.title, u.point AS point_before
-- FROM orders o
-- JOIN product pr ON pr.id = o.product_id
-- JOIN users u ON u.id = pr.seller_id
-- WHERE o.id = @order_id AND o.status = 'CONFIRMED'
-- FOR UPDATE;
--
-- -- (2) 내역 먼저 INSERT (유니크 제약이 이중 보정을 막음 → 실패하면 ROLLBACK)
-- INSERT INTO point_history (user_id, order_id, amount, type, description, balance_after, created_at, updated_at)
-- SELECT pr.seller_id,
--        o.id,
--        o.total_price - FLOOR(o.total_price * 3 / 100),
--        'EARN',
--        CONCAT('판매 정산(보정) - ', pr.title),
--        u.point + (o.total_price - FLOOR(o.total_price * 3 / 100)),
--        NOW(), NOW()
-- FROM orders o
-- JOIN product pr ON pr.id = o.product_id
-- JOIN users u ON u.id = pr.seller_id
-- WHERE o.id = @order_id AND o.status = 'CONFIRMED';
--
-- -- (3) INSERT가 1행일 때만 포인트 증가
-- UPDATE users u
-- JOIN product pr ON pr.seller_id = u.id
-- JOIN orders o ON o.product_id = pr.id
-- SET u.point = u.point + (o.total_price - FLOOR(o.total_price * 3 / 100))
-- WHERE o.id = @order_id AND o.status = 'CONFIRMED';
--
-- -- (4) 확인: 방금 INSERT한 balance_after와 users.point가 같아야 함
-- SELECT u.point, ph.balance_after
-- FROM point_history ph JOIN users u ON u.id = ph.user_id
-- WHERE ph.order_id = @order_id AND ph.type = 'EARN';
--
-- COMMIT;   -- (4)의 두 값이 같을 때만. 다르면 ROLLBACK;
