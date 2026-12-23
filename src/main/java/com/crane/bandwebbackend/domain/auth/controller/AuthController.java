package com.crane.bandwebbackend.domain.auth.controller;

import com.crane.bandwebbackend.domain.auth.dto.ExchangeResponse;
import com.crane.bandwebbackend.domain.auth.dto.RefreshResponse;
import com.crane.bandwebbackend.domain.auth.dto.RestorationInfo;
import com.crane.bandwebbackend.domain.auth.dto.RestorationResult;
import com.crane.bandwebbackend.domain.auth.service.AccountRestorationService;
import com.crane.bandwebbackend.domain.auth.service.AuthExchangeService;
import com.crane.bandwebbackend.domain.auth.service.AuthLogoutService;
import com.crane.bandwebbackend.domain.auth.service.AuthRefreshService;
import com.crane.bandwebbackend.domain.auth.service.KakaoLoginService;
import com.crane.bandwebbackend.domain.auth.service.KakaoUnlinkWebhookService;
import com.crane.bandwebbackend.global.response.ApiResponse;
import com.crane.bandwebbackend.global.security.AuthPrincipal;
import com.crane.bandwebbackend.global.security.CookieFactory;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import java.util.Arrays;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.WebUtils;

@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final KakaoLoginService kakaoLoginService;
    private final AuthExchangeService authExchangeService;
    private final AuthRefreshService authRefreshService;
    private final AuthLogoutService authLogoutService;
    private final AccountRestorationService accountRestorationService;
    private final KakaoUnlinkWebhookService kakaoUnlinkWebhookService;
    private final CookieFactory cookies;

    // API 1
    @GetMapping("/kakao/authorize")
    public ResponseEntity<Void> authorize(@RequestParam(required = false) String returnTo) {
        KakaoLoginService.AuthorizeRedirect redirect = kakaoLoginService.authorize(returnTo);
        return redirect(redirect.getLocation())
                .header(
                        HttpHeaders.SET_COOKIE,
                        cookies.state(redirect.getStateToken()).toString())
                .build();
    }

    // API 2: 성공·실패 모두 FE 인증 완료 페이지로 302. 사용한 state 쿠키는 항상 지운다
    @GetMapping("/kakao/callback")
    public ResponseEntity<Void> callback(
            @RequestParam(required = false) String code,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String error,
            HttpServletRequest request) {
        Cookie stateCookie = WebUtils.getCookie(request, cookies.stateName());
        KakaoLoginService.CallbackResult result =
                kakaoLoginService.callback(code, state, error, stateCookie == null ? null : stateCookie.getValue());
        ResponseEntity.BodyBuilder response = redirect(result.getLocation());
        response.header(HttpHeaders.SET_COOKIE, cookies.deleteState().toString());
        if (result.getExchangeToken() != null) {
            response.header(
                    HttpHeaders.SET_COOKIE,
                    cookies.exchange(result.getExchangeToken()).toString());
        }
        return response.build();
    }

    // 카카오 연결 해제 웹훅(서버 간 호출, form). 카카오는 상태 코드만 본다
    @PostMapping(value = "/kakao/unlink-webhook", consumes = MediaType.APPLICATION_FORM_URLENCODED_VALUE)
    public ResponseEntity<Void> kakaoUnlinkWebhook(
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestParam(name = "app_id", required = false) String appId,
            @RequestParam(name = "user_id", required = false) String userId) {
        kakaoUnlinkWebhookService.handle(authorization, appId, userId);
        return ResponseEntity.ok().build();
    }

    // API 3: 본문 필드는 없다(빈 JSON 객체). 교환 쿠키는 소비 후 지우고, 토큰은 본문이 아니라 Set-Cookie로만 준다
    @PostMapping(value = "/exchange", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<ExchangeResponse>> exchange(HttpServletRequest request) {
        Cookie exchangeCookie = WebUtils.getCookie(request, cookies.exchangeName());
        AuthExchangeService.Result result = authExchangeService.exchange(
                exchangeCookie == null ? null : exchangeCookie.getValue(),
                request.getRemoteAddr(),
                request.getHeader(HttpHeaders.USER_AGENT));
        ResponseEntity.BodyBuilder response = ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.SET_COOKIE, cookies.deleteExchange().toString());
        if (result.getAccessToken() != null) {
            response.header(
                    HttpHeaders.SET_COOKIE,
                    cookies.access(result.getAccessToken()).toString());
            response.header(
                    HttpHeaders.SET_COOKIE,
                    cookies.refresh(result.getRefreshToken()).toString());
        }
        if (result.getRestorationToken() != null) {
            // 다른 계정으로 로그인된 브라우저에서 복구 대상 계정으로 로그인해도 이전 계정의 인증이 남지 않게 한다
            response.header(HttpHeaders.SET_COOKIE, cookies.deleteAccess().toString());
            response.header(HttpHeaders.SET_COOKIE, cookies.deleteRefresh().toString());
            response.header(
                    HttpHeaders.SET_COOKIE,
                    cookies.restore(result.getRestorationToken()).toString());
        }
        return response.body(ApiResponse.ok(result.getBody()));
    }

    // API 4: 토큰은 본문이 아니라 Set-Cookie로만 준다. Refresh 쿠키는 이 경로에만 실린다
    @PostMapping(value = "/refresh", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<RefreshResponse>> refresh(HttpServletRequest request) {
        AuthRefreshService.Result result = authRefreshService.refresh(
                refreshToken(request), request.getRemoteAddr(), request.getHeader(HttpHeaders.USER_AGENT));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(
                        HttpHeaders.SET_COOKIE,
                        cookies.access(result.getTokens().getAccessToken()).toString())
                .header(
                        HttpHeaders.SET_COOKIE,
                        cookies.refresh(result.getTokens().getRefreshToken()).toString())
                .body(ApiResponse.ok(result.getBody()));
    }

    // API 5: Refresh 쿠키는 Path 제한 때문에 이 요청에 실리지 않는다. 있든 없든 204
    @PostMapping(value = "/logout", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> logout(@AuthenticationPrincipal AuthPrincipal principal, HttpServletRequest request) {
        Cookie accessCookie = WebUtils.getCookie(request, cookies.accessName());
        authLogoutService.logout(principal, accessCookie.getValue());
        return clearedSession();
    }

    // API 6
    @PostMapping(value = "/logout-all", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Void> logoutAll(@AuthenticationPrincipal AuthPrincipal principal) {
        authLogoutService.logoutAll(principal);
        return clearedSession();
    }

    // API 131: 복구 선택 쿠키로 보관 정보 조회(소비하지 않음)
    @GetMapping("/restoration")
    public ResponseEntity<ApiResponse<RestorationInfo>> restorationInfo(HttpServletRequest request) {
        RestorationInfo info = accountRestorationService.info(restorationToken(request));
        return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store").body(ApiResponse.ok(info));
    }

    // API 132
    @PostMapping(value = "/restoration/restore", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<RestorationResult>> restore(HttpServletRequest request) {
        return restorationResponse(accountRestorationService.restore(
                restorationToken(request), request.getRemoteAddr(), request.getHeader(HttpHeaders.USER_AGENT)));
    }

    // API 133
    @PostMapping(value = "/restoration/start-new", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<ApiResponse<RestorationResult>> startNew(HttpServletRequest request) {
        return restorationResponse(accountRestorationService.startNew(
                restorationToken(request), request.getRemoteAddr(), request.getHeader(HttpHeaders.USER_AGENT)));
    }

    // 로그인 쿠키를 발급하고 쓴 복구 선택 쿠키를 지운다
    private ResponseEntity<ApiResponse<RestorationResult>> restorationResponse(
            AccountRestorationService.Result result) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.SET_COOKIE, cookies.deleteRestore().toString())
                .header(
                        HttpHeaders.SET_COOKIE,
                        cookies.access(result.getTokens().getAccessToken()).toString())
                .header(
                        HttpHeaders.SET_COOKIE,
                        cookies.refresh(result.getTokens().getRefreshToken()).toString())
                .body(ApiResponse.ok(result.getBody()));
    }

    // 같은 이름의 쿠키가 둘 이상이면 어느 것이 서버가 준 값인지 구분할 수 없으므로, 쿠키가 없을 때와 똑같이 처리한다
    private String refreshToken(HttpServletRequest request) {
        if (request.getCookies() == null) {
            return null;
        }
        List<String> tokens = Arrays.stream(request.getCookies())
                .filter(cookie -> cookies.refreshName().equals(cookie.getName()))
                .map(Cookie::getValue)
                .toList();
        return tokens.size() == 1 ? tokens.get(0) : null;
    }

    private String restorationToken(HttpServletRequest request) {
        Cookie cookie = WebUtils.getCookie(request, cookies.restoreName());
        return cookie == null ? null : cookie.getValue();
    }

    private ResponseEntity<Void> clearedSession() {
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header(HttpHeaders.SET_COOKIE, cookies.deleteAccess().toString())
                .header(HttpHeaders.SET_COOKIE, cookies.deleteRefresh().toString())
                .build();
    }

    // 인증 URL·콜백 URL이 Referer로 새지 않게 하고 캐시하지 않는다
    private static ResponseEntity.BodyBuilder redirect(String location) {
        return ResponseEntity.status(HttpStatus.FOUND)
                .location(URI.create(location))
                .header("Referrer-Policy", "no-referrer")
                .header(HttpHeaders.CACHE_CONTROL, "no-store");
    }
}
