# Message Audio Summary — 라벨 접수 및 분할 결과 관리

범위는 `LABEL_MATCHED + MESSAGE + RECIPIENT_PUSH` 접수, 유형별 생성 확보, Omni 비동기 실행과
UI Part·음성 청크별 결과 영속화다. HTTP 경로와 현재 Message Context(제목·본문·HTML/TEXT)는 유지한다.
Ingress 준비 통지와 수신자별 접수 상태도 관리한다. 프로필·동의·캐시 식별 기준 고도화와 음성 조회·파일 릴레이·스트리밍 API는 후속 범위다.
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
| 409 | 같은 requestId의 불변 입력 변경 |
| 503 | 원본·권한·정책 조회 장애 또는 접수 저장소 장애 |

## 처리 및 저장

계약 검증 → 만료 확인 → 원본 조회 및 원본 수신자 목록 대조 → Global/Feature/User 정책 평가
→ 만료 재확인 → 트랜잭션으로 요청·수신자 판단·식별자 저장 및 음성 실행 확보 순서다.
원본이 없거나 조회가 실패하면 접수 데이터를 저장하지 않는다.
일부 수신자의 정책/권한 거절은 해당 수신자만 제외하며, 허용된 수신자의 D/S/A를 다시 계산한다.
조회 장애 시에는 일부 수신자를 제외하고 접수하지 않고 503으로 반환한다.

`AiFeature.MESSAGE_AUDIO_SUMMARY`의 정책 키는 `message-audio-summary`다.
요청 중복은 tenant·requestId 기준으로 제어한다. Client Ingress가 최초 요청 시 만든 requestId를
lifecycleId로 유지하고, 같은 요청의 전송 재시도에는 같은 ID를 사용한다.
같은 requestId의 전체 불변 입력이 바뀌면 409이며 목록 순서는 의미가 없다.
서로 다른 requestId는 같은 쪽지·triggerId라도 독립 접수한다. 수신자·라벨·음성 유형·시간과
정책 판정은 요청별로 저장하며 다른 요청의 기존 판정으로 대체하지 않는다.
동일 요청 재접수는 저장된 판정을 유지한다. 현재 HTTP 접수 계약은 LABEL_MATCHED를 유지하며
Client 명시 요청 전용 endpoint나 새로운 triggerType은 이 변경에 포함하지 않는다.
음성 결과 재사용은 requestId와 분리하여 tenant·원본·D/S 유형·음성 사양 기준으로 판단한다.

## 생성 확보와 D/S 혼합 실행

접수 트랜잭션은 tenant·원본별 `message_audio_summary_source_lock` 행을 잠그고 유형별 최신 generation을 조회한다.
유효한 전체 결과는 REUSED, QUEUED/RUNNING은 WAITING, 없거나 실패·만료된 유형은 새 시도로 CREATED다.
A는 D와 S 결과의 집계이며 별도 A 음성 파일이나 캐시 항목을 만들지 않는다.

커밋 후 Executor와 복구 Scheduler는 같은 실행 준비 경로를 사용한다.
접수와 같은 원본 잠금 행을 먼저 잠근 뒤 같은 원본·사양의 QUEUED generation을 함께 확보한다.
둘 다 신규이면 `voice.type=A` 실행 한 건에 D/S generation을 연결한다.
D가 재사용 가능하거나 실행 중이면 S만 요청하고 반대 경우에는 D만 요청한다.
HTTP 호출은 DB 트랜잭션 밖에서 수행하며, 정확한 요청 JSON을 먼저 저장한다.
동시 실행 준비가 겹쳐도 같은 generation은 한 execution에만 연결된다.
같은 requestId의 불변 snapshot 검증과 재접수 시 기존 정책 판정 유지는 그대로 적용한다.
대기 조회는 여러 요청이 연결된 generation을 중복 반환하지 않으며, 생성 요청에는 대표 요청 하나의 requestId를 넣는다.
Omni 콜백은 executionId·generation 연결을 통해 해당 음성을 기다리는 모든 요청에 반영한다.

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

## Client Ingress 준비 통지

