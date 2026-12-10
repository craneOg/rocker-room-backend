package com.crane.bandwebbackend.domain.auth.service;

import com.crane.bandwebbackend.domain.auth.client.KakaoOAuthClient;
import com.crane.bandwebbackend.domain.auth.config.AuthLoginProperties;
import com.crane.bandwebbackend.domain.auth.entity.AuthProvider;
import com.crane.bandwebbackend.domain.auth.repository.AuthIdentityRepository;
import com.crane.bandwebbackend.global.error.ExternalGatewayException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

// U-07: 탈퇴 확정 전 카카오 연결을 끊는다. 어드민 키 미설정이나 호출 실패 시 502 예외를 던져 탈퇴를 롤백한다
@Slf4j
@Service
@RequiredArgsConstructor
public class KakaoUnlinkService {

    private static final String UNLINK_FAILED_MESSAGE = "카카오 연결 끊기에 실패했습니다. 잠시 후 다시 시도해 주세요.";

    private final AuthIdentityRepository identities;
    private final KakaoOAuthClient kakao;
    private final AuthLoginProperties properties;

    public void unlink(Long userId) {
        if (properties.kakaoAdminKey() == null || properties.kakaoAdminKey().isBlank()) {
            log.warn("카카오 연결 끊기 실패: 어드민 키 미설정 userId={}", userId);
            throw new ExternalGatewayException(UNLINK_FAILED_MESSAGE);
        }
        try {
            identities
                    .findByUserIdAndProvider(userId, AuthProvider.KAKAO)
                    .ifPresent(identity -> kakao.unlink(identity.getProviderUid()));
        } catch (RuntimeException e) {
            log.warn("카카오 연결 끊기 실패 userId={} reason={}", userId, e.getClass().getSimpleName());
            throw new ExternalGatewayException(UNLINK_FAILED_MESSAGE, e);
        }
    }
}
