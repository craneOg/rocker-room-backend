package com.crane.bandwebbackend.domain.schedule.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.crane.bandwebbackend.TestcontainersConfiguration;
import com.crane.bandwebbackend.domain.schedule.dto.ScheduleCreateRequest;
import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDateTime;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;

@SpringBootTest
@ActiveProfiles("test")
@Import(TestcontainersConfiguration.class)
@Sql({"/performance-flow-cleanup.sql", "/performance-flow-seed.sql"})
@Sql(scripts = "/performance-flow-cleanup.sql", executionPhase = Sql.ExecutionPhase.AFTER_TEST_METHOD)
class ScheduleSpecAlignmentIntegrationTest {
    @Autowired
    private PracticeScheduleService schedules;

    @Autowired
    private CalendarReader calendars;

    @Autowired
    private ScheduleCreateService creates;

    @Autowired
    private ScheduleEditService edits;

    @Autowired
    private ScheduleValidationService validations;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    @DisplayName("schedule-04/API-105 93일을 넘는 395일 조회 구간도 허용한다")
    void longRangeIsAllowed() {
        var from = LocalDateTime.of(2026, 1, 1, 0, 0);
        var page = schedules.page(1L, 1L, 1L, from, from.plusDays(395), null, null, null, null, PageRequest.of(0, 20));
        assertThat(page.getContent()).isEmpty();
    }

    @Test
    @DisplayName("schedule-05/API-114 DRAFT 공연의 일정과 공연일은 개인 캘린더에서 제외한다")
    void personalCalendarSkipsDraft() {
        jdbc.update(
                "INSERT INTO practice_schedule (id,performance_id,title,status,start_at,end_at,for_all_participants,created_by_user_id)"
                        + " VALUES (41,1,'전체','CONFIRMED','2099-01-02 00:00:00','2099-01-02 01:00:00',TRUE,1)");
        var from = LocalDateTime.of(2099, 1, 1, 0, 0);
        var to = from.plusDays(3);
        assertThat(calendars.personal(2L, from, to, null, false, false)).hasSize(1);
        jdbc.update("UPDATE performance SET status='DRAFT' WHERE id=1");
        assertThat(calendars.personal(2L, from, to, null, false, false)).isEmpty();
    }

    @Test
    @DisplayName("schedule-09/API-110 일정 수정 감사에 바뀐 항목의 전·후 값이 남는다")
    void editAuditHasFromTo() throws Exception {
        jdbc.update(
                "INSERT INTO practice_schedule (id,performance_id,title,status,start_at,end_at,for_all_participants,created_by_user_id)"
                        + " VALUES (41,1,'전체','CONFIRMED','2099-01-02 00:00:00','2099-01-02 01:00:00',TRUE,1)");
        String version =
                jdbc.queryForObject("SELECT CAST(version AS CHAR) FROM practice_schedule WHERE id=41", String.class);
        edits.edit(1L, 1L, 41L, 1L, mapper.readTree("{\"version\":\"" + version + "\",\"location\":\"합주실\"}"));
        var json = mapper.readTree(jdbc.queryForObject(
                "SELECT CAST(detail AS CHAR) FROM audit_log WHERE action='SCHEDULE_UPDATED'", String.class));
        assertThat(json.at("/from/location").asText()).isEqualTo("null");
        assertThat(json.at("/to/location").asText()).isEqualTo("합주실");
        assertThat(json.at("/to").size()).isEqualTo(1);
    }

    private void insertSchedule(long id, String status) {
        jdbc.update(
                "INSERT INTO practice_schedule (id,performance_id,title,status,start_at,end_at,for_all_participants,"
                        + "created_by_user_id) VALUES (?,1,'팀합주',?,'2099-01-02 00:00:00','2099-01-02 01:00:00',FALSE,1)",
                id,
                status);
    }

    @Test
    @DisplayName("API-113 참석 대상이 아닌 부원은 확정·취소 일정에서 빈 목록, 임시 일정에서는 404")
    void conflictsForNonAttendeeMember() {
        insertSchedule(51, "CONFIRMED");
        insertSchedule(52, "CANCELED");
        insertSchedule(53, "TENTATIVE");
        assertThat(edits.warningsFor(1L, 1L, 51L, 2L)).isEmpty();
        assertThat(edits.warningsFor(1L, 1L, 52L, 2L)).isEmpty();
        assertThatThrownBy(() -> edits.warningsFor(1L, 1L, 53L, 2L))
                .isInstanceOfSatisfying(
                        BusinessException.class,
                        e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
    }

    private void insertTeamsAndSongs() {
        jdbc.update("INSERT INTO team (id,performance_id,name,status,source,created_by_user_id) VALUES"
                + " (11,1,'승인팀','APPROVED','ADMIN',1),(12,1,'제출팀','SUBMITTED','ADMIN',1)");
        jdbc.update("INSERT INTO song (id,performance_id,title,status,proposed_by_membership_id) VALUES"
                + " (11,1,'후보곡','PROPOSED',1)");
        jdbc.update("INSERT INTO song (id,performance_id,title,status,withdrawal_type,proposed_by_membership_id)"
                + " VALUES (12,1,'철회곡','WITHDRAWN','PROPOSER',1)");
    }

    private ScheduleCreateRequest createRequest(String teamIds, String songIds) throws Exception {
        return mapper.readValue(
                "{\"startAt\":\"2099-01-02T00:00:00Z\",\"endAt\":\"2099-01-02T01:00:00Z\",\"forAllParticipants\":true,"
                        + "\"teamIds\":" + teamIds + ",\"songIds\":" + songIds + "}",
                ScheduleCreateRequest.class);
    }

    private static void assertRuleViolation(Throwable e, String field, String reason) {
        assertThat(e).isInstanceOfSatisfying(BusinessException.class, ex -> {
            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.RULE_VIOLATION);
            assertThat(ex.getDetails()).hasSize(1);
            assertThat(ex.getDetails().get(0).getField()).isEqualTo(field);
            assertThat(ex.getDetails().get(0).getReason()).isEqualTo(reason);
        });
    }

