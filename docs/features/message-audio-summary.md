# Message Audio Summary — 라벨 접수 및 분할 결과 관리

범위는 `LABEL_MATCHED + MESSAGE + RECIPIENT_PUSH` 접수, 유형별 생성 확보, Omni 비동기 실행과
UI Part·음성 청크별 결과 영속화다. HTTP 경로와 현재 Message Context(제목·본문·HTML/TEXT)는 유지한다.
프로필·동의·캐시 식별 기준 고도화, Ingress 통지·수신자별 전달 상태, 음성 조회·파일 릴레이·스트리밍 API는 후속 범위다.
요청 Lifecycle은 기존 `DETECTED`를 유지하며 생성·유형별 종료·부분 제공 상태는 별도로 관리한다.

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

## 생성 확보와 D/S 혼합 실행

접수 트랜잭션은 원본별 canonical 요청을 잠그고 유형별 최신 generation을 조회한다.
유효한 전체 결과는 REUSED, QUEUED/RUNNING은 WAITING, 없거나 실패·만료된 유형은 새 시도로 CREATED다.
A는 D와 S 결과의 집계이며 별도 A 음성 파일이나 캐시 항목을 만들지 않는다.

커밋 후 Executor와 복구 Scheduler는 같은 실행 준비 경로를 사용한다.
canonical 요청 행을 먼저 잠근 뒤 같은 원본·사양의 QUEUED generation을 함께 확보한다.
둘 다 신규이면 `voice.type=A` 실행 한 건에 D/S generation을 연결한다.
D가 재사용 가능하거나 실행 중이면 S만 요청하고 반대 경우에는 D만 요청한다.
HTTP 호출은 DB 트랜잭션 밖에서 수행하며, 정확한 요청 JSON을 먼저 저장한다.
동시 실행 준비가 겹쳐도 같은 generation은 한 execution에만 연결된다.
기존 수신자 snapshot 중복·충돌 처리와 재접수 시 기존 정책 판정 유지 동작은 이번 변경에서 유지한다.

## Omni v2 계약

계약 원본은 [OpenAPI](../../postman/specs/message-audio-summary.openapi.json)이다.
청크 결과가 전체 파일 v1과 호환되지 않으므로 `contract_version=2`로 구분한다.
아래 경로는 기존 값을 유지한다.

| 방향 | 경로 |
| --- | --- |
| 접수 | POST `/api/v1/message-audio-summaries/label-triggered` |
| Orchestrator → Omni | POST `/ai/v1/message-audio-summary/generate` |
| Orchestrator → Omni | GET `/ai/v1/message-audio-summary/executions/{executionId}` |
| Omni → Orchestrator | POST `/api/v1/message-audio-summaries/execution-results` |

생성 요청은 기존 snake_case envelope와 새 input 계약을 사용한다.
Context 필드 확장은 보류하며 S/A도 `profile_ref`, `profile_version` 없이 전달한다.
서비스 인증은 `service-api-keys.ai` 및 `X-Tenant-Id`를 유지한다.

```json
{
  "execution_id": "execution-1",
  "tenant_id": "ucware",
  "task_type": "MESSAGE_AUDIO_SUMMARY",
  "contract_version": 2,
  "input": {
    "request_id": "request-1",
    "type": "MESSAGE",
    "message": { "message_ref": "message-1", "subject": "API 테스트", "body": "테스트 후 회신해 주세요.", "body_format": "TEXT" },
    "voice": { "type": "A" },
    "audio_options": { "language": "ko", "format": "wav" }
  }
}
```

`input.message.message_ref`는 원본 메시지 식별자(`sourceRef.ref`)이며, Omni는 이를 결과의 `result.messageRef`로 반환한다.

이전 `input_type=SUMMARY` 및 전체 요약문 재전달 경로는 신규 실행에서 사용하지 않는다.
Omni가 생성하는 SpeechParts의 `ttsText`는 Omni 내부에만 보존한다.
Orchestrator는 `uiParts(chunkIndex, uiText)`와 음성 청크 메타데이터만 받는다.
별도 실행 간 SpeechParts 재사용은 Omni 계약·구현에서 후속 검증해야 한다.

Callback과 status 결과는 최신 설계의 camelCase 필드를 사용한다.
Callback의 `tenantId`는 `X-Tenant-Id`와 같아야 한다.

```json
{
  "eventId": "event-part-1",
  "tenantId": "ucware",
  "executionId": "execution-1",
  "taskType": "MESSAGE_AUDIO_SUMMARY",
  "contractVersion": 2,
  "eventType": "PART_READY",
  "status": "RUNNING",
  "result": {
    "messageRef": "message-1",
    "audio": [{
      "requestedVoiceType": "D",
      "voiceType": "D",
      "audioRef": "audio-d-1",
      "status": "RUNNING",
      "chunks": [{
        "chunkIndex": 0,
        "chunkRef": "file-d-0",
        "format": "wav",
        "durationMs": 1200,
        "sizeBytes": 48000,
        "expiresAt": "2099-01-01T00:00:00Z"
      }]
    }]
  }
}
```

