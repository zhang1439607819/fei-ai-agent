#!/bin/sh
set -eu
attempt=1
while :; do
    # -U retries downloads previously marked as unavailable; TLS verification stays enabled.
    if mvn -B -ntp -U -s /build-settings.xml -Dmaven.test.skip=true package > /tmp/maven-build.log 2>&1; then
        cat /tmp/maven-build.log
        exit 0
    fi
    cat /tmp/maven-build.log
    # Retry transport failures only; compilation errors should fail immediately.
    if [ "$attempt" -ge 3 ] || ! grep -Eq 'Could not transfer artifact|Remote host terminated|Connection reset|timed out|Temporary failure|502 Bad Gateway|503 Service' /tmp/maven-build.log; then
        exit 1
    fi
    echo "Maven download failed; retrying ($attempt/3), keeping downloaded dependencies." >&2
    attempt=$((attempt + 1))
    sleep 5
done