    @Test
    @DisplayName("API-107 생성은 APPROVED 아닌 팀·연결 불가 곡을 422로 막고 APPROVED 팀·PROPOSED 곡은 통과")
    void createChecksLinkTargets() throws Exception {
        insertTeamsAndSongs();
        assertThatThrownBy(() -> creates.create(1L, 1L, 1L, createRequest("[\"12\"]", "[]")))
                .satisfies(e -> assertRuleViolation(e, "teamIds", "TEAM_NOT_APPROVED"));
        assertThatThrownBy(() -> creates.create(1L, 1L, 1L, createRequest("[]", "[\"12\"]")))
                .satisfies(e -> assertRuleViolation(e, "songIds", "SONG_NOT_LINKABLE"));
        creates.create(1L, 1L, 1L, createRequest("[\"11\"]", "[\"11\"]"));
    }

    @Test
    @DisplayName("API-106 생성 검사는 hardErrors에 담고, API-109 수정 검사·API-110 수정은 기존 연결만 허용")
    void validateAndEditCheckOnlyNewLinks() throws Exception {
        insertTeamsAndSongs();
        var check = validations.create(1L, 1L, 1L, createRequest("[\"12\"]", "[\"12\"]"));
        assertThat(mapper.valueToTree(check).at("/hardErrors").findValuesAsText("type"))
                .containsExactly("TEAM_NOT_APPROVED", "SONG_NOT_LINKABLE");
        assertThat(validations
                        .create(1L, 1L, 1L, createRequest("[\"11\"]", "[\"11\"]"))
                        .get("hardErrors"))
                .isEqualTo(java.util.List.of());

        // 이미 연결된 제출팀·철회곡(상태가 나중에 바뀐 경우)은 그대로 허용된다.
        insertSchedule(61, "TENTATIVE");
        jdbc.update(
                "INSERT INTO practice_schedule_team (practice_schedule_id,team_id,performance_id) VALUES (61,12,1)");
        jdbc.update(
                "INSERT INTO practice_schedule_song (practice_schedule_id,song_id,performance_id) VALUES (61,12,1)");
        String version =
                jdbc.queryForObject("SELECT CAST(version AS CHAR) FROM practice_schedule WHERE id=61", String.class);
        String keep = "{\"version\":\"" + version + "\",\"teamIds\":[\"12\"],\"songIds\":[\"12\"]}";
        assertThat(mapper.valueToTree(validations.edit(1L, 1L, 61L, 1L, mapper.readTree(keep)))
                        .at("/hardErrors"))
                .isEmpty();
        // 새로 추가하는 비승인 팀은 막는다.
        jdbc.update("INSERT INTO team (id,performance_id,name,status,source,created_by_user_id)"
                + " VALUES (13,1,'철회팀','WITHDRAWN','ADMIN',1)");
        String add = "{\"version\":\"" + version + "\",\"teamIds\":[\"12\",\"13\"]}";
        assertThat(mapper.valueToTree(validations.edit(1L, 1L, 61L, 1L, mapper.readTree(add)))
                        .at("/hardErrors/0/teamId")
                        .asText())
                .isEqualTo("13");
        assertThatThrownBy(() -> edits.edit(1L, 1L, 61L, 1L, mapper.readTree(add)))
                .satisfies(e -> assertRuleViolation(e, "teamIds", "TEAM_NOT_APPROVED"));
        edits.edit(1L, 1L, 61L, 1L, mapper.readTree(keep));
    }

    @Test
    @DisplayName("API-110 다른 공연의 비승인 팀·곡은 상태와 무관하게 404(G-04, 존재·상태 비노출)")
    void editHidesOtherPerformanceLinkTargets() throws Exception {
        jdbc.update("INSERT INTO performance (id, club_id, title, preset, status, created_by_user_id)"
                + " VALUES (2, 1, '다른공연', 'CUSTOM', 'ACTIVE', 1)");
        jdbc.update("INSERT INTO team (id,performance_id,name,status,source,created_by_user_id) VALUES"
                + " (21,2,'타공연제출팀','SUBMITTED','ADMIN',1)");
        jdbc.update("INSERT INTO song (id,performance_id,title,status,withdrawal_type,proposed_by_membership_id)"
                + " VALUES (21,2,'타공연철회곡','WITHDRAWN','PROPOSER',1)");
        insertSchedule(71, "TENTATIVE");
        String version =
                jdbc.queryForObject("SELECT CAST(version AS CHAR) FROM practice_schedule WHERE id=71", String.class);
        for (String body : new String[] {
            "{\"version\":\"" + version + "\",\"teamIds\":[\"21\"]}",
            "{\"version\":\"" + version + "\",\"songIds\":[\"21\"]}"
        }) {
            assertThatThrownBy(() -> edits.edit(1L, 1L, 71L, 1L, mapper.readTree(body)))
                    .isInstanceOfSatisfying(
                            BusinessException.class,
                            e -> assertThat(e.getErrorCode()).isEqualTo(ErrorCode.NOT_FOUND));
        }
    }
}
