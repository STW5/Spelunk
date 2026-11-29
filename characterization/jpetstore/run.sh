#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
    printf '%s\n' 'usage: bash characterization/jpetstore/run.sh <observations.json>' >&2
    exit 2
fi

here=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
root=$(cd -- "$here/../.." && pwd)
tag=jpetstore-6.4.0
revision=8ca39c33ed99af075d5260e366f596da131440bc
upstream=https://github.com/mybatis/jpetstore-6.git
cached=${SPELUNK_JPETSTORE:-"$root/demo/$tag"}
work=$(mktemp -d "${TMPDIR:-/tmp}/spelunk-jpetstore.XXXXXX")
staged=
cleanup() {
    [[ -z "$staged" ]] || rm -f -- "$staged"
    rm -rf -- "$work"
}
trap cleanup EXIT

if git -C "$cached" rev-parse --verify "$tag^{commit}" >/dev/null 2>&1; then
    upstream=$cached
fi
git -c advice.detachedHead=false clone --quiet --no-local --depth 1 --branch "$tag" "$upstream" "$work/source"
if [[ $(git -C "$work/source" rev-parse HEAD) != "$revision" ]]; then
    printf '%s\n' "unexpected revision for $tag" >&2
    exit 1
fi

test_source=SpelunkOrderCharacterizationTest.java
cp -- "$here/$test_source" "$work/source/src/test/java/org/mybatis/jpetstore/web/controllers/$test_source"
(
    cd -- "$work/source"
    ./mvnw --batch-mode --no-transfer-progress -Dlicense.skip=true -Drewrite.skip=true \
        -Dtest=SpelunkOrderCharacterizationTest "-Dspelunk.observations=$work/observations.json" test
)
if [[ ! -s "$work/observations.json" ]]; then
    printf '%s\n' 'JUnit did not produce an observation report' >&2
    exit 1
fi

output=$1
mkdir -p -- "$(dirname -- "$output")"
if [[ -d "$output" ]]; then
    printf '%s\n' 'observation output must be a file' >&2
    exit 2
fi
staged=$(mktemp "${output}.tmp.XXXXXX")
cp -- "$work/observations.json" "$staged"
mv -- "$staged" "$output"
staged=
printf 'Observations: %s\n' "$output"
