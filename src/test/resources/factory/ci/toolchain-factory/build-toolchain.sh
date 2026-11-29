#!/usr/bin/env bash
# 중앙 신뢰 factory 의 조합 이미지 생성 job (spec 7.2). 배포시스템이 보낸 trigger 변수(재료 ID·SHA-256·내부 상대위치·
# 버전·specHash·승인 commit)만 입력으로 쓰고, 승인 commit 의 recipe 로 네트워크 없이 조립·push 한 뒤 attestation JSON 을 남긴다.
#
# trigger 변수(비밀 없음): TOOLCHAIN_ATTEMPT_ID TOOLCHAIN_FAMILY TOOLCHAIN_SPEC_HASH TOOLCHAIN_RECIPE_HASH TOOLCHAIN_IMAGE_TAG
#   TOOLCHAIN_FACTORY_COMMIT TOOLCHAIN_JDK_VENDOR TOOLCHAIN_JDK_VERSION TOOLCHAIN_TOOL_VERSION TOOLCHAIN_BASE_IMAGE TOOLCHAIN_OS
#   TOOLCHAIN_ARCH, TOOLCHAIN_JDK_MATERIAL / TOOLCHAIN_TOOL_MATERIAL = "<id>:<sha256>:<RAW 저장소>:<상대경로>",
#   TOOLCHAIN_BASE_MATERIAL = "<id>:<sha256>"
# 위치·대상은 환경 변수가 아니라 승인 commit 에 들어 있는 factory/factory.conf(recipe hash 대상)에서만 읽는다:
#   TOOLCHAIN_NEXUS_URL, TOOLCHAIN_RAW_REPOSITORIES, TOOLCHAIN_REGISTRY_REPOSITORY, TOOLCHAIN_REGISTRY_INSECURE.
#   pipeline 변수로 같은 이름을 넘겨도 무시된다. 저장소 루트·출력 위치는 이 스크립트 위치로 정한다.
# factory 프로젝트 보호·masked 변수(자격 증명만): TOOLCHAIN_NEXUS_USER/TOOLCHAIN_NEXUS_PASSWORD(읽기 전용),
#   TOOLCHAIN_REGISTRY_USER/TOOLCHAIN_REGISTRY_PASSWORD(toolchain 저장소 push 전용). 공백·제어 문자가 든 값은 거절한다.
# Docker CLI 실행 이미지 요구: bash 4+, curl, GNU grep, coreutils(sha256sum·base64·mktemp·cut·tr·head), sed, awk, docker CLI.
# 비밀값은 인수·로그·artifact 에 쓰지 않는다(netrc 0600 임시 파일, docker login --password-stdin).
set -euo pipefail
die() { echo "toolchain-factory: $*" >&2; exit 1; }
need() { local name="$1" pattern="$2"; local value="${!name:-}"; [[ "$value" =~ ^($pattern)$ ]] || die "$name 형식이 올바르지 않습니다"; }
sha() { sha256sum | cut -c1-64; }
nsha() { tr -d '\r' < "$1" | sha; }

for tool in curl grep sed awk tr cut head sha256sum base64 mktemp docker; do
  command -v "$tool" > /dev/null || die "Docker CLI 실행 이미지에 $tool 이 없습니다(bash·curl·GNU grep·coreutils·sed·awk·docker 필요)"
done
grep --version 2>/dev/null | head -n 1 | grep -q 'GNU grep' || die 'GNU grep 이 필요합니다'
(( BASH_VERSINFO[0] >= 4 )) || die 'bash 4 이상이 필요합니다'

# 저장소 루트 = 이 스크립트의 상위 디렉터리. 환경 변수로 바꿀 수 없다.
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
out="$root"

