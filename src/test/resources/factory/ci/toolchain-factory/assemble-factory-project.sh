#!/usr/bin/env bash
# factory GitLab 프로젝트 저장소 내용을 만든다(배포시스템 ToolchainFactoryTemplateService.recipeFiles 와 같은 경로).
# Tomcat runtime recipe 는 Task 12 원본(installer/ci/runtime/tomcat)을 그대로 복사해 중복 관리하지 않는다.
# 사용:
#   assemble-factory-project.sh <빈 출력 디렉터리> --nexus-url http(s)://<내부 Nexus>[:port] \
#     --raw-repositories "<허용 RAW 저장소, 공백 구분>" --registry-repository <registry host[:port]>/<경로> \
#     --docker-cli-image <registry host>/<경로>@sha256:<digest> [--registry-insecure]
# 위치·대상은 factory/factory.conf 와 .gitlab-ci.yml 에 고정되어 recipe hash·승인 commit 에 묶인다(pipeline 변수로 바꿀 수 없음).
# 결과를 factory 프로젝트에 commit·push 한 뒤 그 commit SHA 를 배포시스템 "factory 설정"의 승인 commit 으로 등록한다.
set -euo pipefail
die() { echo "assemble-factory-project: $*" >&2; exit 1; }
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
out="${1:?출력 디렉터리를 지정하세요}"; shift
nexus=''; raw=''; registry=''; cli=''; insecure=0
while (( $# )); do
  case "$1" in
    --nexus-url) nexus="${2:?}"; shift 2 ;;
    --raw-repositories) raw="${2:?}"; shift 2 ;;
    --registry-repository) registry="${2:?}"; shift 2 ;;
    --docker-cli-image) cli="${2:?}"; shift 2 ;;
    --registry-insecure) insecure=1; shift ;;
    *) die "알 수 없는 인수: $1" ;;
  esac
done
[[ "$nexus" =~ ^https?://[A-Za-z0-9-]+(\.[A-Za-z0-9-]+)*(:[0-9]{1,5})?$ ]] || die '--nexus-url 형식 오류'
[[ "$raw" =~ ^[A-Za-z0-9_-][A-Za-z0-9._-]{0,59}( [A-Za-z0-9_-][A-Za-z0-9._-]{0,59})*$ ]] || die '--raw-repositories 형식 오류'
[[ "$registry" =~ ^[a-z0-9-]+(\.[a-z0-9-]+)*(:[0-9]{1,5})?(/[a-z0-9][a-z0-9._-]{0,63}){1,6}$ && "/$registry/" != */../* && "/$registry/" != */./* ]] \
  || die '--registry-repository 형식 오류'
[[ "$cli" =~ ^[a-z0-9-]+(\.[a-z0-9-]+)*(:[0-9]{1,5})?(/[a-z0-9][a-z0-9._-]{0,63}){1,6}@sha256:[0-9a-f]{64}$ ]] || die '--docker-cli-image 는 @sha256 고정 이미지여야 합니다'
[[ ! -e "$out" || -z "$(ls -A "$out")" ]] || die "출력 디렉터리가 비어 있지 않습니다: $out"
mkdir -p "$out/factory" "$out/recipes/maven" "$out/recipes/gradle" "$out/recipes/tomcat" "$out/recipes/node" "$out/recipes/jdk" "$out/recipes/java-runtime"
sed "s|__TOOLCHAIN_DOCKER_CLI_IMAGE__|$cli|" "$here/gitlab-ci.yml" > "$out/.gitlab-ci.yml"; chmod 0644 "$out/.gitlab-ci.yml"
grep -q "name: $cli\$" "$out/.gitlab-ci.yml" || die 'Docker CLI 이미지를 .gitlab-ci.yml 에 고정하지 못했습니다'
printf '# 승인 commit 에 고정되는 factory 위치·대상. build-toolchain.sh 는 이 파일만 읽는다(pipeline 변수 무시).\nTOOLCHAIN_NEXUS_URL=%s\nTOOLCHAIN_RAW_REPOSITORIES=%s\nTOOLCHAIN_REGISTRY_REPOSITORY=%s\nTOOLCHAIN_REGISTRY_INSECURE=%s\n' \
  "$nexus" "$raw" "$registry" "$insecure" > "$out/factory/factory.conf"
# Windows 에서 clone·commit 해도 LF 가 유지되게 한다(CRLF 는 Docker RUN·bash 를 깨뜨린다).
printf '* text eol=lf\n' > "$out/.gitattributes"
install -m 0755 "$here/build-toolchain.sh" "$out/factory/build-toolchain.sh"
install -m 0755 "$here/version-probe.sh" "$out/factory/version-probe.sh"
install -m 0644 "$here/maven/Dockerfile.recipe" "$out/recipes/maven/Dockerfile.recipe"
install -m 0644 "$here/gradle/Dockerfile.recipe" "$out/recipes/gradle/Dockerfile.recipe"
install -m 0644 "$here/node/Dockerfile.recipe" "$out/recipes/node/Dockerfile.recipe"
install -m 0644 "$here/jdk/Dockerfile.recipe" "$out/recipes/jdk/Dockerfile.recipe"
install -m 0644 "$here/java-runtime/Dockerfile.recipe" "$out/recipes/java-runtime/Dockerfile.recipe"
for f in Dockerfile.recipe server.xml setenv.sh; do
  install -m 0644 "$here/../runtime/tomcat/$f" "$out/recipes/tomcat/$f"
done
( cd "$out" && find . -type f ! -path './.git/*' | LC_ALL=C sort | while read -r f; do
    printf '%s  %s\n' "$(tr -d '\r' < "$f" | sha256sum | cut -c1-64)" "${f#./}"; done ) > "$out/../factory-recipe-inventory.txt"
echo "factory 저장소 내용: $out (inventory: $(cd "$out/.." && pwd)/factory-recipe-inventory.txt)"
