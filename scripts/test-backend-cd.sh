#!/usr/bin/env bash
set -euo pipefail

workflow=".github/workflows/cd.yml"
ci_workflow=".github/workflows/ci.yml"

fail() {
  echo "trade CD contract: FAIL: $1" >&2
  exit 1
}

test -f "$workflow" || fail "missing $workflow"
test -f "$ci_workflow" || fail "missing $ci_workflow"

grep -q '^  deploy:' "$workflow" || fail "missing deploy job"
grep -q '^  deploy-vercel:' "$workflow" || fail "missing Vercel deploy job"
grep -q 'Deploy Spring backend and dashboard' "$workflow" ||
  fail "CD must identify the dashboard deployment"
grep -q 'Deploy dashboard to Vercel' "$workflow" ||
  fail "CD must identify the Vercel deployment"
grep -q '^  workflow_run:' "$workflow" || fail "CD must wait for CI workflow completion"
grep -q 'workflows: \[CI\]' "$workflow" || fail "CD must follow the CI workflow"
grep -q 'web-dashboard/' "$ci_workflow" ||
  fail "CI must detect web-dashboard changes"
grep -q '^  dashboard:' "$ci_workflow" || fail "missing dashboard CI job"
grep -q '^  backend:' "$ci_workflow" || fail "CI must include backend gates"
grep -q '^  analysis:' "$ci_workflow" || fail "CI must include analysis gates"
grep -q '^  dashboard:' "$ci_workflow" || fail "CI must include dashboard gates"
grep -q '^  stack:' "$ci_workflow" || fail "CI must include stack gates"
grep -q '^  ci-gate:' "$ci_workflow" || fail "CI must expose a single release gate"
grep -q 'cancel-in-progress: false' "$workflow" ||
  fail "an active backend deploy must not be cancelled by a newer push"
test "$(grep -c 'uses: docker/build-push-action@v7' "$workflow")" -eq 4 ||
  fail "all four runtime images must build in the verified checkout"
for component in backend analysis dashboard ev1; do
  grep -q "cache-from: type=gha,scope=cd-$component" "$workflow" ||
    fail "runtime images must reuse separate build caches"
  grep -q "tags: trade-$component:" "$workflow" || fail "missing runtime image tag"
done
test "$(grep -c 'load: true' "$workflow")" -eq 4 || fail "built images must load for SSH transfer"
test "$(grep -c 'pull: true' "$workflow")" -eq 4 || fail "base images must still be refreshed"
grep -q 'context: trading-backend' "$workflow" || fail "missing backend build context"
grep -Fq 'ENTRYPOINT ["java", "-XX:+ExitOnOutOfMemoryError", "-XX:MaxRAMPercentage=50.0", "-jar", "app.jar"]' trading-backend/Dockerfile ||
  fail "backend JVM must reserve container memory outside the heap and exit on heap exhaustion"
if ! awk '
  /^  migrate:/ { in_migrate=1; next }
  /^  [[:alnum:]_-]+:/ { if (in_migrate) exit }
  in_migrate && /^    entrypoint: sh$/ { found=1 }
  END { if (!found) exit 1 }
' compose.staging.yaml; then
  fail "the one-shot migration service must keep overriding the backend Java entrypoint"
fi
grep -q 'memory: ${STAGING_EV1_MEMORY_LIMIT:-1024m}' compose.staging.yaml ||
  fail "EV-1 staging memory default must be 1024m"
for diagnostic_field in OOMKilled ExitCode Status; do
  grep -q "{{.State.$diagnostic_field}}" "$workflow" ||
    fail "EV-1 deploy failure diagnostics must include $diagnostic_field"
done
if ! awk '
  /EV-1 deployment failed; collecting non-secret Compose diagnostics/ { in_failure=1 }
  in_failure && /docker inspect --format/ { found_inspect=1 }
  in_failure && /^            exit 1$/ {
    if (!found_inspect) exit 1
    found_failure=1
    exit
  }
  END { if (!found_failure) exit 1 }
' "$workflow"; then
  fail "EV-1 state diagnostics must run before deployment failure exits"
fi
grep -q 'context: analysis-service' "$workflow" || fail "missing analysis build context"
grep -q 'context: web-dashboard' "$workflow" || fail "missing dashboard build context"
grep -q 'build-args: BACKEND_URL=http://backend:8080' "$workflow" ||
  fail "dashboard image must use the internal backend route"
