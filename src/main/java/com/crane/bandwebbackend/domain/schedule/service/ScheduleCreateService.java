package com.crane.bandwebbackend.domain.schedule.service;

import com.crane.bandwebbackend.domain.club.entity.ClubStatus;
import com.crane.bandwebbackend.domain.membership.service.CoreEntityLookupService;
import com.crane.bandwebbackend.domain.membership.service.MembershipService;
import com.crane.bandwebbackend.domain.performance.entity.PerformanceStatus;
import com.crane.bandwebbackend.domain.performance.service.PerformanceService;
import com.crane.bandwebbackend.domain.schedule.dto.ScheduleCreateRequest;
import com.crane.bandwebbackend.domain.schedule.entity.PracticeSchedule;
import com.crane.bandwebbackend.domain.schedule.entity.PracticeScheduleSong;
import com.crane.bandwebbackend.domain.schedule.entity.PracticeScheduleTeam;
import com.crane.bandwebbackend.domain.schedule.entity.ScheduleStatus;
import com.crane.bandwebbackend.domain.schedule.entity.ScheduleType;
import com.crane.bandwebbackend.domain.schedule.repository.PracticeScheduleRepository;
import com.crane.bandwebbackend.domain.schedule.repository.PracticeScheduleSongRepository;
import com.crane.bandwebbackend.domain.schedule.repository.PracticeScheduleTeamRepository;
import com.crane.bandwebbackend.domain.song.entity.Song;
import com.crane.bandwebbackend.domain.team.entity.Team;
import com.crane.bandwebbackend.global.audit.AuditRecorder;
import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.ErrorCode;
import com.crane.bandwebbackend.global.response.ApiIds;
import jakarta.persistence.EntityManager;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** API-107: 일정과 대상 연결을 같이 저장한 뒤 경고를 계산한다. */
@Service
@Transactional
@RequiredArgsConstructor
public class ScheduleCreateService {
    private final MembershipService memberships;
    private final PerformanceService performances;
    private final PracticeScheduleRepository schedules;
    private final PracticeScheduleTeamRepository teams;
    private final PracticeScheduleSongRepository songs;
    private final ScheduleEditService warnings;
    private final CoreEntityLookupService entityLookup;
    private final EntityManager entityManager;
    private final AuditRecorder auditRecorder;

