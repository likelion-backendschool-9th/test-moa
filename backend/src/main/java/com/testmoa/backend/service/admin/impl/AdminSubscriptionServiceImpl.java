package com.testmoa.backend.service.admin.impl;

import com.testmoa.backend.dto.request.AdminSubscriptionGrantRequest;
import com.testmoa.backend.dto.response.AdminSubscriptionResponse;
import com.testmoa.backend.entity.Plan;
import com.testmoa.backend.entity.Subscription;
import com.testmoa.backend.entity.User;
import com.testmoa.backend.global.exception.BusinessException;
import com.testmoa.backend.global.exception.ErrorCode;
import com.testmoa.backend.global.security.Role;
import com.testmoa.backend.repository.PlanRepository;
import com.testmoa.backend.repository.SubscriptionRepository;
import com.testmoa.backend.repository.UserRepository;
import com.testmoa.backend.service.SubscriptionService;
import com.testmoa.backend.service.admin.AdminSubscriptionService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.List;

/**
 * 운영자 구독 부여·해제(#204). 결제(payments)와 크레딧은 건드리지 않고 구독 기간(subscriptions)만 만들거나 취소한다.
 * 같은 회원의 동시 부여·해제는 회원 행을 잠가 한 줄로 처리한다.
 */
@Service
@Transactional(readOnly = true)
public class AdminSubscriptionServiceImpl implements AdminSubscriptionService {

    static final String DEFAULT_GRANT_REASON = "시연용 부여";
    static final String DEFAULT_REVOKE_REASON = "시연용 해제";
    private static final int REASON_MAX = 200;
    private static final String REASON_TOO_LONG = "사유는 200자 이하로 적어 주세요";

    private final UserRepository userRepository;
    private final PlanRepository planRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final SubscriptionService subscriptionService;

    public AdminSubscriptionServiceImpl(
            UserRepository userRepository,
            PlanRepository planRepository,
            SubscriptionRepository subscriptionRepository,
            SubscriptionService subscriptionService
    ) {
        this.userRepository = userRepository;
        this.planRepository = planRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.subscriptionService = subscriptionService;
    }

    @Override
    public AdminSubscriptionResponse find(String email) {
        return responseOf(requireByEmail(email));
    }

    @Override
    @Transactional
    public AdminSubscriptionResponse grant(Long adminId, AdminSubscriptionGrantRequest request) {
        User user = requireByEmailForUpdate(request.email());
        if (user.getRole() == Role.ADMIN) {
            throw new BusinessException(ErrorCode.FORBIDDEN, "운영자 계정은 구독 대상이 아니에요");
        }
        Plan plan = planRepository.findCurrentPlans().stream()
                .filter(current -> current.getId().equals(request.planId()))
                .findFirst()
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));

        // 이용 시작은 결제(#71)와 같은 규칙이다: max(지금, 끝나지 않은 ACTIVE 기간 중 가장 늦은 end_at)
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime startAt = unfinished(user, now).stream()
                .map(Subscription::getEndAt)
                .max(LocalDateTime::compareTo)
                .orElse(now);
        subscriptionRepository.save(Subscription.builder()
                .user(user).plan(plan).startAt(startAt).endAt(startAt.plusDays(plan.getPeriodDays()))
                .grantedBy(adminId).grantReason(reasonOr(request.reason(), DEFAULT_GRANT_REASON)).build());
        return responseOf(user);
    }

    @Override
    @Transactional
    public AdminSubscriptionResponse revoke(Long adminId, String email, String reason) {
        // 부여 요청의 @Size(max = 200)와 같은 규칙이다. 해제는 쿼리 값으로 받아 여기서 본다
        if (reason != null && reason.trim().length() > REASON_MAX) {
            throw new BusinessException(ErrorCode.INVALID_INPUT, REASON_TOO_LONG, Map.of("reason", REASON_TOO_LONG));
        }
        String recorded = reasonOr(reason, DEFAULT_REVOKE_REASON);
        User user = requireByEmailForUpdate(email);
        if (user.getRole() != Role.ADMIN) {
            unfinished(user, LocalDateTime.now()).forEach(subscription -> subscription.revoke(adminId, recorded));
        }
        return responseOf(user);
    }

    private static String reasonOr(String reason, String fallback) {
        return reason == null || reason.isBlank() ? fallback : reason.trim();
    }

    private AdminSubscriptionResponse responseOf(User user) {
        return AdminSubscriptionResponse.of(user, subscriptionService.getStatus(user.getId()));
    }

    private List<Subscription> unfinished(User user, LocalDateTime now) {
        return subscriptionRepository.findByUserIdAndStatusAndEndAtAfterOrderByStartAtAsc(
                user.getId(), Subscription.Status.ACTIVE, now);
    }

    private User requireByEmail(String email) {
        return userRepository.findByEmail(normalize(email))
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    /** 찾은 회원의 행을 잠그고 다시 읽는다 */
    private User requireByEmailForUpdate(String email) {
        User found = requireByEmail(email);
        return userRepository.findByIdForUpdate(found.getId())
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
    }

    private String normalize(String email) {
        if (email == null || email.isBlank()) {
            throw new BusinessException(ErrorCode.INVALID_INPUT);
        }
        return email.trim();
    }
}
