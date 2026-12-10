# 운영 환경의 쪽지 음성 요약 테스트 API

`POST /api/v1/test/message-audio-summaries/label-triggered`

기존 API는 Message owner를 계속 조회한다. 테스트 API만 직접 받은 제목·본문·수신자를 사용한다.
정책 평가, 중복 방지, Omni v2 실행, callback·결과 저장 로직은 공통으로 사용한다.
테스트 수신자에게도 기존 Global/Feature/User 정책이 적용되며, 테스트 API는 원본 권한 검증을 대체하므로
테스트 담당자에게만 키를 제공하고 신뢰된 ingress에서 사용한다. 실제 Omni 호출은 발생한다.

## 배포 순서

1. 기존 DB에 DB 종류에 맞는 `src/main/resources/db/{h2|mariadb}/add-audio-summary-test-message.sql`을 적용한다.
   신규 DB는 갱신된 `schema.sql`을 사용한다. 테이블 자동 생성은 하지 않는다.
2. 기존 운영 컨테이너의 `environment`에 다음을 추가한다. WS_API_KEY와는 별개의 인바운드 인증 키다.

   ```yaml
   MESSAGE_AUDIO_SUMMARY_TEST_API_ENABLED: "true"
   MESSAGE_AUDIO_SUMMARY_TEST_API_KEY: "${MESSAGE_AUDIO_SUMMARY_TEST_API_KEY}"
   ```

3. 키는 배포 환경에 설정하고 새 이미지로 컨테이너를 재생성한다. 활성화 상태에서 키가 비어 있으면 시작을 거절한다.
4. 기존 운영 포트(예: 8099)의 테스트 endpoint에 `X-Test-Api-Key`와 JSON을 보낸다.
5. 신규 202 / 중복·정책 거절·만료 200을 확인하고 기존 로그·DB에서 Omni 실행과 결과를 확인한다.

## 요청 예시

기존 label-triggered 필드에 `message`를 추가한다. `subject`는 선택, `body`와 `bodyFormat`은 필수다.
`bodyFormat`은 `TEXT` 또는 `HTML`이다. 최상위 `userId`, `routingRef`는 생략 또는 null이다.
아래 시간을 실제 요청 시각으로 바꾸고, `expiresAt`은 미래 시각으로 지정한다.

```json
{
  "requestId": "test-request-001",
  "triggerId": "test-trigger-001",
  "tenantId": "ucware",
  "triggerType": "LABEL_MATCHED",
  "sourceRef": {
    "type": "MESSAGE",
    "ref": "test-source-001"
  },
  "recipients": [
    {
      "userId": "kipo3195@ucware",
      "voiceType": "D",
      "matchedLabelIds": [
        "label-001"
      ],
      "eligibleLabelIds": [
        "label-001"
      ]
    }
  ],
  "occurredAt": "2026-12-10T05:00:00Z",
  "expiresAt": "2026-12-10T05:05:00Z",
  "audioOptions": {
    "voiceType": "D"
  },
  "message": {
    "subject": "테스트 쪽지",
    "body": "내일 오전 10시에 회의가 있습니다.",
    "bodyFormat": "TEXT"
  }
}
```

JSON을 `test-message.json`으로 저장한 뒤 호출한다. `--data`를 사용하므로 구버전 curl에서도 사용할 수 있다.

```bash
curl -i 'http://127.0.0.1:8099/api/v1/test/message-audio-summaries/label-triggered' \
  -H 'Content-Type: application/json' \
  -H "X-Test-Api-Key: ${MESSAGE_AUDIO_SUMMARY_TEST_API_KEY}" \
  --data @test-message.json
```

## 식별자·재시도·복구

- 서버는 tenant와 입력 `sourceRef.ref`로 결정적인 `test-message:<UUID>`를 만들고 응답의 `sourceRef`에 반환한다.
  원본 메시지 키와 구분되며 실제 쪽지에 접근하지 않는다. 같은 테스트를 재시도할 때는 **원래 요청 JSON**을 그대로 사용한다.
- `requestId`와 `triggerId`는 기존 접수와 같은 식별자 공간을 사용한다. `test-request-*`, `test-trigger-*`처럼 별도 값을 쓴다.
  기존 접수와 충돌하면 409이며 덮어쓰지 않는다.
- 같은 tenant·입력 sourceRef에 다른 제목·본문·형식·수신자 집합을 보내면 409다. 내용을 바꿔 테스트하려면 sourceRef와 요청·트리거 ID를 새로 지정한다.
- 기존 API에 `test-message:`로 시작하는 키를 보내면 400이다. 테스트 키 조회 실패 시 Message owner로 우회하지 않는다.
- 테스트 원문은 DB에 보관하여 요청 종료·재시작 후에도 비동기 실행·복구에서 사용한다. 원문과 인증 키는 로그에 기록하지 않는다.
- 접수 중 예외 발생 시 원문 저장도 롤백한다. 정상적인 정책 거절·만료 응답은 테스트 원문을 남길 수 있다.
- 테스트 API는 기본 비활성이다. 비활성화 후 QUEUED 테스트 작업은 원본 조회를 진행하지 못하므로, 가능하면 작업 종료 후 끈다.
  다시 활성화하면 기존 스케줄러가 복구한다. 이미 준비된 RUNNING 실행은 기존 상태 조회·callback으로 처리한다.
- 자동 정리 기능은 추가하지 않았다. 재시도·복구가 필요한 동안 테스트 원문을 삭제하지 않는다.

## 오류와 검증 자료

오류는 RFC 9457 `application/problem+json`이다. 400은 요청 계약 오류, 403은 테스트 키 누락/불일치,
409는 불변 입력 충돌, 503은 정책·저장소 장애다.

계약: `postman/specs/message-audio-summary.openapi.json`.
저장 요청: `postman/collections/message-audio-summary-test/label-triggered.request.yaml`.
Postman에서는 `test_api_key`를 로컬 비밀 값으로 제공하고 정책이 허용된 tenant/user를 사용한다.
저장 요청은 매번 새 식별자와 현재 시각/5분 만료를 만들어 신규 접수를 확인한다.

자동 검증: `./gradlew test`. 테스트 API HTTP 검증과 실제 JDBC 저장·복구,
로컬 HTTP Omni 대역으로의 본문 전달 및 기존 callback 저장을 확인한다.
실제 운영 Message owner/Omni 연결·실제 음성 생성은 로컬 테스트의 검증 범위에 포함되지 않는다.
