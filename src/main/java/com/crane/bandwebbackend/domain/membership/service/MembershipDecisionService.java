package com.crane.bandwebbackend.domain.membership.service;

import com.crane.bandwebbackend.domain.club.entity.Club;
import com.crane.bandwebbackend.domain.club.entity.ClubStatus;
import com.crane.bandwebbackend.domain.membership.entity.Membership;
import com.crane.bandwebbackend.domain.membership.entity.MembershipStatus;
import com.crane.bandwebbackend.domain.participant.service.ParticipationLookup;
import com.crane.bandwebbackend.domain.performance.entity.PerformancePreset;
import com.crane.bandwebbackend.domain.performance.entity.PerformanceStatus;
import com.crane.bandwebbackend.domain.performance.service.PerformanceService;
import com.crane.bandwebbackend.domain.user.entity.UserStatus;
import com.crane.bandwebbackend.global.audit.AuditRecorder;
import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** API-024~027: 가입·초대 결정은 소속 상태와 감사 기록을 함께 저장한다. */
@Service
@Transactional
@RequiredArgsConstructor
public class MembershipDecisionService {
    private final MembershipService members;
    private final PerformanceService performances;
    private final ParticipationLookup participants;
    private final EntityManager entityManager;
    private final AuditRecorder auditRecorder;

    /** 소속 신청을 승인하거나 거절한다 */
    @Transactional
    public Membership decide(
            Long clubId,
            Long membershipId,
            Long actorUserId,
            MembershipStatus expectedSource,
            MembershipStatus target,
            String reason) {
        // 취소·승인 직렬화(§0.4): 동아리 행을 먼저 잠근다.
        entityManager.find(Club.class, clubId, LockModeType.PESSIMISTIC_WRITE);
        // 권한을 상태보다 먼저 검사한다. 승인·거절은 임원만, 초대 수락·거절은 본인만 한다.
        boolean invitation = expectedSource == MembershipStatus.INVITED;
        if (!invitation) {
            members.requireAdmin(clubId, actorUserId);
        }
        Membership member = members.require(clubId, membershipId);
        if (invitation && !member.getUser().getId().equals(actorUserId)) {
            // 소속이 없는 사용자에게는 대상이 없을 때와 같은 404를 준다
            if (!members.exists(clubId, actorUserId)) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "소속을 찾을 수 없습니다.");
            }
            throw new BusinessException(
                    ErrorCode.FORBIDDEN,
                    target == MembershipStatus.ACTIVE ? "초대받은 본인만 수락할 수 있습니다." : "초대받은 본인만 거절할 수 있습니다.");
        }
        if (member.getStatus() != expectedSource) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "INVALID_STATE", "처리할 수 없는 소속 상태입니다.");
        }
        if (member.getClub().getStatus() != ClubStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "CLUB_INACTIVE", "비활성 동아리에서는 처리할 수 없습니다.");
        }
        if (invitation
                && target == MembershipStatus.ACTIVE
                && !LocalDateTime.now(ZoneOffset.UTC).isBefore(members.invitationExpiresAt(member))) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "INVITATION_EXPIRED", "초대가 만료되었습니다.");
        }
        // 원본 상태와 목표 상태의 허용 조합을 최종 확인한다.
        boolean allowed = (member.getStatus() == MembershipStatus.PENDING
                        && (target == MembershipStatus.ACTIVE || target == MembershipStatus.REJECTED))
                || (member.getStatus() == MembershipStatus.INVITED
                        && (target == MembershipStatus.ACTIVE || target == MembershipStatus.DECLINED));
        if (!allowed) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "INVALID_STATE", "처리할 수 없는 소속 상태입니다.");
        }
        // #55: 탈퇴한 사용자의 소속은 ACTIVE로 만들지 않는다(가입 신청·초대 시점 확인을 지나 남은 PENDING·INVITED 방어)
        if (target == MembershipStatus.ACTIVE && member.getUser().getStatus() != UserStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "활성 사용자를 찾을 수 없습니다.");
        }
        // 상태를 전이하고 감사 로그용 이전 상태와 현재 시각을 보존한다.
        MembershipStatus before = member.getStatus();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        member.transitionTo(target, now);
        // C-14: 신규 승인자는 BAND 프리셋으로 만든 DRAFT·ACTIVE 공연에 자동 편입한다.
        // 동아리 유형이 아니라 공연 프리셋으로 판단해 clubType 변경이 기존 공연에 영향을 주지 않게 한다(API-016).
        if (before == MembershipStatus.PENDING && target == MembershipStatus.ACTIVE) {
            performances.list(clubId, actorUserId).stream()
                    .filter(performance -> performance.getPreset() == PerformancePreset.BAND)
                    .filter(performance -> performance.getStatus() == PerformanceStatus.DRAFT
                            || performance.getStatus() == PerformanceStatus.ACTIVE)
                    .forEach(performance -> participants.ensureAdminParticipation(performance, member, now));
        }
        // 목표 상태를 도메인 감사 이벤트 이름으로 변환해 변경 내역을 기록한다.
        String action = switch (target) {
            case ACTIVE -> before == MembershipStatus.PENDING ? "MEMBERSHIP_APPROVED" : "INVITATION_ACCEPTED";
            case REJECTED -> "MEMBERSHIP_REJECTED";
            case DECLINED -> "INVITATION_DECLINED";
            default -> throw new IllegalStateException("지원하지 않는 소속 결정입니다.");
        };
        auditRecorder.record(
                clubId,
                actorUserId,
                action,
                "MEMBERSHIP",
                membershipId,
                reason,
                Map.of("from", before.toString(), "to", target.toString()));
        return member;
    }
}
