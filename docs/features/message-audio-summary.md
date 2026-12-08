# Message Audio Summary — 라벨 요청 접수 및 생성 실행 등록

범위는 `LABEL_MATCHED + MESSAGE + RECIPIENT_PUSH` 요청의 검증·영속 접수와 음성 유형별 결과 재사용 및 생성 실행 등록이다.
Omni AI 호출, Context 저장, 음성 프로필, callback/status 반영 및 Push는 아직 구현하지 않는다.
접수 상태 `DETECTED`와 별도로 생성 실행을 `QUEUED`로 영속화한다. 실행 소비자는 아직 없으므로 자동 실행을 보장하지 않는다.

## HTTP 계약

`POST /api/v1/message-audio-summaries/label-triggered`

```json
{
  "requestId": "request-1",
  "triggerId": "trigger-1",
  "tenantId": "ucware",
  "triggerType": "LABEL_MATCHED",
  "sourceRef": { "type": "MESSAGE", "ref": "message-key-1" },
  "recipients": [
    { "userId": "user-1", "voiceType": "D", "matchedLabelIds": ["label-1"], "eligibleLabelIds": ["label-1"] }
  ],
  "occurredAt": "2026-12-03T00:00:00Z",
  "expiresAt": "2026-12-03T00:05:00Z",
  "audioOptions": { "voiceType": "D" }
}
```

`userId`와 `routingRef`는 최상위에서 생략하거나 null이어야 한다.
수신자는 중복 없이 1명 이상이며, 수신자 유형은 D/S다. 적격 라벨은 매칭 라벨의 비어 있지 않은
부분집합이다. 요청 유형은 수신자 유형의 집계(D/S/A)와 같아야 한다. 라벨 필터는 Message owner가
수행하며, Orchestrator는 auto_play를 접수 조건으로 사용하지 않는다.

신규 접수는 202, 중복 접수와 정상적인 정책 거절·만료는 200이다.
응답에는 `requestId`, `triggerId`, `outcome`(CREATED/EXISTING/REJECTED), `reason`,
`status`, `requiredVoiceType`, `eligibleRecipientCount`가 있다. 중복 응답의 식별자는 기존 접수의
식별자다. 정책 거절·만료 시에는 Lifecycle을 생성하지 않는다.

오류는 RFC 9457 `application/problem+json`이며 `type: about:blank`, 표준 상태 문구의
`title`, HTTP 코드와 같은 `status`, 안전한 `detail`을 반환한다.

| 상태 | 의미 |
| --- | --- |
| 400 | JSON/필수 필드/라벨/음성 유형/시간 계약 오류 또는 미지원 경로 |
| 403 | 설정된 Message owner의 tenant와 요청 tenant가 다름 |
| 404 | Message owner가 정상 조회 결과로 원본 부재를 확인함 |
| 409 | 같은 식별자의 입력 변경 또는 같은 원본의 다른 라벨 snapshot |
| 503 | 원본·권한·정책 조회 장애 또는 접수 저장소 장애 |

## 처리 및 저장

계약 검증 → 만료 확인 → 원본 조회 및 원본 수신자 목록 대조 → Global/Feature/User 정책 평가
→ 만료 재확인 → 트랜잭션으로 요청·수신자 판단·식별자 저장 및 음성 실행 확보 순서다.
원본이 없거나 조회가 실패하면 접수 데이터를 저장하지 않는다.
일부 수신자의 정책/권한 거절은 해당 수신자만 제외하며, 허용된 수신자의 D/S/A를 다시 계산한다.
조회 장애 시에는 일부 수신자를 제외하고 접수하지 않고 503으로 반환한다.

`AiFeature.MESSAGE_AUDIO_SUMMARY`의 정책 키는 `message-audio-summary`다.
요청은 tenant/원본/triggerType으로 중복을 제어한다(기능은 전용 테이블로 구분).
requestId/triggerId 재사용은 전체 불변 입력을 비교한다. 목록 순서는 의미가 없다.
새 식별자로 같은 원본·수신자·음성 snapshot을 보내면 기존 접수를 반환하고 식별자도 연결한다.
이 경우 occurredAt/expiresAt는 기존 접수 값을 유지한다. 다른 snapshot은 충돌로 거절한다.
요청 snapshot과 수신자별 허용/거절 결과는 별도로 저장한다.

## 음성 결과 및 생성 실행 트랜잭션

`AudioSummaryRepository.create()`는 신규 접수와 기존 접수 모두에 대해 같은 트랜잭션에서 다음을 처리한다.

