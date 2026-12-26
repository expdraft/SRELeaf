package com.sreleaf.agent.dto;

public record RegisterRequest(
        String username,
        String password,
        String nickname
) {
}
