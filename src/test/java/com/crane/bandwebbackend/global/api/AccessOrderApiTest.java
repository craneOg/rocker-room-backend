package com.crane.bandwebbackend.global.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.crane.bandwebbackend.TestcontainersConfiguration;
import com.crane.bandwebbackend.global.security.AuthPrincipal;
import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;

/** 시드: 1 = 임원, 2·3 = 부원, 4 = 탈퇴자. 5 = 가입 대기, 6 = 초대 대기, 9 = 동아리 밖 사용자. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@Sql({"/performance-flow-cleanup.sql", "/performance-flow-seed.sql"})
@Sql(scripts = "/performance-flow-cleanup.sql", executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
class AccessOrderApiTest {

    private static final long OUTSIDER = 9;

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @BeforeEach
    void addUsers() {
        jdbc.update("INSERT INTO users (id, name, handle) VALUES"
                + " (5, '대기', 'pending_5'), (6, '초대', 'invited_6'), (9, '외부', 'outsider_9')");
        jdbc.update("INSERT INTO membership (id, club_id, user_id, role, status, join_source, invited_at) VALUES"
                + " (5, 1, 5, 'MEMBER', 'PENDING', 'JOIN_CODE', NULL),"
                + " (6, 1, 6, 'MEMBER', 'INVITED', 'JOIN_CODE', UTC_TIMESTAMP(6))");
    }

    private record Reply(int status, String body) {
        private String error() {
            return status + " " + JsonPath.read(body, "$.error.message");
        }
    }

    private Reply send(long actorId, String method, String path, String json) throws Exception {
        return send(new AuthPrincipal(actorId, "sid", "jti", false), method, path, json);
    }

    private Reply send(AuthPrincipal actor, String method, String path, String json) throws Exception {
        var builder = request(HttpMethod.valueOf(method), URI.create("/api/v1" + path))
                .with(authentication(new UsernamePasswordAuthenticationToken(
                        actor,
                        null,
                        actor.isSuperAdmin() ? List.of(new SimpleGrantedAuthority("ROLE_SUPER_ADMIN")) : List.of())))
                .header("X-Requested-With", "XMLHttpRequest");
        if (json != null) {
            builder.contentType(MediaType.APPLICATION_JSON).content(json);
        }
        var response = mvc.perform(builder).andReturn().getResponse();
        return new Reply(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    private void deactivateClub() {
        jdbc.update("UPDATE club SET status = 'INACTIVE' WHERE id = 1");
    }

    // 소속 ID가 없음·대기·초대·활동일 때와 동아리가 비활성일 때의 응답을 모은다
    private List<String> outsiderReplies(String method, String suffix, String json) throws Exception {
        List<String> replies = new ArrayList<>();
        for (long membershipId : new long[] {99, 5, 6, 2}) {
            replies.add(send(OUTSIDER, method, "/clubs/1/memberships/" + membershipId + suffix, json)
                    .error());
        }
        deactivateClub();
        for (long membershipId : new long[] {99, 5, 6, 2}) {
            replies.add(send(OUTSIDER, method, "/clubs/1/memberships/" + membershipId + suffix, json)
                    .error());
        }
        return replies;
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            POST | /approve | {}
            POST | /reject | {"reason":"사유"}
            POST | /accept | {}
            POST | /decline | {}
            POST | /take-leave | {"reason":"사유"}
            POST | /withdraw | {}
            PUT | /parts | {"partIds":["1"]}
            GET | '' |
            """)
    @DisplayName("G-05·G-08: 동아리 밖 사용자는 대상과 동아리 상태에 관계없이 같은 404를 받는다")
    void outsiderGetsSameReply(String method, String suffix, String json) throws Exception {
        List<String> replies = outsiderReplies(method, suffix, json);

        assertThat(replies.stream().distinct()).singleElement().asString().startsWith("404 ");
    }

    @Test
    @DisplayName("G-05: 임원의 상태 불일치와 비활성 동아리는 409 그대로다")
    void adminStillSeesStateConflicts() throws Exception {
        assertThat(send(1, "POST", "/clubs/1/memberships/2/approve", "{}").status())
                .isEqualTo(409);
        assertThat(send(1, "POST", "/clubs/1/memberships/6/approve", "{}").status())
                .isEqualTo(409);
        deactivateClub();
        assertThat(send(1, "POST", "/clubs/1/memberships/5/approve", "{}").status())
                .isEqualTo(409);
        assertThat(send(1, "POST", "/clubs/1/memberships/2/take-leave", "{\"reason\":\"사유\"}")
                        .status())
                .isEqualTo(409);
        assertThat(send(2, "PUT", "/clubs/1/memberships/2/parts", "{\"partIds\":[\"1\"]}")
                        .status())
                .isEqualTo(409);
        assertThat(send(5, "POST", "/clubs/1/memberships/5/withdraw", "{}").status())
                .isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"/accept", "/decline"})
    @DisplayName("C-02: 초대받은 본인은 수락·거절하고, 다른 부원은 403이다")
    void inviteeCanDecide(String action) throws Exception {
        assertThat(send(2, "POST", "/clubs/1/memberships/6" + action, "{}").status())
                .isEqualTo(403);
        assertThat(send(6, "POST", "/clubs/1/memberships/6" + action, "{}").status())
                .isEqualTo(200);
    }

    @Test
    @DisplayName("C-02: 만료된 초대의 수락은 409 INVITATION_EXPIRED다")
    void expiredInvitation() throws Exception {
        jdbc.update("UPDATE membership SET invited_at = UTC_TIMESTAMP(6) - INTERVAL 2 MONTH WHERE id = 6");

        Reply reply = send(6, "POST", "/clubs/1/memberships/6/accept", "{}");

        assertThat(reply.status()).isEqualTo(409);
        assertThat(reply.body()).contains("INVITATION_EXPIRED");
    }

    @Test
    @DisplayName("G-05 API-058: 탈퇴한 본인의 참여 영향 조회는 403, 활동 중 본인은 200이다")
    void impactRequiresValidMembership() throws Exception {
        String path = "/clubs/1/performances/1/members/2/impact";
        assertThat(send(2, "GET", path, null).status()).isEqualTo(200);

        jdbc.update("UPDATE membership SET status = 'WITHDRAWN' WHERE id = 2");

        assertThat(send(2, "GET", path, null).status()).isEqualTo(403);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/me/memberships",
                "/clubs/search?q=밴드",
                "/clubs/1/audit-logs",
                "/clubs/1/memberships",
                "/clubs/1/performances",
                "/clubs/1/performances/1/members",
                "/clubs/1/performances/1/teams",
                "/clubs/1/performances/1/songs",
                "/clubs/1/performances/1/auditions",
                "/clubs/1/performances/1/schedules?from=2026-10-01T00:00:00%2B09:00&to=2026-10-02T00:00:00%2B09:00"
            })
    @DisplayName("G-10: 너무 큰 page는 서버 오류가 아니다")
    void hugePage(String path) throws Exception {
        String separator = path.contains("?") ? "&" : "?";

        Reply reply = send(1, "GET", path + separator + "page=2147483647", null);

        assertThat(reply.status()).as(reply.body()).isIn(200, 400);
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "/clubs/search?q=밴드",
                "/clubs/1/audit-logs",
                "/admin/audit-logs",
                "/clubs/1/performances/1/schedules?from=2026-10-01T00:00:00%2B09:00&to=2026-10-02T00:00:00%2B09:00"
            })
    @DisplayName("G-10: page 상한 1,000,000을 넘으면 400 VALIDATION_ERROR다")
    void pageOverLimit(String path) throws Exception {
        jdbc.update("UPDATE users SET is_super_admin = TRUE WHERE id = 1");
        String separator = path.contains("?") ? "&" : "?";

        Reply reply = send(new AuthPrincipal(1, "sid", "jti", true), "GET", path + separator + "page=1000001", null);

        assertThat(reply.status()).as(reply.body()).isEqualTo(400);
        assertThat(reply.body()).contains("VALIDATION_ERROR");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/admin/clubs", "/admin/users", "/admin/audit-logs"})
    @DisplayName("G-10: 관리자 목록도 너무 큰 page는 서버 오류가 아니다")
    void hugeAdminPage(String path) throws Exception {
        jdbc.update("UPDATE users SET is_super_admin = TRUE WHERE id = 1");

        Reply reply = send(new AuthPrincipal(1, "sid", "jti", true), "GET", path + "?page=2147483647", null);

        assertThat(reply.status()).as(reply.body()).isIn(200, 400);
    }

    @Test
    @DisplayName("G-10 API-010: 비어 있는 status 값은 400이다")
    void blankStatusFilter() throws Exception {
        Reply reply = send(1, "GET", "/me/memberships?status=%20", null);

        assertThat(reply.status()).as(reply.body()).isEqualTo(400);
        assertThat(reply.body()).contains("VALIDATION_ERROR");
    }
}