1. 원본별 canonical 요청 행을 `FOR UPDATE`로 잠근다. 현재 지원하는 trigger는 LABEL_MATCHED 하나다.
2. 저장된 적격 수신자의 필요 유형을 사용한다. A는 D와 S로 분리하며 A 파일을 만들지 않는다.
3. tenant/원본 유형/원본 참조/D 또는 S/사양 버전별 최신 생성 시도를 확인한다.
4. 유효한 완료 결과는 REUSED, QUEUED/RUNNING 실행은 WAITING으로 반환한다.
5. 없거나 실패·만료·불완전한 결과면 새 generationId와 증가한 attempt로 QUEUED 실행을 등록한다.
6. 요청과 각 음성 유형의 generationId를 연결한다. 재시도 시 연결은 새 시도로 바꾸고 이전 실행 이력은 보존한다.

실행·요청 연결까지 모두 커밋하거나 모두 롤백한다. 행 잠금과 생성 시도의 유일성 제약으로 동시 접수의 중복 등록을 방지한다.
기존 DETECTED 요청에 실행이 없는 경우도 재접수 시 복구한다. 다른 수신자/라벨 snapshot의 요청을 충돌 처리하는 기존 규칙은 유지한다.

`message_audio_summary_generation`은 다음을 저장한다.

| 필드 | 의미 |
| --- | --- |
| status | QUEUED / RUNNING / COMPLETED / FAILED 생성 실행 상태 |
| file_status | PENDING / CONVERTING / STORED / FAILED 파일 처리 상태 |
| availability | NOT_READY / PARTIALLY_AVAILABLE / AVAILABLE / UNAVAILABLE 음성 제공 가능 상태. 사용자 권한과는 별도 |
| omni_execution_id | 후속 Omni AI 호출에서 연결할 외부 실행 ID(현재 null) |
| file_ref | 완료 파일의 내부 참조(다운로드 URL이나 접근 권한을 의미하지 않음) |
| valid_until | 완료 결과의 유효기간 |
| specification_version | 현재 고정 v1. 요약·음성 사양 변경 시 버전을 바꿔 이전 결과와 분리 |
| attempt | 동일 원본·유형·사양의 생성 시도 번호 |

전체 결과 재사용 조건은 availability=AVAILABLE + COMPLETED + STORED + 비어 있지 않은 file_ref + 현재 DB 시각보다 미래인 valid_until이다.
유효기간이나 파일 참조가 없는 완료 결과는 재사용하지 않는다. file_status=FAILED인 실행은 진행 중으로 취급하지 않는다.
최초 INSERT는 status=QUEUED, file_status=PENDING, availability=NOT_READY다.
RUNNING 실행의 availability가 PARTIALLY_AVAILABLE이어도 create()는 WAITING으로 기존 실행에 연결하며,
부분 제공 상태를 내부 CreationResult.generations에 그대로 반환한다. WAITING은 다운로드 금지를 뜻하지 않는다.
availability는 저장된 제공 상태이며 현재 사용자 권한·유효기간·실제 청크 준비 여부의 검증을 대신하지 않는다.
실제 저장소에서의 파일 존재 여부는 이번 범위에서 조회하지 않는다.
청크 저장·조회, 상태 갱신 callback/status, 첫 청크 Push, 다운로드·스트리밍 API는 아직 구현하지 않았다.
따라서 현재 신규 실행의 availability는 자동으로 NOT_READY에서 바뀌지 않는다.
원본 본문 버전은 현재 요청 계약에 없으므로 수정된 원본의 자동 무효화는 지원하지 않는다.
진행 중 실행의 timeout/복구 및 실패 원인의 재시도 정책은 후속 실행 처리에서 정해야 한다.

`CreationResult.generations`는 유형별 generation과 CREATED/WAITING/REUSED 판정을 반환한다.
CREATED는 외부 호출 완료가 아니라 호출할 실행이 DB에 등록됐다는 뜻이다.
요청 수준의 `created`와 별개이므로 기존 요청에도 신규 실행이 등록될 수 있다.
HTTP 응답은 기존 접수 계약을 유지한다. callback/status에 따른 상태 변경은 아직 연결하지 않았으며
테스트에서는 완료·실패 상태를 DB에 구성해 분기를 검증한다.

## Message owner 연동