0번 청크가 유효하고 해당 실행의 0번 UI Part가 존재하면, 적격 수신자의 음성 유형에 맞는
전달 대기를 청크·UI 저장과 같은 트랜잭션에서 생성한다. 콜백과 status 조회 모두 같은 경로를 사용한다.
UI script가 늦게 도착해도 전달 대기를 생성하며, 재사용 결과는 접수 트랜잭션에서 확인한다.
D/S는 독립적으로 통지하고 S→D 대체는 적용하지 않는다. 생성 요청 A는 D+S이며 사용자 유형은 D/S다.
동일 tenant·requestId·generation(실제 음성 유형 D 또는 S)의 적격 수신자를 `user_ids` 배열로 묶어 한 번의 HTTP callback으로 전송한다.
S가 먼저 준비되면 S 수신자 그룹부터, D가 먼저 준비되면 D 수신자 그룹부터 통지한다. 다른 유형을 기다리며 전송을 지연하지 않는다.

전송하는 `delivery_id`는 그룹의 영속 `event_id`를 사용하며 tenant·requestId·generation별로 고정된다.
중복 콜백, 후속 청크, 전체 완료, 동일 요청의 결과 재사용은 새 delivery를 생성하지 않는다.
다른 requestId는 같은 음성을 재사용해도 독립 delivery를 생성하며 lifecycleId는 해당 requestId다.
실패·만료 후 새 generation을 만들면 새 delivery를 생성할 수 있다.
`audio_ref`는 첫 파일이 아닌 논리 음성 결과이며 같은 음성 결과를 사용하는 수신자가 공유한다.

Orchestrator가 다음 요청을 Client Ingress에 전송한다. UI script·청크 메타데이터·청크 수·routingRef는 포함하지 않는다.

```http
POST /ai/deliveries/message-audio-summary/ready-notifications
Content-Type: application/json
Accept: application/json
X-Tenant-Id: TENANT001
```

```json
{
  "type": "MESSAGE_AUDIO_READY",
  "data": {
    "schema_version": 2,
    "tenant_id": "TENANT001",
    "voice_type": "S",
    "user_ids": ["USER001", "USER002"],
    "delivery_id": "a7f71f8e-6754-48b7-bcf9-c699ed6c9793",
    "lifecycle_id": "REQUEST001",
    "event_id": "a7f71f8e-6754-48b7-bcf9-c699ed6c9793",
    "revision": 1,
    "state": "AUDIO_READY",
    "occurred_at": "2026-12-11T05:44:12.061Z",
    "message_ref": "MSG001",
    "audio_ref": "AUDIO001",
    "sendID": "SENDER001",
    "sendName": "발신자",
    "expires_at": "2026-12-11T09:00:00Z"
  }
}
```

`lifecycle_id`는 Client Ingress가 최초 생성하고 Orchestrator가 접수한 requestId이며, 새 generation에서도 유지한다.
`state=AUDIO_READY`는 UI 텍스트와 첫 재생 가능 청크가 준비됐다는 공개 상태로 전체 생성 성공을 의미하지 않는다.
DB의 내부 event 상태 `READY`는 Ingress 전송 시 `AUDIO_READY`로 명시적으로 매핑한다.
Orchestrator는 `(tenant_id, request_id, generation_id)`별 준비 event를 영속화한다. 같은 유형·generation을
공유하는 수신자를 하나의 callback으로 전달하며 같은 `delivery_id`, `event_id`, `revision`, `state`, `occurred_at`을 사용한다.
`user_ids`는 사용자 ID 오름차순의 중복 없는 배열이다. 부적격 수신자는 제외하고 단일 수신자도 배열로 전달한다.
기존 수신자별 알림 레코드는 유지하고 그룹을 claim할 때 같은 lease token을 적용한다. 수락·실패도 그룹 전체에 적용한다.
새 DB migration은 필요하지 않으며 기존 수신자별 delivery_id 열은 내부 레코드 식별자로 유지한다.
`revision`은 Client에 노출되는 단계의 순서다. UI 텍스트와 첫 재생 가능 음성이 함께 준비되어
처음 전송하는 `AUDIO_READY` 알림은 수신자의 D/S 유형·준비 순서·generation과 관계없이 revision 1이다.
후속 청크·전체 완료·음성 재생성은 내부 처리이므로 준비 알림의 revision을 증가시키지 않는다.
명시적 음성 요청의 파일 제공 결과는 revision 2로 정의하되, 해당 API와 결과 이벤트는 아직 구현되지 않았다.
`message_audio_summary_ready_revision` 카운터 테이블은 사용하지 않는다.
`occurred_at`은 event 최초 생성 시각을 UTC RFC 3339로 전송한다. 재시작 후에도 저장된 metadata를 사용한다.
Ingress는 Push에도 같은 event metadata를 유지한다. Omni 실행 callback의 event ID·status와는 별개다.

