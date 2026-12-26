package com.sreleaf.agent.dto;

public record AuthTokenResponse(
        String token,
        String tokenType,
        long expiresIn,
        UserProfileResponse user
) {
    public static AuthTokenResponse bearer(String token, long expirationMs, UserProfileResponse user) {
        return new AuthTokenResponse(token, "Bearer", expirationMs / 1000, user);
    }
}
