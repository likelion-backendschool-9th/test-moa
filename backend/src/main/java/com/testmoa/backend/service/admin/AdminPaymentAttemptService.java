package com.testmoa.backend.service.admin;

import com.testmoa.backend.dto.response.AdminPaymentAttemptResponse;

import java.util.List;

/** 운영자가 PG 승인 뒤 끝나지 않은 결제 시도를 조회하는 서비스(#274) */
public interface AdminPaymentAttemptService {
    /** 기준 시간보다 오래 승인 중이거나 취소까지 실패한 시도를 최근 것부터 돌려준다 */
    List<AdminPaymentAttemptResponse> findStuck();

    /**
     * 조회 목록에 나오는 시도(NEEDS_REVIEW, 오래된 APPROVING)를 RESOLVED로 바꾸고 처리한 운영자와 사유를 남긴다.
     * PG는 부르지 않는다. 대상이 아니면 409, 없으면 404
     */
    AdminPaymentAttemptResponse resolve(Long adminId, Long attemptId, String reason);
}