`sendID`, `sendName`은 접수 시 `MSG_INFO`의 `msg_send_id`, `msg_send_name`에서 확보한
발신자 정보다. `message_audio_summary_request.send_id/send_name`에 별도로 저장하며
중복 접수에서 변경하지 않는다. Omni 요청·콜백에는 추가하지 않는다.
기존 접수 데이터 또는 owner 응답에 값이 없으면 해당 필드는 생략한다.
Ingress도 이 두 필드를 접수·저장하고 Client Push까지 전달하도록 지원해야 한다.

`expires_at`는 Omni가 전달한 0번 오디오 청크의 유효 시각(UTC RFC 3339)이며, 통지 재시도의 기한이 아니다.
전체 생성 완료나 전체 청크의 유효기간을 뜻하지 않는다. 최초 전송 전에 이 시각이 지나면 통지를 보내지 않고 EXPIRED로 처리한다.
전송을 시도한 뒤 실패하면 유효 시각이 남아 있어도 FAILED로 종료하며 재시도하지 않는다.
Client는 재생 요청 시 현재 상태와 권한을 확인해야 한다.
Ingress는 tenant_id와 user_ids의 각 사용자로 Push 대상을 찾아 개별 배포한다. 그룹의 전체 수신자 목록을 각 클라이언트에 노출하지 않고 기존 Push 계약에 맞게 전달한다.

Ingress는 그룹의 모든 수신자에 대한 통지와 Push 발송 대기를 영속적으로 접수한 뒤 다음 응답을 반환해야 한다. 일부 수신자만 접수한 상태에서 그룹 전체를 ACCEPTED로 응답하면 안 된다.

```http
HTTP/1.1 202 Accepted
Content-Type: application/json
```

```json
{"delivery_id":"a7f71f8e-6754-48b7-bcf9-c699ed6c9793","status":"ACCEPTED"}
```

Ingress는 `(tenant_id, delivery_id)`의 같은 요청을 중복 접수해도 동일 응답을 반환하고,
Push 발송 대기를 추가하지 않아야 한다. 같은 식별자의 다른 payload는 409이며 오류는
RFC 9457 `application/problem+json` 계약을 따른다. 이 endpoint는 Ingress 측 구현 대상이다.

전달 worker는 별도 scheduler에서 기본 1초 간격으로 최대 20개 수신자 그룹을 처리한다.
HTTP 호출 전에 DB lease를 확보하고, 202와 일치하는 delivery_id/ACCEPTED 응답을 확인하면 ACCEPTED로 저장한다.
Ingress의 수신자별 `results`, `accepted_count`, `rejected_count` 응답도 지원한다. 요청한 모든 사용자에 대해
동일한 delivery ID와 ACCEPTED/202 결과가 각각 한 번씩 있어야 전체 그룹을 ACCEPTED로 저장한다.
거절된 수신자 결과는 사용자 ID·상태·HTTP 상태를 로그에 남긴다.
timeout·비정상 JSON·응답 불일치·일부 거절·202 이외의 HTTP 응답은 그룹 전체를 FAILED로 저장하며 재전송하지 않는다.
재시작 후 만료된 lease도 FAILED로 정리한다. lease token은 이전 작업자의 늦은 응답이 새 상태를 변경하지 못하게 한다.
발송 시 저장된 수신자 적격 여부와 현재 generation 연결·실패 여부를 확인하고 만료된 대기는 EXPIRED로 전환한다.
실시간 권한 변경을 owner에 재조회하는 기능은 포함하지 않는다.
Orchestrator는 Ingress 접수만 관리하고 FCM 발송 상태는 Ingress가 관리한다.

### 수신자 그룹 callback으로 전환

- 준비 알림 schema_version을 1에서 2로 올렸다. 기존 user_id는 제거하고 user_ids 배열과 실제 voice_type(D/S)을 전달한다.
- Ingress는 schema_version=2 수신자 배열과 그룹 단위 영속 접수·중복 처리를 지원해야 한다. 음성 다운로드 GET과 수신자별 다운로드 권한 검증은 변경하지 않는다.
- 구버전 worker와 신버전 worker를 동시에 실행하지 않는다. 이미 발송 중인 구버전 알림은 전환 전에 정리한다.
- 구버전 알림이 Ingress에 접수됐지만 응답이 유실되어 PENDING인 경우, 전환 후 그룹 알림의 delivery_id가 달라질 수 있다. 전환 구간의 중복 Push는 `(tenant_id, event_id, user_id)` 기준으로 방지하거나 구버전 대기를 먼저 정상 접수 완료해야 한다.
- 실제 Ingress와의 배포·연동은 별도 작업이며 Orchestrator 저장소 변경만으로 Ingress가 새 계약을 처리하게 되지는 않는다.

