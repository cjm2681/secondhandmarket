package com.secondHand.SecondHandMarket.domain.admin.service;

import com.secondHand.SecondHandMarket.domain.admin.dto.AdminUserResponse;
import com.secondHand.SecondHandMarket.domain.board.entity.Board;
import com.secondHand.SecondHandMarket.domain.board.entity.Comment;
import com.secondHand.SecondHandMarket.domain.board.repository.BoardRepository;
import com.secondHand.SecondHandMarket.domain.board.repository.CommentRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.Role;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.domain.user.entity.UserStatus;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import com.secondHand.SecondHandMarket.global.jwt.RefreshTokenRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true) // 기본적으로 읽기 전용 트랜잭션
                                // SELECT 쿼리에서 불필요한 Dirty Checking 스킵 → 성능 최적화
                                // 쓰기가 필요한 메서드에만 @Transactional 별도 선언
public class AdminService {

    private final UserRepository userRepository;
    private final ProductRepository productRepository;
    private final BoardRepository boardRepository;
    private final CommentRepository commentRepository;
    private final OrderStatusUpdater orderStatusUpdater;
    private final RefreshTokenRepository refreshTokenRepository;

    // 전체 회원 목록 조회
    public Page<AdminUserResponse> getUsers(String keyword, int page) {
        Pageable pageable = PageRequest.of(page, 20, Sort.by("createdAt").descending());
        return userRepository.findAllByKeyword(keyword, pageable)
                .map(AdminUserResponse::from);
    }

    // 특정 회원 정보 조회 (닉네임 클릭 시)
    public AdminUserResponse getUser(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));
        return AdminUserResponse.from(user);
    }

    // 회원 정지 / 정지 해제 (상태 보고 자동 토글)
    @Transactional
    public AdminUserResponse toggleBan(Long userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        // 어드민 계정은 정지 불가
        if (user.getRole() == Role.ADMIN) {
            throw new CustomException(ErrorCode.CANNOT_BAN_ADMIN);
        }

        // 현재 상태 보고 토글
        // User 엔티티의 ban(), activate() 메서드가 상태 변경 → Dirty Checking으로 자동 UPDATE
        if (user.getStatus() == UserStatus.ACTIVE) {
            user.ban();
            // [2-A] 정지 즉시 Refresh Token 삭제 (2-5)
            //   이전에는 정지돼도 Refresh Token으로 7일 동안 계속 Access Token을 재발급받을 수 있었음
            //   → 삭제하면 다음 재발급(최대 15분 뒤 Access Token 만료 시점)부터 막힘
            //   알려진 제한: 이미 발급된 Access Token은 만료(최대 15분)까지는 유효 (매 요청 DB 조회를 하지 않으므로)
            refreshTokenRepository.delete(userId);
        } else {
            user.activate();
        }

        return AdminUserResponse.from(user);
    }

    // 판매글 삭제 (소프트 삭제)
    // DB에서 실제 삭제하지 않고 is_deleted = true 로 표시만 함
    // 이유: 주문/결제 이력이 연결되어 있어 실제 삭제 시 데이터 정합성 문제 발생 가능
    //
    // [1-E] 진행 중인 주문은 상태별로 정리 (OrderStatusUpdater.prepareProductDeletionByAdmin)
    //   READY → 취소, CONFIRMING/CANCELLING → 삭제 거부(409), PAID → 경고 로그 후 삭제 허용(환불은 구매자가 직접 취소)
    @Transactional
    public void deleteProduct(Long productId) {
        productRepository.findById(productId)
                .filter(p -> !p.isDeleted())
                .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));

        orderStatusUpdater.prepareProductDeletionByAdmin(productId);

        // 주문 정리 중 조건부 UPDATE가 1차 캐시를 비웠을 수 있으므로 상품을 다시 조회
        Product product = productRepository.findById(productId)
                .filter(p -> !p.isDeleted())
                .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));
        product.delete();   // is_deleted = true → Dirty Checking으로 자동 UPDATE
    }

    // 게시글 삭제 (소프트 삭제)
    @Transactional
    public void deleteBoard(Long boardId) {
        Board board = boardRepository.findById(boardId)
                .filter(b -> !b.isDeleted())
                .orElseThrow(() -> new CustomException(ErrorCode.BOARD_NOT_FOUND));
        board.delete();
    }

    // 댓글/대댓글 삭제
    @Transactional
    public void deleteComment(Long commentId) {
        Comment comment = commentRepository.findById(commentId)
                .orElseThrow(() -> new CustomException(ErrorCode.COMMENT_NOT_FOUND));

        if (!comment.getChildren().isEmpty()) {
            // 대댓글이 있는 부모 댓글 → 소프트 삭제
            // 완전 삭제 시 대댓글의 맥락이 사라지는 UX 문제 방지
            // 화면에는 "삭제된 댓글입니다."로 표시
            comment.delete();
        } else {
            // 대댓글 없는 댓글 → 완전 삭제
            // 불필요한 데이터 누적 방지
            commentRepository.delete(comment);
        }
    }
}