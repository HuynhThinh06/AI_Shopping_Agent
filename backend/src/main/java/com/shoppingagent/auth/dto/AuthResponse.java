package com.shoppingagent.auth.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AuthResponse {
    private String token; // Access Token (cho backward compatibility)
    private String accessToken;

    /**
     * Refresh Token chỉ được truyền nội bộ trong tầng Server để AuthController
     * thiết lập vào HttpOnly Cookie; tuyệt đối không serialize ra JSON response body.
     */
    @JsonIgnore
    private String refreshToken;

    private Long expiresIn;
    @Builder.Default
    private String tokenType = "Bearer";
    private UserSummary user;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UserSummary {
        private Integer id;
        private String username;
        private String email;
        private String displayName;
        private String role;
        private Boolean isActive;
    }
}
