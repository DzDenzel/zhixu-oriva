#!/bin/sh
set +x
set -eu

usage() {
    printf '%s\n' 'Usage: sh deploy/approve-login.sh <requestId> <verificationCode> [--deny]' >&2
    exit 2
}

[ "$#" -ge 2 ] && [ "$#" -le 3 ] || usage
REQUEST_ID=$1
VERIFICATION_CODE=$2
ACTION=APPROVE
if [ "$#" -eq 3 ]; then
    [ "$3" = --deny ] || usage
    ACTION=DENY
fi
case "$REQUEST_ID" in apr_*) ;; *) usage ;; esac
hex=${REQUEST_ID#apr_}
case "$hex" in *[!0123456789abcdef]*) usage ;; esac
[ "${#hex}" -eq 32 ] || usage
case "$VERIFICATION_CODE" in *[!0123456789]*) usage ;; esac
[ "${#VERIFICATION_CODE}" -eq 6 ] || usage

cd -- "$(dirname -- "$0")"
# Git Bash must pass the container's classpath through unchanged.
export MSYS2_ARG_CONV_EXCL=/opt/oriva/health
exec docker compose --env-file .env -f docker-compose.yml exec -T backend java -cp /opt/oriva/health AdminApproveLogin "$REQUEST_ID" "$VERIFICATION_CODE" "$ACTION"
