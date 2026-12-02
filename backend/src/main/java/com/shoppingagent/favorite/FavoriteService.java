package com.shoppingagent.favorite;

import com.shoppingagent.admin.UserRepository;
import com.shoppingagent.favorite.dto.ToggleFavoriteResponse;
import com.shoppingagent.product.ProductRepository;
import com.shoppingagent.shared.entity.Product;
import com.shoppingagent.shared.entity.User;
import com.shoppingagent.shared.entity.UserFavorite;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class FavoriteService {

    private final UserFavoriteRepository userFavoriteRepository;
    private final UserRepository userRepository;
    private final ProductRepository productRepository;

    @Transactional(readOnly = true)
    public List<Long> getFavoriteProductIds(Integer userId) {
        if (userId == null) return Collections.emptyList();
        return userFavoriteRepository.findProductIdsByUserId(userId);
    }

    @Transactional
    public ToggleFavoriteResponse toggleFavorite(Integer userId, Long productId) {
        if (userId == null) {
            throw new IllegalArgumentException("Người dùng chưa được xác thực.");
        }
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new IllegalArgumentException("Không tìm thấy người dùng ID: " + userId));

        if (productId == null) {
            throw new IllegalArgumentException("Mã sản phẩm không được để trống.");
        }
        Product product = productRepository.findById(productId)
                .filter(p -> !Boolean.FALSE.equals(p.getIsActive()))
                .orElseThrow(() -> new IllegalArgumentException("Sản phẩm #" + productId + " không tồn tại."));

        Optional<UserFavorite> existing = userFavoriteRepository.findByUserIdAndProductId(user.getId(), productId);

        if (existing.isPresent()) {
            userFavoriteRepository.delete(existing.get());
            log.info("[Favorite] User #{} REMOVED product #{}", user.getId(), productId);
            return ToggleFavoriteResponse.builder()
                    .productId(productId)
                    .isFavorite(false)
                    .message("Đã xóa khỏi danh sách yêu thích.")
                    .build();
        } else {
            UserFavorite favorite = UserFavorite.builder()
                    .user(user)
                    .product(product)
                    .build();
            userFavoriteRepository.save(favorite);
            log.info("[Favorite] User #{} ADDED product #{}", user.getId(), productId);
            return ToggleFavoriteResponse.builder()
                    .productId(productId)
                    .isFavorite(true)
                    .message("Đã lưu vào danh sách yêu thích thành công.")
                    .build();
        }
    }

    @Transactional
    public void removeFavorite(Integer userId, Long productId) {
        if (userId != null && productId != null) {
            userFavoriteRepository.deleteByUserIdAndProductId(userId, productId);
            log.info("[Favorite] User #{} DELETED product #{}", userId, productId);
        }
    }
}