grep -q 'stream_image()' "$workflow" ||
  fail "runtime images must transfer without a registry secret"
grep -q 'stream_image "\$IMAGE_TAG"' "$workflow" || fail "backend image must transfer"
grep -q 'stream_image "\$ANALYSIS_IMAGE"' "$workflow" || fail "analysis image must transfer"
grep -q 'stream_image "\$DASHBOARD_IMAGE"' "$workflow" || fail "dashboard image must transfer"
grep -q 'stream_image "\$EV1_IMAGE"' "$workflow" || fail "EV1 image must transfer"
grep -q 'tar -czf - compose.yaml' "$workflow" ||
  fail "deploy must sync the compose files to the server"
grep -q 'tar -xzf - -C' "$workflow" ||
  fail "server must extract the synced compose files"
grep -q 'BACKEND_DEPLOY_PORT' "$workflow" || fail "SSH port must be configurable"
grep -q -- '-p \"\$BACKEND_DEPLOY_PORT\"' "$workflow" || fail "SSH must use the configured port"
grep -q 'StrictHostKeyChecking=yes' "$workflow" || fail "SSH host verification must stay enabled"
grep -q 'UserKnownHostsFile=' "$workflow" || fail "SSH must use pinned known hosts"
grep -q 'doppler run --project trade --config stg' "$workflow" ||
  fail "server deploy must load trade/stg through Doppler"
grep -q 'ANALYSIS_IMAGE="\$ANALYSIS_IMAGE"' "$workflow" ||
  fail "server deploy must select the transferred analysis image"
grep -q 'DASHBOARD_IMAGE="\$DASHBOARD_IMAGE"' "$workflow" ||
  fail "server deploy must select the transferred dashboard image"
grep -q 'EV1_IMAGE="\$EV1_IMAGE"' "$workflow" ||
  fail "server deploy must select the transferred EV1 image"
grep -q 'PATH="\$HOME/bin:\$PATH"' "$workflow" ||
  fail "server deploy must find a user-local Doppler CLI"
grep -q 'compose.staging.credentialed.yaml' "$workflow" ||
  fail "server deploy must use the credentialed staging overlay"
grep -q 'migrate backend' "$workflow" || fail "server deploy must run migration before backend"
grep -q '/actuator/health/readiness' "$workflow" || fail "server deploy must verify readiness"
grep -q 'BACKEND_DEPLOY_SSH_KEY' "$workflow" || fail "SSH key must come from GitHub Secrets"
grep -q 'BACKEND_DEPLOY_KNOWN_HOSTS' "$workflow" ||
  fail "known hosts must come from GitHub Secrets"

if grep -En 'BEGIN (RSA|OPENSSH) PRIVATE KEY|ghp_[A-Za-z0-9]|DOPPLER_TOKEN=' \
  "$workflow" docs/ops/backend-cd.md docs/superpowers/specs/2026-08-03-backend-cd-delta.md >/dev/null; then
  fail "credential-like value found in CD configuration"
fi

grep -q 'up --no-build -d --wait migrate backend dashboard ev1' "$workflow" ||
  fail "server deploy must use only the transferred images"
grep -q 'cleanup_on_exit()' "$workflow" ||
  fail "server deploy must define an exit cleanup"
grep -q 'trap cleanup_on_exit EXIT' "$workflow" ||
  fail "server deploy must clean unused images after success or failure"
grep -q "trap 'exit 143' INT TERM" "$workflow" ||
  fail "server deploy must clean images when interrupted"
grep -q 'exit_status=1' "$workflow" ||
  fail "server deploy must fail when image cleanup fails"
grep -q 'exit "\$exit_status"' "$workflow" ||
  fail "server deploy must propagate cleanup failures"
grep -q "docker inspect --format '{{.Config.Image}}'" "$workflow" ||
  fail "server deploy must preserve exact container image references"
if grep -q 'docker image rm --no-prune' "$workflow"; then
  fail "server deploy must prune untagged image parents"
fi
grep -q 'docker image rm "\$image"' "$workflow" ||
  fail "server deploy must remove unused images with parent pruning"
grep -q 'find -- "\$BACKEND_DEPLOY_PATH" -maxdepth 1 -type f' "$workflow" ||
  fail "server deploy must scope archive cleanup to the deploy path"
grep -Fq -- "-name '.[0-9a-f]*-trade-backend_*.tar.gz'" "$workflow" ||
  fail "server deploy must clean backend transfer archives"
