# Prod bugs: findings

## 2026-11-30: HTTPS certificate expired, site down

**What happened:** the Let's Encrypt certificate issued during the HTTPS setup on 2026-08-30
expired after 90 days and browsers refused to open pismonadar.com.

**Why:** renewal never ran. `docker-compose.prod.yml` said renewal was a cron job on the host,
but that crontab line was never installed (`crontab -l` was empty for both `deploy` and `root`).
Nothing failed, so nothing alerted. Even if renewal had run, nginx would have kept serving the
old certificate from memory until reloaded.

**Fix (no server setup needed, comes with the normal deploy):**
- `certbot-renew` service in `docker-compose.prod.yml` runs `certbot renew` every 12h.
- `front/cert-reload.sh` (in the front image) checks the cert every 12h and reloads nginx
  only when it changed.
- `.github/workflows/cert-check.yml` runs daily and fails if the live certificate expires
  within 14 days, so GitHub emails a warning before an outage.
- `www.pismonadar.com` added to nginx `server_name`.

**Lesson:** anything prod depends on must be part of what the deploy starts (compose), not a
manual step on the host, and must have an alert that fires before it breaks.