| eventType | status | 내용 |
| --- | --- | --- |
| SCRIPT_READY | RUNNING | `result.messageRef`, 전체 `uiParts[]` |
| PART_READY | RUNNING | `result.messageRef`, 유형별 `audio[]`와 준비된 `chunks[]` |
| COMPLETED | SUCCEEDED | 전체 스크립트 및 요청한 모든 유형의 성공·전체 청크 목록 |
| FAILED | FAILED | 안전한 `failureReason`, 가능하면 유형별 누적 최종 결과 |
| CANCELLED | CANCELLED | 가능하면 유형별 누적 최종 결과 |

SCRIPT_READY 예시는 OpenAPI에 포함한다. uiParts는 0부터 연속된 전체 스크립트 snapshot이다.
처음 저장한 이후 동일 실행에서 텍스트·개수·순번을 변경할 수 없다.
PART_READY의 chunks는 증분이며 status는 전체 스크립트·준비된 청크·유형별 종료 결과를 누적 반환한다.
최종 결과의 각 음성은 SUCCEEDED/FAILED/CANCELLED 상태를 명시한다.
한 음성의 SUCCEEDED는 전체 uiParts와 같은 순번·개수의 청크를 요구한다.
최종 결과 목록이 불완전하면 409로 롤백하고 RUNNING을 유지하여 status로 복구한다.

전체 FAILED/CANCELLED가 result 없이 오면 아직 RUNNING인 음성 유형만 실패·취소한다.
이미 성공한 다른 유형의 청크·제공 가능 상태는 유지한다.
유형별 실패 이후의 청크는 기존 유형을 재개하거나 덮어쓰지 않는다.
requestedVoiceType과 voiceType은 분리 저장하지만 음성 대체 정책은 보류하므로 현재 서로 달라서는 안 된다.

## 개별 결과 저장과 제공 가능 상태

| 저장소 | 역할 |
| --- | --- |
| message_audio_summary_generation | 원본·유형·사양·시도별 생성과 제공 상태, 논리 audioRef |
| message_audio_summary_execution | 변경 불가능한 요청 JSON, 전체 실행 상태와 polling 시각 |
| message_audio_summary_execution_audio | execution과 D/S generation 연결, 요청/실제 유형, audioRef, 유형별 종료 상태 |
| message_audio_summary_ui_part | tenant·execution·chunkIndex별 불변 uiText |
| message_audio_summary_audio_chunk | tenant·generation·chunkIndex별 파일 참조·포맷·길이·크기·만료 |

음성 청크는 generation의 audioRef와 생성 execution을 통해 UI Part에 연결한다.
같은 A 실행의 D/S는 동일 UI Part 목록을 공유한다. 전체 UI 스크립트 문자열과 전체 음성 파일은 별도 저장하지 않는다.
`audioRef`는 개별 파일이 아닌 유형별 논리 결과 ID다. 처음 반영한 ID와 실제 음성 유형·프로필 버전은 변경할 수 없다.
다른 생성 시도가 이전 audioRef를 재사용하는 것도 거절한다.
원본·요청·execution·유형을 대조하고 이전 실행의 지연 통지가 신규 시도를 덮어쓰지 않게 한다.

청크 중복은 같은 순번의 내용이 모두 일치하면 멱등 반영하고, 내용이 다르면 409다.
뒤 순번이 먼저 오면 저장하지만 0번부터 연속된 유효 청크와 대응 UI 텍스트가 있어야 PARTIALLY_AVAILABLE이다.
SCRIPT_READY가 나중에 오면 이미 저장된 청크를 다시 평가한다.
음성 유형이 성공하고 전체 결과 목록과 매핑이 동기화되면 `generation_finished=true`,
`result_synchronized=true`이며 모든 청크가 유효하면 AVAILABLE이다.
실패·취소 유형은 저장된 청크가 남아도 UNAVAILABLE이다.
기존 generation의 FAILED는 실패/취소 시도를 함께 나타내며 상세 CANCELLED는 execution_audio와 execution에 보존한다.
다운로드 연결이나 Ingress 전달과는 독립적인 상태다.

v2 캐시 기준은 기존 tenant·sourceRef·D/S·사양 버전을 유지한다.
호환되지 않는 v1 전체 파일을 청크 결과로 오인하지 않도록 음성 사양 버전만 v2로 올린다.
AVAILABLE + COMPLETED + STORED + 논리 audioRef + 생성 종료·최종 동기화 완료 + 유효기간을 모두 확인한다.
원본 fingerprint·음성 프로필·TTS 모델별 세분화와 동의 철회 무효화는 후속 범위다.
현재 원본 변경 자동 무효화와 실제 파일 존재 검사는 하지 않는다.

