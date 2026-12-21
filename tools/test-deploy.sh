#!/bin/bash
set -eu
cd "$(dirname "$0")"
# Export a shell function so the deployment subprocess never touches a real device.
adb() {
    case "${1:-}:${3:-}" in
        connect:) return 0 ;;
        -s:install) echo installed ;;
        -s:push) return 0 ;;
        -s:shell)
            if [[ "$4" == *"/api/power/check"* ]]; then
                echo "$sample"
                return "$failure"
            fi
            # stopped-flag probe after install: empty = not stopped
            if [[ "$4" == *"/state/stopped"* ]]; then
                return 1
            fi
            ;;
        *) return 1 ;;
    esac
}
export -f adb
export sample failure=0
valid='{"ready":true,"power":"ON","gear":"P","speed":0}'
sample=$valid
[[ $(bash deploy.sh test.apk fake) == installed ]]
reject() {
    sample=$1
    if output=$(bash deploy.sh test.apk fake 2>&1) || [[ $output == *installed* ]]; then
        echo "Unexpected acceptance of $sample" >&2
        exit 1
    fi
}
reject ""
reject "getGearboxAutoModeType type is: 1"
reject "${valid/ON/OFF}"
reject "${valid/P/R}"
reject "${valid/0/0.1}"
reject "${valid/0/null}"
reject "${valid/true/false}"
reject "$valid $valid"
failure=1
reject "$valid"
echo "Deploy checks passed"
