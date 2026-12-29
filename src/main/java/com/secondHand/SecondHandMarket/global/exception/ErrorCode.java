package com.secondHand.SecondHandMarket.global.exception;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;

// Enum으로 에러 코드를 한 곳에서 관리하는 이유:
//   1. HttpStatus + 메시지를 세트로 관리 → 일관성 보장
//   2. 새 에러 추가 시 이 파일만 수정 → 변경 범위 최소화
//   3. 오타·실수로 잘못된 상태코드 반환 방지
@Getter
@RequiredArgsConstructor
public enum ErrorCode {

    // HTTP 상태코드 선택 기준:
    // 409 CONFLICT     → 중복 (이미 존재하는 데이터와 충돌)
    // 404 NOT_FOUND    → 존재하지 않는 리소스
    // 403 FORBIDDEN    → 접근 권한 없음 (인증은 됐지만 인가 실패)
    // 401 UNAUTHORIZED → 인증 실패 (토큰 없음, 만료, 비밀번호 틀림)
    // 400 BAD_REQUEST  → 잘못된 요청 (클라이언트 입력 오류)
    // 500 INTERNAL_SERVER_ERROR → 서버 내부 오류


    // 공통
    // INVALID_INPUT: @Valid 검증 실패 (응답 message는 첫 번째 필드 오류 문구로 대체됨)
    INVALID_INPUT(HttpStatus.BAD_REQUEST, "입력값 오류입니다"),

    // User
    DUPLICATE_EMAIL(HttpStatus.CONFLICT, "이미 사용 중인 이메일입니다"),
    DUPLICATE_NICKNAME(HttpStatus.CONFLICT, "이미 사용 중인 닉네임입니다"),
    USER_NOT_FOUND(HttpStatus.NOT_FOUND, "존재하지 않는 회원입니다"),
    BANNED_USER(HttpStatus.FORBIDDEN, "정지된 계정입니다"),

