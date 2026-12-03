package com.testmoa.backend.service.admin.impl;

import com.testmoa.backend.dto.response.AdminPaymentAttemptResponse;
import com.testmoa.backend.entity.PaymentAttempt;
import com.testmoa.backend.global.exception.BusinessException;
import com.testmoa.backend.global.exception.ErrorCode;
import com.testmoa.backend.repository.PaymentAttemptRepository;
import com.testmoa.backend.repository.UserRepository;
import com.testmoa.backend.service.admin.AdminPaymentAttemptService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

@Service
public class AdminPaymentAttemptServiceImpl implements AdminPaymentAttemptService {

    static final String DEFAULT_RESOLVE_REASON = "PG에서 확인하고 처리함";

    private final PaymentAttemptRepository paymentAttemptRepository;
    private final UserRepository userRepository;
    private final Duration stuckAfter;
    private final Clock clock = Clock.systemDefaultZone();

    /** @param stuckMinutes 승인 중으로 이만큼 지나면 멈춘 것으로 본다(payment.stuck-minutes, 시도 유효 시간 10분보다 길게) */
    public AdminPaymentAttemptServiceImpl(
            PaymentAttemptRepository paymentAttemptRepository,
            UserRepository userRepository,
            @Value("${payment.stuck-minutes:15}") long stuckMinutes
    ) {
        this.paymentAttemptRepository = paymentAttemptRepository;
        this.userRepository = userRepository;
        this.stuckAfter = Duration.ofMinutes(stuckMinutes);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AdminPaymentAttemptResponse> findStuck() {
        LocalDateTime threshold = LocalDateTime.now(clock).minus(stuckAfter);
        return paymentAttemptRepository.findStuck(threshold).stream()
                .map(AdminPaymentAttemptResponse::of)
                .toList();
    }

    @Override
    @Transactional
    public AdminPaymentAttemptResponse resolve(Long adminId, Long attemptId, String reason) {
        // 승인 ③과 같이 회원 행을 먼저 잠근 뒤 시도를 읽는다. 같은 시도를 동시에 처리해도 한쪽만 바뀐다
        Long userId = paymentAttemptRepository.findUserIdById(attemptId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        userRepository.findByIdForUpdate(userId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        PaymentAttempt attempt = paymentAttemptRepository.findById(attemptId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
        // 방금 APPROVING이 된 시도는 PG 승인 중일 수 있어 막는다
        if (!attempt.isStuck(LocalDateTime.now(clock).minus(stuckAfter))) {
            throw new BusinessException(ErrorCode.PAYMENT_ATTEMPT_NOT_RESOLVABLE);
        }
        attempt.resolve(adminId, reason == null || reason.isBlank() ? DEFAULT_RESOLVE_REASON : reason.trim());
        return AdminPaymentAttemptResponse.of(attempt);
    }
}