# 승인 commit 고정 설정(factory/factory.conf). source 하지 않고 허용 키만 엄격히 읽는다.
conf="$root/factory/factory.conf"
[[ -f "$conf" && ! -L "$conf" ]] || die 'factory/factory.conf 가 없습니다(assemble-factory-project.sh 로 만드세요)'
cfg_nexus=''; cfg_raw=''; cfg_registry=''; cfg_insecure=0
while IFS= read -r line || [[ -n "$line" ]]; do
  line="${line%$'\r'}"
  [[ -z "$line" || "$line" == \#* ]] && continue
  [[ "$line" =~ ^([A-Z_]+)=(.*)$ ]] || die "factory.conf 형식 오류: $line"
  key="${BASH_REMATCH[1]}"; value="${BASH_REMATCH[2]}"
  case "$key" in
    TOOLCHAIN_NEXUS_URL) [[ "$value" =~ ^https?://[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*(:[0-9]{1,5})?$ ]] || die 'factory.conf TOOLCHAIN_NEXUS_URL 형식 오류'; cfg_nexus="$value" ;;
    TOOLCHAIN_RAW_REPOSITORIES) [[ "$value" =~ ^[A-Za-z0-9_-][A-Za-z0-9._-]{0,59}( [A-Za-z0-9_-][A-Za-z0-9._-]{0,59})*$ ]] || die 'factory.conf TOOLCHAIN_RAW_REPOSITORIES 형식 오류'; cfg_raw="$value" ;;
    TOOLCHAIN_REGISTRY_REPOSITORY) cfg_registry="$value" ;;
    TOOLCHAIN_REGISTRY_INSECURE) [[ "$value" =~ ^[01]$ ]] || die 'factory.conf TOOLCHAIN_REGISTRY_INSECURE 는 0 또는 1'; cfg_insecure="$value" ;;
    *) die "factory.conf 에 알 수 없는 키: $key" ;;
  esac
done < "$conf"
[[ -n "$cfg_nexus" && -n "$cfg_raw" && -n "$cfg_registry" ]] || die 'factory.conf 에 필수 값이 빠졌습니다'
# 이미지 저장소: host[:port]/경로, 각 경로 조각에 . 또는 .. 금지
image_repo_ok() {
  local value="$1" part
  [[ "$value" =~ ^[a-z0-9-]+(\.[a-z0-9-]+)*(:[0-9]{1,5})?(/[a-z0-9._-]{1,64}){1,6}$ ]] || return 1
  IFS=/ read -r -a parts <<< "${value#*/}"
  for part in "${parts[@]}"; do [[ "$part" != . && "$part" != .. && "$part" =~ ^[a-z0-9] ]] || return 1; done
}
image_repo_ok "$cfg_registry" || die 'factory.conf TOOLCHAIN_REGISTRY_REPOSITORY 형식 오류'
registry_host="${cfg_registry%%/*}"

