#!/usr/bin/env bash
# Starts Mvuzo with its built-in PostgreSQL and demo data.
#   ./run.sh         employer dashboard on http://localhost:8080, worker app on http://localhost:8080/app/
#   ./run.sh --lan   also serves https://<this Mac's IP>:8443 so a phone on the same Wi-Fi can clock in
set -euo pipefail
cd "$(dirname "$0")"
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"
MVN="$(command -v mvn || echo "$HOME/.local/java-tools/apache-maven-3.9.9/bin/mvn")"

# The key for /staff.html, where lenders are checked. Made once and kept in data/, which never goes to GitHub.
if [[ -z "${MVUZO_STAFF_KEY:-}" ]]; then
  mkdir -p data
  [[ -s data/staff-key.txt ]] || (umask 077; openssl rand -hex 24 > data/staff-key.txt)
  export MVUZO_STAFF_KEY="$(cat data/staff-key.txt)"
fi

# The SimplePay key, if there is one. It lives outside the project, so it can't end up on GitHub.
if [[ -z "${MVUZO_SIMPLEPAY_KEY:-}" && -s "$HOME/.config/mvuzo/simplepay.key" ]]; then
  export MVUZO_SIMPLEPAY_KEY="$(cat "$HOME/.config/mvuzo/simplepay.key")"
fi

if [[ "${1:-}" == "--lan" ]]; then
  shift
  IP="$(ipconfig getifaddr en0 2>/dev/null || ipconfig getifaddr en1 2>/dev/null || true)"
  [[ -n "$IP" ]] || { echo "No Wi-Fi address found. Connect to Wi-Fi and try again."; exit 1; }
  mkdir -p data
  # A new certificate whenever the address changes; the password never leaves data/
  if [[ ! -f data/lan-keystore.p12 || "$(cat data/lan-keystore.ip 2>/dev/null)" != "$IP" ]]; then
    rm -f data/lan-keystore.p12
    openssl rand -hex 24 > data/lan-keystore.pass
    "$JAVA_HOME/bin/keytool" -genkeypair -alias mvuzo -keyalg RSA -keysize 2048 -validity 365 \
      -dname "CN=Mvuzo local demo" -ext "SAN=ip:$IP,dns:localhost,ip:127.0.0.1" \
      -storetype PKCS12 -keystore data/lan-keystore.p12 -storepass "$(cat data/lan-keystore.pass)" >/dev/null 2>&1
    echo "$IP" > data/lan-keystore.ip
  fi
  export MVUZO_LAN_KEYSTORE_PASSWORD="$(cat data/lan-keystore.pass)"
  echo "Phone (same Wi-Fi): https://$IP:8443/app/  - accept the certificate warning once."
  echo "Worker links are in data/demo-credentials.txt; swap http://localhost:8080 for https://$IP:8443."
  exec "$MVN" -q spring-boot:run -Dspring-boot.run.profiles=dev,lan "$@"
fi
exec "$MVN" -q spring-boot:run "$@"
