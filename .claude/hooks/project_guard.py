#!/usr/bin/env python3
"""Spelunk 저장소용 Claude Code 편집 훅 (표준 라이브러리만 사용).

사용법: project_guard.py pre-edit | post-edit
  표준 입력으로 훅 이벤트 JSON을 받습니다.

pre-edit   Edit, Write, MultiEdit, NotebookEdit 대상이 어느 깊이에서든 .env 또는 .env.*
           (심볼릭 링크 대상 포함)이면 exit 2로 막습니다. 공유용 .env.example은 허용합니다.
post-edit  편집이 끝난 파일이 이 프로젝트의 .claude/settings.json 또는
           .claude/settings.local.json이면 JSON 문법만 확인합니다. 잘못되면 exit 2로
           수정 안내를 보냅니다. 파일 내용은 출력하지 않습니다.

셸 명령이 파일을 간접적으로 여는 경우(Bash의 python, sed -i 등)는 이 훅의 범위 밖입니다.
"""

import json
import os
import sys

EDIT_TOOLS = {"Edit", "Write", "MultiEdit", "NotebookEdit"}
SETTINGS_FILES = ("settings.json", "settings.local.json")
ALLOWED_ENV_NAMES = {".env.example"}


def _fail(message):
    sys.stderr.write(message + "\n")
    sys.exit(2)


def _read_event():
    try:
        event = json.load(sys.stdin)
    except (ValueError, UnicodeDecodeError):
        return None
    return event if isinstance(event, dict) else None


def _target_path(event):
    """절대 경로를 돌려주되 '..'와 심볼릭 링크 구성 요소는 접지 않습니다.

    os.path.normpath는 'link/..'를 어휘적으로 지워 파일 시스템 조회와 다른 위치를 가리킬 수
    있으므로, realpath가 원래 구성 요소를 조회 순서대로 해석하도록 그대로 둡니다.
    """
    tool_input = event.get("tool_input")
    if not isinstance(tool_input, dict):
        return None
    path = tool_input.get("file_path") or tool_input.get("notebook_path")
    if not isinstance(path, str) or not path:
        return None
    path = os.path.expanduser(path)
    if not os.path.isabs(path):
        cwd = event.get("cwd")
        base = cwd if isinstance(cwd, str) and cwd else os.getcwd()
        path = os.path.join(os.path.expanduser(base), path)
    return path


def _is_secret_env(path):
    name = os.path.basename(path).lower()
    if name in ALLOWED_ENV_NAMES:
        return False
    return name == ".env" or name.startswith(".env.")


def pre_edit(event):
    if event.get("tool_name") not in EDIT_TOOLS:
        return 0
    path = _target_path(event)
    if path is None:
        return 0
    for candidate in (os.path.normpath(path), os.path.realpath(path)):
        if _is_secret_env(candidate):
            _fail(
                "Spelunk 훅: .env 계열 파일 편집은 막혀 있습니다. "
                "공유할 키 이름은 .env.example에 적고 실제 값은 직접 관리하세요."
            )
    return 0


def _project_dir(event):
    root = os.environ.get("CLAUDE_PROJECT_DIR")
    if not root:
        cwd = event.get("cwd")
        root = cwd if isinstance(cwd, str) and cwd else os.getcwd()
    return os.path.realpath(os.path.expanduser(root))


def post_edit(event):
    if event.get("tool_name") not in EDIT_TOOLS:
        return 0
    path = _target_path(event)
    if path is None:
        return 0
    real = os.path.realpath(path)
    claude_dir = os.path.join(_project_dir(event), ".claude")
    watched = {os.path.join(claude_dir, name) for name in SETTINGS_FILES}
    if real not in watched:
        return 0
    label = ".claude/" + os.path.basename(real)
    try:
        with open(real, encoding="utf-8") as handle:
            data = json.load(handle)
    except FileNotFoundError:
        return 0
    except UnicodeDecodeError:
        _fail(f"Spelunk 훅: {label}가 UTF-8이 아닙니다. 편집은 이미 적용됐으니 UTF-8 JSON으로 다시 저장하세요.")
    except json.JSONDecodeError as error:
        _fail(
            f"Spelunk 훅: {label}가 올바른 JSON이 아닙니다 "
            f"({error.lineno}행 {error.colno}열: {error.msg}). "
            "편집은 이미 적용됐으니 같은 파일을 고쳐 유효한 JSON 객체로 되돌리세요."
        )
    except OSError:
        _fail(f"Spelunk 훅: {label}를 읽지 못했습니다. 파일 권한과 경로를 확인하세요.")
    if not isinstance(data, dict):
        _fail(f"Spelunk 훅: {label}의 최상위 값은 JSON 객체여야 합니다. 편집은 이미 적용됐으니 고쳐 주세요.")
    return 0


def main(argv):
    mode = argv[1] if len(argv) > 1 else ""
    if mode not in ("pre-edit", "post-edit"):
        _fail("Spelunk 훅: 사용법은 project_guard.py pre-edit|post-edit 입니다.")
    event = _read_event()
    if event is None:
        if mode == "pre-edit":
            _fail("Spelunk 훅: 훅 입력 JSON을 읽지 못해 편집을 막았습니다.")
        return 0
    return pre_edit(event) if mode == "pre-edit" else post_edit(event)


if __name__ == "__main__":
    sys.exit(main(sys.argv))