need TOOLCHAIN_ATTEMPT_ID '[0-9a-f-]{36}'
need TOOLCHAIN_FAMILY 'MAVEN|GRADLE|TOMCAT_RUNTIME|NODE|JDK|JAVA_RUNTIME'
need TOOLCHAIN_SPEC_HASH '[0-9a-f]{64}'
need TOOLCHAIN_RECIPE_HASH '[0-9a-f]{64}'
need TOOLCHAIN_IMAGE_TAG '[a-z-]{3,20}-[0-9a-f]{64}-[0-9a-f]{8}'
need TOOLCHAIN_FACTORY_COMMIT '[0-9a-f]{40}'
need TOOLCHAIN_JDK_VENDOR '[A-Za-z0-9._+-]{1,64}'
need TOOLCHAIN_JDK_VERSION '[A-Za-z0-9._+-]{1,64}'
if [[ "$TOOLCHAIN_FAMILY" == JDK || "$TOOLCHAIN_FAMILY" == JAVA_RUNTIME ]]; then need TOOLCHAIN_TOOL_VERSION '[A-Za-z0-9._+-]{1,64}'; else need TOOLCHAIN_TOOL_VERSION '[0-9]{1,2}\.[0-9]{1,3}(\.[0-9]{1,3})?'; fi
need TOOLCHAIN_BASE_IMAGE '[a-z0-9][a-z0-9._:/-]*@sha256:[0-9a-f]{64}'
need TOOLCHAIN_OS 'linux'
need TOOLCHAIN_ARCH 'amd64|arm64'
loc='[1-9][0-9]{0,18}:[0-9a-f]{64}:[A-Za-z0-9_-][A-Za-z0-9._-]{0,59}:[A-Za-z0-9._+-]{1,128}(/[A-Za-z0-9._+-]{1,128}){0,15}'
need TOOLCHAIN_JDK_MATERIAL "$loc"
need TOOLCHAIN_TOOL_MATERIAL "$loc"
need TOOLCHAIN_BASE_MATERIAL '[1-9][0-9]{0,18}:[0-9a-f]{64}'
need CI_PIPELINE_ID '[0-9]{1,19}'
need CI_JOB_ID '[0-9]{1,19}'
need CI_COMMIT_SHA '[0-9a-f]{40}'
[[ "$TOOLCHAIN_IMAGE_TAG" == *"-$TOOLCHAIN_SPEC_HASH-${TOOLCHAIN_ATTEMPT_ID:0:8}" ]] || die 'image tag 가 specHash·attempt 와 다릅니다'
# 빌드 전에 승인 commit 을 확인한다(다른 commit 의 recipe 로 만들고 push 한 뒤에야 버려지는 일을 막는다).
[[ "$CI_COMMIT_SHA" == "$TOOLCHAIN_FACTORY_COMMIT" ]] || die "승인된 factory commit($TOOLCHAIN_FACTORY_COMMIT)이 아닌 commit($CI_COMMIT_SHA)에서 실행됐습니다"
[[ "${TOOLCHAIN_BASE_IMAGE%%/*}" == "$registry_host" ]] || die "base 이미지는 내부 registry($registry_host)의 것만 씁니다"
image_repo_ok "${TOOLCHAIN_BASE_IMAGE%@sha256:*}" || die 'base 이미지 저장소 이름 형식 오류'
[[ "${TOOLCHAIN_BASE_IMAGE##*@sha256:}" == "${TOOLCHAIN_BASE_MATERIAL#*:}" ]] || die 'base 이미지 digest 가 승인 재료와 다릅니다'

# 1. 승인 commit 의 recipe 원문 hash (배포시스템 ToolchainFactoryTemplateService.recipeHash 와 같은 규칙)
files=(.gitlab-ci.yml factory/build-toolchain.sh factory/factory.conf factory/version-probe.sh)
case "$TOOLCHAIN_FAMILY" in
  MAVEN) files+=(recipes/maven/Dockerfile.recipe); recipe="recipes/maven/Dockerfile.recipe" ;;
  GRADLE) files+=(recipes/gradle/Dockerfile.recipe); recipe="recipes/gradle/Dockerfile.recipe" ;;
  NODE) files+=(recipes/node/Dockerfile.recipe); recipe="recipes/node/Dockerfile.recipe"; need TOOLCHAIN_NODE_MANAGER 'npm|yarn' ;;
  JDK) files+=(recipes/jdk/Dockerfile.recipe); recipe="recipes/jdk/Dockerfile.recipe" ;;
  JAVA_RUNTIME) files+=(recipes/java-runtime/Dockerfile.recipe); recipe="recipes/java-runtime/Dockerfile.recipe" ;;
  TOMCAT_RUNTIME) files+=(recipes/tomcat/Dockerfile.recipe recipes/tomcat/server.xml recipes/tomcat/setenv.sh); recipe="recipes/tomcat/Dockerfile.recipe" ;;
esac
recipe_hash="$(for f in $(printf '%s\n' "${files[@]}" | LC_ALL=C sort); do
  [[ -f "$root/$f" && ! -L "$root/$f" ]] || die "recipe 파일 없음: $f"; printf '%s\n%s\n' "$f" "$(nsha "$root/$f")"; done | sha)"
[[ "$recipe_hash" == "$TOOLCHAIN_RECIPE_HASH" ]] || die "recipe hash 불일치(요청 $TOOLCHAIN_RECIPE_HASH, commit $recipe_hash)"
recipe_revision="$(nsha "$root/$recipe")"

