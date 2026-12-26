package com.sreleaf.agent.services;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.sreleaf.agent.common.BusinessException;
import com.sreleaf.agent.dto.AuthTokenResponse;
import com.sreleaf.agent.dto.LoginRequest;
import com.sreleaf.agent.dto.RegisterRequest;
import com.sreleaf.agent.dto.UserProfileResponse;
import com.sreleaf.agent.entity.SysUser;
import com.sreleaf.agent.mapper.SysUserMapper;
import com.sreleaf.agent.security.JwtTokenProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

@Service
public class AuthService {

    private static final Pattern USERNAME_PATTERN = Pattern.compile("^[a-zA-Z0-9._-]{3,64}$");

    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final JwtTokenProvider jwtTokenProvider;

    public AuthService(SysUserMapper sysUserMapper,
                       PasswordEncoder passwordEncoder,
                       JwtTokenProvider jwtTokenProvider) {
        this.sysUserMapper = sysUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.jwtTokenProvider = jwtTokenProvider;
    }

    public AuthTokenResponse register(RegisterRequest request) {
        if (request == null) {
            throw new BusinessException(400, "注册请求不能为空");
        }

        String username = request.username() == null ? "" : request.username().trim();
        if (!USERNAME_PATTERN.matcher(username).matches()) {
            throw new BusinessException(400, "用户名须为 3-64 位字母、数字、点、下划线或连字符");
        }

        String password = request.password();
        if (password == null || password.length() < 6) {
            throw new BusinessException(400, "密码长度不能少于 6 位");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw new BusinessException(400, "密码长度不能超过 72 字节");
        }

        String nickname = request.nickname() == null || request.nickname().trim().isEmpty()
                ? username
                : request.nickname().trim();
        if (nickname.length() > 64) {
            throw new BusinessException(400, "昵称长度不能超过 64 个字符");
        }

        Long existing = sysUserMapper.selectCount(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));
        if (existing != null && existing > 0) {
            throw new BusinessException(409, "用户名已存在");
        }

        SysUser user = new SysUser();
        user.setUsername(username);
        user.setPasswordHash(passwordEncoder.encode(password));
        user.setNickname(nickname);
        user.setStatus(SysUser.STATUS_ACTIVE);

        try {
            sysUserMapper.insert(user);
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(409, "用户名已存在");
        }

        String token = jwtTokenProvider.generateToken(user.getId(), user.getUsername());
        return AuthTokenResponse.bearer(token, jwtTokenProvider.getExpirationMs(), UserProfileResponse.from(user));
    }

    public AuthTokenResponse login(LoginRequest request) {
        if (request == null || request.username() == null || request.username().trim().isEmpty()
                || request.password() == null || request.password().isEmpty()) {
            throw new BusinessException(400, "用户名和密码不能为空");
        }

        String username = request.username().trim();
        SysUser user = sysUserMapper.selectOne(
                new LambdaQueryWrapper<SysUser>().eq(SysUser::getUsername, username));

        if (user == null || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new BusinessException(401, "用户名或密码错误");
        }
        if (!Integer.valueOf(SysUser.STATUS_ACTIVE).equals(user.getStatus())) {
            throw new BusinessException(403, "账号已被禁用，请联系管理员");
        }

        String token = jwtTokenProvider.generateToken(user.getId(), user.getUsername());
        return AuthTokenResponse.bearer(token, jwtTokenProvider.getExpirationMs(), UserProfileResponse.from(user));
    }

    public UserProfileResponse getCurrentUser(Long userId) {
        SysUser user = sysUserMapper.selectById(userId);
        if (user == null) {
            throw new BusinessException(401, "用户不存在或登录状态已失效");
        }
        if (!Integer.valueOf(SysUser.STATUS_ACTIVE).equals(user.getStatus())) {
            throw new BusinessException(403, "账号已被禁用，请联系管理员");
        }
        return UserProfileResponse.from(user);
    }
}
