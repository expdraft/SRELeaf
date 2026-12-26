package com.sreleaf.agent.dto;

public record LoginRequest(
        String username,
        String password
) {
}
