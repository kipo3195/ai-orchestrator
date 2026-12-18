# Message audio summary 순차 청크 다운로드

## 요청

```http
GET /api/v1/message-audio-summaries/{audioRef}/stream
X-Tenant-Id: ucware
X-User-Id: recipient-1
Accept: multipart/mixed, application/problem+json
```

`audioRef`는 READY 알림의 논리 음성 결과 ID다. 실행 ID나 개별 파일 ID가 아니다.
이 API는 인증된 내부 Client Ingress에서만 접근하도록 배치한다. 헤더의 tenant/user는 Ingress가 검증한 값이어야 한다.
Orchestrator는 tenant, 해당 generation에 연결된 eligible 수신자, 수신자가 요청한 음성 유형(D/S)을 확인한다.
식별자 불일치나 권한 없음은 정보 노출을 줄이기 위해 동일한 404로 응답한다.
파일 만료는 청크의 expiresAt을 기준으로 확인하며, 원래 트리거 요청의 expiresAt을 다운로드 만료로 사용하지 않는다.
기존 생성·알림의 상태와 재시도 횟수는 다운로드가 변경하지 않는다. DB 스키마 변경은 없다.

## 순서와 재시도

1. 처음 DB 조회에서 전체 `uiParts` 개수를 확인한다. 전체 스크립트가 없으면 즉시 `AUDIO_NOT_READY`로 종료한다. SCRIPT_READY를 기다리며 재조회하지 않는다.
2. 처음 확인한 generation/execution과 전체 청크 수에 고정한다. 준비된 파일 수를 전체 수로 사용하지 않는다.
3. 0번이 준비되어 있으면 즉시 Omni에서 받아 전달한다. 스크립트는 있으나 0번 파일이 없으면 청크 대기 정책을 적용한다.
4. 각 청크 전송과 `CHUNK_COMPLETE` 전송이 끝난 뒤 1초 후 다음 인덱스를 처음 조회한다. 다음 파일이 이미 준비되어 있어도 이 간격을 적용한다.
5. 파일이 없으면 1초마다 추가로 최대 5회 조회한다. 인덱스별 최초 확인을 포함해 최대 6회이며, 마지막 재조회에도 없으면 즉시 `CHUNK_WAIT_EXHAUSTED`로 종료한다. 인덱스가 바뀌면 횟수를 초기화한다.
6. 파일이 있는 경우 만료를 검사한 뒤 Omni GET을 정확히 한 번 실행한다. DB 장애, 생성 실패/취소, 만료, 다운로드 HTTP 오류, 바이트 수 불일치, 읽기 오류는 `AUDIO_STREAM_FAILED`로 즉시 종료한다. 이 오류들을 미준비로 취급하거나 자동 재다운로드하지 않는다.
7. 0부터 `totalChunks - 1`까지 완료한 경우에만 `COMPLETE`를 전달한다.

DB 조회는 하나의 SQL에서 스크립트 수, generation 상태, 현재 인덱스 메타데이터를 읽는다.
각 대기 후 DB를 새로 읽으므로 callback/status 동기화로 준비된 청크를 인식한다.
다운로드 자체가 Omni 실행 상태 폴링을 추가하거나 기존 실행 폴링 횟수를 소비하지는 않는다.
생성 callback/status가 DB에 반영되는 시점까지는 파일을 미준비로 판단한다.

## 성공 및 스트림 중간 오류 형식

HTTP 응답은 `200`, `Content-Type: multipart/mixed; boundary=audio-<random UUID>`이다.
`Cache-Control: no-store`, `X-Accel-Buffering: no`도 설정한다. HTTP 전체 Content-Length는 지정하지 않는다.
각 JSON 메시지는 독립적인 `application/json` 파트다. 청크 바이너리는 `application/octet-stream` 파트다.

파트 순서는 아래와 같다.

```text
METADATA JSON
바이너리 파트 (메타데이터 헤더 + index=0 음성 데이터)
CHUNK_COMPLETE JSON (index=0)
... 다음 인덱스 ...
COMPLETE JSON
최종 multipart boundary
```

JSON 예시:

```json
{"type":"METADATA","schemaVersion":2,"audioRef":"audio-d-1","totalChunks":5}
{"type":"CHUNK_COMPLETE","chunkIndex":0}
{"type":"COMPLETE","totalChunks":5}
```

바이너리 파트 헤더:

```http
Content-Type: application/octet-stream
X-Chunk-Index: 0
X-Audio-Format: wav
X-Expected-Size: 48000
X-Duration-Ms: 1200
```

개별 청크 메타데이터는 위의 **각 바이너리 파트 헤더**에 포함한다. HTTP 전체 응답 헤더가 아니다.
헤더 이름은 대소문자를 구분하지 않는다. 숫자는 10진수로 해석한다.

