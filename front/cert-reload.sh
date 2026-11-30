#!/bin/sh
# Runs from the nginx image's /docker-entrypoint.d/ before nginx starts.
# Starts a background loop that reloads nginx when the Let's Encrypt certificate
# changes (the certbot-renew service in docker-compose.prod.yml renews it in the
# shared certbot-conf volume, but nginx keeps serving the old cert until reloaded).
# No-op locally: if the cert file doesn't exist, the hash is just "none".

CERT=/etc/letsencrypt/live/pismonadar.com/fullchain.pem
INTERVAL=${CERT_RELOAD_INTERVAL:-43200}   # 12h

cert_hash() {
    sha256sum "$CERT" 2>/dev/null | cut -d' ' -f1 || true
}

(
    last=$(cert_hash)
    while :; do
        sleep "$INTERVAL"
        current=$(cert_hash)
        if [ -n "$current" ] && [ "$current" != "$last" ]; then
            echo "cert-reload: certificate changed, reloading nginx"
            nginx -s reload && last=$current
        fi
    done
) &
