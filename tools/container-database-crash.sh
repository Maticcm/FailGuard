#!/usr/bin/env bash
set -euo pipefail

container="${FAILGUARD_TEST_MARIADB_SERVICE_ID:?Expected the disposable MariaDB service ID}"
[[ "$container" =~ ^[0-9a-f]{64}$ ]]
[[ "$(docker inspect --format '{{.Config.Image}}' "$container")" == 'mariadb:11.8.6' ]]
binding="$(docker port "$container" 3306/tcp)"
[[ "$binding" == '127.0.0.1:43306' ]]

control="$(mktemp -d)"
python3 tools/paper-integration.py --accept-minecraft-eula --distributed --proxy-fence \
    --shared-database-outage --ambiguous-database-crash --rollback-database-crash \
    --database-crash-control "$control" &
runner=$!
trap 'touch "$control/failed"; wait "$runner" || true' EXIT

while kill -0 "$runner" 2>/dev/null; do
    for request in "$control"/request-*/; do
        if [[ -f "${request}crash" && ! -f "${request}stopped" ]]; then
            docker kill --signal KILL "$container"
            [[ "$(docker wait "$container")" == 137 ]]
            touch "${request}stopped"
        fi
        if [[ -f "${request}restart" && -f "${request}stopped" && ! -f "${request}ready" ]]; then
            docker start "$container"
            [[ "$(docker port "$container" 3306/tcp)" == "$binding" ]]
            deadline=$((SECONDS + 20))
            until timeout 2s docker exec "$container" healthcheck.sh --connect --innodb_initialized; do
                if (( SECONDS >= deadline )); then
                    echo "Restarted MariaDB fixture did not become ready" >&2
                    exit 1
                fi
                sleep 0.2
            done
            touch "${request}ready"
        fi
    done
    sleep 0.1
done

wait "$runner"
trap - EXIT