| 헤더 | 기존 CHUNK_METADATA JSON 필드 | 의미 |
| --- | --- | --- |
| X-Chunk-Index | chunkIndex | 0부터 시작하는 순번 |
| X-Audio-Format | format | wav, mp3 등 파일 포맷 |
| X-Expected-Size | sizeBytes | 예상 바이너리 크기(byte) |
| X-Duration-Ms | durationMs | 청크 재생 시간(ms) |

포맷 값은 비어 있지 않은 출력 가능한 ASCII로 제한한다. 줄바꿈 등 제어 문자가 있으면 헤더를 출력하지 않고 AUDIO_STREAM_FAILED로 처리한다.
별도 CHUNK_METADATA JSON 파트와 그에 따른 JSON 직렬화·파트 출력·flush는 제거했다.
바이너리 스트리밍은 기존대로 버퍼 단위로 전달한다.

바이너리 파트에는 Content-Length를 지정하지 않는다. Omni 읽기가 도중에 실패하면 해당 파트를 닫고 오류 JSON 파트를 보낼 수 있도록 하기 위함이다.
Ingress는 경계 문자열을 처리하는 **바이너리 안전한 multipart 파서**로 읽어야 한다. TCP/HTTP 수신 버퍼 경계가 파트 경계와 같다고 가정하면 안 된다.
크기와 청크 순서를 검증하고 `CHUNK_COMPLETE`를 받은 청크만 완료로 확정한다.
각 WAV는 독립 파일이며 단순 이어 붙인 결과를 단일 WAV로 취급하지 않는다.

오류 예시:

```json
{"type":"ERROR","errorType":"orchestrator:chunk-wait-exhausted","title":"Audio chunk wait exhausted","detail":"Audio chunk wait limit exceeded","code":"CHUNK_WAIT_EXHAUSTED","chunkIndex":1,"retryCount":5,"lastCompletedChunkIndex":0}
```

`AUDIO_STREAM_FAILED`는 `errorType=orchestrator:audio-stream-failed`, `title=Audio stream failed`, `detail=Audio download could not be completed`로 보낸다.
`type=ERROR`는 multipart 이벤트 종류이며 `errorType`은 오류별 고정 식별자다.
`retryCount`는 현재 인덱스에서 실제 추가 조회를 수행한 횟수이며 최초 확인을 제외한다.
첫 파일 도중 실패하면 `lastCompletedChunkIndex=-1`이다.
오류 파트 뒤에는 최종 boundary를 전송하며 COMPLETE는 전송하지 않는다.
현재 바이너리 파트가 일부만 수신되었다면 그 청크는 미완료로 처리한다. 이미 재생된 바이트의 복구는 보장하지 않는다.
스트림 내부 오류는 HTTP Problem Details 응답이 아니므로 `status` 필드를 넣지 않는다. HTTP 상태는 이미 200으로 확정되었을 수 있다.

연결 단절이나 전체 요청 타임아웃처럼 오류 파트 자체를 보낼 수 없는 상황도 있다.
**HTTP 200이나 EOF만으로 전체 성공을 판단하지 않는다. 유효한 COMPLETE와 최종 boundary까지 확인해야 한다.**
Ingress 연결 종료가 write 실패로 감지되면 upstream 스트림을 닫고 추가 청크를 요청하지 않는다.
대기 중의 연결 종료는 즉시 감지되지 않을 수 있으며 다음 write 또는 요청 타임아웃에서 정리된다.
다운로드 연결 실패가 generation 실패로 기록되지는 않는다.

## 응답 시작 전 오류

| HTTP 상태 | code | 의미 |
| --- | --- | --- |
| 400 | INVALID_AUDIO_DOWNLOAD_REQUEST | 필수 헤더 누락 또는 잘못된 요청 |
| 404 | AUDIO_NOT_FOUND | 결과 없음 또는 해당 수신자에게 접근 불가 |
| 409 | AUDIO_NOT_READY | 최초 조회에 전체 스크립트 없음 |
| 503 | AUDIO_STREAM_FAILED | 최초 DB 조회 장애, 생성 실패, 다운로드 실행 자원 부족 등 |

JSON 오류 응답은 RFC 9457 `application/problem+json`이다.
`type`은 `orchestrator:` 접두어와 `code`를 소문자 kebab-case로 변환한 값으로 구성한 오류별 고정 식별자다(예: `orchestrator:invalid-audio-download-request`, `orchestrator:audio-not-ready`). 상태 코드는 HTTP 응답에만 포함하고 JSON 본문에는 `status` 필드를 넣지 않는다.
응답을 시작한 이후 청크 대기 초과 또는 기타 장애는 위의 ERROR 파트로 전달된다.

## Omni 임시 다운로드 계약과 설정

현재 경로는 Omni와 합의하기 전의 **임시 계약**이다. 실제 서버가 이 API를 제공하는지는 별도 확인해야 한다.

```http
GET {baseUrl}/ai/v1/message-audio-summary/audio/{audioRef}/chunks/{chunkIndex}
X-Tenant-Id: <tenant>
X-API-Key: <existing AI_API_KEY, when configured>
Accept: application/octet-stream, audio/*
Accept-Encoding: identity
```

