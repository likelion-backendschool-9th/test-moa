package com.testmoa.backend.entity;

import com.testmoa.backend.entity.enums.PaymentProvider;
import com.testmoa.backend.global.exception.BusinessException;
import com.testmoa.backend.global.exception.ErrorCode;
import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.LocalDateTime;

/**
 * 결제 대행사(PG)로 하는 현금 결제 시도 한 번. 결제 준비에서 만들고, 승인이 끝나면 결제·구독이 따로 저장된다.
 * 금액은 준비할 때 서버가 정한 값이다. 승인할 때는 이 값만 쓴다.
 */
@Entity
@Table(name = "payment_attempts")
@Getter
@ToString
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PaymentAttempt {
    /** 이 시간이 지난 PENDING 시도는 승인할 수 없다. 토스는 결제 요청 뒤 10분 안에 승인해야 한다 */
    public static final java.time.Duration VALID_FOR = java.time.Duration.ofMinutes(10);

    public enum Status {
        PENDING,    // 결제 준비를 마치고 결제창 결과를 기다림
        APPROVING,  // 승인 요청을 받아 PG 승인을 부르는 중(또는 PG 승인 뒤 저장이 실패해 멈춤)
        APPROVED,   // 승인하고 결제·구독까지 저장함
        FAILED,     // PG가 승인을 거절함
        CANCELED,   // PG가 승인했지만 저장이 실패해 PG 승인을 취소함(#274)
        NEEDS_REVIEW, // PG가 승인했고 저장도 취소도 실패해 운영자가 봐야 함(#274)
        RESOLVED    // 운영자가 PG에서 확인하고 처리를 마침. 처리한 운영자와 사유가 남는다(#274, PR #277 리뷰)
    }

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ToString.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(nullable = false)
    private User user;

    @ToString.Exclude
    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(nullable = false)
    private Plan plan;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private PaymentProvider provider;

    // 우리가 만든 주문번호. PG에 그대로 넘기고 돌아올 때 이 값으로 시도를 찾는다
    @Column(nullable = false, unique = true, length = 64)
    private String orderId;

    // 서버가 정한 현금 금액
    @Column(nullable = false)
    private Integer amount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    private Status status;

    // 카카오페이는 준비 때 받은 tid, 토스는 승인 때 쓴 paymentKey
    @Column(length = 200)
    private String pgTransactionId;

    // 멈춘 시도를 처리 완료로 바꾼 운영자의 회원 id와 사유(#276과 같은 방식)
    private Long resolvedBy;

    @Column(length = 200)
    private String resolveReason;

    @CreationTimestamp
    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @UpdateTimestamp
    @Column(nullable = false)
    private LocalDateTime updatedAt;

    @Builder
    public PaymentAttempt(User user, Plan plan, PaymentProvider provider, String orderId, Integer amount, String pgTransactionId) {
        this.user = user;
        this.plan = plan;
        this.provider = provider;
        this.orderId = orderId;
        this.amount = amount;
        this.pgTransactionId = pgTransactionId;
        this.status = Status.PENDING;
    }

    /** 승인할 수 있는 시도인지. 아니면 409를 던진다(이미 처리했거나 만료됨) */
    public void requireApprovable(LocalDateTime now) {
        if (status != Status.PENDING || createdAt.plus(VALID_FOR).isBefore(now)) {
            throw new BusinessException(ErrorCode.PAYMENT_NOT_APPROVABLE);
        }
    }

    /** 승인을 시작한다. 이 상태로 바뀐 시도는 다른 요청이 다시 승인하지 못한다 */
    public void startApproving() {
        this.status = Status.APPROVING;
    }

    /** PG 승인이 끝나고 결제·구독을 저장했다 */
    public void approve(String pgTransactionId) {
        this.status = Status.APPROVED;
        this.pgTransactionId = pgTransactionId;
    }

    /** PG가 승인을 거절했다 */
    public void fail() {
        this.status = Status.FAILED;
    }

    /** PG가 승인한 뒤 저장이 실패해서 PG 승인을 취소했다. 취소한 시도는 다시 승인할 수 없다 */
    public void cancel(String pgTransactionId) {
        this.status = Status.CANCELED;
        this.pgTransactionId = pgTransactionId;
    }

    /** PG가 승인했는데 저장도 취소도 실패했다. 운영자가 PG 거래 식별자로 직접 처리하도록 식별자를 남긴다 */
    public void needsReview(String pgTransactionId) {
        this.status = Status.NEEDS_REVIEW;
        this.pgTransactionId = pgTransactionId;
    }

    /** 운영자가 볼 시도인지. NEEDS_REVIEW이거나 기준 시각보다 오래 APPROVING이다(조회 목록과 같은 기준) */
    public boolean isStuck(LocalDateTime threshold) {
        return status == Status.NEEDS_REVIEW || (status == Status.APPROVING && updatedAt.isBefore(threshold));
    }

    /** 운영자가 PG에서 확인하고 처리를 마쳤다. 처리한 운영자와 사유를 남긴다 */
    public void resolve(Long adminId, String reason) {
        this.status = Status.RESOLVED;
        this.resolvedBy = adminId;
        this.resolveReason = reason;
    }
}
