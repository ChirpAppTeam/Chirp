# Shared by the Compose launcher and the remote release script.
# Call under the deployment lock with umask 077 and deploy_dir set.
remind_backup() {
    if [ -d "$deploy_dir/root-backup" ]; then
        if [ -f "$deploy_dir/root-backup/Chirp-App-Review.txt" ]; then
            printf '\n【审核资料】从 %s/root-backup/ 一并取回 Chirp-App-Review.txt 和 Chirp-Demo.zip。只向审核方提供审核字段和 ZIP。\n' "$deploy_dir"
        fi
        printf '\n【请立即备份】从部署机 %s/root-backup/ 下载 server-root.chirproot 和 root-password.txt。\n' "$deploy_dir"
        echo '持有这两个文件即可恢复站点根密钥。请核对后分开保管，将根备份离线保存，并删除服务器上的交接文件和空目录。'
    fi
}

fail() { printf '%s\n' "$1" >&2; exit 1; }
regular() { [ -f "$1" ] && [ -s "$1" ] && [ ! -L "$1" ]; }
site_files() {
    regular "$1/chirp.db" && regular "$1/keys/livekit.keys" || return 1
    # A rotation keeps earlier certificates but only one online private key.
    count=0
    for key in "$1"/keys/[0-9]*/online.key; do
        [ ! -L "${key%/*}" ] && regular "$key" || return 1
        count=$((count + 1))
    done
    [ "$count" -eq 1 ]
}

check_site() {
    project=$1
    data="$deploy_dir/data"
    staging="$deploy_dir/.initializing"
    backup="$deploy_dir/root-backup"
    for path in "$data" "$data/keys" "$deploy_dir/log" "$backup" "$staging"; do
        [ ! -L "$path" ] || fail "持久化路径不得为符号链接：$path"
    done
    [ ! -e "$staging" ] || fail "发现中断的初始化，请先核对 $staging 中的数据库、密钥和根备份。"
    initialize=0
    if site_files "$data"; then return; fi

    for dir in "$data" "$deploy_dir/log"; do
        if [ -e "$dir" ]; then
            [ -d "$dir" ] || fail "请检查站点目录 ${dir}。"
            entry=$(find "$dir" -mindepth 1 -print -quit)
            [ -z "$entry" ] || fail "站点数据不完整或存在旧文件，拒绝自动初始化。请检查 $dir 和挂载。"
        fi
    done
    for path in "$backup" "$deploy_dir/.image.env" "$deploy_dir/server-root.chirproot" "$deploy_dir/root-password.txt"; do
        [ ! -e "$path" ] && [ ! -L "$path" ] || fail "发现旧站点文件，请先核对 ${path}。"
    done
    containers=$(docker ps -aq --filter "label=com.docker.compose.project=$project")
    volumes=$(docker volume ls -q --filter "label=com.docker.compose.project=$project")
    [ -z "$containers$volumes" ] || fail '发现已有 Chirp 容器或卷，拒绝自动初始化。请先核对原站点数据。'
    initialize=1
}

initialize_site() {
    image=$1
    origin=$2
    # Only a remote demo release opts in. A custom Compose project name on its own never does.
    release_kind=${3:-chirp}
    # Keep any partial issuance in the private staging directory. Never
    # publish the database until the encrypted root backup has been saved.
    mkdir "$staging"
    install -d -m 0700 -o 65532 -g 65532 "$staging/data"
    install -d -m 0700 -o 65532 -g 65532 "$staging/backup"
    # Keep the password off the command line, out of CI and outside all mounts.
    # Verify the length before use, including on a short read from /dev/urandom.
    password_file="$staging/root-password.txt"
    LC_ALL=C od -An -v -N32 -tx1 /dev/urandom | tr -d ' \n' > "$password_file"
    [ "$(wc -c < "$password_file")" -eq 64 ] || fail '生成随机口令失败。'
    printf '\n' >> "$password_file"
    if [ "$release_kind" = chirp-review ]; then
        set -- init-demo --origin "$origin" --out /offline/kit
    else
        set -- init --origin "$origin" --root /offline/server-root.chirproot
    fi
    docker run --rm -i --pull never --user 65532:65532 --read-only --network none \
        --log-driver none --cap-drop ALL --security-opt no-new-privileges \
        -e CHIRP_DATABASE_PATH=/data/chirp.db \
        --mount "type=bind,src=$staging/data,dst=/data" \
        --mount "type=bind,src=$staging/backup,dst=/offline" \
        "$image" "$@" \
        < "$password_file" >/dev/null ||
        fail "初始化失败，已保留 ${staging}，请核对后再发布。"
    site_files "$staging/data" || fail "初始化结果不完整，已保留 ${staging}。"
    handoff="$staging/backup"
    if [ "$release_kind" = chirp-review ]; then
        handoff="$staging/backup/kit"
        [ -d "$handoff" ] && [ ! -L "$handoff" ] && regular "$staging/data/keys/demo-recovery" &&
            regular "$handoff/Chirp-App-Review.txt" && regular "$handoff/Chirp-Demo.zip" ||
            fail "审核资料不完整，已保留 ${staging}。"
        chown 0:0 "$handoff/Chirp-App-Review.txt" "$handoff/Chirp-Demo.zip"
        chmod 0600 "$handoff/Chirp-App-Review.txt" "$handoff/Chirp-Demo.zip"
    fi
    regular "$handoff/server-root.chirproot" || fail "缺少根备份，已保留 ${staging}。"
    chown 0:0 "$handoff" "$handoff/server-root.chirproot" "$password_file"
    chmod 0700 "$handoff"
    chmod 0600 "$handoff/server-root.chirproot" "$password_file"
    mv "$password_file" "$handoff/root-password.txt"
    mv "$handoff" "$backup"
    if [ "$release_kind" = chirp-review ]; then rmdir "$staging/backup"; fi
    if [ -d "$data" ]; then rmdir "$data"; fi
    mv "$staging/data" "$data"
    rmdir "$staging"
    echo '已初始化新站点。'
}
