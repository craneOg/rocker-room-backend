package com.crane.bandwebbackend.domain.team.dto;

import com.crane.bandwebbackend.domain.song.dto.SongResponse;
import com.crane.bandwebbackend.domain.team.entity.TeamStatus;
import com.crane.bandwebbackend.global.response.PageResponse;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.util.Map;
import lombok.Builder;
import lombok.Getter;

public final class TeamResults {

    private TeamResults() {}

    // API-086: {team, song}
    @Getter
    @Builder
    public static class CreatedFromSong {

        private final TeamResponse team;
        private final SongResponse song;
    }

    // API-061: statusCounts는 A에게만(필터와 무관하게 공연 전체 기준)
    @Getter
    @Builder
    public static class ListResult {

        @JsonUnwrapped
        private final PageResponse<TeamResponse> page;

        private final Map<TeamStatus, Integer> statusCounts;
    }

    // API-154
    @Getter
    @Builder
    public static class DefaultName {

        private final String name;
    }
}
