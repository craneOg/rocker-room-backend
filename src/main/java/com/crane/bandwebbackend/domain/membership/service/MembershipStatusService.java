package com.crane.bandwebbackend.domain.membership.service;

import com.crane.bandwebbackend.domain.club.entity.Club;
import com.crane.bandwebbackend.domain.club.entity.ClubStatus;
import com.crane.bandwebbackend.domain.membership.entity.JoinSource;
import com.crane.bandwebbackend.domain.membership.entity.MemberType;
import com.crane.bandwebbackend.domain.membership.entity.Membership;
import com.crane.bandwebbackend.domain.membership.entity.MembershipRole;
import com.crane.bandwebbackend.domain.membership.entity.MembershipStatus;
import com.crane.bandwebbackend.domain.membership.repository.MembershipRepository;
import com.crane.bandwebbackend.domain.participant.service.ParticipationLookup;
import com.crane.bandwebbackend.domain.performance.entity.PerformanceStatus;
import com.crane.bandwebbackend.global.audit.AuditRecorder;
import com.crane.bandwebbackend.global.error.BusinessException;
import com.crane.bandwebbackend.global.error.ErrorCode;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** API-160~163. 상태와 유형은 API-029의 프로필 PATCH와 분리한다. */
@Service
@Transactional
@RequiredArgsConstructor
public class MembershipStatusService {
    private final MembershipService membershipService;
    private final MembershipRepository repository;
    private final ParticipationLookup performanceMemberRepository;
    private final EntityManager entityManager;
    private final AuditRecorder auditRecorder;