기본 발송은 비활성이다. 다음 환경변수로 활성화한다.

```properties
CLIENT_INGRESS_AUDIO_SUMMARY_ENABLED=true
CLIENT_INGRESS_BASE_URL=http://client-ingress:8080
CLIENT_INGRESS_API_KEY_HEADER=X-Service-Key
CLIENT_INGRESS_API_KEY=<service-key>
```

주소·인증·HTTP 타임아웃은 기존 결과 전달과 동일한 `client-ingress.*`의 base-url/owner-base-urls/
delivery-path/connect-timeout/request-timeout/api-key 설정을 사용한다. 결과 전달은 현재 연결의
owner-base-urls를 사용하고, 준비 통지는 연결과 무관한 base-url을 사용한다.
`CLIENT_INGRESS_API_KEY_HEADER`/`CLIENT_INGRESS_API_KEY`를 생략하면 기존 `service-api-keys.ws` 설정을 사용한다.
준비 통지 경로는 공통 delivery-path 뒤에 `/message-audio-summary/ready-notifications`를 붙인다.
`CLIENT_INGRESS_DELIVERY_PATH`로 공통 경로를 변경할 수 있다(기본 `/ai/deliveries`).
음성 통지 전용 설정은 `client-ingress.message-audio-summary.*`의 enabled/
claim-duration/sweep-interval/batch-size다. claim-duration은 공통 connect-timeout과 request-timeout의 합보다 커야 한다.
서비스 키는 로그에 출력하지 않는다.

## 복구 및 운영

callback/status는 같은 트랜잭션 반영 경로를 사용한다.
불확실한 HTTP timeout·5xx·잘못된 응답은 RUNNING으로 유지한다.
400/409/422는 명시적 실행 실패로 처리한다.
404/NOT_FOUND 시 새로운 execution을 만들지 않고 동일 execution ID·저장 입력으로 start를 재전송한다.
Omni는 tenant·execution ID 기준 같은 입력의 start를 멱등 처리해야 한다.
polling은 `omni-ai.message-audio-summary.max-poll-attempts`(기본 10회, 양수)로 제한한다.
최초 start는 횟수에 포함하지 않으며 RUNNING/UNKNOWN 응답, 조회 오류, NOT_FOUND 후 같은 ID의 start 재전송도 polling 1회로 센다.
시도 횟수는 execution의 `poll_attempts`에 HTTP 호출 전에 저장하므로 재시작 후에도 유지된다.
10번째 조회 결과를 먼저 반영한 뒤에도 종료되지 않았으면 미완료 음성을 `AI_POLL_ATTEMPTS_EXHAUSTED` 사유로 실패 처리한다.
이미 완료된 음성은 보존하며, 모든 음성이 성공한 채 전체 완료 이벤트만 누락된 실행은 성공으로 정리한다. 종료 이후 도착한 callback은 상태를 다시 열지 않는다.
마지막 시도 중 프로세스가 종료되면 다음 polling 예정 시각 이후 남은 실행을 정리한다.
30초 polling 간격 기준 약 5분 이상이지만 scheduler 지연과 HTTP 처리 시간에 따라 더 길어질 수 있다.
이 제한은 Orchestrator의 대기를 종료하며 Omni 작업 취소를 요청하지 않는다. backoff/jitter는 아직 없다.
`eventId`는 필수이나 별도 이벤트 이력은 저장하지 않으며 불변 결과와 상태 조건으로 멱등성을 보장한다.

접수 커밋 이후 Executor가 실행하고 등록 거절·재시작으로 놓친 QUEUED는 Scheduler가 복구한다.
기본 Executor 4개 스레드/대기열 100, Scheduler 30초/최대 20건 설정을 유지한다.
여러 인스턴스의 HTTP 조회·동일 start 재전송 자체는 겹칠 수 있다.
원문이 포함된 요청 JSON은 DB에 저장되며 본문·인증 키·응답 원문을 로그에 출력하지 않는다.
callback은 기존 내부 API와 같이 신뢰된 Ingress 경계에서 노출한다.

