package com.crane.bandwebbackend.global.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.crane.bandwebbackend.TestcontainersConfiguration;
import com.crane.bandwebbackend.global.security.AuthPrincipal;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 0.4: 공연 상태를 검사하는 변경은 공연 행을 먼저 잠근다. 시드: 1 = 임원, 2 = 승인된 부원, 공연 1은 ACTIVE. */
@SpringBootTest
@ActiveProfiles("test")
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
@Sql({"/performance-flow-cleanup.sql", "/performance-flow-seed.sql"})
@Sql(scripts = "/performance-flow-cleanup.sql", executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
class PerformanceRowLockApiTest {

    private static final String PERFORMANCE = "/clubs/1/performances/1";
    private static final String TIMES =
            "\"startAt\":\"2030-02-01T10:00:00+09:00\",\"endAt\":\"2030-02-01T11:00:00+09:00\"";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    PlatformTransactionManager transactionManager;

    private record Call(long actorId, String method, String path, String json) {}

    private record Reply(int status, String body) {}

    private Reply send(Call call) throws Exception {
        var response = mvc.perform(request(HttpMethod.valueOf(call.method()), URI.create("/api/v1" + call.path()))
                        .with(authentication(new UsernamePasswordAuthenticationToken(
                                new AuthPrincipal(call.actorId(), "sid", "jti", false), null, List.of())))
                        .header("X-Requested-With", "XMLHttpRequest")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(call.json()))
                .andReturn()
                .getResponse();
        return new Reply(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    // 공연 행을 잡아 둔 채 두 요청을 차례로 출발시켜, 둘 다 잠금을 기다리게 한다
    private List<Reply> queued(Call first, Call second) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<Reply>> futures = new ArrayList<>();
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                jdbc.queryForList("SELECT id FROM performance WHERE id = 1 FOR UPDATE");
                for (var call : List.of(first, second)) {
                    futures.add(pool.submit(() -> send(call)));
                    pause();
                }
            });
            return List.of(
                    futures.get(0).get(30, TimeUnit.SECONDS), futures.get(1).get(30, TimeUnit.SECONDS));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void pause() {
        try {
            Thread.sleep(400);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    @DisplayName("0.4 API-042: 곡 등록이 먼저면 팀 후보곡 범위로 바꾸는 정책 수정은 409다")
    void policyChangeSeesEarlierSong() throws Exception {
        jdbc.update("UPDATE performance_policy SET practice_season_start = '2030-01-01',"
                + " practice_season_end = '2030-03-01' WHERE performance_id = 1");

        List<Reply> replies = queued(
                new Call(2, "POST", PERFORMANCE + "/songs", "{\"title\":\"곡\"}"),
                new Call(
                        1,
                        "PATCH",
                        PERFORMANCE + "/policy",
                        "{\"version\":\"0\",\"candidateScope\":\"TEAM_MEMBERS\"}"));

        assertThat(replies.get(0).status()).as(replies.get(0).body()).isEqualTo(201);
        assertThat(replies.get(1).status()).as(replies.get(1).body()).isEqualTo(409);
        assertThat(replies.get(1).body()).contains("POLICY_SCOPE_CONFLICT");
    }

    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(delimiter = '|', textBlock = """
            POST | ''          | {%s}
            PATCH | /50        | {"version":"0","memo":"메모"}
            POST | /50/confirm | {"version":"0","confirmed":true}
            POST | /50/cancel  | {"version":"0","reason":"사유"}
            """)
    @DisplayName("0.4 E-02: 공연 취소가 먼저면 일정 생성·수정·확정·취소는 409다")
    void scheduleChangeSeesEarlierCancel(String method, String suffix, String json) throws Exception {
        jdbc.update(
                "INSERT INTO practice_schedule (id, performance_id, title, start_at, end_at, for_all_participants, created_by_user_id)"
                        + " VALUES (50, 1, '합주', '2030-02-01 01:00:00', '2030-02-01 02:00:00', TRUE, 1)");

        List<Reply> replies = queued(
                new Call(1, "POST", PERFORMANCE + "/cancel", "{\"version\":\"0\",\"reason\":\"취소\"}"),
                new Call(1, method, PERFORMANCE + "/schedules" + suffix, json.formatted(TIMES)));

        assertThat(replies.get(0).status()).as(replies.get(0).body()).isEqualTo(200);
        assertThat(replies.get(1).status()).as(replies.get(1).body()).isEqualTo(409);
        assertThat(replies.get(1).body()).contains("INVALID_STATE");
    }
}