    /** 일정 생성한다 */
    @Transactional
    public ScheduleEditService.EditResult create(
            Long clubId, Long performanceId, Long actorUserId, ScheduleCreateRequest request) {
        // 0.4: 상태를 읽기 전에 공연 행을 잠가 공연 취소·종료와 겹치지 않게 한다.
        var locked = performances.lock(clubId, performanceId);
        // 관리자 권한과 필수 시간 입력을 확인한다.
        memberships.requireAdmin(clubId, actorUserId);
        if (request == null || request.getStartAt() == null || request.getEndAt() == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "시작·종료 시각이 필요합니다.");
        }
        // 동아리와 공연 상태가 일정 생성을 허용하는지 검사한다.
        var performance = locked.orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "공연을 찾을 수 없습니다."));
        if (performance.getClub().getStatus() != ClubStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "CLUB_INACTIVE", "비활성 동아리에서는 일정을 만들 수 없습니다.");
        }
        if (performance.getStatus() != PerformanceStatus.DRAFT
                && performance.getStatus() != PerformanceStatus.ACTIVE
                && performance.getStatus() != PerformanceStatus.LOCKED) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "INVALID_STATE", "일정을 만들 수 없는 공연 상태입니다.");
        }
        if (request.getStatus() == ScheduleStatus.CANCELED) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "취소 상태로 생성할 수 없습니다.");
        }
        ScheduleType type = request.getEventType() == null ? ScheduleType.PRACTICE : request.getEventType();
        ScheduleStatus status = request.getStatus() == null ? ScheduleStatus.TENTATIVE : request.getStatus();
        List<Long> teamIds = ids(request.getTeamIds(), "teamIds");
        List<Long> songIds = ids(request.getSongIds(), "songIds");
        // 요청된 팀과 곡이 모두 같은 공연 소속인지 엔티티 기준으로 검증한다.
        List<Team> linkedTeams = teamIds.stream()
                .map(id -> {
                    Team team = entityManager.find(Team.class, id);
                    if (team == null || !team.getPerformance().getId().equals(performanceId)) {
                        throw new BusinessException(ErrorCode.NOT_FOUND, "같은 공연의 팀을 찾을 수 없습니다.");
                    }
                    return team;
                })
                .toList();
        List<Song> linkedSongs = songIds.stream()
                .map(id -> {
                    Song song = entityManager.find(Song.class, id);
                    if (song == null || !song.getPerformance().getId().equals(performanceId)) {
                        throw new BusinessException(ErrorCode.NOT_FOUND, "같은 공연의 곡을 찾을 수 없습니다.");
                    }
                    return song;
                })
                .toList();
        // E-03: 생성은 모든 연결의 상태를 검사한다.
        warnings.requireLinkable(performanceId, null, teamIds, songIds);
        // 제목이 없으면 공연일·대표 팀·일정 유형으로 사람이 읽을 수 있는 제목을 만든다.
        String title = ScheduleTitles.resolve(
                request.getTitle(),
                performance,
                type,
                linkedTeams.isEmpty() ? null : linkedTeams.get(0).getName(),
                linkedTeams.size());
        if ((request.getLocation() != null && request.getLocation().length() > 200)
                || (request.getMemo() != null && request.getMemo().length() > 500)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "일정 문자열 길이가 유효하지 않습니다.");
        }
        // 오프셋 시각을 UTC로 변환해 일정 엔티티를 생성한다.
        PracticeSchedule schedule;
        try {
            schedule = PracticeSchedule.create(
                    performance,
                    type,
                    status,
                    title,
                    request.getStartAt().withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(),
                    request.getEndAt().withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(),
                    request.getLocation(),
                    Boolean.TRUE.equals(request.getForAllParticipants()),
                    request.getMemo(),
                    entityLookup.requireActive(actorUserId));
        } catch (IllegalArgumentException exception) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, exception.getMessage());
        }
        // 일정 ID를 확보한 뒤 팀·곡 대상 연결을 저장한다.
        schedules.saveAndFlush(schedule);
        for (Team team : linkedTeams) {
            teams.save(PracticeScheduleTeam.link(schedule, team));
        }
        for (Song song : linkedSongs) {
            songs.save(PracticeScheduleSong.link(schedule, song));
        }
        entityManager.flush();
        // 확정 일정은 실제 참석자가 있어야 하며, 저장 후 경고와 감사 로그를 반환한다.
        if (status == ScheduleStatus.CONFIRMED && !warnings.hasAttendees(schedule.getId())) {
            throw new BusinessException(ErrorCode.RULE_VIOLATION, "SCHEDULE_TARGET_EMPTY", "확정 일정에 참석 대상이 없습니다.");
        }
        // U-09: 생성된 일정의 유형·상태·시각과 연결 대상 ID를 남긴다.
        auditRecorder.record(
                clubId,
                actorUserId,
                "SCHEDULE_CREATED",
                "PRACTICE_SCHEDULE",
                schedule.getId(),
                null,
                Map.of(
                        "to",
                        Map.of(
                                "eventType", type.name(),
                                "status", status.name(),
                                "startAt", schedule.getStartAt().toString(),
                                "endAt", schedule.getEndAt().toString(),
                                "teamIds", teamIds,
                                "songIds", songIds)));
        return new ScheduleEditService.EditResult(
                schedule, warnings.warningsFor(clubId, performanceId, schedule.getId(), actorUserId));
    }

    /** 문자열 대상 식별자 목록을 중복 없는 양의 정수 목록으로 변환한다. */
    private static List<Long> ids(List<String> raw, String field) {
        if (raw == null) {
            return List.of();
        }
        List<Long> result = new ArrayList<>();
        for (String item : raw) {
            result.add(ApiIds.positive(item, field));
        }
        if (new HashSet<>(result).size() != result.size()) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, field + "에 중복 값이 있습니다.");
        }
        return result;
    }
}
