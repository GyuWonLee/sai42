# GMS 실표본(AI·인프라 11-12 전달)

- `chat-200-stop.json`: `/chat/completions` HTTP 200 실응답(`finish_reason=stop`, 모델 `gpt-6.1-sol`). `temperature` 없이 보낸 요청.
- `chat-400-temperature-unsupported.json`: HTTP 400 실응답. `temperature: 0`을 보낸 진단 요청에 대한 거절(이 모델은 기본값 1만 지원).
  GMS 게이트웨이가 공급자 오류를 `{"message","statusCode","error":{...}}`로 감싸 돌려준다.

출처: AI·인프라 실측(합성 아님). 키·식별 정보는 들어 있지 않다. `/responses` 정상·incomplete 원문은 민감정보 점검 뒤 따로 전달 예정,
5xx·429·전송 중 잘림은 실측 미확보(합성 시험으로 둔다).
