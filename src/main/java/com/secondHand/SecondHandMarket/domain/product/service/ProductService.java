package com.secondHand.SecondHandMarket.domain.product.service;

import com.secondHand.SecondHandMarket.domain.order.entity.OrderStatus;
import com.secondHand.SecondHandMarket.domain.order.repository.OrderRepository;
import com.secondHand.SecondHandMarket.domain.order.service.OrderStatusUpdater;
import com.secondHand.SecondHandMarket.domain.product.dto.*;
import com.secondHand.SecondHandMarket.domain.product.entity.Product;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductImage;
import com.secondHand.SecondHandMarket.domain.product.entity.ProductStatus;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductImageRepository;
import com.secondHand.SecondHandMarket.domain.product.repository.ProductRepository;
import com.secondHand.SecondHandMarket.domain.user.Repository.UserRepository;
import com.secondHand.SecondHandMarket.domain.user.entity.User;
import com.secondHand.SecondHandMarket.global.exception.CustomException;
import com.secondHand.SecondHandMarket.global.exception.ErrorCode;
import com.secondHand.SecondHandMarket.global.util.ClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.concurrent.TimeUnit;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)     // 기본 읽기 전용: Dirty Checking 비활성화 → SELECT 성능 최적화
                                    // 쓰기 메서드에만 @Transactional 개별 선언
@Slf4j
public class ProductService {

    private final ProductRepository productRepository;
    private final ProductImageRepository productImageRepository;
    private final UserRepository userRepository;
    private final ImageService imageService;

    private final RedisTemplate<String, String> redisTemplate;

    // [1-E] 진행 중인 주문 확인 / 관리자 삭제 시 주문 정리
    private final OrderRepository orderRepository;
    private final OrderStatusUpdater orderStatusUpdater;

    // 판매글 등록
    @Transactional
    public ProductResponse create(Long sellerId,
                                  ProductCreateRequest request,
                                  List<MultipartFile> images) {

        User seller = userRepository.findById(sellerId)
                .orElseThrow(() -> new CustomException(ErrorCode.USER_NOT_FOUND));

        Product product = Product.builder()
                .seller(seller)
                .title(request.getTitle())
                .description(request.getDescription())
                .price(request.getPrice())
                .build();

        // 이미지 업로드 후 연결
        List<String> imageUrls = imageService.uploadImages(images);

        // product.addImage(): 이미지를 Product의 images 컬렉션에 추가
        // Product Entity의 addImage() 내부에서 image.setProduct(this)도 같이 설정
        // → 양방향 관계 동기화 (product→image, image→product 모두 설정)
        for (int i = 0; i < imageUrls.size(); i++) {
            ProductImage image = ProductImage.builder()
                    .imageUrl(imageUrls.get(i))
                    .sortOrder(i)   // 업로드 순서가 이미지 표시 순서
                    .build();
            product.addImage(image);
        }
        // CascadeType.ALL → product 저장 시 images도 함께 INSERT
        return ProductResponse.from(productRepository.save(product));
    }

    // 판매글 목록 조회 (페이징 + 검색)
    public Page<ProductListResponse> getList(String keyword, int page) {
        Pageable pageable = PageRequest.of(page, 10);  // 한 페이지 12개
        return productRepository
                .findAllByKeyword(keyword, pageable)
                .map(ProductListResponse::from);
    }

