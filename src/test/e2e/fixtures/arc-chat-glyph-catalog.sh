#!/bin/sh
set -eu

# Refuse to seed an unconfigured developer or host Redis on accidental invocation.
[ "${REDISCLI_AUTH:-}" = 'e2e-secret' ] || exit 2

publish_catalog() {
    # redis-cli can still run a command after an implicit authentication error.
    redis-cli -e -h 127.0.0.1 AUTH "$REDISCLI_AUTH" >/dev/null
    published_at_ms=$(($(date +%s) * 1000))
    catalog=$(printf '%s%s%s' \
        '{"schemaVersion":1,"serverId":"spawn","publishedAtMillis":' "$published_at_ms" \
        ',"definitions":[{"id":"fixture:catalog_probe","unicode":"\ue000","technical":true}]}')
    redis-cli -e -h 127.0.0.1 HSET arc:chat-glyphs:v1:catalog spawn "$catalog" >/dev/null
}

publish_catalog
if [ "${1:-}" = --once ]; then
    exit 0
fi

# ARC keeps the catalog lease for 120 seconds.
while sleep 30; do
    publish_catalog
done
