# ADR 0008 — Antigravity 규칙 모델 연결

## 배경

Gemini CLI의 개인 Google 계정 로그인이 종료되면서 Antigravity 제품군으로 이전이 안내되었습니다. 기존 기본값인 Claude Code CLI와 `openai-compatible` API는 그대로 유지하면서, 토큰당 과금 없이 개인 Google 계정의 Google AI 플랜 쿼터로 규칙을 추출할 수 있는 연결이 필요했습니다. [이슈 #32](https://github.com/STW5/Spelunk/issues/32)

## 결정

- `SPELUNK_LLM_PROVIDER=antigravity`로 선택합니다. 구현은 `src/main/java/spelunk/llm/AntigravityRuleModel.java`에 두고, 공통 프로세스 실행은 `CliProcess.java`를 사용합니다.
- 설정 환경변수는 `SPELUNK_ANTIGRAVITY_EXECUTABLE`(기본 `agy`), `SPELUNK_ANTIGRAVITY_MODEL`(기본 `gemini-helium-high`, `agy models`로 목록 확인), `SPELUNK_ANTIGRAVITY_TIMEOUT`(기본 `PT5M`), `SPELUNK_ANTIGRAVITY_MAX_RESPONSE_BYTES`(기본 1,048,576바이트)입니다.
- `brew install --cask antigravity-cli`로 설치하고 `agy login`으로 로그인해 개인 Google 계정의 Google AI 플랜 쿼터를 사용합니다. 무료·Google AI Plus 등급은 주간 쿼터이며 Gemini Helium·Hydrogen 모델을 사용할 수 있습니다. 남은 쿼터는 `agy usage`로 확인합니다. [플랜 안내](https://antigravity.google/docs/plans/)
- 기존 기본값(`claude-code`)과 `openai-compatible`은 변경하지 않습니다. 전송 범위도 기존 provider와 동일하게 선택한 흐름의 소스, 재구성한 SQL, 분석 진단으로 한정하며 업무 코드에는 조직 승인 범위를 적용합니다. [모델 API 설정](../deployment.md#모델-api-설정)
- 안전장치로 프롬프트는 stdin으로만 전달해 프로세스 목록에 소스가 나타나지 않게 합니다. 빈 임시 폴더에서 `--no-server --mode plan --sandbox`로 실행하고, `GEMINI_API_KEY`·`GOOGLE_API_KEY`·`GOOGLE_GENAI_USE_VERTEXAI`·`GOOGLE_APPLICATION_CREDENTIALS`를 자식 환경에서 제거해 과금 API로 넘어가지 않게 합니다. 응답은 `structured_output`만 사용하며 오류 시 원문을 메시지에 넣지 않습니다. `/`로 시작하는 프롬프트는 agy가 명령으로 해석하므로 실행 전에 거부합니다.

## 대안과 절충점

| 대안 | 평가 |
| --- | --- |
| Gemini CLI | 개인 Google 계정 로그인이 종료되었습니다. |
| Gemini API 키 | 토큰당 과금이 발생합니다. |
| Claude Code CLI | 기존 기본값이며 Claude 구독이 필요합니다. |
| Antigravity CLI | 채택. 개인 Google 계정의 Google AI 플랜 쿼터를 사용해 토큰당 과금이 없습니다. |

agy에는 Claude Code의 `--tools ""`처럼 도구를 끄는 옵션이 없습니다. 격리는 plan 모드(읽기 전용), 터미널 sandbox, 빈 작업 폴더에 의존하며, 헤드리스 실행에서 권한이 필요한 도구 호출은 기다리지 않고 실패합니다. 소스 주석에 심은 지시가 읽기 도구를 유도할 가능성은 남아 있으므로, 업무 코드에는 조직이 승인한 범위에서만 사용합니다.

## 검증

`AntigravityRuleModelTest`를 포함한 `spelunk.llm` 테스트와 공개 JPetStore 검증을 포함한 전체 테스트가 통과했습니다.

실제 `agy`(`gemini-helium-high`)로 공개 JPetStore 6.4.0 `'POST /order/new'`를 분석했을 때 규칙 30건(`transition` 21, `output` 3, `branch` 3, `input` 2, `exception` 1)이 근거 인용 검증을 통과해 저장되었습니다. 회사 소스는 이 검증 범위 밖입니다.
