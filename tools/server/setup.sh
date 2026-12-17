#!/usr/bin/env bash
# Prepares an Ubuntu server (e.g. Oracle Cloud free tier) to hold Shomer:
#   - a private git mirror any machine/model can clone over SSH:  ssh://<user>@<ip>/srv/shomer.git
#   - the showcase page behind a password at http://<ip>/
# Usage (from the Mac, in the repo):  tools/server/setup.sh <user>@<ip> <page-user> <page-password>
set -euo pipefail
HOST=$1; PU=$2; PP=$3
ssh "$HOST" "sudo apt-get update -qq && sudo DEBIAN_FRONTEND=noninteractive apt-get install -y -qq nginx git apache2-utils >/dev/null
  sudo mkdir -p /srv/shomer.git /var/www/shomer && sudo chown -R \$USER /srv/shomer.git /var/www/shomer
  [ -d /srv/shomer.git/objects ] || git init -q --bare /srv/shomer.git
  echo '$PP' | sudo htpasswd -ic /etc/nginx/shomer.htpasswd '$PU' >/dev/null
  sudo tee /etc/nginx/sites-available/shomer >/dev/null <<'NG'
server {
  listen 80 default_server;
  root /var/www/shomer;
  index index.html;
  auth_basic \"Shomer\";
  auth_basic_user_file /etc/nginx/shomer.htpasswd;
  location / { try_files \$uri \$uri/ =404; }
}
NG
  sudo ln -sf /etc/nginx/sites-available/shomer /etc/nginx/sites-enabled/shomer && sudo rm -f /etc/nginx/sites-enabled/default
  # Oracle images block port 80 in iptables by default
  sudo iptables -C INPUT -p tcp --dport 80 -j ACCEPT 2>/dev/null || sudo iptables -I INPUT 6 -p tcp --dport 80 -j ACCEPT
  command -v netfilter-persistent >/dev/null && sudo netfilter-persistent save >/dev/null || true
  sudo nginx -t -q && sudo systemctl reload nginx"
"$(dirname "$0")/publish.sh" "$HOST"
