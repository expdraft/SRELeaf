package com.sreleaf.agent.dto;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.sreleaf.agent.entity.SysUser;

import java.time.LocalDateTime;

public record UserProfileResponse(
        Long id,
        String username,
        String nickname,
        Integer status,
        @JsonFormat(pattern = "yyyy-MM-dd HH:mm:ss")
        LocalDateTime createdAt
) {
    public static UserProfileResponse from(SysUser user) {
        return new UserProfileResponse(
                user.getId(),
                user.getUsername(),
                user.getNickname(),
                user.getStatus(),
                user.getCreatedAt()
        );
    }
}
