package com.testmoa.backend.dto.request;

import jakarta.validation.constraints.Size;

/** 멈춘 결제 시도를 처리 완료로 바꾸는 요청(#274). 운영자가 PG 가맹점 화면에서 한 처리를 사유로 남긴다 */
public record AdminPaymentAttemptResolveRequest(
        /** 처리 사유(선택, 200자 이하). 비어 있으면 "PG에서 확인하고 처리함"을 기록한다 */
        @Size(max = 200, message = "사유는 200자 이하로 적어 주세요")
        String reason
) {}
