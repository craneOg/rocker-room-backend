package com.crane.bandwebbackend.domain.auth.service;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import com.crane.bandwebbackend.domain.auth.client.KakaoOAuthClient;
import com.crane.bandwebbackend.domain.auth.config.AuthLoginProperties;
import com.crane.bandwebbackend.domain.auth.repository.AuthIdentityRepository;
import com.crane.bandwebbackend.global.error.ExternalGatewayException;
import org.junit.jupiter.api.Test;

class KakaoUnlinkServiceTest {

    @Test
    void throwsWhenAdminKeyIsBlank() {
        AuthIdentityRepository identities = mock(AuthIdentityRepository.class);
        KakaoOAuthClient kakao = mock(KakaoOAuthClient.class);
        AuthLoginProperties properties = new AuthLoginProperties(
                "client", "secret", "http://localhost/cb", "http://localhost/complete", "", "app-id");
        KakaoUnlinkService service = new KakaoUnlinkService(identities, kakao, properties);

        assertThatThrownBy(() -> service.unlink(1L)).isInstanceOf(ExternalGatewayException.class);
        verifyNoInteractions(identities, kakao);
    }
}