# 2. canonical spec 재계산 (배포시스템 ToolchainSpec.canonicalJson 과 같은 키 순서)
IFS=: read -r jdk_id jdk_sha jdk_repo jdk_path <<< "$TOOLCHAIN_JDK_MATERIAL"
IFS=: read -r tool_id tool_sha tool_repo tool_path <<< "$TOOLCHAIN_TOOL_MATERIAL"
IFS=: read -r base_id base_sha <<< "$TOOLCHAIN_BASE_MATERIAL"
if [[ "$TOOLCHAIN_FAMILY" == JDK || "$TOOLCHAIN_FAMILY" == JAVA_RUNTIME ]]; then
  [[ "$jdk_id:$jdk_sha" == "$tool_id:$tool_sha" ]] || die 'JDK-only 재료가 일치하지 않습니다'
  jdk_kind=BUILD; [[ "$TOOLCHAIN_FAMILY" != JAVA_RUNTIME ]] || jdk_kind=RUNTIME
  canonical="$(printf '{"arch":"%s","baseImage":"%s","family":"%s","jdkArchiveSha256":"%s","jdkVendor":"%s","jdkVersion":"%s","kind":"%s","os":"%s","recipeRevision":"%s","schemaVersion":"1"}' \
    "$TOOLCHAIN_ARCH" "$TOOLCHAIN_BASE_IMAGE" "$TOOLCHAIN_FAMILY" "$jdk_sha" "$TOOLCHAIN_JDK_VENDOR" "$TOOLCHAIN_JDK_VERSION" "$jdk_kind" "$TOOLCHAIN_OS" "$recipe_revision")"
elif [[ "$TOOLCHAIN_FAMILY" == NODE ]]; then
  canonical="$(printf '{"arch":"%s","baseImage":"%s","family":"NODE","kind":"BUILD","managerArchiveSha256":"%s","managerVersion":"%s","nodeArchiveSha256":"%s","nodeManager":"%s","nodeVersion":"%s","os":"%s","recipeRevision":"%s","schemaVersion":"1"}' \
    "$TOOLCHAIN_ARCH" "$TOOLCHAIN_BASE_IMAGE" "$tool_sha" "$TOOLCHAIN_TOOL_VERSION" "$jdk_sha" "$TOOLCHAIN_NODE_MANAGER" \
    "$TOOLCHAIN_JDK_VERSION" "$TOOLCHAIN_OS" "$recipe_revision")"
elif [[ "$TOOLCHAIN_FAMILY" == TOMCAT_RUNTIME ]]; then
  config_revision="$({ tr -d '\r' < "$root/recipes/tomcat/server.xml"; printf '\0'; tr -d '\r' < "$root/recipes/tomcat/setenv.sh"; } | sha)"
  canonical="$(printf '{"arch":"%s","baseImage":"%s","configRevision":"%s","family":"TOMCAT_RUNTIME","jreArchiveSha256":"%s","jreVendor":"%s","jreVersion":"%s","kind":"RUNTIME","os":"%s","recipeRevision":"%s","schemaVersion":"1","tomcatArchiveSha256":"%s","tomcatVersion":"%s"}' \
    "$TOOLCHAIN_ARCH" "$TOOLCHAIN_BASE_IMAGE" "$config_revision" "$jdk_sha" "$TOOLCHAIN_JDK_VENDOR" "$TOOLCHAIN_JDK_VERSION" \
    "$TOOLCHAIN_OS" "$recipe_revision" "$tool_sha" "$TOOLCHAIN_TOOL_VERSION")"
else
  tool_name="$(printf '%s' "$TOOLCHAIN_FAMILY" | tr 'A-Z' 'a-z')"
  canonical="$(printf '{"arch":"%s","baseImage":"%s","family":"%s","jdkArchiveSha256":"%s","jdkVendor":"%s","jdkVersion":"%s","kind":"BUILD","os":"%s","recipeRevision":"%s","schemaVersion":"1","toolArchiveSha256":"%s","toolName":"%s","toolVersion":"%s"}' \
    "$TOOLCHAIN_ARCH" "$TOOLCHAIN_BASE_IMAGE" "$TOOLCHAIN_FAMILY" "$jdk_sha" "$TOOLCHAIN_JDK_VENDOR" "$TOOLCHAIN_JDK_VERSION" \
    "$TOOLCHAIN_OS" "$recipe_revision" "$tool_sha" "$tool_name" "$TOOLCHAIN_TOOL_VERSION")"
