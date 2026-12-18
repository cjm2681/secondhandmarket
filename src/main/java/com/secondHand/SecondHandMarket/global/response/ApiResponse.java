package com.secondHand.SecondHandMarket.global.response;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import lombok.Builder;
import lombok.Getter;


// 모든 API 응답을 통일된 형식으로 감싸는 래퍼 클래스
// 이점:
//   1. 클라이언트가 응답 구조를 예측 가능 → 파싱 로직 단순화
//   2. success 필드로 성공/실패 여부를 HTTP 상태코드 외에 추가로 전달
//   3. 제네릭 <T>로 data 타입을 유연하게 지원
//
// 실제 응답 예시:
// 성공: { "success": true, "message": "회원가입 성공", "data": { "id": 1, ... } }
// 실패: { "success": false, "code": "DUPLICATE_EMAIL", "message": "이미 사용 중인 이메일입니다", "data": null }
@Getter
@Builder
public class ApiResponse<T> {

    private boolean success;    // 성공 여부 (true/false)

    // 실패 응답에만 담기는 에러 코드 (ErrorCode enum 이름, 예: "PAYMENT_IN_PROGRESS")
    // 추가 이유:
    //   message는 사람이 읽는 한국어 문장이라 프론트가 에러 종류를 구분하는 기준으로 쓰기 어려움
    //   (문구가 바뀌면 프론트 분기도 깨짐)
    //   → 기계가 읽을 수 있는 고정 문자열을 함께 내려줌
    //   예: 결제 승인 실패(PAYMENT_CONFIRM_FAILED)와 처리 중(PAYMENT_IN_PROGRESS)을 구분해 다른 화면으로 이동
    // @JsonInclude(NON_NULL): 성공 응답에서는 code가 null → JSON에서 아예 빠짐
    //   → 기존 성공 응답 형식({success, message, data})은 그대로 유지
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String code;

    private String message;     // 응답 메시지
    private T data;              // 실제 응답 데이터 (실패 시 null)


    // 데이터만 반환할 때 (메시지 없음)
    // 사용: 목록 조회, 단건 조회 등
    // 예: ApiResponse.ok(productList)
    public static <T> ApiResponse<T> ok(T data) {
        return ApiResponse.<T>builder()
                .success(true)
                .message("success")
                .data(data)
                .build();
    }

    // 메시지 + 데이터 함께 반환할 때
    // 사용: 생성, 수정, 삭제 등 명시적 메시지가 필요한 경우
    // 예: ApiResponse.ok("회원가입 성공", userResponse)
    public static <T> ApiResponse<T> ok(String message, T data) {
        return ApiResponse.<T>builder()
                .success(true)
                .message(message)
                .data(data)
                .build();
    }

    // 실패 응답 (data는 항상 null)
    // GlobalExceptionHandler, JwtFilter 등에서 사용
    // 예: ApiResponse.fail(ErrorCode.PRODUCT_NOT_FOUND)
    //     → { "success": false, "code": "PRODUCT_NOT_FOUND", "message": "존재하지 않는 판매글입니다", "data": null }
    public static <T> ApiResponse<T> fail(ErrorCode errorCode) {
        return fail(errorCode, errorCode.getMessage());
    }

    // 실패 응답 — 메시지를 ErrorCode 기본 문구 대신 직접 지정할 때
    // 예: @Valid 실패 시 필드별 메시지("이메일 형식이 아닙니다")를 그대로 보여주고 code는 INVALID_INPUT
    public static <T> ApiResponse<T> fail(ErrorCode errorCode, String message) {
        return ApiResponse.<T>builder()
                .success(false)
                .code(errorCode.name())
                .message(message)
                .data(null)
                .build();
    }

}