    // Auth
    INVALID_PASSWORD(HttpStatus.UNAUTHORIZED, "비밀번호가 올바르지 않습니다"),
    // [2-A] LOGIN_FAILED: 로그인 실패 시 "없는 이메일"과 "틀린 비밀번호"를 같은 응답으로 (N1)
    //   이전에는 USER_NOT_FOUND / INVALID_PASSWORD로 달라서 이메일 가입 여부가 드러났음
    LOGIN_FAILED(HttpStatus.UNAUTHORIZED, "이메일 또는 비밀번호가 올바르지 않습니다"),
    // [2-A] LOGIN_ATTEMPTS_EXCEEDED: 로그인 실패가 너무 많음 (이메일+IP 10회 또는 IP 50회 / 15분) — 무차별 대입 방지
    LOGIN_ATTEMPTS_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "로그인 시도가 너무 많습니다. 15분 후 다시 시도해주세요"),
    // [2-A] LOGIN_REQUIRED / ACCESS_DENIED: Spring Security 인증 실패·권한 없음 응답 (N3)
    //   이전에는 본문 없는 403이었음 → JSON + code로 통일
    //   403을 유지하는 이유: 프론트(axios)는 401일 때 재발급/로그인 페이지 이동을 하므로,
    //   토큰이 아예 없는 비로그인 사용자까지 401로 응답하면 의도치 않게 로그인 페이지로 이동할 수 있음
    //   (만료·위조 토큰은 JwtFilter가 401 EXPIRED_TOKEN/INVALID_TOKEN으로 응답 → 재발급 흐름 유지)
    LOGIN_REQUIRED(HttpStatus.FORBIDDEN, "로그인이 필요합니다"),
    ACCESS_DENIED(HttpStatus.FORBIDDEN, "접근 권한이 없습니다"),
    EMAIL_NOT_VERIFIED(HttpStatus.FORBIDDEN, "이메일 인증이 필요합니다"),
    INVALID_TOKEN(HttpStatus.UNAUTHORIZED, "유효하지 않은 토큰입니다"),
    SAME_AS_CURRENT_PASSWORD(HttpStatus.BAD_REQUEST, "현재 비밀번호와 동일합니다"),

    // JWT 토큰
    // EXPIRED_TOKEN을 INVALID_TOKEN과 분리한 이유:
    //   만료된 경우는 클라이언트가 Refresh Token으로 재발급할 수 있음
    //   구분하지 않으면 클라이언트가 재발급을 시도해야 하는지 알 수 없음
    EXPIRED_TOKEN(HttpStatus.UNAUTHORIZED, "만료된 토큰입니다"),
    REFRESH_TOKEN_NOT_FOUND(HttpStatus.UNAUTHORIZED, "Refresh Token이 존재하지 않습니다"),
    REFRESH_TOKEN_MISMATCH(HttpStatus.UNAUTHORIZED, "Refresh Token이 일치하지 않습니다"),


    // 이메일 인증
    // VERIFICATION_CODE_NOT_FOUND: 코드가 없거나 5분 TTL 만료된 경우
    VERIFICATION_CODE_NOT_FOUND(HttpStatus.NOT_FOUND, "인증코드가 존재하지 않습니다. 다시 요청해주세요"),
    VERIFICATION_CODE_MISMATCH(HttpStatus.BAD_REQUEST, "인증코드가 일치하지 않습니다"),
    EMAIL_SEND_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "이메일 발송에 실패했습니다"),
    // [2-B] VERIFICATION_ATTEMPTS_EXCEEDED: 인증·재설정 코드를 5회 틀림 → 코드 폐기, 다시 요청해야 함 (2-6)
    VERIFICATION_ATTEMPTS_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "인증코드 입력 횟수를 초과했습니다. 코드를 다시 요청해주세요"),
    // [2-B] EMAIL_SEND_TOO_FREQUENT: 같은 이메일로 60초 안에 다시 발송 요청 (메일 폭탄 방지)
    EMAIL_SEND_TOO_FREQUENT(HttpStatus.TOO_MANY_REQUESTS, "메일은 1분에 한 번만 보낼 수 있습니다. 잠시 후 다시 시도해주세요"),
    // [2-B] EMAIL_DAILY_LIMIT_EXCEEDED: 하루 발송 상한 초과 (이메일당 10통 / IP당 30통)
    EMAIL_DAILY_LIMIT_EXCEEDED(HttpStatus.TOO_MANY_REQUESTS, "오늘 보낼 수 있는 메일 횟수를 초과했습니다. 내일 다시 시도해주세요"),
    ALREADY_VERIFIED_EMAIL(HttpStatus.BAD_REQUEST, "이미 인증된 이메일입니다"),



    //판매글
    PRODUCT_NOT_FOUND(HttpStatus.NOT_FOUND, "존재하지 않는 판매글입니다"),
    PRODUCT_FORBIDDEN(HttpStatus.FORBIDDEN, "수정/삭제 권한이 없습니다"),
    IMAGE_UPLOAD_FAILED(HttpStatus.INTERNAL_SERVER_ERROR, "이미지 업로드에 실패했습니다"),
    EMPTY_FILE(HttpStatus.BAD_REQUEST, "파일이 비어있습니다"),
    INVALID_FILE_TYPE(HttpStatus.BAD_REQUEST, "이미지 파일만 업로드 가능합니다"),
    FILE_SIZE_EXCEEDED(HttpStatus.BAD_REQUEST, "파일 크기는 10MB 이하여야 합니다"),
    // CANNOT_SET_SOLD_DIRECTLY: SOLD 상태는 주문 흐름을 통해서만 변경 가능
    //   판매자가 직접 SOLD로 바꾸면 결제 없이 상품이 품절 처리되는 문제 방지
    CANNOT_SET_SOLD_DIRECTLY(HttpStatus.BAD_REQUEST, "판매완료는 직접 변경할 수 없습니다"),
    // [1-E] PRODUCT_RESERVED: 다른 구매자의 결제(READY 주문)가 진행 중이라 구매할 수 없음
    //   이전에는 PRODUCT_ALREADY_SOLD("이미 판매된 상품입니다")를 반환해 사실과 다른 안내였음
    PRODUCT_RESERVED(HttpStatus.CONFLICT, "다른 구매자가 결제를 진행하고 있습니다"),
    // [1-E] PRODUCT_HAS_ACTIVE_ORDER: 진행 중인 주문(READY/CONFIRMING/PAID/CANCELLING)이 있어 판매자가 변경/삭제할 수 없음
    //   예) 판매 완료된 상품을 판매중으로 되돌려 다시 판매(이중 판매), 결제 중 수정으로 결제 반영 실패 등을 방지
    PRODUCT_HAS_ACTIVE_ORDER(HttpStatus.CONFLICT, "진행 중인 주문이 있어 변경하거나 삭제할 수 없습니다"),

    // 자유게시판, 댓글
    BOARD_NOT_FOUND(HttpStatus.NOT_FOUND, "존재하지 않는 게시글입니다"),
    BOARD_FORBIDDEN(HttpStatus.FORBIDDEN, "수정/삭제 권한이 없습니다"),
    COMMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "존재하지 않는 댓글입니다"),
    COMMENT_FORBIDDEN(HttpStatus.FORBIDDEN, "댓글 수정/삭제 권한이 없습니다"),
    PARENT_COMMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "부모 댓글이 존재하지 않습니다"),
    // 2depth 제한: 대댓글의 대댓글은 UX 복잡도 증가 → 최대 2단계만 허용
    REPLY_DEPTH_EXCEEDED(HttpStatus.BAD_REQUEST, "대댓글에는 댓글을 달 수 없습니다"),

    // 주문, 결제
    // PAYMENT_AMOUNT_MISMATCH: 금액 위변조 방지 핵심 에러
    //   클라이언트가 amount 조작 시 서버에서 DB 저장값과 비교 후 이 에러 반환
    ORDER_NOT_FOUND(HttpStatus.NOT_FOUND, "존재하지 않는 주문입니다"),
    ORDER_FORBIDDEN(HttpStatus.FORBIDDEN, "주문 조회 권한이 없습니다"),
    PRODUCT_ALREADY_SOLD(HttpStatus.BAD_REQUEST, "이미 판매된 상품입니다"),
    CANNOT_BUY_OWN_PRODUCT(HttpStatus.BAD_REQUEST, "본인 상품은 구매할 수 없습니다"),
    ALREADY_PURCHASED(HttpStatus.BAD_REQUEST, "이미 구매한 상품이거나 취소한 상품입니다"),
    PAYMENT_NOT_FOUND(HttpStatus.NOT_FOUND, "결제 정보가 존재하지 않습니다"),
    PRODUCT_CONFLICT(HttpStatus.CONFLICT, "다른 사용자가 먼저 구매했습니다. 다시 시도해주세요"),

    // [1-B] 결제 승인 상태 관련
    // ORDER_INVALID_STATUS: 결제 승인을 할 수 없는 상태 (취소됨, 이미 확정됨 등)
    //   예: 주문 취소 후 이전 결제창의 성공 콜백이 늦게 도착한 경우 → 승인하지 않고 거부 (이중 판매 방지)
    ORDER_INVALID_STATUS(HttpStatus.BAD_REQUEST, "결제를 진행할 수 없는 주문 상태입니다"),
    // PAYMENT_IN_PROGRESS: 결제 결과를 아직 확정할 수 없는 상태 (CONFIRMING 유지)
    //   - 같은 주문에 승인 요청이 또 들어온 경우 (더블클릭, 새로고침)
    //   - 토스 응답을 못 받았거나 결과가 애매해서 배치/웹훅의 확인을 기다리는 경우
    //   409를 쓰는 이유: 2xx(예: 202)면 axios가 성공으로 처리해 프론트가 "결제 완료"를 띄움
    //   409면 기존 프론트의 catch → /payment/pending(처리 중) 화면으로 이동해 안전함
    PAYMENT_IN_PROGRESS(HttpStatus.CONFLICT, "결제를 처리하고 있습니다. 잠시 후 주문 내역에서 확인해주세요"),

    // [1-C] 환불(결제 취소) 관련
    // REFUND_IN_PROGRESS: 환불 결과를 아직 확정할 수 없음 (CANCELLING 유지 → 배치가 확정)
    //   - 이미 환불 진행 중인 주문에 취소를 또 누른 경우(더블클릭)
    //   - 토스 취소 API 응답을 못 받았거나(타임아웃/5xx), 토스가 아직 처리 중인 경우
    REFUND_IN_PROGRESS(HttpStatus.CONFLICT, "환불을 처리하고 있습니다. 잠시 후 주문 내역에서 확인해주세요"),
    // PAYMENT_CANCEL_FAILED: 토스가 취소를 확실히 거절했고, 조회해도 결제가 그대로(DONE) → 주문은 PAID로 복구
    PAYMENT_CANCEL_FAILED(HttpStatus.BAD_REQUEST, "결제 취소에 실패했습니다. 잠시 후 다시 시도해주세요"),

    // 구매 확정 불가 메세지
    ORDER_CANNOT_CONFIRM(HttpStatus.BAD_REQUEST, "결제 완료 상태에서만 구매 확정이 가능합니다"),

    ORDER_ALREADY_CONFIRMED(HttpStatus.BAD_REQUEST, "구매 확정된 주문은 취소할 수 없습니다"),

    //포인트
    INSUFFICIENT_POINT(HttpStatus.BAD_REQUEST, "포인트가 부족합니다"),

    // 출금
    WITHDRAWAL_NOT_FOUND(HttpStatus.NOT_FOUND, "출금 신청을 찾을 수 없습니다"),
    WITHDRAWAL_ALREADY_PROCESSED(HttpStatus.BAD_REQUEST, "이미 처리된 출금 신청입니다"),


    // 채팅
    CHAT_ROOM_NOT_FOUND(HttpStatus.NOT_FOUND, "존재하지 않는 채팅방입니다"),
    CHAT_ROOM_FORBIDDEN(HttpStatus.FORBIDDEN, "채팅방 접근 권한이 없습니다"),
    CANNOT_CHAT_OWN_PRODUCT(HttpStatus.BAD_REQUEST, "본인 상품에는 채팅을 할 수 없습니다"),


    CANNOT_BAN_ADMIN(HttpStatus.BAD_REQUEST, "관리자 계정은 정지할 수 없습니다"),


    // 토스 페이먼츠
    // PAYMENT_CONFIRM_FAILED: 토스 서버 응답이 200이 아닐 때
    //   이 에러 발생 전에 금액 위변조 검증이 통과한 경우이므로 서버/네트워크 문제일 가능성 높음
    PAYMENT_CONFIRM_FAILED(HttpStatus.BAD_REQUEST, "결제 승인에 실패했습니다"),
    PAYMENT_AMOUNT_MISMATCH(HttpStatus.BAD_REQUEST, "결제 금액이 일치하지 않습니다");

    private final HttpStatus httpStatus;
    private final String message;
}
