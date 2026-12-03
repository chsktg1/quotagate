#!/usr/bin/env bash
# QuotaGate build + test. JDK only (Java 21), no Maven, no external deps.
set -euo pipefail
cd "$(dirname "$0")"

rm -rf out
mkdir -p out

echo "== Compiling service =="
javac -d out src/QuotaGate.java

echo "== Compiling tests =="
javac -cp out -d out test/TestQuotaGate.java

echo "== Running tests =="
java -cp out quotagate.TestQuotaGate

echo
echo "== HTTP smoke: start server, drive it with curl, stop =="
# Note: the HTTP layer is driven with curl rather than a JVM HTTP client
# because this sandbox intercepts outbound TCP sockets opened by the JVM
# itself; curl is permitted and exercises the exact same server code.
java -cp out quotagate.QuotaGate 18099 &
SERVER_PID=$!
trap 'kill "$SERVER_PID" 2>/dev/null || true' EXIT
BASE=http://127.0.0.1:18099
for i in $(seq 1 50); do
  if curl -fsS --noproxy '*' "$BASE/health" >/dev/null 2>&1; then break; fi
  sleep 0.1
done

fail=0
expect_contains() { # name, haystack, needle
  if [[ "$2" == *"$3"* ]]; then echo "PASS  http-smoke: $1"; else echo "FAIL  http-smoke: $1 -- got: $2"; fail=1; fi
}
expect_status() { # name, expected, actual
  if [[ "$2" == "$3" ]]; then echo "PASS  http-smoke: $1"; else echo "FAIL  http-smoke: $1 -- expected HTTP $2, got $3"; fail=1; fi
}

OUT=$(curl -fsS --noproxy '*' "$BASE/health")
expect_contains "GET /health reports UP" "$OUT" '"status":"UP"'

OUT=$(curl -fsS --noproxy '*' -X POST "$BASE/v1/tenants" -H 'Content-Type: application/json' \
  -d '{"tenantId":"smoke","ratePerSecond":0.1,"burst":3}')
expect_contains "POST /v1/tenants registers smoke tenant" "$OUT" '"tenantId":"smoke"'

OUT=$(curl -fsS --noproxy '*' -X POST "$BASE/v1/check" -H 'Content-Type: application/json' \
  -d '{"tenantId":"smoke","resource":"compute","units":2}')
expect_contains "POST /v1/check allowed with remaining=1" "$OUT" '"remaining":1'

LEASE_OUT=$(curl -fsS --noproxy '*' -X POST "$BASE/v1/leases" -H 'Content-Type: application/json' \
  -d '{"tenantId":"smoke","resource":"compute","units":1,"durationMs":60000}')
expect_contains "POST /v1/leases returns a leaseId" "$LEASE_OUT" '"leaseId":"'
LEASE_ID=$(printf '%s' "$LEASE_OUT" | sed -n 's/.*"leaseId":"\([^"]*\)".*/\1/p')

STATUS=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X POST "$BASE/v1/check" \
  -H 'Content-Type: application/json' -d '{"tenantId":"smoke","resource":"compute","units":1}')
expect_status "check blocked by active lease is HTTP 429" 429 "$STATUS"

OUT=$(curl -fsS --noproxy '*' "$BASE/v1/tenants/smoke/usage")
expect_contains "GET usage shows leased=1" "$OUT" '"leased":1'

OUT=$(curl -fsS --noproxy '*' -X DELETE "$BASE/v1/leases/$LEASE_ID")
expect_contains "DELETE lease releases it" "$OUT" '"released":true'

STATUS=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X POST "$BASE/v1/check" \
  -H 'Content-Type: application/json' -d '{"tenantId":"smoke","resource":"compute","units":1}')
expect_status "check allowed again after lease deleted is HTTP 200" 200 "$STATUS"

STATUS=$(curl -s --noproxy '*' -o /dev/null -w '%{http_code}' -X POST "$BASE/v1/check" \
  -H 'Content-Type: application/json' -d '{"tenantId":"ghost","resource":"compute","units":1}')
expect_status "unknown tenant is HTTP 404" 404 "$STATUS"

kill "$SERVER_PID" 2>/dev/null || true
trap - EXIT
if [[ "$fail" -ne 0 ]]; then echo "HTTP smoke FAILED"; exit 1; fi
echo "HTTP smoke OK"
