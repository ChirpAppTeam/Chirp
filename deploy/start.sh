#!/bin/sh
# Run from the directory containing the selected compose.yaml.
set -eu
umask 077
. "$(dirname "$0")/site.sh"
deploy_dir=$(pwd -P)
[ -f compose.yaml ] || fail '请在所选 compose.yaml 所在目录执行。'
[ ! -L .deploy.lock ] || fail '部署锁不得为符号链接。'
exec 9>.deploy.lock
flock -w 120 9 || fail '另一个发布仍在执行。'
trap remind_backup 0
trap 'exit 1' 1 2 15

# Use Compose's resolved project, image, origin and mounts, including overrides.
# Never source .env or evaluate interpolated values as shell commands.
settings=$(python3 - <<'PY'
import json, subprocess
from pathlib import Path

config = json.loads(subprocess.check_output(["docker", "compose", "config", "--format", "json"]))
app = config["services"]["app"]
media = config["services"]["livekit"]
for service, target, path in (
    (app, "/data", "data"), (app, "/data/keys", "data/keys"),
    (app, "/app/log", "log"), (media, "/etc/livekit.keys", "data/keys/livekit.keys"),
):
    mounts = [v for v in service["volumes"] if v["target"] == target]
    if (len(mounts) != 1 or mounts[0]["type"] != "bind" or
            Path(mounts[0]["source"]).resolve() != Path(path).resolve()):
        raise SystemExit(f"请核对 {target} 的挂载路径，自动部署要求使用当前目录的 {path}。")
if app["environment"].get("CHIRP_DATABASE_PATH") != "/data/chirp.db":
    raise SystemExit("自动部署要求使用 /data/chirp.db。")
for mount in media["volumes"]:
    if mount["target"] == "/etc/livekit.yaml":
        path = Path(mount["source"])
        if not path.is_file() or "REPLACE_WITH_" in path.read_text():
            raise SystemExit("请先填写 livekit.yaml 中的媒体公网地址。")
for value in (config["name"], app["image"], "build" if "build" in app else "pull",
              app["environment"].get("CHIRP_PUBLIC_ORIGIN") or ""):
    if "\n" in value or "\r" in value:
        raise SystemExit("配置值不能含换行。")
    print(value)
PY
)
{
    IFS= read -r project
    IFS= read -r image
    IFS= read -r mode
    IFS= read -r origin || origin=''
} <<EOF
$settings
EOF
check_site "$project"
if [ "$initialize" = 1 ]; then
    case "$origin" in
        *REPLACE_WITH_*|https://chirp.example.org|https://voice.example.org) fail '请将示例地址替换为实际站点地址。' ;;
        https://?*) ;;
        *) fail '首次部署请设置 CHIRP_DOMAIN 或完整的 CHIRP_PUBLIC_ORIGIN。' ;;
    esac
fi

docker compose pull --ignore-buildable --policy missing
if [ "$mode" = build ]; then docker compose build app; fi
if [ "$initialize" = 1 ]; then initialize_site "$image" "$origin"; fi
install -d -m 0700 -o 65532 -g 65532 "$deploy_dir/log"
docker compose up -d --no-build --pull never --wait --wait-timeout 600