grep -Fq -- "-name '.[0-9a-f]*-trade-analysis_*.tar.gz'" "$workflow" ||
  fail "server deploy must clean analysis transfer archives"
grep -Fq -- "-name '.[0-9a-f]*-trade-dashboard_*.tar.gz'" "$workflow" ||
  fail "server deploy must clean dashboard transfer archives"
grep -Fq -- "-name '.[0-9a-f]*-trade-ev1_*.tar.gz'" "$workflow" ||
  fail "server deploy must clean EV1 transfer archives"
grep -q 'python3 /app/scripts/ev1-status.py' "$workflow" ||
  fail "server deploy must verify EV1 status"
grep -q -- '--manifest /var/lib/ev1/forward/manifest.json' "$workflow" ||
  fail "server deploy must verify the EV1 manifest"
grep -q -- '--runner-status /var/lib/ev1/runner-health.json' "$workflow" ||
  fail "server deploy must verify EV1 runner health"
if bash -c '
  cleanup_on_exit() {
    local exit_status=$?
    exit_status=1
    exit "$exit_status"
  }
  trap cleanup_on_exit EXIT
  true
'; then
  fail "cleanup failure must fail an otherwise successful shell"
fi
grep -q 'VERCEL_TOKEN' "$workflow" || fail "Vercel token must come from GitHub Secrets"
grep -q 'VERCEL_ORG_ID' "$workflow" || fail "Vercel org ID must be configured"
grep -q 'VERCEL_PROJECT_ID' "$workflow" || fail "Vercel project ID must be configured"
if grep -En 'vercel@58.5.1 (link|pull|build)' "$workflow" >/dev/null; then
  fail "Vercel project tokens must deploy without project-settings or local-build CLI calls"
fi
grep -q 'vercel@58.5.1 deploy --yes --prod' "$workflow" ||
  fail "Vercel deploy must use a non-interactive production deployment"
grep -q -- '--project "\$VERCEL_PROJECT_ID"' "$workflow" ||
  fail "Vercel deploy must target the configured project explicitly"

grep -q 'source scripts/cd-image-reuse.sh' "$workflow" || fail "CD must load exact image reuse helper"
grep -q 'if reuse_remote_image "$image"; then return 0; fi' "$workflow" ||
  fail "identical images must reuse the verified image content before transfer"

test "$(grep -Fc 'labels: io.trade.cd.managed=true' "$workflow")" -eq 4 ||
  fail "all four images need the CD cleanup label"
cleanup=$(awk '/<<.CLEANUP.$/ {emit=1; next} /^          CLEANUP$/ {exit} emit {sub(/^          /, ""); print}' "$workflow")
sandbox=$(mktemp -d)
trap 'rm -rf -- "$sandbox"' EXIT
export BACKEND_DEPLOY_PATH="$sandbox"
# Run the remote heredoc with no access to the Docker daemon.
docker() {
  case "$*" in
    'ps -aq'|'image ls --format {{.Repository}}:{{.Tag}}') ;;
    'image ls --filter dangling=true --quiet --no-trunc')
      printf 'sha256:%s%052d\n' 686bc4c2469e 0 d5703ba9466a 0 b5d0bb847a81 0 5f58a9abac05 0 deadbeef0000 0 ;;
    'image inspect --format {{len .RepoTags}} '*)
      if [[ "$5" == sha256:d5703ba9466a* ]]; then echo 1; else echo 0; fi ;;
    'ps -aq --filter ancestor='*)
      if [[ "$4" == ancestor=sha256:b5d0bb847a81* ]]; then echo stopped; fi ;;
    'image rm '*) echo "$*" ;;
    'image prune --force --filter label=io.trade.cd.managed=true') echo scoped; return "${PRUNE_STATUS:-0}" ;;
    *) echo "unexpected docker command: $*" >&2; return 99 ;;
  esac
}
export -f docker
result=$(bash -c "$cleanup") || fail "remote cleanup failed"
[[ "$result" == "$(printf 'image rm sha256:686bc4c2469e%052d\nscoped' 0)" ]] ||
  fail "cleanup must only remove unused legacy IDs and scoped dangling images"
if PRUNE_STATUS=1 bash -c "$cleanup" >/dev/null; then
  fail "remote prune errors must propagate"
fi

echo "trade CD contract: PASS"