설정은 `omni-ai.message-audio-summary.*`의 enabled/base-url/start-path/status-path/
connect-timeout/request-timeout/sweep-interval/batch-size/max-poll-attempts/execution-pool-size/queue-capacity를 사용한다.
Omni가 v2 계약을 구현하기 전 환경에서는 `enabled=false`를 사용한다.

### DB 업그레이드

유한 polling 배포 전에는 `add-audio-summary-poll-attempts.sql`을 적용한다. 기존 실행은 0회부터 계산한다.

신규 DB는 `schema.sql`을 사용한다. 기존 DB는 기존 migration을 적용한 뒤
각 DB 디렉터리의 `add-audio-summary-chunks.sql`을 한 번 적용한다.
이번 버전 배포 전에는 `add-audio-summary-ready-notification.sql`도 적용한다. 통지 발송이 비활성이어도 전달 대기는 저장한다.
발신자 정보 지원 배포 전에는 `add-audio-summary-sender.sql`을 한 번 적용하여
`message_audio_summary_request`에 nullable `send_id VARCHAR(100)`, `send_name VARCHAR(255)`를 추가한다.
기존 행은 NULL을 유지하며 자동으로 발신자 정보를 보정하지 않는다.
독립 lifecycle 지원 배포 전에는 Orchestrator 인스턴스를 중지하고 각 DB의
`add-audio-summary-independent-lifecycles.sql`을 한 번 적용한다. 원본·trigger 유니크 제약을 제거하고
원본 잠금 테이블을 생성한다. 과거 canonical 요청에 합쳐진 alias 요청은 독립 요청으로 복원하며,
저장된 수신자 판정과 generation 연결을 복사한다. 음성·청크·기존 delivery ID는 보존한다.
과거 통지는 기존 requestId를 유지하고, 복원된 요청의 후속 통지는 복원된 requestId를 사용한다.
Ingress event metadata 지원 배포 전에는 Orchestrator 인스턴스를 중지하고 각 DB의
`add-audio-summary-ready-event.sql`을 적용한다. 위 기존 migration(독립 lifecycle 포함)을 먼저 적용한다.
기존 알림을 request·generation별로 묶어 revision 1과 최초 알림 생성 시각 occurred_at을 보정한다.
이 스크립트의 이전 버전을 이미 적용했어도 수정 버전을 다시 적용해야 한다. 기존 revision을 1로 맞추고,
request 내 revision 유니크 제약과 잘못 추가한 카운터 테이블을 제거한다.
기존 event ID·delivery ID·전송 횟수·접수 상태·만료 시각은 유지한다. 이미 ACCEPTED인 알림을 다시 발송하지 않는다.
새 준비 event와 수신자별 전달 대기는 같은 트랜잭션에 저장한다.
재전송 없는 준비 통지 worker 배포 전에는 `add-audio-summary-ready-terminal-failure.sql`을 적용한다.
기존 PENDING 중 전송 시도 횟수가 1 이상인 건은 새 worker가 FAILED로 정리하며 재전송하지 않는다.
신규 DB는 갱신된 `schema.sql`만 적용한다.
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
Ingress 통지는 로컬 HTTP 서버로 최소 payload·서비스 인증·접수 응답 검증, D/S별 수신자 선택,
지연 script·중복·완료·재사용, 수신자별 응답 검증·재전송 방지·만료 lease 실패 처리와 저장 롤백을 확인한다.
실제 Omni/Ingress/Message owner/MariaDB를 연결한 통합 검증과 실제 음성 생성은 후속 검증 대상이다.
Postman CLI는 로컬 macOS 자격 증명 접근 오류(`SecItemCopyMatching failed -50`)로 실행하지 못했다.
따라서 조직 API 소비자 검색·CLI simulation·workspace 실행 이력은 확인하지 않았으며,
OpenAPI와 JUnit의 로컬 HTTP 통합 테스트를 검증 근거로 사용한다.

## 순차 청크 다운로드 API

Ingress GET 스트리밍, 1초/인덱스별 추가 재조회 5회, multipart 이벤트, 오류 계약과 Omni 임시 경로 설정은
[다운로드 연동 가이드](message-audio-summary-download.md)를 참고한다.
