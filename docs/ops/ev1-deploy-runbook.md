# EV-1 production deployment runbook

## 상태: 중단 (2026-12-26)

- CD에서 제외: `.github/workflows/cd.yml`은 더 이상 EV-1 이미지를 빌드·전송·기동하지 않는다.
- 서버의 `ev1` 컨테이너는 `docker stop`으로 정지했다.
- 보존: Compose 서비스 정의(`profile: ev1`), `ev1-data` 볼륨, EV-1 코드.
- 중단 이유:
  - 발표문 35건 중 30건에서 EPS를 읽지 못함
  - 지난 오류가 남아 있으면 `ev1-recorder.py`가 계속 1을 돌려줘 가격 갱신을 건너뜀
  - 공시 원본이 하루 평균 약 115MB 쌓여 12GB 디스크를 채우는 데 일조
  - 판정에 약 8~9년 추정
- 되살리려면: 이 CD 제외 변경을 되돌리고, 위 결함을 먼저 고친다.

## Production shape

EV-1 is a separate, read-only Compose service. It has no database, broker, order, approval, or risk-path dependency.

- Image: `scripts/ev1/Dockerfile`; runner: `scripts/ev1-runner.sh`.
- State volume: named Compose volume `ev1-data`, mounted at `/var/lib/ev1`.
- Recorder manifest: `/var/lib/ev1/forward/manifest.json`.
- Yahoo daily files: `/var/lib/ev1/prices`; the runner refreshes them through the public chart endpoint.
- Backend reads the manifest read-only at `/var/lib/ev1/forward/manifest.json` and exposes MCP tool `get_ev1_status` with `connector:read` only.
- The base service has the `ev1` profile, so local default `docker compose up` does not start it. Credentialed staging explicitly supplies `SEC_USER_AGENT` from Doppler.

The recorder persists a non-secret SEC CIK/SIC mapping in `universe-metadata.json` on first start when the legacy full SEC manifest is absent. It uses only SEC `company_tickers.json` and issuer submissions for that mapping; later XBRL/companyfacts is never used as an event signal. Existing accession-keyed events, raw hashes, `observed_at`, parser status, controls, and metrics remain in the manifest and resume after restart.

## PR → main → CD flow

1. Create a feature branch and PR against `main`.
2. Run applicable CI gates, including the offline EV-1 tests and Compose/CD static contract test.
3. Review the service profile, volume, healthcheck, Doppler reference, read-only MCP scope, and rollback plan. Production merge remains human-approved.
4. Merge the PR into `main` only after review and required checks pass.
5. The existing `.github/workflows/cd.yml` runs after successful CI on the `main` push. It builds/loads backend, analysis, and dashboard images tagged with the commit SHA, streams each image through the existing pinned SSH path, and transfers the three Compose files. EV-1 is excluded (상태 절 참조).
6. On the host, CD runs the existing pinned command with server-side Doppler:

   ```sh
   doppler run --project trade --config stg -- env \
     BACKEND_IMAGE=trade-backend:<commit> \
     ANALYSIS_IMAGE=trade-analysis:<commit> \
     DASHBOARD_IMAGE=trade-dashboard:<commit> \
     docker compose -f compose.yaml -f compose.staging.yaml \
       -f compose.staging.credentialed.yaml \
       up --no-build -d --wait migrate backend dashboard
   ```

   Doppler supplies `SEC_USER_AGENT`; no credential is written to YAML, the workflow, the image, or the manifest.
7. CD waits for Compose health and checks backend readiness. It prunes unused image archives/images, including old `trade-ev1` ones, using the same cleanup path as the other images.

## EV-1 memory and failure diagnosis

CD run `45611134098` recorded `Killed` in the remote EV-1 Compose log during an SEC poll while the backend and dashboard remained healthy. This is treated as EV-1 process/container memory pressure, not an order, database, or rule-path failure. The staging overlay now defaults `STAGING_EV1_MEMORY_LIMIT` to `1024m`; the existing CPU limit, restart policy, named volume, and healthcheck remain unchanged.

EV-1이 CD에서 제외된 뒤 CD는 EV-1 상태 필드(`OOMKilled`, `ExitCode`, `Status`)를 출력하지 않는다. 배포 실패 시 CD는 컨테이너 상태(`ps -a`)만 출력한다. 저장소가 공개라 서비스 로그, 환경값, Doppler 출력은 남기지 않으며, 로그는 서버에서 직접 확인한다.

## Health and status commands

On the deployment host, use the service health and read-only status command. Do not read or print secret environment values.

```sh
docker compose -f compose.yaml -f compose.staging.yaml \
  -f compose.staging.credentialed.yaml --profile ev1 ps ev1

docker compose -f compose.yaml -f compose.staging.yaml \
  -f compose.staging.credentialed.yaml --profile ev1 exec -T ev1 \
  python3 /app/scripts/ev1-status.py \
  --manifest /var/lib/ev1/forward/manifest.json \
  --runner-status /var/lib/ev1/runner-health.json --max-age-seconds 3600
```

A healthy status has `status=healthy`, `health=green`, `error_count=0`, a recent `last_poll`, a metrics object, and `runner_status.status=healthy` when the marker exists. A runner marker with `status=error` makes the result red even if the manifest itself is recent; this surfaces Yahoo/SEC dependency failures without rewriting event data. `NO_DATA` before the first future event is valid and must not be changed to a zero return. The MCP equivalent is the authenticated read-only `get_ev1_status` tool; it never refreshes providers or writes state.

## First-event verification

After the first post-cutoff event, verify the manifest contains:

- SEC acceptance timestamp and recorder `observed_at` separately.
- Raw SEC document hashes and parser status.
- EPS_STRONG25 and CORE_EARNINGS classification, with material concurrent exclusions preserved.
- Ready time, entry bar, primary 5-day and secondary 3/10/20-day exits.
- 30/40/70bp net returns and matched same-date SIC2/liquidity-tercile controls.
- No duplicate accession after a second poll or service restart.
- No broker, order, approval, or risk endpoint activity.

## Restart, recovery, and rollback

- Restart the service without removing `ev1-data`; the manifest and raw evidence are the resume point.
- SEC/Yahoo transient failures remain recorded and are retried on later polls; do not replace missing values with synthetic bars.
- A malformed or stale manifest is unhealthy and must be investigated, not deleted.
- Roll back the image and Compose revision together using the existing CD rollback procedure. Keep the named `ev1-data` volume unless a separately approved data-recovery action exists.
- After rollback, rerun the status command and compare the accession set and manifest hash before and after. Never roll back by creating an empty manifest.

## Boundaries

- EV-1 preregistration remains `claudedocs/event-independent-validation-registration.md`.
- No parameter changes, new strategy, DB migration, order-system change, paper/live order, or approval bypass is part of this runbook.
- Do not deploy or merge without human approval.