    // 판매글 상세 조회 + Redis TTL 기반 조회수 중복 방지
    @Transactional
    public ProductResponse getDetail(Long productId, HttpServletRequest request) {

        String viewer = getViewerIdentifier(request);

        long start = System.currentTimeMillis();

        // Redis TTL 방식 선택 이유:
        //   세션: 서버 메모리 저장 → 다중 서버 환경에서 공유 불가
        //   DB 이력 테이블: 매 조회마다 SELECT+INSERT → 100만건 기준 30ms 이상으로 성능 저하 (직접 측정)
        //   Redis: O(1) 조회, TTL 자동 만료 → 10ms 이하 유지, 데이터 누적 없음
        //
        // 키 구조: "VIEW:PRODUCT:{productId}:{USER:userId 또는 IP:ip}"
        //   (이전 코드는 "VIEW:PRODUCT" 뒤 콜론이 빠져 있어 주석의 키 구조와 달랐음 → 수정)
        // TTL = 1시간 → 1시간 후 키 자동 만료 → 동일 사용자도 재조회 카운트 가능
        String key = "VIEW:PRODUCT:" + productId + ":" + viewer;

        // setIfAbsent (Redis SET NX EX): "키가 없을 때만 저장"을 한 번의 원자적 명령으로 처리
        //   이전 방식(hasKey 확인 → set 저장)은 두 명령 사이에 같은 사용자의 요청이 동시에 들어오면
        //   둘 다 "키 없음"으로 판단해 조회수가 2 증가할 수 있었음
        //   true  → 이번이 1시간 내 첫 조회 → 조회수 증가
        //   false → 이미 조회한 기록 있음 → 증가하지 않음
        Boolean firstView = redisTemplate.opsForValue()
                .setIfAbsent(key, "1", 1L, TimeUnit.HOURS);

        if (Boolean.TRUE.equals(firstView)) {
            // JPQL 벌크 UPDATE로 증가 → @Version이 올라가지 않음
            // (결제 중인 상품을 누가 조회해도 낙관적 락 충돌이 생기지 않음 — ProductRepository 주석 참고)
            productRepository.increaseViewCount(productId);

            long end = System.currentTimeMillis();
            log.info("[조회수 처리 시간 - Redis방식] 처리시간: {}ms", end - start);
        }

        // 상품 조회는 조회수 증가 "이후"에 수행
        //   벌크 UPDATE는 영속성 컨텍스트(1차 캐시)를 거치지 않으므로,
        //   먼저 조회해 둔 엔티티가 있으면 증가 전 값이 응답에 담김
        //   → 증가 후에 조회하면 DB의 최신 조회수가 응답에 반영됨
        Product product = productRepository.findByIdWithImages(productId)
                .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));

        return ProductResponse.from(product);
    }


    // 조회자 식별자 추출
    // 로그인: "USER:{userId}" → 계정 기반 정확한 식별
    // 비로그인: "IP:{ip}" → IP 기반 어뷰징 방지
    private String getViewerIdentifier(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        if (authentication != null
                && authentication.isAuthenticated()
                && authentication.getPrincipal() instanceof Long userId) {
            return "USER:" + userId;
        }

        // 비로그인: nginx가 덮어쓰는 X-Real-IP 기준으로 실제 클라이언트 IP 추출
        //   (X-Forwarded-For는 nginx가 설정하지 않아 조작 가능/전원 동일 IP 문제가 있었음 — ClientIpResolver 주석 참고)
        return "IP:" + ClientIpResolver.resolve(request);
    }


    // 판매글 수정
    @Transactional
    public ProductResponse update(Long productId,
                                  Long requestUserId,
                                  ProductUpdateRequest request,
                                  List<MultipartFile> newImages) {

        Product product = getProductOrThrow(productId);
        checkOwnership(product, requestUserId);   // 본인 글인지 확인

        // [1-E] 진행 중인 주문이 있으면 수정 불가
        //   수정도 상품 @Version을 올림 → 구매자 결제 중(CONFIRMING)에 수정하면 토스 승인 후
        //   completePayment의 상품 SOLD 처리가 version 충돌로 실패 (결제는 됐는데 "다른 사용자가 먼저 구매" 안내)
        checkNoActiveOrder(productId);

        product.update(request.getTitle(), request.getDescription(), request.getPrice());

        // 새 이미지가 있으면 기존 이미지 삭제 후 교체
        if (newImages != null && !newImages.isEmpty()) {

            // AWS S3에서 기존 이미지 파일 삭제
            product.getImages().forEach(img -> imageService.deleteImage(img.getImageUrl()));

            // product.getImages().clear(): orphanRemoval = true 설정으로
            // 컬렉션에서 제거된 이미지 Entity가 자동으로 DB에서 DELETE됨
            product.getImages().clear();  // orphanRemoval로 DB에서도 삭제

            List<String> imageUrls = imageService.uploadImages(newImages);
            for (int i = 0; i < imageUrls.size(); i++) {
                product.addImage(ProductImage.builder()
                        .imageUrl(imageUrls.get(i))
                        .sortOrder(i)
                        .build());
            }
        }
        // @Transactional + Dirty Checking → 별도 save() 없이 자동 UPDATE
        return ProductResponse.from(product);
    }

    // 판매글 삭제 (소프트 삭제)
    //
    // [1-E] 삭제 규칙
    //   판매자 본인: 진행 중인 주문이 있으면 삭제 불가 (409 PRODUCT_HAS_ACTIVE_ORDER)
    //   관리자(본인 글이 아닐 때): 사기 게시글 등은 지워야 하므로 허용하되, 주문 상태별로 정리
    //     (AdminService.deleteProduct와 같은 규칙 — OrderStatusUpdater.prepareProductDeletionByAdmin)
    @Transactional
    public void delete(Long productId, Long requestUserId, String role) {
        Product product = getProductOrThrow(productId);
        boolean isOwner = product.getSeller().getId().equals(requestUserId);

        // 본인 또는 어드민만 삭제 가능
        if (!isOwner && !role.equals("ADMIN")) {
            throw new CustomException(ErrorCode.PRODUCT_FORBIDDEN);
        }

        if (isOwner) {
            checkNoActiveOrder(productId);
        } else {
            // 관리자 삭제: READY 취소 / 결제·환불 처리 중이면 거부 / PAID는 경고 후 허용
            orderStatusUpdater.prepareProductDeletionByAdmin(productId);
            // 위에서 조건부 UPDATE가 1차 캐시를 비웠을 수 있으므로 상품을 다시 조회
            product = getProductOrThrow(productId);
        }

        product.delete();  // is_deleted = true
    }

    // [1-E] 진행 중인 주문(READY/CONFIRMING/PAID/CANCELLING)이 있으면 판매자 변경 불가
    //   경쟁 상황(확인 직후 구매자가 주문)은 상품 @Version이 막음:
    //   구매자 createReady가 먼저 커밋되면 판매자의 상품 UPDATE는 version 불일치로 409 PRODUCT_CONFLICT
    private void checkNoActiveOrder(Long productId) {
        if (orderRepository.existsByProductIdAndStatusIn(productId, OrderStatus.ACTIVE)) {
            throw new CustomException(ErrorCode.PRODUCT_HAS_ACTIVE_ORDER);
        }
    }

    // 내 판매글 목록
    public Page<ProductListResponse> getMyProducts(Long sellerId, int page) {
        Pageable pageable = PageRequest.of(page, 10, Sort.by("createdAt").descending());
        return productRepository
                .findBySellerIdAndIsDeletedFalse(sellerId, pageable)
                .map(ProductListResponse::from);
    }

    // 공통 - 상품 조회
    private Product getProductOrThrow(Long productId) {
        return productRepository.findById(productId)
                .filter(p -> !p.isDeleted())
                .orElseThrow(() -> new CustomException(ErrorCode.PRODUCT_NOT_FOUND));
    }

    // 공통 - 본인 글 확인
    private void checkOwnership(Product product, Long userId) {
        if (!product.getSeller().getId().equals(userId)) {
            throw new CustomException(ErrorCode.PRODUCT_FORBIDDEN);
        }
    }

    //  주문 상태 변경 SALE → RESERVED → SALE 등
    @Transactional
    public ProductResponse updateStatus(Long productId, Long userId, ProductStatusRequest request) {
        Product product = getProductOrThrow(productId);
        checkOwnership(product, userId);  // 본인 상품만 변경 가능

        // SOLD는 직접 변경 불가 (주문을 통해서만 변경)
        if (request.getStatus() == ProductStatus.SOLD) {
            throw new CustomException(ErrorCode.CANNOT_SET_SOLD_DIRECTLY);
        }

        // [1-E] 판매 완료된 상품은 되돌릴 수 없음
        //   이전에는 "SOLD로 바꾸기"만 막아서, SOLD → SALE로 되돌려 같은 상품을 다시 팔 수 있었음 (이중 판매)
        if (product.getStatus() == ProductStatus.SOLD) {
            throw new CustomException(ErrorCode.PRODUCT_ALREADY_SOLD);
        }

        // [1-E] 진행 중인 주문이 있으면 변경 불가
        //   예) 구매자가 결제 중(RESERVED)인데 판매자가 SALE로 바꾸면 다른 사람도 결제를 시작할 수 있었음
        checkNoActiveOrder(productId);

        product.updateStatus(request.getStatus());
        return ProductResponse.from(product);
    }






}