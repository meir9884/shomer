#!/usr/bin/env bash
# Pushes the repo to the server's git mirror and updates the showcase page.
# Usage: tools/server/publish.sh <user>@<ip>
set -euo pipefail
HOST=$1; cd "$(dirname "$0")/../.."
git push -q "ssh://$HOST/srv/shomer.git" --all
rsync -a --delete site/ "$HOST:/var/www/shomer/"
echo "published to $HOST"
