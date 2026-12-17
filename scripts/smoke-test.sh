#!/usr/bin/env bash
# End-to-end check of DevFlow with real Keycloak tokens; usage: smoke-test.sh [api-url] [keycloak-url]
set -uo pipefail
BASE=${1:-http://127.0.0.1:8090}
KC=${2:-http://localhost:8180}
FAILED=0
BODY=$(mktemp)
trap 'rm -f "$BODY"' EXIT

token() { # username password -> prints access token
  curl -s --max-time 15 -d grant_type=password -d client_id=devflow-cli -d "username=$1" -d "password=$2" \
    "$KC/realms/devflow/protocol/openid-connect/token" | jq -r .access_token
}
call() { # token method path [json] [idempotency-key] [extra-header]; sets CODE and writes body to $BODY
  local args=(-s -o "$BODY" -w '%{http_code}' --max-time 15 -X "$2")
  [ -n "$1" ] && args+=(-H "Authorization: Bearer $1")
  [ -n "${4:-}" ] && args+=(-H 'Content-Type: application/json' --data "$4")
  [ -n "${5:-}" ] && args+=(-H "Idempotency-Key: $5")
  [ -n "${6:-}" ] && args+=(-H "$6")
  CODE=$(curl "${args[@]}" "$BASE$3" || true)
  CODE=${CODE:-000}
}
expect() { # description expected-code
  if [ "$CODE" = "$2" ]; then echo "PASS  $1 -> $CODE"; else echo "FAIL  $1 -> got $CODE, want $2: $(cat "$BODY")"; FAILED=$((FAILED + 1)); fi
}
check() { # description actual expected
  if [ "$2" = "$3" ]; then echo "PASS  $1"; else echo "FAIL  $1: got $2, want $3"; FAILED=$((FAILED + 1)); fi
}
env_body() { # environment cpu
  echo "{\"environment\":\"$1\",\"cloud\":\"aws\",\"region\":\"eu-west-2\",\"resources\":{\"cpu\":\"$2\",\"memory\":\"2Gi\"}}"
}

for i in $(seq 40); do
  call "" GET /actuator/health/readiness
  [ "$CODE" = 200 ] && break
  echo "waiting for $BASE (attempt $i, status $CODE)"
  sleep 3
done
expect "readiness (database reachable)" 200

ALICE=$(token alice alice-local-only)
DAVE=$(token dave dave-local-only)
MALLORY=$(token mallory mallory-local-only)
ADMIN=$(token admin admin-local-only)
check "Keycloak issued tokens for all four users" "$([ ${#ALICE} -gt 100 ] && [ ${#DAVE} -gt 100 ] && [ ${#MALLORY} -gt 100 ] && [ ${#ADMIN} -gt 100 ] && echo yes)" yes

call "" GET /api/v1/me
expect "no token" 401
call "not-a-real-token" GET /api/v1/me
expect "forged token" 401
for t in "$ALICE" "$DAVE" "$MALLORY"; do call "$t" GET /api/v1/me; done
expect "users are provisioned on first sign-in" 200

call "$ALICE" GET /api/v1/catalog
expect "service catalog" 200
call "$ALICE" GET /api/v1/catalog "" "" 'If-None-Match: "catalog-v1"'
expect "catalog revalidation with ETag" 304

TEAM="payments-$(date +%s)"
call "$ALICE" POST /api/v1/teams "{\"slug\":\"$TEAM\",\"name\":\"Payments\"}"
expect "alice creates team $TEAM" 201
call "$ALICE" PUT "/api/v1/teams/$TEAM/members/dave@devflow.local" '{"role":"DEVELOPER"}'
expect "alice adds dave as DEVELOPER" 200

call "$ALICE" POST "/api/v1/teams/$TEAM/projects" '{"name":"payment-service","runtime":"spring-boot","database":"postgresql"}'
expect "register project payment-service" 201
PROJECT=$(jq -r .id "$BODY")

KEY="smoke-$(date +%s)-staging"
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body staging 1000m)" "$KEY"
expect "request staging environment (async)" 202
WORKFLOW=$(jq -r .workflowId "$BODY")
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body staging 1)" "$KEY"
expect "retry with the same key replays" 200
check "replay returns the same workflow" "$(jq -r .workflowId "$BODY")" "$WORKFLOW"
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body staging 2)" "$KEY"
expect "same key with a different body" 409

call "$DAVE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body production 2)" "smoke-$(date +%s)-dave-prod"
expect "developer requests production" 403
call "$DAVE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body development 250m)" "smoke-$(date +%s)-dave-dev"
expect "developer requests development" 202
call "$ALICE" POST "/api/v1/projects/$PROJECT/environments" "$(env_body production 2)" "smoke-$(date +%s)-prod"
expect "owner requests production" 202
check "production needs approval" "$(jq -r .requiresApproval "$BODY")" true

call "$ALICE" GET "/api/v1/workflows/$WORKFLOW"
expect "workflow status" 200
check "workflow is queued for a Terraform worker" "$(jq -r '.status + "/" + .provisioningJob.status' "$BODY")" "PENDING/QUEUED"
STREAM=$(curl -s -N --max-time 3 -H "Authorization: Bearer $ALICE" "$BASE/api/v1/workflows/$WORKFLOW/events" || true)
check "workflow status streams over SSE" "$(grep -c '^event:status' <<< "$STREAM")" 1

call "$MALLORY" GET "/api/v1/projects/$PROJECT"
expect "outsider cannot see the project" 404
call "$MALLORY" GET "/api/v1/workflows/$WORKFLOW"
expect "outsider cannot see the workflow" 404

call "$ALICE" PATCH "/api/v1/teams/$TEAM" '{"projectQuota":1}'
expect "team owner cannot change quota" 403
call "$ADMIN" PATCH "/api/v1/teams/$TEAM" '{"projectQuota":1}'
expect "platform admin sets quota to 1" 200
call "$ALICE" POST "/api/v1/teams/$TEAM/projects" '{"name":"second-service","runtime":"go"}'
expect "project over quota" 422

call "$ALICE" GET "/api/v1/teams/$TEAM/audit-logs?limit=20"
expect "audit trail" 200
check "audit trail recorded the environment requests" "$(jq '[.items[] | select(.action == "ENVIRONMENT_REQUESTED")] | length' "$BODY")" 3

echo
if [ "$FAILED" -eq 0 ]; then echo "All smoke checks passed"; else echo "$FAILED smoke check(s) failed"; exit 1; fi