기존 WS `/rest/his_note`에 `{ "sqlName": "MSG_INFO", "msgKey": "..." }`를 POST하여
원본과 `msg_recv_ids`를 한 번에 조회한다. 요청의 각 수신자가 이 목록에 포함되는지 정확한 ID로
대조하며, 수신자 수와 무관하게 HTTP 호출은 1회다. `MSG_INFO_RECV`는 호출하지 않는다.
`msg_recv_ids`의 수신/참조/숨은참조 그룹은 CR 문자, 각 그룹의 ID는 `|`로 구분된다.
빈 항목과 중복 ID는 제거하며 부분 문자열로 수신자를 판별하지 않는다.
`retrieved_flag=Y`인 회수 원본의 수신자는 접수 대상에서 제외한다. 읽음 처리는 하지 않는다.
이 검증은 원본의 수신자 포함 여부를 확인하며, 수신자별 현재 삭제 상태는 조회하지 않는다.
서비스 인증은 기존 `service-api-keys.ws` 설정, 사용자 식별은 `X-Acting-User-Id`를 사용한다.
`MSG_INFO`의 acting user는 첫 수신자이며 서비스 인증에만 사용한다. 공유 요청의 소유자를 뜻하지 않는다.

owner의 `result_code=100`이고 data가 배열인 정상 응답만 사용한다. 모든 결과 행의 msg_key가
요청 키와 같아야 한다. 빈 정상 원본 결과는 404, 목록에 없는 수신자는 권한 거절이다.
`msg_recv_ids`가 없거나 문자열이 아니면 503이다. 조인으로 같은 원본 행이 반복되어도
수신자 집합이 같으면 한 원본으로 처리하고, 서로 다르면 503으로 거절한다.
HTTP 404 자체는 endpoint 오류일 수 있으므로 다른 HTTP 오류/timeout/비정상 JSON과 같이 503으로 처리한다.
본문 등 조회에 따라 함께 오는 필드는 저장하거나 로그로 출력하지 않는다.

조회 결과는 INFO에 `messageRef`, HTTP 상태, resultCode, rowCount, elapsedMs와 원본·요청·일치
수신자 수, 회수 여부를 기록한다. HTTP 실패, 응답 계약 오류, 수신자 필드 오류, 연결/timeout 오류는
WARN으로 구분하며 응답 원문이나 예외 메시지는 출력하지 않는다. owner 설정이 없어서 호출하지 못한
경우에는 `MESSAGE_OWNER_NOT_CONFIGURED`를 기록한다.

다음 설정으로 DEBUG를 켜면 첫 결과 행의 `msg_key`, `msg_recv_ids`, `retrieved_flag`만 확인할 수 있다.
각 값은 최대 1024자이며 CR/LF는 이스케이프한다. 제목·본문·암호화 키·인증 정보는 기록하지 않는다.

```properties
logging.level.com.ucware.ai_orchestrator.messageaudiosummary.infrastructure.client=DEBUG
```

기존 owner API는 tenant를 반환하지 않으므로 다음 단일 tenant 설정을 명시해야 한다.

```properties
message-audio-summary.message-query.base-url=http://message-owner:port
message-audio-summary.message-query.tenant-id=ucware
message-audio-summary.message-query.path=/rest/his_note
message-audio-summary.message-query.connect-timeout=3s
message-audio-summary.message-query.request-timeout=5s
```

base-url 미설정 시 접수는 503으로 차단된다. 다른 tenant를 이 서버에 조회하지 않는다.
기존 내부 API와 동일하게 신뢰된 ingress 경계에서 노출해야 하며, 이 변경에 인바운드 인증 방식 변경은 포함하지 않는다.
H2/MariaDB 스키마는 기존 배포 절차대로 서비스 시작 전에 별도 적용한다.
기존 message_audio_summary_generation 테이블에 availability 컬럼이 없는 환경은 코드 배포 전에
각 DB 디렉터리의 add-audio-availability.sql을 한 번 적용한다. 신규 DB는 schema.sql만 사용한다.
업그레이드는 유효한 기존 완료 파일만 AVAILABLE로 보정하고, 실패·만료·불완전한 완료 결과는 UNAVAILABLE,
나머지는 NOT_READY로 둔다. 기존 데이터에 청크가 있다고 추정하지 않으며, 이미 컬럼이 있는 DB에 재실행하지 않는다.

## 검증 범위

자동화 테스트는 HTTP 계약, 실제 HTTP 클라이언트와 로컬 owner 서버의 요청·오류 처리,
정책 평가, 원본 부재/장애 시 미저장, H2 트랜잭션·동시 접수·식별자 충돌을 검증한다.
음성 유형별 재사용·실행 대기·부분 생성 등록·실패/만료 재시도·동시 재시도·전체 롤백도 검증한다.
실제 ingress/Message owner/MariaDB를 연결한 통합 검증과 음성 생성은 별도 검증 대상이다.