    /** 소속 상태를 전환한다 */
    @Transactional
    public Membership transition(
            Long clubId, Long membershipId, Long actorUserId, MembershipStatus target, String reason) {
        // C-09: 관리자 권한과 임원 수 검사는 같은 club 행을 잠근 상태에서 한다.
        Club club = lockClub(clubId);
        membershipService.requireAdmin(clubId, actorUserId);
        requireActive(club);
        Membership member = membershipService.require(clubId, membershipId);
        // 활동·휴학·졸업 사이에서만 허용되는 상태 전이를 계산한다.
        boolean allowed = switch (target) {
            case ON_LEAVE, GRADUATED ->
                member.getStatus() == MembershipStatus.ACTIVE
                        || (target == MembershipStatus.GRADUATED && member.getStatus() == MembershipStatus.ON_LEAVE)
                        || (target == MembershipStatus.ON_LEAVE && member.getStatus() == MembershipStatus.GRADUATED);
            case ACTIVE ->
                member.getStatus() == MembershipStatus.ON_LEAVE || member.getStatus() == MembershipStatus.GRADUATED;
            default -> false;
        };
        if (!allowed) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "INVALID_MEMBERSHIP_STATUS", "허용되지 않은 소속 상태 전이입니다.");
        }
        // 마지막 관리자를 졸업 처리해 관리자가 사라지는 상황을 방지한다.
        if (target == MembershipStatus.GRADUATED && member.getRole() == MembershipRole.CLUB_ADMIN) {
            boolean otherAdmin = repository.existsByClub_IdAndIdNotAndRoleAndStatusIn(
                    clubId,
                    member.getId(),
                    MembershipRole.CLUB_ADMIN,
                    List.of(MembershipStatus.ACTIVE, MembershipStatus.ON_LEAVE));
            if (!otherAdmin) {
                throw new BusinessException(ErrorCode.RULE_VIOLATION, "LAST_ADMIN", "마지막 임원은 졸업 처리할 수 없습니다.");
            }
        }
        // 변경 전후 값을 감사 로그에 남기기 위해 이전 상태를 보존한다.
        MembershipStatus previous = member.getStatus();
        member.transitionTo(target, LocalDateTime.now(ZoneOffset.UTC));
        audit(
                clubId,
                actorUserId,
                "MEMBERSHIP_STATUS_CHANGED",
                member,
                reason,
                Map.of("from", previous.toString(), "to", target.toString()));
        return member;
    }

    /** API-031: 임원 역할을 부여하거나 해제한다. 동아리 행을 먼저 잠가 마지막 임원 계산을 직렬화한다 */
    @Transactional
    public Membership changeRole(
            Long clubId, Long membershipId, Long actorUserId, MembershipRole target, String reason) {
        String note = reason == null ? null : reason.strip();
        if (target == null || (note != null && (note.isEmpty() || note.length() > 500))) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "role 또는 reason이 유효하지 않습니다.");
        }
        Club club = lockClub(clubId);
        membershipService.requireAdmin(clubId, actorUserId);
        requireActive(club);
        Membership member = membershipService.require(clubId, membershipId);
        MembershipRole previous = member.getRole();
        if (previous == target) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "RELATION_CONFLICT", "이미 같은 역할입니다.");
        }
        if (target == MembershipRole.CLUB_ADMIN) {
            // 엔티티 changeRole 예외 전에 정회원 활동·휴학 조건을 422로 막는다
            if (member.getMemberType() != MemberType.REGULAR
                    || (member.getStatus() != MembershipStatus.ACTIVE
                            && member.getStatus() != MembershipStatus.ON_LEAVE)) {
                throw new BusinessException(
                        ErrorCode.RULE_VIOLATION, "ADMIN_TARGET_NOT_ELIGIBLE", "활동·휴학 중인 정회원만 임원이 될 수 있습니다.");
            }
        } else if (!repository.existsByClub_IdAndIdNotAndRoleAndStatusIn(
                clubId,
                member.getId(),
                MembershipRole.CLUB_ADMIN,
                List.of(MembershipStatus.ACTIVE, MembershipStatus.ON_LEAVE))) {
            throw new BusinessException(ErrorCode.RULE_VIOLATION, "LAST_ADMIN", "마지막 임원은 해제할 수 없습니다.");
        }
        member.changeRole(target);
        audit(
                clubId,
                actorUserId,
                target == MembershipRole.CLUB_ADMIN ? "ADMIN_GRANTED" : "ADMIN_REVOKED",
                member,
                note,
                Map.of("from", previous.toString(), "to", target.toString()));
        return member;
    }

    /**
     * API-121 긴급 관리자 교체의 소속 변경. 호출자가 동아리 행 잠금을 먼저 잡는다. 동아리 상태는 검사하지 않는다.
     * overrideActiveAdmin이면 활동 임원이 있어도 진행한다(운영자 우회).
     */
    public AdminReplacement replaceAdmins(Long clubId, Long successorMembershipId, boolean overrideActiveAdmin) {
        if (!overrideActiveAdmin
                && repository.existsByClub_IdAndRoleAndStatusIn(
                        clubId, MembershipRole.CLUB_ADMIN, List.of(MembershipStatus.ACTIVE))) {
            throw new BusinessException(
                    ErrorCode.RULE_VIOLATION, "OTHER_ACTIVE_ADMIN_EXISTS", "활동 중인 동아리 임원이 있어 교체할 수 없습니다.");
        }
        Membership successor = repository
                .findByIdAndClub_Id(successorMembershipId, clubId)
                .filter(m -> m.getStatus() == MembershipStatus.ACTIVE
                        && m.getMemberType() == MemberType.REGULAR
                        && m.getRole() != MembershipRole.CLUB_ADMIN)
                .orElseThrow(() -> new BusinessException(
                        ErrorCode.RULE_VIOLATION, "SUCCESSOR_NOT_ELIGIBLE", "동아리 임원 후임으로 지정할 수 없습니다."));
        successor.changeRole(MembershipRole.CLUB_ADMIN);
        // ponytail: 소속 전체를 읽어 거른다. 동아리 규모가 커지면 역할 조건 조회를 저장소에 추가한다
        List<Long> revoked = new ArrayList<>();
        for (Membership m : repository.findByClub_Id(clubId)) {
            if (m.getRole() == MembershipRole.CLUB_ADMIN && !m.getId().equals(successor.getId())) {
                m.changeRole(MembershipRole.MEMBER);
                revoked.add(m.getId());
            }
        }
        return new AdminReplacement(successor, revoked);
    }

    /** 후임과 해제된 기존 임원 소속 ID. 감사 detail의 ID는 기존 관례대로 숫자로 둔다 */
    public record AdminReplacement(Membership successor, List<Long> revokedMembershipIds) {}

    /** 소속 유형을 변경한다 */
    @Transactional
    public Membership changeType(Long clubId, Long membershipId, Long actorUserId, MemberType target, String reason) {
        // 동아리를 잠근 뒤 관리자 권한과 대상 소속을 조회한다.
        Club club = lockClub(clubId);
        membershipService.requireAdmin(clubId, actorUserId);
        requireActive(club);
        Membership member = membershipService.require(clubId, membershipId);
        if (target == null) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "memberType이 필요합니다.");
        }
        if (!EnumSet.of(MembershipStatus.ACTIVE, MembershipStatus.ON_LEAVE, MembershipStatus.GRADUATED)
                        .contains(member.getStatus())
                || target == member.getMemberType()) {
            throw new BusinessException(
                    ErrorCode.STATE_CONFLICT,
                    target == member.getMemberType() ? "SAME_MEMBER_TYPE" : "INVALID_MEMBERSHIP_STATUS",
                    "변경할 수 없는 멤버 유형입니다.");
        }
        // 객원 전환은 관리자·진행 공연·가입 경로 제약을 추가로 검사한다.
        if (target == MemberType.GUEST) {
            if (member.getRole() == MembershipRole.CLUB_ADMIN) {
                throw new BusinessException(ErrorCode.RULE_VIOLATION, "ADMIN_CANNOT_BE_GUEST", "임원은 객원이 될 수 없습니다.");
            }
            boolean connected = performanceMemberRepository.membersOfMembership(membershipId).stream()
                    .anyMatch(pm -> EnumSet.of(
                                    PerformanceStatus.DRAFT, PerformanceStatus.ACTIVE, PerformanceStatus.LOCKED)
                            .contains(pm.getPerformance().getStatus()));
            if (connected) {
                throw new BusinessException(ErrorCode.RULE_VIOLATION, "PERFORMANCE_LINKED", "진행 중 공연 연결이 있습니다.");
            }
            if (member.getJoinSource() != JoinSource.ADMIN_ADDED) {
                throw new BusinessException(ErrorCode.RULE_VIOLATION, "NOT_DIRECTLY_ADDED", "직접 추가된 소속만 객원이 될 수 있습니다.");
            }
        }
        // 유형을 변경하고 이전·이후 값을 감사 기록으로 남긴다.
        MemberType previous = member.getMemberType();
        member.changeMemberType(target);
        audit(
                clubId,
                actorUserId,
                "MEMBER_TYPE_CHANGED",
                member,
                reason,
                Map.of("from", previous.toString(), "to", target.toString()));
        return member;
    }

    /** 소속 표시 이름을 수정한다 */
    @Transactional
    public Membership updateDisplayName(Long clubId, Long membershipId, Long actorUserId, String displayName) {
        // 동아리 상태를 잠근 뒤 대상 소속과 요청자의 본인 여부를 확인한다.
        Club club = lockClub(clubId);
        // G-05: 요청자 소속이 없으면 404, 활동·휴학·졸업이 아니면 403
        membershipService.requireMember(clubId, actorUserId);
        Membership member = membershipService.require(clubId, membershipId);
        if (!member.getUser().getId().equals(actorUserId)) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "본인의 표시 이름만 바꿀 수 있습니다.");
        }
        requireActive(club);
        if (displayName != null && (displayName.isBlank() || displayName.length() > 50)) {
            throw new BusinessException(ErrorCode.VALIDATION_ERROR, "표시 이름은 1~50자여야 합니다.");
        }
        // null은 사용자 기본 이름 사용을 의미하며 엔티티가 공백 정규화를 담당한다.
        member.changeDisplayName(displayName);
        return member;
    }

    /** 최소 관리자 수를 안전하게 검사하도록 동아리 행을 잠근다. */
    private Club lockClub(Long clubId) {
        Club club = entityManager.find(Club.class, clubId, LockModeType.PESSIMISTIC_WRITE);
        if (club == null) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "동아리를 찾을 수 없습니다.");
        }
        return club;
    }

    /** G-08: 권한 검사를 통과한 뒤에 비활성 동아리를 거절한다. */
    private void requireActive(Club club) {
        if (club.getStatus() != ClubStatus.ACTIVE) {
            throw new BusinessException(ErrorCode.STATE_CONFLICT, "CLUB_INACTIVE", "비활성 동아리에서는 변경할 수 없습니다.");
        }
    }

    /** 소속 상태 또는 유형 변경 내역을 감사 로그로 남긴다. */
    private void audit(
            Long clubId,
            Long actorUserId,
            String action,
            Membership member,
            String reason,
            Map<String, Object> detail) {
        auditRecorder.record(clubId, actorUserId, action, "MEMBERSHIP", member.getId(), reason, detail);
    }
}
