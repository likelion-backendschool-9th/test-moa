# 백엔드 PG 승인 뒤 저장 실패 복구

시나리오 제목 끝의 태그가 확인 방법이다. `[테스트]`만 이 문서 시나리오와 백엔드 테스트가 1:1이고, `[직접]`은 사람이 PG 테스트 환경에서 확인한다. 테스트에서 PG 서버는 가짜 구현으로 바꿔 끼운다.

이슈: [#274](https://github.com/likelion-backendschool-9th/test-moa/issues/274). 요구·시나리오는 `#274-S…`부터 센다. 결제 승인의 세 토막과 시도 상태는 [pg-checkout.md](pg-checkout.md)(#249), 도메인 결정은 [README.md](README.md).

## 한눈에
- 끝나면: PG가 승인한 뒤 우리 쪽 결제·구독 저장이 실패해도 그 결제는 PG에서 취소되고 구독은 켜지지 않는다. 취소까지 실패한 건은 `NEEDS_REVIEW`로 남아 운영자가 조회하고, PG에서 처리한 뒤 처리 완료(`RESOLVED`)로 바꿀 수 있다.
- 선행: #249(PG 연동), #71(결제 실행), #204(회원 행 잠금).
- 이 이슈 범위 밖: 환불(#275), 처리자 기록(#276), 운영자 화면, 멈춘 시도를 주기적으로 다시 처리하는 스케줄러.

## 정한 것 (#274)
- **저장 실패 보상은 승인 ③의 `catch`에서 한다.** PG를 부르는 동안 회원 행을 잡지 않는 #249의 세 토막 설계는 바꾸지 않는다. 취소 호출도 잠금 밖에서 한다.
- **시도 상태를 둘 더한다.** `CANCELED`(PG 취소까지 마침)와 `NEEDS_REVIEW`(취소도 실패해 사람이 봐야 함). 이미 `APPROVING`에 멈춘 옛 시도는 바꾸지 않고 조회 대상에 포함한다. 새 값은 컬럼에 문자열로 들어가지만, `ddl-auto: update`는 기존 허용 값 제약(`payment_attempts_status_check`)을 고치지 않는다. 그대로면 `CANCELED`·`NEEDS_REVIEW` 저장이 제약에 막혀 보상이 실패하므로 아래 "DB 변경"의 SQL을 배포 전에 한 번 실행한다.
- **취소 호출은 `PaymentGateway`에 `cancel`을 더해 한다.** 카카오페이는 `tid`, 토스는 `paymentKey`(`Approved.pgTransactionId`)로 전액 취소한다. 구현은 `KakaoPayGateway`, `TossPaymentsGateway`이고 가짜 구현도 같이 고친다. 이 호출은 환불(#275)도 쓴다.
- **토스 취소는 멱등 키를 보내고, 이미 취소된 결제는 성공으로 본다.** `Idempotency-Key: cancel-<주문번호>`를 보내 재시도가 두 번 취소하지 않게 하고, `ALREADY_CANCELED_PAYMENT` 응답은 보상이 목표한 상태이므로 성공으로 처리한다. 토스는 `cancelAmount`를 보내지 않으면 전액 취소다.
- **취소에 성공하면 다시 결제하라고 알린다.** 시도를 `CANCELED`로 바꾸고 500 `PG_APPROVE_CANCELED`("결제를 저장하지 못해 결제를 취소했어요. 다시 결제해 주세요")를 준다. 원래 예외는 오류 로그에 남긴다. 서버 오류만 보면 회원이 돈이 빠져나갔다고 여겨 문의하거나 다시 결제할 수 있어서다(PR #277 리뷰).
- **취소가 실패해도 예외를 삼키지 않는다.** 시도를 `NEEDS_REVIEW`로 바꾸고 오류 로그에 시도 id·주문번호·provider를 남긴다. 사용자에게는 원래 오류(500)를 그대로 돌려준다.
- **취소 전에 저장이 정말 실패했는지 다시 본다.** ③의 커밋이 DB에 반영된 뒤 응답 전에 연결이 끊기면 예외가 나도 결제·구독은 저장돼 있다. 그래서 취소하기 전에 새 트랜잭션으로 시도를 다시 읽어, 이미 `APPROVED`면 취소하지 않고 오류 로그만 남긴 채 원래 예외를 돌려준다. 다시 읽지 못하면 저장되지 않은 것으로 보고 취소한다(PR #277 리뷰).
- **멈춘 시도 조회 API를 운영자에게 준다.** `GET /api/v1/admin/payment-attempts/stuck`가 기준 시간보다 오래된 `APPROVING`과 모든 `NEEDS_REVIEW`를 최신순으로 돌려준다. 기준 시간은 설정 `payment.stuck-minutes`(기본 15분, 시도 유효 시간 10분보다 길게). `/api/v1/admin/**`은 SecurityConfig가 ADMIN만 허용한다.
- **운영자가 처리를 마친 시도는 `RESOLVED`로 바꾼다(PR #277 리뷰).** 그대로 두면 PG에서 직접 취소한 뒤에도 조회 목록에 남아 처리한 건과 처리할 건이 섞인다. `POST /api/v1/admin/payment-attempts/{attemptId}/resolve`가 조회 목록에 나오는 시도(`NEEDS_REVIEW`, 기준 시간보다 오래된 `APPROVING`)만 바꾸고, 그 밖은 409 `PAYMENT_ATTEMPT_NOT_RESOLVABLE`이다. 처리한 운영자와 사유는 #276과 같은 방식으로 `resolved_by`·`resolve_reason`에 남긴다. 사유는 본문 `reason`(선택, 200자 이하, 본문 없이도 된다)이고 없거나 비어 있으면 "PG에서 확인하고 처리함"이다. 이 호출은 PG를 부르지 않는다. 승인 ③처럼 회원 행을 잠근 뒤 시도를 읽어 같은 시도를 동시에 처리해도 한쪽만 바뀐다.
- **보상 중 중복 승인은 막힌다.** 시도가 `APPROVING`인 동안 같은 시도의 둘째 승인은 이미 막혀 있다(#249). 보상이 끝나 `CANCELED`가 되면 그 시도는 다시 승인할 수 없다.

(고침 #274: #249-S12의 "자동 취소는 하지 않는다"를 바꾼다. 저장 실패 때 PG 취소를 시도하고 결과를 시도 상태로 남긴다.)

## DB 변경
`payment_attempts.status`의 허용 값에 `CANCELED`, `NEEDS_REVIEW`, `RESOLVED`를 더한다. `resolved_by`·`resolve_reason` 컬럼은 `ddl-auto: update`가 더한다. `RESOLVED`는 #281 PR(#294)에서 더했으므로, 그 전에 이 SQL을 실행했다면 #294를 배포하기 전에 한 번 더 실행한다(몇 번 실행해도 같다). 테이블이 이미 있는 DB(테스트 서버, 로컬 `docker compose`)에서 배포 전에 한 번 실행한다. 비어 있는 새 DB(CI)는 Hibernate가 새 값까지 넣어 만든다.

```sql
alter table payment_attempts drop constraint if exists payment_attempts_status_check;
alter table payment_attempts add constraint payment_attempts_status_check
  check (status in ('PENDING','APPROVING','APPROVED','FAILED','CANCELED','NEEDS_REVIEW','RESOLVED'));
```

실행하지 않으면 PG 취소는 나가는데 시도 상태 저장이 제약에 막혀 시도가 `APPROVING`으로 남고, 15분 뒤 운영자 목록에 취소가 안 된 건처럼 보인다.

## API

| 메서드 | 경로 | 설명 |
| --- | --- | --- |
| `GET` | `/api/v1/admin/payment-attempts/stuck` | 오래 멈춘 `APPROVING`·`NEEDS_REVIEW` 시도 목록. 운영자만 |
| `POST` | `/api/v1/admin/payment-attempts/{attemptId}/resolve` | 멈춘 시도를 처리 완료(`RESOLVED`)로 바꿈. 본문 `{ "reason": "…" }`(선택). 운영자만 |

응답 항목: `attemptId`, `orderId`, `provider`, `amount`, `status`, `userEmail`(운영자가 회원을 찾는 용도), `pgTransactionId`(운영자가 PG에서 직접 취소할 때 쓰는 거래 식별자), `createdAt`, `updatedAt`(오프셋 포함, [server-time.md](../../server-time.md)). 목록은 짧아서 페이지를 나누지 않는다. 처리 완료 응답도 같은 모양이고 `status`가 `RESOLVED`다. 없는 시도는 404, 201자 이상 사유는 400.

## 시나리오

#274-S1 승인 뒤 저장이 실패하면 PG 취소를 부르고 구독은 켜지지 않는다 [테스트]
- Given `PENDING` 시도 하나, 가짜 PG가 승인을 돌려주고 결제·구독 저장에서 예외가 난다
- When  `POST /api/v1/my/subscription/checkout/approve`
- Then  500 `PG_APPROVE_CANCELED`이고, 가짜 PG의 취소가 그 거래 식별자로 한 번 불렸다
- Then  시도는 `CANCELED`이고 결제·구독 행도 크레딧 장부 변화도 없다

#274-S2 취소도 실패하면 `NEEDS_REVIEW`로 남고 로그가 남는다 [테스트]
- Given 승인 성공, 저장 실패, 가짜 PG의 취소도 실패
- Then  원래 오류(500)이고 시도는 `NEEDS_REVIEW`다
- Then  오류 로그에 시도 id·주문번호·provider가 남는다

#274-S3 정상 결제는 바뀌지 않는다 [테스트]
- Given 승인과 저장이 모두 성공한다
- Then  결제·구독이 만들어지고 시도는 `APPROVED`이며 취소는 불리지 않는다. 기존 `PgPaymentTest`의 #249 시나리오가 그대로 통과한다

#274-S4 PG가 승인을 거절한 시도는 취소하지 않는다 [테스트]
- Given 가짜 PG가 승인을 거절한다
- Then  시도는 `FAILED`이고 취소는 불리지 않는다(#249-S7)

#274-S5 `CANCELED`가 된 시도는 다시 승인할 수 없다 [테스트]
- Given 보상으로 `CANCELED`가 된 시도
- When  같은 `orderId`로 다시 승인한다
- Then  409 `PAYMENT_NOT_APPROVABLE`이고 PG를 부르지 않는다

#274-S6 운영자가 오래 멈춘 시도만 조회한다 [테스트]
- Given 기준 시간보다 오래된 `APPROVING` 시도, `NEEDS_REVIEW` 시도, 최근 `APPROVING` 시도, `APPROVED` 시도
- When  운영자가 `GET /api/v1/admin/payment-attempts/stuck`
- Then  앞의 둘만 최신순으로 나오고 최근 `APPROVING`과 `APPROVED`는 나오지 않는다
- When  일반 회원 토큰
- Then  403. 토큰이 없으면 401이다

#274-S7 카카오페이·토스 취소 요청이 각 PG 규격으로 나간다 [테스트]
- Given 각 PG의 HTTP 가짜 서버
- Then  카카오페이는 `tid`와 취소 금액을, 토스는 `paymentKey`와 취소 사유를 보내고, 각 헤더(`Authorization`)가 맞다
- Then  카카오페이는 응답 `status`가 `CANCEL_PAYMENT`일 때만, 토스는 `CANCELED`일 때만 성공이다. 토스는 이미 취소된 결제(`ALREADY_CANCELED_PAYMENT`)를 성공으로 보고, 카카오페이는 이미 취소된 결제를 다시 취소하면 400(-710)이라 실패로 본다
- When  PG가 취소를 거절하거나 연결이 안 된다
- Then  취소 호출이 오류로 끝나 보상 쪽이 `NEEDS_REVIEW`로 처리한다

#274-S8 PG 테스트 환경에서 저장 실패 때 실제로 취소된다 [직접]
- Given 로컬 `docker compose`(`AUTH_MODE=backend`), 개발용 키, 위 "DB 변경"의 SQL을 실행한 DB, 결제 저장이 실패하도록 일시적으로 조작한 서버(예: `payments`에 일시적으로 실패하는 제약)
- Then  각 PG에서 결제창 승인 뒤 오류 응답이 오고, PG 테스트 결제 내역이 취소로 보이며, `payment_attempts`가 `CANCELED`이고 구독이 없다
- 조작을 되돌린 뒤 정상 결제가 그대로 되는 것도 확인한다
- 확인함(2026-11-21, 로컬 `docker compose`, 개발용 키): `payments`에 일시적으로 실패하는 제약을 걸고 카카오페이 두 번, 토스 한 번 결제했다. 세 시도 모두 승인 뒤 저장이 실패했고 `CANCELED`가 되었으며(PG 취소가 성공해야 이 값이 된다), 결제·구독 행은 생기지 않았다. 오류 로그에는 시도 id·provider·주문번호가 남았다. 조작은 되돌렸다

#274-S9 저장이 실제로 커밋됐는데 응답 전에 오류가 나면 취소하지 않는다 [테스트]
- Given 가짜 PG가 승인하고, 결제·구독 저장은 커밋된 뒤 커밋 응답 단계에서 예외가 난다
- Then  원래 예외가 나고 PG 취소는 불리지 않는다
- Then  시도는 `APPROVED`이고 구독이 만들어져 있다

#274-S10 운영자가 멈춘 시도를 처리 완료로 바꾸면 처리한 운영자와 사유가 남고 조회에서 빠진다 [테스트]
- Given `NEEDS_REVIEW` 시도, 기준 시간보다 오래된 `APPROVING` 시도
- When  운영자가 사유를 적어(앞뒤 공백 포함), 빈 본문으로, 본문 없이 처리 완료를 부른다
- Then  200이고 시도는 `RESOLVED`, `resolved_by`는 그 운영자다. `resolve_reason`은 공백을 지운 사유이거나 "PG에서 확인하고 처리함"이다
- Then  조회 목록에서 빠진다

#274-S11 처리 완료로 바꿀 수 없는 경우를 거절한다 [테스트]
- When  방금 `APPROVING`이 된 시도, `APPROVED`·`CANCELED`·이미 `RESOLVED`인 시도를 처리한다
- Then  409 `PAYMENT_ATTEMPT_NOT_RESOLVABLE`이고 바뀌지 않는다. 없는 시도는 404
- 사유가 201자면 400이고 200자면 된다. 일반 회원은 403, 토큰이 없으면 401

## 범위 밖
환불(#275), 운영자 처리자 기록(#276), 운영자 화면, 멈춘 시도를 주기적으로 다시 처리하는 스케줄러, 부분 취소.

## 작업 순서
1. `PaymentAttempt.Status`에 `CANCELED`·`NEEDS_REVIEW`와 상태 전이 메서드, 설정 `payment.stuck-minutes`
2. `PaymentGateway.cancel`과 두 구현, 가짜 구현
3. `PgPaymentServiceImpl` 승인 ③ 실패 보상
4. 멈춘 시도 조회 서비스·컨트롤러·응답 DTO
5. 테스트: 위 `[테스트]` 시나리오, `PgPaymentTest`의 #249-S12를 이 이슈의 동작에 맞게 고침
6. `[직접]` 확인(S8), 문서 정리
7. PR #277 리뷰 반영: 멈춘 시도 처리 완료 API(`RESOLVED`, 처리 운영자·사유)와 S10·S11 테스트

## 가정
- 토스 취소는 `POST https://api.tosspayments.com/v1/payments/{paymentKey}/cancel`이고 본문은 `cancelReason`(필수, 200자 이하)이다. 성공 응답은 Payment 객체이며 전액 취소 뒤 `status`가 `CANCELED`다(공식 문서, 2026-11-21 확인). 테스트 키로 승인한 결제를 이 요청(멱등 키 포함)으로 취소해 HTTP 200, `status: CANCELED`를 확인했고, 같은 멱등 키로 다시 불러도 같은 결과가 돌아왔다(2026-11-21).
- 카카오페이 취소는 `POST https://open-api.kakaopay.com/online/v1/payment/cancel`(`cid`, `tid`, `cancel_amount`, `cancel_tax_free_amount`)로 구현했다. 공식 문서 본문은 읽지 못했지만(페이지가 스크립트로 그려짐) 테스트 CID로 승인한 결제를 이 요청으로 취소해 HTTP 200, `status: CANCEL_PAYMENT`를 확인했다(2026-11-21).
- 승인 직후 같은 거래의 전액 취소를 두 PG의 테스트 환경이 지원한다. 지원하지 않으면 S8의 확인 방법을 고친다.
- 카카오페이는 이미 취소된 결제를 다시 취소하면 400(-710, "취소 금액이 취소 가능 금액보다 큼")을 돌려준다(테스트 결제로 확인, 2026-11-21). "이미 취소됨"만 따로 알려 주지 않아 성공으로 보지 않는다.
- 보상 취소는 한 번만 시도한다. 일시 오류 재시도는 하지 않고 `NEEDS_REVIEW`로 남긴다(운영자가 조회해 처리).

## 참고
- `PaymentAttempt`의 상태 값은 문자열로 저장하지만 Hibernate가 허용 값 제약도 같이 만들고, `ddl-auto: update`(테스트 서버 `compose.prod.yaml`, 로컬)는 그 제약을 고치지 않는다. enum 값을 더하면 SQL로 제약을 고쳐야 한다. 같은 경우가 #84의 `users_status_check`에서 있었다([auth/README.md](../auth/README.md)). CI는 빈 DB에 테이블을 새로 만들어(`create-drop`) 이 문제를 잡지 못한다. Flyway 도입은 별도 이슈(#162)다.