Omni는 200과 `audio/*` 또는 `application/octet-stream` 본문을 반환해야 한다.
Content-Length가 있으면 저장된 sizeBytes와 같아야 하고, 없더라도 실제 수신 바이트 수를 검증한다.
404를 포함한 200 외 모든 상태, 잘못된 Content-Type, 크기 불일치는 일반 다운로드 실패다. 리다이렉트를 따라가지 않는다.
개별 파일을 8KiB 버퍼로 바로 중계하며 전체 파일을 메모리나 디스크에 저장하지 않는다.

```properties
omni-ai.message-audio-summary.download.base-url=${omni-ai.base-url}
omni-ai.message-audio-summary.download.path=/ai/v1/message-audio-summary/audio/{audioRef}/chunks/{chunkIndex}
omni-ai.message-audio-summary.download.connect-timeout=3s
omni-ai.message-audio-summary.download.read-timeout=5s
omni-ai.message-audio-summary.download.stream-timeout=2m
omni-ai.message-audio-summary.download.pool-size=4
```

경로에는 `{audioRef}` + `{chunkIndex}` 또는 `{chunkRef}`를 사용할 수 있다.
예: `/ai/v1/files/{chunkRef}/download`. 각 참조는 URL 인코딩하며 DB의 chunkRef를 임의의 다운로드 URL로 직접 사용하지 않는다.
인증은 기존 `service-api-keys.ai.header-name/value`를 사용한다.
1초와 추가 재조회 5회는 요구사항의 고정 정책이다.
전용 다운로드 실행기는 기본 동시 연결 4개이고 대기 큐는 없다. 생성 작업 실행기와 분리한다.
read-timeout은 upstream 읽기 대기 제한이며 stream-timeout은 전체 비동기 요청 제한이다.
프록시도 스트리밍 버퍼링을 끄고 응답/유휴 타임아웃을 맞춰야 한다. X-Accel-Buffering은 모든 프록시에서 동작하는 보장이 없다.

## 호출 확인 및 후속 연동

```bash
curl --no-buffer \
  -H 'X-Tenant-Id: ucware' \
  -H 'X-User-Id: recipient-1' \
  -H 'Accept: multipart/mixed, application/problem+json' \
  'http://localhost:8080/api/v1/message-audio-summaries/audio-d-1/stream' \
  --output /tmp/audio-summary.multipart
```

이 출력은 단일 음성 파일이 아닌 multipart 원문이다.

1. Omni 팀과 실제 다운로드 경로, 식별자, 인증, Content-Type, 크기 계약을 확정하고 설정을 조정한다.
2. Ingress에서 multipart 파싱, 순서·크기 검증, CHUNK_COMPLETE/COMPLETE/ERROR 처리를 구현한다.
3. 실제 프록시 경유로 첫 청크 즉시 수신, 1초 대기, 준비 지연, 부분 파일 오류, 연결 종료를 확인한다.
4. 외부 사용자가 tenant/user 헤더를 임의로 지정해 내부 API에 접근하지 못하도록 기존 내부 인증 경계를 적용한다.

테스트는 관련 서비스, MVC 응답, H2 조회, 로컬 HTTP 가짜 Omni 서버 범위에서 수행한다. 실제 Omni/Ingress/프록시 검증은 포함하지 않는다.

## 기존 JSON 청크 메타데이터 형식에서 변경할 부분

이번 스트림 형식의 METADATA.schemaVersion은 **2**다. 기존 schemaVersion=1의 CHUNK_METADATA JSON 파트는 더 이상 전송하지 않는다.

1. Ingress는 최초 METADATA에서 schemaVersion=2를 확인한다. 전체 청크 수는 기존처럼 totalChunks에서 읽는다.
2. CHUNK_METADATA JSON을 기다리는 로직을 제거한다. application/octet-stream 파트를 만나면 위의 네 헤더에서 해당 청크 정보를 읽는다.
3. 헤더를 읽은 직후 해당 파트 본문을 음성 데이터로 처리한다. 바이트 수와 순서를 확인하고 CHUNK_COMPLETE 수신 시에만 청크 완료로 확정한다.
4. COMPLETE/ERROR 처리와 최종 boundary 검증은 유지한다. Ingress가 하위 클라이언트에 기존 JSON 파트를 전달했다면 그 클라이언트의 파서도 함께 변경해야 한다.
5. 구버전도 처리해야 하는 Ingress는 schemaVersion으로 분기하거나, 새 형식을 처리할 수 있는 Ingress/클라이언트를 먼저 준비한 뒤 Orchestrator를 배포한다.

이번 변경은 Orchestrator 응답 작성·HTTP 응답 테스트·OpenAPI·가이드에 적용했다. Ingress 및 하위 클라이언트 코드는 이 저장소에서 변경하지 않았다.
