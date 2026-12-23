#!/bin/sh
# Run once on a separate Linux host with a local image from the submitted revision.
set -eu
umask 077
fail() { printf '%s\n' "$1" >&2; exit 1; }
[ "$#" = 3 ] || fail '用法  sh deploy/init-demo.sh https://审核域名 媒体公网IPv4 离线输出父目录'
origin=$1
ip=$2
base=/data/chirp-review
templates=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
offline=$(CDPATH= cd -- "$3" && pwd -P)/chirp-review
image=chirp-server:review

[ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ] || fail '请在独立的 Linux x86_64 主机上运行。'
[ -t 0 ] && [ -t 1 ] || fail '请在交互终端输入站点根备份口令。'
case "$origin" in
    https://?*) ;;
    *) fail '请填写 HTTPS 地址。' ;;
esac
case "${origin#https://}" in
    *[!a-zA-Z0-9.:-]*|*.example.org|*.example.com) fail '请填写独立审核域名，不带路径。' ;;
esac
case "$ip" in *[!0-9.]*|'') fail '请填写媒体公网 IPv4。' ;; esac
printf '%s\n' "$ip" | awk -F. 'NF != 4 {exit 1} {for(i=1;i<=4;i++) if ($i == "" || $i > 255 || $i ~ /^0[0-9]/) exit 1}' ||
    fail '媒体 IPv4 格式不正确。'
case "$offline" in *,*) fail '离线目录不能包含逗号。' ;; esac
for dir in "$base" "$offline"; do
    [ ! -e "$dir" ] && [ ! -L "$dir" ] || fail "目录已存在，拒绝覆盖 $dir"
done

unset CHIRP_PUBLIC_ORIGIN CHIRP_IMAGE CHIRP_LIVEKIT_IMAGE CHIRP_HTTP_PUBLISH_IP \
    CHIRP_LOG_LEVEL CHIRP_ROOM_WAIT_IDLE CHIRP_ROOM_WAIT_BUILD COMPOSE_FILE COMPOSE_PROJECT_NAME
docker compose version
for project in chirp chirp-review; do
    containers=$(docker ps -aq --filter "label=com.docker.compose.project=$project")
    volumes=$(docker volume ls -q --filter "label=com.docker.compose.project=$project")
    [ -z "$containers$volumes" ] || fail "已有 $project 容器或卷，请换用空白审核主机。"
done
docker run --rm --pull never --network none "$image" help | grep -q '^chirp init-demo ' ||
    fail "请先构建包含 init-demo 的 $image 镜像。"

mkdir -p /data
mkdir "$base" "$offline"
chown 65532:65532 "$offline"
cd "$base"
install -d -m 0700 -o 65532 -g 65532 data log
install -m 0600 "$templates/compose.yaml" compose.yaml
install -m 0600 "$templates/compose.demo.yaml" compose.override.yaml
printf 'CHIRP_PUBLIC_ORIGIN=%s\nCHIRP_IMAGE=%s\nCHIRP_HTTP_PUBLISH_IP=127.0.0.1\n' "$origin" "$image" > .env
sed "s/REPLACE_WITH_YOUR_PUBLIC_IP/$ip/g" "$templates/livekit.yaml.example" > livekit.yaml
chown 65532:65532 livekit.yaml
chmod 0400 livekit.yaml
docker compose -p chirp-review config --quiet

docker run --rm -it --pull never --user 65532:65532 --read-only --network none \
    --log-driver none --cap-drop ALL --security-opt no-new-privileges \
    -e CHIRP_DATABASE_PATH=/data/chirp.db \
    --mount "type=bind,src=$base/data,dst=/data" \
    --mount "type=bind,src=$offline,dst=/offline" \
    "$image" init-demo --origin "$origin" --out /offline/kit
printf '审核资料保存在 %s/kit。请先移走离线目录并保管根备份。\n' "$offline"
printf '启动命令  cd %s && docker compose -p chirp-review up -d --no-build --wait --wait-timeout 90\n' "$base"