## 복구 및 운영

callback/status는 같은 트랜잭션 반영 경로를 사용한다.
불확실한 HTTP timeout·5xx·잘못된 응답은 RUNNING으로 유지한다.
400/409/422는 명시적 실행 실패로 처리한다.
404/NOT_FOUND 시 새로운 execution을 만들지 않고 동일 execution ID·저장 입력으로 start를 재전송한다.
Omni는 tenant·execution ID 기준 같은 입력의 start를 멱등 처리해야 한다.
UNKNOWN/RUNNING의 강제 만료·취소 및 backoff/jitter 상한은 아직 없다.
`eventId`는 필수이나 별도 이벤트 이력은 저장하지 않으며 불변 결과와 상태 조건으로 멱등성을 보장한다.

접수 커밋 이후 Executor가 실행하고 등록 거절·재시작으로 놓친 QUEUED는 Scheduler가 복구한다.
기본 Executor 4개 스레드/대기열 100, Scheduler 30초/최대 20건 설정을 유지한다.
여러 인스턴스의 HTTP 조회·동일 start 재전송 자체는 겹칠 수 있다.
원문이 포함된 요청 JSON은 DB에 저장되며 본문·인증 키·응답 원문을 로그에 출력하지 않는다.
callback은 기존 내부 API와 같이 신뢰된 Ingress 경계에서 노출한다.

설정은 `omni-ai.message-audio-summary.*`의 enabled/base-url/start-path/status-path/
connect-timeout/request-timeout/sweep-interval/batch-size/execution-pool-size/queue-capacity를 유지한다.
Omni가 v2 계약을 구현하기 전 환경에서는 `enabled=false`를 사용한다.

### DB 업그레이드

신규 DB는 `schema.sql`을 사용한다. 기존 DB는 기존 migration을 적용한 뒤
각 DB 디렉터리의 `add-audio-summary-chunks.sql`을 한 번 적용한다.
v1 작업 접수를 중지하고 진행 중 실행을 기존 버전에서 종료한 뒤 업그레이드한다.
새 코드의 복구 대상은 contract_version=2뿐이며 v1 입력을 v2로 재해석하거나 재전송하지 않는다.
기존 whole-file/summary 데이터와 저장소는 이력 호환을 위해 남기지만 v2 실행 경로는 사용하지 않는다.
v1의 QUEUED/RUNNING이 남은 채 전환되면 자동 복구하지 않으므로 전환 전 별도 정리가 필요하다.
이전 전체 파일을 추정해서 청크·UI 텍스트로 변환하지 않는다.
기존 migration으로 추가된 contract_version 기본값은 1이고 신규 INSERT는 2를 명시한다.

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
접수 단계에서는 본문 등 함께 오는 필드를 저장하거나 로그로 출력하지 않는다.
실행 단계는 원본을 다시 조회하여 회수 여부·수신자 일치와 행별 본문 일관성을 확인한다.
제목은 `msg_subject`, 본문은 `msg_srh_contents`를 사용하고 HTML로 전달한다. 암호화된 `msg_content`로 대체하지 않는다.
각 항목은 `message-audio-summary.message-query.subject-field/body-field/body-format`으로 변경할 수 있다.
실제 owner가 이 필드에 복호화된 본문을 반환하는지와 HTML/TEXT 형식은 배포 환경에서 확인해야 한다.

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

자동화 테스트는 라벨 접수 HTTP·정책·원본 권한, H2 트랜잭션과 동시 접수,
원본·유형별 재사용·실패/만료 시도 분리, 실제 Java HTTP 클라이언트와 로컬 HTTP 서버를 통한
v2 요청 직렬화·A 단일 실행·D/S 유형별 성공/실패/취소, callback/status 동일 반영을 검증한다.
청크 순서 역전·중복·불변 데이터 충돌, SCRIPT_READY 지연, 최종 누락 snapshot 롤백·status 복구,
동일 실행·동일 입력 재전송, 커밋 후 실행·등록 거절·복구 경합을 확인한다.
H2 업그레이드 테스트는 기존 데이터 보존과 v1/v2 구분을 확인한다.
실제 Omni/Ingress/Message owner/MariaDB를 연결한 통합 검증과 실제 음성 생성은 후속 검증 대상이다.
Postman CLI는 로컬 macOS 자격 증명 접근 오류(`SecItemCopyMatching failed -50`)로 실행하지 못했다.
따라서 조직 API 소비자 검색·CLI simulation·workspace 실행 이력은 확인하지 않았으며,
OpenAPI와 JUnit의 로컬 HTTP 통합 테스트를 검증 근거로 사용한다.