fi
[[ "$(printf '%s' "$canonical" | sha)" == "$TOOLCHAIN_SPEC_HASH" ]] || die 'specHash 재계산 불일치(재료·버전·recipe revision 확인)'
material_hash="$(printf 'base=%s:%s\njdk=%s:%s\ntool=%s:%s\n' "$base_id" "$base_sha" "$jdk_id" "$jdk_sha" "$tool_id" "$tool_sha" | sha)"

# 3. 재료 받기: 허용 RAW 저장소만, 받은 bytes 의 SHA-256 확인
allowed=" $cfg_raw "
work="$(mktemp -d)"; trap 'rm -rf "$work"' EXIT
chmod 700 "$work"; mkdir "$work/context"
netrc=()
no_space() { [[ "$2" =~ ^[^[:space:][:cntrl:]#]+$ ]] || die "$1 에 공백·제어 문자·# 이 있어 netrc 로 안전하게 전달할 수 없습니다. 다른 값을 쓰세요"; }
if [[ -n "${TOOLCHAIN_NEXUS_USER:-}" ]]; then
  no_space TOOLCHAIN_NEXUS_USER "$TOOLCHAIN_NEXUS_USER"; no_space TOOLCHAIN_NEXUS_PASSWORD "${TOOLCHAIN_NEXUS_PASSWORD:-}"
  host="${cfg_nexus#*://}"; host="${host%%:*}"
  ( umask 077; printf 'machine %s login %s password %s\n' "$host" "$TOOLCHAIN_NEXUS_USER" "${TOOLCHAIN_NEXUS_PASSWORD:-}" > "$work/netrc" )
  netrc=(--netrc-file "$work/netrc")
fi
fetch() { # repo path sha target
  [[ "$allowed" == *" $1 "* ]] || die "허용되지 않은 RAW 저장소: $1"
  [[ "$1" != . && "$1" != .. ]] || die "RAW 저장소 이름 오류: $1"
  [[ "/$2/" != *"/../"* && "/$2/" != *"/./"* ]] || die "상대경로 오류: $2"
  curl -fsS --proto '=http,https' --max-redirs 0 "${netrc[@]}" -o "$4" "$cfg_nexus/repository/$1/$2" || die "재료 다운로드 실패: $1/$2"
  [[ "$(sha < "$4")" == "$3" ]] || die "재료 SHA-256 불일치: $1/$2"
}
if [[ "$TOOLCHAIN_FAMILY" == JDK || "$TOOLCHAIN_FAMILY" == JAVA_RUNTIME ]]; then
  fetch "$jdk_repo" "$jdk_path" "$jdk_sha" "$work/context/jdk.tar.gz"
  build_args=(--build-arg "JDK_ARCHIVE_SHA256=$jdk_sha" --build-arg "JDK_VERSION=$TOOLCHAIN_JDK_VERSION"
    --build-arg "TOOLCHAIN_SPEC_HASH=$TOOLCHAIN_SPEC_HASH")
elif [[ "$TOOLCHAIN_FAMILY" == NODE ]]; then
  fetch "$jdk_repo" "$jdk_path" "$jdk_sha" "$work/context/node.tar.gz"
  fetch "$tool_repo" "$tool_path" "$tool_sha" "$work/context/manager.tar.gz"
  build_args=(--build-arg "NODE_ARCHIVE_SHA256=$jdk_sha" --build-arg "MANAGER_ARCHIVE_SHA256=$tool_sha"
    --build-arg "NODE_VERSION=$TOOLCHAIN_JDK_VERSION" --build-arg "MANAGER_VERSION=$TOOLCHAIN_TOOL_VERSION"
    --build-arg "MANAGER_NAME=$TOOLCHAIN_NODE_MANAGER" --build-arg "TOOLCHAIN_SPEC_HASH=$TOOLCHAIN_SPEC_HASH")
elif [[ "$TOOLCHAIN_FAMILY" == TOMCAT_RUNTIME ]]; then
  fetch "$jdk_repo" "$jdk_path" "$jdk_sha" "$work/context/jre.tar.gz"
  fetch "$tool_repo" "$tool_path" "$tool_sha" "$work/context/tomcat.tar.gz"
  cp "$root/recipes/tomcat/server.xml" "$root/recipes/tomcat/setenv.sh" "$work/context/"
  build_args=(--build-arg "JRE_ARCHIVE_SHA256=$jdk_sha" --build-arg "TOMCAT_ARCHIVE_SHA256=$tool_sha"
    --build-arg "JRE_VERSION=$TOOLCHAIN_JDK_VERSION" --build-arg "TOMCAT_VERSION=$TOOLCHAIN_TOOL_VERSION"
    --build-arg "RUNTIME_SPEC_HASH=$TOOLCHAIN_SPEC_HASH")
else
  fetch "$jdk_repo" "$jdk_path" "$jdk_sha" "$work/context/jdk.tar.gz"
  fetch "$tool_repo" "$tool_path" "$tool_sha" "$work/context/tool.archive"
  build_args=(--build-arg "JDK_ARCHIVE_SHA256=$jdk_sha" --build-arg "TOOL_ARCHIVE_SHA256=$tool_sha"
    --build-arg "JDK_VERSION=$TOOLCHAIN_JDK_VERSION" --build-arg "TOOL_VERSION=$TOOLCHAIN_TOOL_VERSION"
    --build-arg "TOOLCHAIN_SPEC_HASH=$TOOLCHAIN_SPEC_HASH")
fi
cp "$root/$recipe" "$work/Dockerfile.recipe"

# 4. base 는 digest 로만. 없으면 내부 registry 에서 digest pull(외부 이름 해석 없음)
# r17 D4: 익명 접근을 끈 Nexus 에서는 pull 도 인증이 필요하다. 로그인을 push 직전이 아니라 pull 전에 한다.
# 자격 증명은 job 전용 DOCKER_CONFIG(작업 폴더, 종료 시 삭제)에만 남고 Runner 호스트의 docker 설정은 건드리지 않는다.
export DOCKER_CONFIG="$work/docker-config"; mkdir "$DOCKER_CONFIG"; chmod 700 "$DOCKER_CONFIG" 2>/dev/null || true
if [[ -n "${TOOLCHAIN_REGISTRY_USER:-}" ]]; then
  printf '%s' "${TOOLCHAIN_REGISTRY_PASSWORD:-}" | docker login --username "$TOOLCHAIN_REGISTRY_USER" --password-stdin "$registry_host" > /dev/null \
    || die "내부 registry($registry_host) 로그인에 실패했습니다. TOOLCHAIN_REGISTRY_USER/PASSWORD 와 Nexus 권한을 확인하세요."
fi
base_host="${TOOLCHAIN_BASE_IMAGE%%/*}"
if ! docker image inspect "$TOOLCHAIN_BASE_IMAGE" > /dev/null 2>&1; then
  docker pull "$TOOLCHAIN_BASE_IMAGE" > /dev/null \
    || die "base 이미지를 받지 못했습니다: $TOOLCHAIN_BASE_IMAGE$([[ "$base_host" == "$registry_host" ]] || printf ' (게시 registry 와 다른 %s 에는 로그인하지 않습니다)' "$base_host")"
fi
tag="$cfg_registry:$TOOLCHAIN_IMAGE_TAG"
# BuildKit 은 provenance/SBOM attestation 을 붙이면 다중 manifest index 를 push 한다. 조합 이미지는 단일 플랫폼 manifest 여야 한다.
build_help="$(docker build --help 2>/dev/null || true)"
single=(); [[ "$build_help" != *--provenance* ]] || single=(--provenance=false --sbom=false)
docker build --pull=false --network=none "${single[@]}" -f "$work/Dockerfile.recipe" \
  --build-arg "BASE_IMAGE=$TOOLCHAIN_BASE_IMAGE" "${build_args[@]}" -t "$tag" "$work/context"

# 5. 실제 도구 버전 probe + 1차 판정. image 가 만든 출력은 신뢰하지 않는다: 권한 없는 사용자·읽기 전용·capability 없음·
#    네트워크 없음으로 실행하고, 결과는 base64 로만 받아 엄격한 형식 검사 뒤 해독한다.
docker run --rm -i --pull never --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --user 65534:65534 --tmpfs /tmp:rw,nosuid,nodev,size=64m -e HOME=/tmp --entrypoint sh \
  "$tag" -s "$TOOLCHAIN_FAMILY" "${TOOLCHAIN_NODE_MANAGER:-}" < "$root/factory/version-probe.sh" > "$work/tools.json"
b64='[A-Za-z0-9+/]*={0,2}'   # POSIX ERE 반복 상한(255) 때문에 길이는 아래에서 따로 확인
tools_line="$(head -c 65536 "$work/tools.json" | tr -d '\r\n')"
[[ "$tools_line" =~ ^\{\"family\":\"$TOOLCHAIN_FAMILY\",\"java\":\"($b64)\",\"tool\":\"($b64)\"\}$ ]] \
  || die 'version probe 출력 형식이 올바르지 않습니다(base64 JSON 한 줄)'
java_b64="$(printf '%s' "$tools_line" | sed -e 's/.*"java":"\([^"]*\)".*/\1/')"
tool_b64="$(printf '%s' "$tools_line" | sed -e 's/.*"tool":"\([^"]*\)".*/\1/')"
(( ${#java_b64} <= 21848 && ${#tool_b64} <= 21848 && ${#java_b64} % 4 == 0 && ${#tool_b64} % 4 == 0 )) \
  || die 'version probe 출력 길이·base64 형식이 올바르지 않습니다'
printf '%s' "$java_b64" | base64 -d > "$work/java.txt" 2>/dev/null || die 'version probe java 출력 해독 실패'
printf '%s' "$tool_b64" | base64 -d > "$work/tool.txt" 2>/dev/null || die 'version probe 도구 출력 해독 실패'
# 정확한 줄 비교(부분 문자열 일치 금지)
line_is() { tr -d '\r' < "$1" | grep -Fxq -- "$2"; }
first_java_ok() { # openjdk|java version "<v>" [날짜...]
  tr -d '\r' < "$work/java.txt" | awk -v v="\"$TOOLCHAIN_JDK_VERSION\"" \
    '($1=="openjdk"||$1=="java") && $2=="version" && $3==v {ok=1} END{exit ok?0:1}'
}
if [[ "$TOOLCHAIN_FAMILY" == NODE ]]; then
  line_is "$work/java.txt" "v$TOOLCHAIN_JDK_VERSION" || die 'node --version 불일치'
else
  first_java_ok || die 'java -version 이 선택한 JDK 와 다릅니다'
fi
case "$TOOLCHAIN_FAMILY" in
  MAVEN) tr -d '\r' < "$work/tool.txt" | awk -v v="$TOOLCHAIN_TOOL_VERSION" '$1=="Apache" && $2=="Maven" && $3==v {ok=1} END{exit ok?0:1}' || die 'mvn -version 불일치' ;;
  GRADLE) line_is "$work/tool.txt" "Gradle $TOOLCHAIN_TOOL_VERSION" || die 'gradle --version 불일치' ;;
  TOMCAT_RUNTIME) line_is "$work/tool.txt" "Server version: Apache Tomcat/$TOOLCHAIN_TOOL_VERSION" || die 'catalina.sh version 불일치' ;;
  NODE) line_is "$work/tool.txt" "$TOOLCHAIN_TOOL_VERSION" || die 'npm/yarn --version 불일치' ;;
  JDK) line_is "$work/tool.txt" "javac $TOOLCHAIN_JDK_VERSION" || die 'javac -version 불일치' ;;
  JAVA_RUNTIME) : ;;  # java -version 은 위 first_java_ok 가 이미 확인한다(JRE 재료는 javac 가 없다)
esac

# 6. push. 같은 immutable tag 가 이미 있으면 config 가 같을 때만 그대로 쓰고, 다르면 충돌로 멈춘다.
# 이미지 ID 는 저장 방식에 따라 config digest(classic) 또는 manifest digest(containerd)다. 정본은 registry 에서 다시 읽는다.
local_id="$(docker image inspect --format '{{.Id}}' "$tag")"
platform="$(docker image inspect --format '{{.Os}}/{{.Architecture}}' "$tag")"
[[ "$platform" == "$TOOLCHAIN_OS/$TOOLCHAIN_ARCH" ]] || die "플랫폼 불일치: $platform"
inspect_args=(); [[ "$cfg_insecure" != 1 ]] || inspect_args=(--insecure)
config_of() { tr -d ' \t\r\n' < "$1" | grep -o '"config":{[^}]*}' | grep -o 'sha256:[0-9a-f]\{64\}' | head -n 1; }
if docker manifest inspect "${inspect_args[@]}" "$tag" > "$work/remote.json" 2> "$work/remote.err"; then
  ! grep -q '"manifests"' "$work/remote.json" || die "TAG_CONFLICT: $tag 가 다중 manifest index 를 가리킵니다"
  remote_config="$(config_of "$work/remote.json")"
  remote_digest="$(docker manifest inspect "${inspect_args[@]}" --verbose "$tag" \
    | tr -d ' \t\r\n' | grep -o '"Descriptor":{[^}]*}' | grep -o 'sha256:[0-9a-f]\{64\}' | head -n 1)"
  [[ "$local_id" == "$remote_config" || "$local_id" == "$remote_digest" ]] \
    || die "TAG_CONFLICT: $tag 가 이미 다른 내용을 가리킵니다"
  action=same-image-skip
else
  grep -Eqi 'manifest unknown|no such manifest|not found' "$work/remote.err" || die 'registry 조회 결과가 모호해 push 하지 않습니다'
  docker push "$tag" > /dev/null
  action=published
fi
manifest_digest="$(docker image inspect --format '{{range .RepoDigests}}{{println .}}{{end}}' "$tag" \
  | grep -F "$cfg_registry@sha256:" | head -n 1 | sed 's/.*@//' | tr -d '\r')"
[[ "$manifest_digest" =~ ^sha256:[0-9a-f]{64}$ ]] || die 'push 한 manifest digest 를 읽을 수 없습니다'
docker manifest inspect "${inspect_args[@]}" "$cfg_registry@$manifest_digest" > "$work/pushed.json" \
  || die 'push 한 manifest 를 다시 읽을 수 없습니다'
! grep -q '"manifests"' "$work/pushed.json" || die '단일 플랫폼 manifest 가 아닙니다(index)'
config_digest="$(config_of "$work/pushed.json")"
[[ "$config_digest" =~ ^sha256:[0-9a-f]{64}$ ]] || die 'config digest 를 읽을 수 없습니다'

# 7. attestation (배포시스템이 GitLab API·registry 로 다시 대조한다). 도구 출력은 base64 그대로 싣는다.
runtime_key=java; tool_key=tool; [[ "$TOOLCHAIN_FAMILY" != NODE ]] || { runtime_key=node; tool_key=manager; }
printf '{"schemaVersion":"1","attemptId":"%s","family":"%s","specHash":"%s","canonicalSpec":"%s","recipeHash":"%s","materialHash":"%s","materials":[{"role":"base","id":"%s","sha256":"%s"},{"role":"jdk","id":"%s","sha256":"%s"},{"role":"tool","id":"%s","sha256":"%s"}],"pipelineId":"%s","jobId":"%s","commitSha":"%s","image":{"repository":"%s","tag":"%s","manifestDigest":"%s","configDigest":"%s","platform":"%s","action":"%s"},"tools":{"encoding":"base64","%s":"%s","%s":"%s"}}\n' \
  "$TOOLCHAIN_ATTEMPT_ID" "$TOOLCHAIN_FAMILY" "$TOOLCHAIN_SPEC_HASH" "$(printf '%s' "$canonical" | sed 's/"/\\"/g')" "$recipe_hash" \
  "$material_hash" "$base_id" "$base_sha" "$jdk_id" "$jdk_sha" "$tool_id" "$tool_sha" "$CI_PIPELINE_ID" "$CI_JOB_ID" "$CI_COMMIT_SHA" \
  "$cfg_registry" "$TOOLCHAIN_IMAGE_TAG" "$manifest_digest" "$config_digest" "$platform" "$action" \
  "$runtime_key" "$java_b64" "$tool_key" "$tool_b64" > "$out/toolchain-attestation.json"
echo "toolchain-factory: $action $cfg_registry@$manifest_digest (spec $TOOLCHAIN_SPEC_HASH)"
