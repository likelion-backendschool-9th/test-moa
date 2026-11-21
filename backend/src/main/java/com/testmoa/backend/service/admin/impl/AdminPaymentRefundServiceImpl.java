package com.testmoa.backend.service.admin.impl;

import com.testmoa.backend.dto.response.AdminPaymentRefundResponse;
import com.testmoa.backend.entity.Payment;
import com.testmoa.backend.entity.Subscription;
import com.testmoa.backend.entity.enums.PaymentProvider;
import com.testmoa.backend.global.client.pg.PaymentGateway;
import com.testmoa.backend.global.client.pg.PaymentGateways;
import com.testmoa.backend.global.exception.BusinessException;
import com.testmoa.backend.global.exception.ErrorCode;
import com.testmoa.backend.repository.PaymentRepository;
import com.testmoa.backend.repository.SubscriptionRepository;
import com.testmoa.backend.repository.UserRepository;
import com.testmoa.backend.service.admin.AdminPaymentRefundService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 운영자 결제 환불(#275). 승인과 같이 세 토막으로 나눈다.
 * ① 회원 행을 잠그고 결제를 REFUNDING으로 바꾼 뒤 커밋 ② 잠금 밖에서 PG 취소
 * ③ 회원 행을 다시 잠그고 결제를 REFUNDED로, 그 구독을 CANCELLED로 바꾸고 뒤에 이어 붙은 기간을 그만큼 앞으로 당김.
 * PG가 취소를 거절하면 결제를 REFUND_FAILED로 되돌리고 502를 준다. PG가 취소했는데 ③이 실패하면 REFUNDING으로 남기고 오류 로그를 남긴다.
 */
@Slf4j
@Service
public class AdminPaymentRefundServiceImpl implements AdminPaymentRefundService {

    private static final String REASON = "운영자 환불";

    private final UserRepository userRepository;
    private final PaymentRepository paymentRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final PaymentGateways gateways;
    private final TransactionTemplate transaction;
    private final Clock clock;

    @Autowired
    public AdminPaymentRefundServiceImpl(
            UserRepository userRepository,
            PaymentRepository paymentRepository,
            SubscriptionRepository subscriptionRepository,
            PaymentGateways gateways,
            PlatformTransactionManager transactionManager
    ) {
        this(userRepository, paymentRepository, subscriptionRepository, gateways, transactionManager, Clock.systemDefaultZone());
    }

    /** 시계를 바꿔 끼우는 테스트용 */
    AdminPaymentRefundServiceImpl(
            UserRepository userRepository,
            PaymentRepository paymentRepository,
            SubscriptionRepository subscriptionRepository,
            PaymentGateways gateways,
            PlatformTransactionManager transactionManager,
            Clock clock
    ) {
        this.userRepository = userRepository;
        this.paymentRepository = paymentRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.gateways = gateways;
        this.transaction = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Override
    public AdminPaymentRefundResponse refund(Long adminId, Long paymentId) {
        Long userId = transaction.execute(status -> paymentRepository.findUserIdByPaymentId(paymentId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND)));

        // ① 검증하고 REFUNDING으로 바꾼다
        Refunding refunding = transaction.execute(status -> {
            userRepository.findByIdForUpdate(userId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            Payment payment = paymentRepository.findById(paymentId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
            if (!payment.isPgPayment()) {
                throw new BusinessException(ErrorCode.INVALID_INPUT, "카카오페이·토스페이로 결제한 건만 환불할 수 있어요");
            }
            if (!payment.isRefundable()) {
                throw new BusinessException(ErrorCode.PAYMENT_NOT_REFUNDABLE);
            }
            payment.startRefund();
            return new Refunding(payment.getProvider(), payment.getAmount(), payment.getPgTransactionId(),
                    payment.getSubscription().getId());
        });

        // ② 잠금 밖에서 PG 취소
        try {
            gateways.get(refunding.provider()).cancel(new PaymentGateway.CancelCommand(
                    "refund-" + paymentId + "-" + UUID.randomUUID(), refunding.amount(), refunding.pgTransactionId(), REASON));
        } catch (BusinessException e) {
            transaction.executeWithoutResult(status -> paymentRepository.findById(paymentId)
                    .ifPresent(Payment::failRefund));
            throw e;
        }

        // ③ 결제와 구독을 되돌린다
        try {
            return transaction.execute(status -> {
                userRepository.findByIdForUpdate(userId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND));
                Payment payment = paymentRepository.findById(paymentId)
                        .orElseThrow(() -> new BusinessException(ErrorCode.INTERNAL_ERROR));
                LocalDateTime now = LocalDateTime.now(clock);
                Subscription refunded = payment.getSubscription();
                payment.refund(adminId, now);
                refunded.cancel();
                pullLaterPeriods(userId, refunded, now);
                return new AdminPaymentRefundResponse(paymentId, payment.getStatus(), payment.getRefundedAt());
            });
        } catch (RuntimeException e) {
            log.error("PG가 취소한 환불을 저장하지 못함 paymentId={} provider={} pgTransactionId={}",
                    paymentId, refunding.provider(), refunding.pgTransactionId(), e);
            throw e;
        }
    }

    /**
     * 환불한 기간 뒤에 이어 붙은 기간을 쓰지 못한 길이만큼 앞으로 당긴다. 회원 행을 잠근 트랜잭션 안에서 부른다.
     * 이미 끝난 기간을 환불했으면 빈 곳이 없어 그대로다
     */
    private void pullLaterPeriods(Long userId, Subscription refunded, LocalDateTime now) {
        LocalDateTime unusedFrom = refunded.getStartAt().isAfter(now) ? refunded.getStartAt() : now;
        Duration unused = Duration.between(unusedFrom, refunded.getEndAt());
        if (unused.isNegative() || unused.isZero()) return;
        subscriptionRepository.findByUserIdAndStatusAndEndAtAfterOrderByStartAtAsc(userId, Subscription.Status.ACTIVE, now).stream()
                .filter(later -> !later.getId().equals(refunded.getId()) && !later.getStartAt().isBefore(refunded.getEndAt()))
                .forEach(later -> later.moveEarlier(unused));
    }

    private record Refunding(PaymentProvider provider, int amount,
                             String pgTransactionId, Long subscriptionId) {
    }
}
