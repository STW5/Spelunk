@AGENTS.md

## Claude Code 메모

- 전체 빌드와 테스트: `./gradlew test bootJar`
- 대상 테스트: `./gradlew test --tests 'spelunk.llm.ClaudeRuleModelTest'`처럼 클래스나 메서드를 지정합니다.
- 공개 데모 검증: `./gradlew fetchJpetstore` 후 `SPELUNK_JPETSTORE="$PWD/demo/jpetstore-6.4.0" ./gradlew test`
- 세션 시작: 작업 worktree 루트에서 `claude --model claude-opus-5-5 --effort medium --setting-sources project,local`을 실행합니다. Herdr 패널도 같은 명령과 작업 디렉터리를 씁니다. `/hooks`와 `/memory`로 이 저장소의 훅과 메모리가 로드됐는지 확인합니다.
- 저장소 훅은 [.claude/settings.json](.claude/settings.json)에 있고 `.env` 계열 편집을 막고 Claude 설정 JSON을 검증합니다. 범위와 개인 설정은 [기여 절차](CONTRIBUTING.md#claude-code-세션-설정)를 따릅니다.
