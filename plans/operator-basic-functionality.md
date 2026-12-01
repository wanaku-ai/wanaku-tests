# Test Plan: Wanaku Operator Basic Functionality on OpenShift

## Overview

This test plan verifies the basic functionality of the Wanaku Kubernetes operator on OpenShift. It covers operator
installation, the `WanakuRouter` lifecycle, the resources that the operator creates, Wanaku Server behavior through
the Ingresses, authentication through oauth2-proxy, update reconciliation, the exposure modes, and the deletion
cascade. Wanaku Barn and `WanakuServiceCatalog` are covered by [operator-service-catalog.md](operator-service-catalog.md).

**Components under test:**

| Component       | How the plan uses it                                                                                                                                                                                 |
|-----------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Wanaku operator | Installed with Helm. Reconciles `WanakuRouter`.                                                                                                                                                      |
| Wanaku Server   | Deployed by the operator (`spec.server`). Deployment `<router>-server`, Service `server-<router>` (ports 8080 management, 8081 MCP, 8083 inference, 8084 A2A), Ingresses `<router>-management` and `<router>-mcp`. |
| oauth2-proxy    | Deployed by the operator in Phase 6 (`spec.auth.enabled: true`). Deployment `<router>-oauth2-proxy`, Service `oauth2-proxy-<router>` (ports 4180 MCP, 4181 management).                              |
| Keycloak        | OIDC provider for Phase 6 (see [common/keycloak-setup.md](common/keycloak-setup.md)).                                                                                                                |

The plan does not call tools. Wanaku Server only gets tools from forwards, and the forward workflow on OpenShift is
covered by [camel-integration-capability.md](camel-integration-capability.md).

Every step is fully automatable.

When Saci runs this plan, invoked procedures execute before their parent step. A parent's `Follow` instruction
refers to those completed procedure steps; do not locate the Markdown file in the worker or repeat the procedure.
Assess the parent criteria using the preceding procedure results and any additional state checks needed for evidence.

Run command blocks in Saci's shared Bash session, including procedure blocks, so helper functions and exported
variables remain available to later tests. Source each block in that session; a top-level `return 1` fails the
block without terminating the session. Do not execute blocks as separate scripts or enable `set -e` globally.

**Hard timeout rule:** Saci stops a command block that runs longer than 120 seconds (`limits.operation_timeout_secs`),
and a stopped block can lose the shared Bash session. Any single operation (oc wait, polling loop, port-forward setup,
etc.) that takes longer than **100 seconds** MUST be considered broken. Mark the test as FAIL immediately and abort —
do not wait longer. All `--timeout` values and polling deadlines in this plan MUST NOT exceed `100s`. A test that waits
for several slow operations splits them into separate blocks, so that each block finishes within the Saci limit.

> [!NOTE]
> `docs/operator.md` recommends a wait of 300 seconds for `Ready`, because the Server startup probe allows 150
> seconds and image pulls add time. On a slow cluster, pre-pull the images or record the timeout as an environment
> problem, not as an operator failure.

## Prerequisites

### Required tools

| Tool            | Minimum version              | Verify command            |
|-----------------|------------------------------|---------------------------|
| `oc`            | 4.12+                        | `oc version --client`     |
| `helm`          | 3.x                          | `helm version --short`    |
| `curl`          | any (HTTP-level checks only) | `curl --version`          |
| `jq`            | 1.6+                         | `jq --version`            |
| `openssl`       | any (cookie secret)          | `openssl version`         |
| `tar`           | any (source archive)         | `tar --version`           |
| `wanaku` CLI    | build from source            | `${WANAKU_CLI} --version` |

### Environment variables

Before running this plan, an administrator must provision the `wanaku-test-runner` service account and its RBAC
using [the service account setup guide](setup/service-account-setup.md). The local bootstrap script is
`setup/create-service-account.sh`, relative to this plan directory. Provisioning and token generation are
one-time administrative prerequisites; do not run the bootstrap script as part of this test plan.

Provide these inputs to the test environment before Step 0.1:

| Variable              | Required | Purpose                                                                                 |
|-----------------------|----------|-----------------------------------------------------------------------------------------|
| `OPENSHIFT_API_URL`   | Yes      | Target OpenShift API URL.                                                               |
| `OPENSHIFT_SA_TOKEN`  | Yes      | Secret token for the provisioned `wanaku-test-runner` service account. Do not print it. |
| `WANAKU_SA_NAMESPACE` | No       | Namespace containing that service account; defaults to `wanaku-test-infra`.             |

`WANAKU_SA_NAMESPACE` identifies the persistent service-account infrastructure. It is separate from
`WANAKU_NAMESPACE`, the unique per-run test namespace created in Step 1.1.

All later phases require a successful login and identity verification in Step 0.1. Use a Saci run policy that
stops on failure so a rejected identity cannot proceed to namespace creation or deployment.

Step S.0 reuses the current directory when it contains the Wanaku Barn operator chart and realm configuration;
otherwise it downloads those assets from `wanaku-ai/wanaku-barn`. Set `WANAKU_BARN_REF` to a branch, tag or commit
(default: `main`) to select the source version. To use an existing checkout instead, explicitly set
`WANAKU_REPO_ROOT` to its root; an invalid explicit path fails rather than triggering a download. Downloaded
sources are isolated in a temporary directory and removed after Helm teardown in Step 10.1.

Supply `WANAKU_KEYCLOAK_ADMIN_CLI` if its executable is not named `wanaku-keycloak-admin`. Both CLIs must already
exist in the worker; the plan does not build or download executable binaries.

All image tags default to `latest` and can be overridden. The setup phase sets the environment variables after
Step 1.1 creates and verifies the unique `WANAKU_NAMESPACE` for this run.

`WANAKU_CLI_TLS_OPTS` and `CURL_TLS_OPTS` are not quoted in the commands below on purpose: each holds zero or one
option.

---

## Phase 0: OpenShift Login

### Step 0.1: Log in to OpenShift

Log in to the target OpenShift cluster using the token for the provisioned `wanaku-test-runner` service account.

Follow [common/openshift-login.md](common/openshift-login.md).

After the login procedure, verify the exact identity before creating the test namespace. Reject personal accounts
and other service accounts. Run this block in the shared Bash session.

```bash run
EXPECTED_IDENTITY="system:serviceaccount:${WANAKU_SA_NAMESPACE:-wanaku-test-infra}:wanaku-test-runner"
if ! ACTUAL_IDENTITY=$(oc whoami 2>/dev/null); then
  echo "FAIL: cannot verify the logged-in service account"
  return 1
fi
if [ "${ACTUAL_IDENTITY}" != "${EXPECTED_IDENTITY}" ]; then
  echo "FAIL: logged-in identity is not the configured wanaku-test-runner service account"
  return 1
fi
echo "PASS: logged in as the configured wanaku-test-runner service account"
```

**Expected result:**

- The procedure logs in to the target OpenShift cluster using a service account token.
- The output includes `PASS: logged in as the configured wanaku-test-runner service account`.
- The output contains no line starting with `FAIL:`.
- The identity verification script exits with code 0.


---

## Phase 1: Environment Setup

### Step 1.1: Create namespace

Create and verify the namespace.

Follow [common/namespace-setup.md](common/namespace-setup.md).

**Expected result:**

- The namespace is created and verified.

## Phase S: Setup

### Step S.0: Prepare the operator Helm chart and realm configuration

Reuse a supplied Wanaku Barn checkout, or download its source archive from the official repository. Keep the
chart available through Helm teardown. Run this block in the shared Bash session.

```bash run
WANAKU_DOWNLOADED_SOURCE_DIR=""
export WANAKU_BARN_REF="${WANAKU_BARN_REF:-main}"
if [ -n "${WANAKU_REPO_ROOT+x}" ]; then
  if [ ! -r "${WANAKU_REPO_ROOT}/apps/wanaku-operator/deploy/helm/wanaku-operator/Chart.yaml" ] \
      || [ ! -r "${WANAKU_REPO_ROOT}/deploy/auth/wanaku-config.json" ]; then
    echo "FAIL: supplied WANAKU_REPO_ROOT lacks the operator chart or realm configuration"
    return 1
  fi
  export WANAKU_REPO_ROOT
  echo "PASS: existing Wanaku Barn source assets reused"
elif [ -r "./apps/wanaku-operator/deploy/helm/wanaku-operator/Chart.yaml" ] \
    && [ -r "./deploy/auth/wanaku-config.json" ]; then
  export WANAKU_REPO_ROOT="${PWD}"
  echo "PASS: existing Wanaku Barn source assets reused"
else
  for CMD in curl tar; do
    command -v "${CMD}" > /dev/null 2>&1 || { echo "FAIL: ${CMD} is required to download source assets"; return 1; }
  done
  WANAKU_DOWNLOADED_SOURCE_DIR=$(mktemp -d "${TMPDIR:-/tmp}/wanaku-operator-source.XXXXXX") || return 1
  mkdir "${WANAKU_DOWNLOADED_SOURCE_DIR}/repo" || return 1
  curl --fail --location --connect-timeout 10 --max-time 90 \
    "https://github.com/wanaku-ai/wanaku-barn/archive/${WANAKU_BARN_REF}.tar.gz" \
    --output "${WANAKU_DOWNLOADED_SOURCE_DIR}/source.tar.gz" \
    || { echo "FAIL: Wanaku Barn source archive download failed"; return 1; }
  tar -xzf "${WANAKU_DOWNLOADED_SOURCE_DIR}/source.tar.gz" \
    --strip-components=1 -C "${WANAKU_DOWNLOADED_SOURCE_DIR}/repo" \
    || { echo "FAIL: Wanaku Barn source archive extraction failed"; return 1; }
  if [ ! -r "${WANAKU_DOWNLOADED_SOURCE_DIR}/repo/apps/wanaku-operator/deploy/helm/wanaku-operator/Chart.yaml" ] \
      || [ ! -r "${WANAKU_DOWNLOADED_SOURCE_DIR}/repo/deploy/auth/wanaku-config.json" ]; then
    echo "FAIL: downloaded source lacks the operator chart or realm configuration"
    return 1
  fi
  export WANAKU_REPO_ROOT="${WANAKU_DOWNLOADED_SOURCE_DIR}/repo"
  echo "PASS: Wanaku Barn source assets downloaded"
fi
```

**Expected result:**

- The output includes `PASS: existing Wanaku Barn source assets reused` or `PASS: Wanaku Barn source assets downloaded`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test S.1: Prerequisite check script

Run this block in the shared Bash session.

```bash run
FAIL=0
for CMD in oc helm curl jq openssl tar; do
  if ! command -v "${CMD}" > /dev/null 2>&1; then
    echo "FAIL: ${CMD} is not installed"
    FAIL=1
  else
    echo "PASS: ${CMD} found at $(command -v "${CMD}")"
  fi
done

if ! ${WANAKU_CLI:-wanaku} --help > /dev/null 2>&1; then
  echo "FAIL: the Wanaku CLI (${WANAKU_CLI:-wanaku}) does not run"
  FAIL=1
else
  echo "PASS: the Wanaku CLI runs"
fi

if ! ${WANAKU_KEYCLOAK_ADMIN_CLI:-wanaku-keycloak-admin} --help > /dev/null 2>&1; then
  echo "FAIL: the Keycloak admin CLI does not run"
  FAIL=1
else
  echo "PASS: the Keycloak admin CLI runs"
fi

for ASSET in "${WANAKU_REPO_ROOT:-.}/deploy/auth/wanaku-config.json" \
    "${WANAKU_REPO_ROOT:-.}/apps/wanaku-operator/deploy/helm/wanaku-operator/Chart.yaml"; do
  if [ -r "${ASSET}" ]; then
    echo "PASS: required deployment asset is readable: ${ASSET}"
  else
    echo "FAIL: required deployment asset is missing or unreadable: ${ASSET}"
    FAIL=1
  fi
done

[ "${FAIL}" -eq 0 ] && echo "PASS: all prerequisites met" || { echo "FAIL: one or more prerequisites missing"; return 1; }
```

**Expected result:**

- The output includes `PASS: oc found at`.
- The output includes `PASS: helm found at`.
- The output includes `PASS: curl found at`.
- The output includes `PASS: jq found at`.
- The output includes `PASS: openssl found at`.
- The output includes `PASS: tar found at`.
- The output includes `PASS: the Wanaku CLI runs`.
- The output includes `PASS: the Keycloak admin CLI runs`.
- The output includes `PASS: required deployment asset is readable:` for the realm configuration and operator chart.
- The output includes `PASS: all prerequisites met`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Step S.2: Set environment variables

All image tags default to `latest` and can be overridden.

```bash run
export WANAKU_REPO_ROOT="${WANAKU_REPO_ROOT:-.}"
export WANAKU_SERVER_IMAGE="${WANAKU_SERVER_IMAGE:-quay.io/wanaku/wanaku-server:latest}"
export WANAKU_ROUTER_NAME="${WANAKU_ROUTER_NAME:-wanaku-test-router}"
# Wanaku CLI: an installed binary, or "java -jar ${WANAKU_REPO_ROOT}/apps/wanaku-cli/target/quarkus-app/quarkus-run.jar"
export WANAKU_CLI="${WANAKU_CLI:-wanaku}"
# The operator Ingresses use the TLS certificate of the cluster ingress controller. Set these to empty values when that certificate is trusted.
export WANAKU_CLI_TLS_OPTS="${WANAKU_CLI_TLS_OPTS---insecure}"
export CURL_TLS_OPTS="${CURL_TLS_OPTS--k}"
# Isolate credentials per test run to avoid contention (see #1697)
export WANAKU_CREDENTIALS="${WANAKU_CREDENTIALS:-/tmp/wanaku-creds-${WANAKU_NAMESPACE}}"
```

**Expected result:**

- The commands exit with code 0 (inferred).

### Step S.3: Define the wait_for_deletion helper

Define the `wait_for_deletion` function.

Follow [common/wait-for-deletion.md](common/wait-for-deletion.md).

**Expected result:**

- The block defines the `wait_for_deletion` function without errors (inferred).

### Step S.4: Define the custom resource condition helpers

The function polls a condition until it has the expected status and, optionally, the expected reason. It fails after
100 seconds.

```bash run
wait_cr_condition() {
  # $1 = kind, $2 = name, $3 = condition type, $4 = expected status, $5 = expected reason (optional)
  WCC_END=$(( $(date +%s) + 100 ))
  while [ "$(date +%s)" -lt "${WCC_END}" ]; do
    WCC_STATUS=$(oc get "$1" "$2" -n "${WANAKU_NAMESPACE}" \
      -o jsonpath="{.status.conditions[?(@.type==\"$3\")].status}" 2>/dev/null)
    WCC_REASON=$(oc get "$1" "$2" -n "${WANAKU_NAMESPACE}" \
      -o jsonpath="{.status.conditions[?(@.type==\"$3\")].reason}" 2>/dev/null)
    if [ "${WCC_STATUS}" = "$4" ] && { [ -z "$5" ] || [ "${WCC_REASON}" = "$5" ]; }; then
      echo "PASS: $1/$2 condition $3=${WCC_STATUS} (reason ${WCC_REASON})"
      return 0
    fi
    sleep 3
  done
  echo "FAIL: $1/$2 condition $3 is '${WCC_STATUS}' (reason '${WCC_REASON}'), expected '$4' ${5:+(reason $5)}"
  oc get "$1" "$2" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.status.conditions}'; echo
  return 1
}

router_jsonpath() {
  oc get wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" -o jsonpath="$1"
}

# Compares a value with the expected value. Sets FAIL=1 on a mismatch. Each test resets FAIL=0 first.
check() { # $1 = description, $2 = actual, $3 = expected
  if [ "$2" = "$3" ]; then echo "PASS: $1 = $2"; else echo "FAIL: $1 = '$2', expected '$3'"; FAIL=1; fi
}
```

**Expected result:**

- The block defines the `wait_cr_condition`, `router_jsonpath` and `check` functions without errors (inferred).

---

## Phase 1: Environment Setup (continued)

### Step 1.2: Deploy Keycloak

Follow [common/keycloak-setup.md](common/keycloak-setup.md).

Keycloak is used only in Phase 6. After completion,
verify these variables are set:

Run this block in the shared Bash session.

```bash run
for VAR_NAME in KEYCLOAK_URL WANAKU_CLIENT_SECRET WANAKU_AUTH_SECRET_NAME WANAKU_AUTH_ISSUER_URL WANAKU_AUTH_INTERNAL_ISSUER_URL WANAKU_TEST_USER WANAKU_TEST_PASS; do
  eval "VAL=\${${VAR_NAME}}"
  if [ -z "${VAL}" ]; then
    echo "FAIL: ${VAR_NAME} is not set"
    return 1
  fi
  echo "PASS: ${VAR_NAME} is set"
done
```

**Expected result:**

- The output includes `PASS: KEYCLOAK_URL is set`.
- The output includes `PASS: WANAKU_CLIENT_SECRET is set`.
- The output includes `PASS: WANAKU_AUTH_SECRET_NAME is set`.
- The output includes `PASS: WANAKU_AUTH_ISSUER_URL is set`.
- The output includes `PASS: WANAKU_AUTH_INTERNAL_ISSUER_URL is set`.
- The output includes `PASS: WANAKU_TEST_USER is set`.
- The output includes `PASS: WANAKU_TEST_PASS is set`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.


---

## Phase 2: Operator Installation

### Step 2.1: Install the operator

Install the operator via Helm and verify CRDs, RBAC, and health endpoints.

Follow [common/operator-deployment.md](common/operator-deployment.md).

**Expected result:**

- The operator is installed via Helm, and the procedure verifies CRDs, RBAC, and health endpoints.


---

## Phase 3: WanakuRouter Lifecycle

### Test 3.1: Create a WanakuRouter without authentication

**Description:** Create a `WanakuRouter`. Authentication stays disabled until Phase 6.

```bash run
cat <<EOF | oc apply -n "${WANAKU_NAMESPACE}" -f -
apiVersion: "wanaku.ai/v1alpha1"
kind: WanakuRouter
metadata:
  name: ${WANAKU_ROUTER_NAME}
spec:
  exposure:
    listeners:
      management:
        host: ${WANAKU_ROUTER_NAME}-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}
      mcp:
        host: ${WANAKU_ROUTER_NAME}-mcp-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}
  imagePullPolicy: Always
  server:
    image: ${WANAKU_SERVER_IMAGE}
EOF
```

**Verification - CR accepted and Ready:**

```bash run
oc get wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" -o name
echo "router-cr-exists=$?"
# Expected: router-cr-exists=0

oc wait "wanakurouter/${WANAKU_ROUTER_NAME}" --for=condition=Ready --timeout=100s -n "${WANAKU_NAMESPACE}"
# Expected output: wanakurouter.wanaku.ai/wanaku-test-router condition met
```

**Expected result:**

- The output includes `router-cr-exists=0`.
- The output reports the `WanakuRouter` condition is met.

### Test 3.2: Verify the router conditions

**Description:** `Ready` is `True` only when every other condition is `True`. Without authentication, `AuthConfigured`
is `True` with the reason `AuthDisabled`, and the operator records one `Warning` event.

Run this block in the shared Bash session.

```bash run
FAIL=0
for EXPECTED in "Reconciled:True:ReconcileSucceeded" "ServerAvailable:True:Available" \
    "AuthConfigured:True:AuthDisabled" "ExposureReady:True:Exposed" "Ready:True:"; do
  TYPE=$(echo "${EXPECTED}" | cut -d: -f1)
  STATUS=$(echo "${EXPECTED}" | cut -d: -f2)
  REASON=$(echo "${EXPECTED}" | cut -d: -f3)
  wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" "${TYPE}" "${STATUS}" "${REASON}" || FAIL=1
done

# Without auth there is no AuthProxyAvailable condition
[ -z "$(router_jsonpath '{.status.conditions[?(@.type=="AuthProxyAvailable")].status}')" ] \
  && echo "PASS: no AuthProxyAvailable condition without auth" \
  || { echo "FAIL: AuthProxyAvailable condition present without auth"; FAIL=1; }

GEN=$(router_jsonpath '{.metadata.generation}')
OBS=$(router_jsonpath '{.status.observedGeneration}')
[ "${GEN}" = "${OBS}" ] && echo "PASS: observedGeneration=${OBS}" \
  || { echo "FAIL: observedGeneration=${OBS}, generation=${GEN}"; FAIL=1; }

oc get events -n "${WANAKU_NAMESPACE}" --field-selector "involvedObject.name=${WANAKU_ROUTER_NAME},type=Warning" \
  -o jsonpath='{.items[*].reason}' | grep -q "AuthDisabled" \
  && echo "PASS: Warning event AuthDisabled recorded" \
  || echo "WARN: no AuthDisabled Warning event found (events may have expired)"

[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Reconciled=True (reason ReconcileSucceeded)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition ServerAvailable=True (reason Available)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition AuthConfigured=True (reason AuthDisabled)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition ExposureReady=True (reason Exposed)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Ready=True`.
- The output includes `PASS: no AuthProxyAvailable condition without auth`.
- The output includes `PASS: observedGeneration=`.
- The output includes `PASS: Warning event AuthDisabled recorded` or `WARN: no AuthDisabled Warning event found (events may have expired)`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 3.3: Verify the Wanaku Server Deployment

**Description:** The operator creates the `<router>-server` Deployment with the requested image, the global pull
policy, the persistence settings and the `/healthz` probes on the named `management` port.

Run this block in the shared Bash session.

```bash run
DEPLOYMENT="${WANAKU_ROUTER_NAME}-server"
oc wait "deployment/${DEPLOYMENT}" --for=condition=Available --timeout=100s -n "${WANAKU_NAMESPACE}"

dep_jsonpath() { oc get deployment "${DEPLOYMENT}" -n "${WANAKU_NAMESPACE}" -o jsonpath="$1"; }
FAIL=0

check "image" "$(dep_jsonpath '{.spec.template.spec.containers[0].image}')" "${WANAKU_SERVER_IMAGE}"
check "imagePullPolicy" "$(dep_jsonpath '{.spec.template.spec.containers[0].imagePullPolicy}')" "Always"
check "container name" "$(dep_jsonpath '{.spec.template.spec.containers[0].name}')" "wanaku-server"
check "WANAKU_MGMT_LISTEN" "$(dep_jsonpath '{.spec.template.spec.containers[0].env[?(@.name=="WANAKU_MGMT_LISTEN")].value}')" "0.0.0.0:8080"
check "WANAKU_PERSIST_BACKEND" "$(dep_jsonpath '{.spec.template.spec.containers[0].env[?(@.name=="WANAKU_PERSIST_BACKEND")].value}')" "file"
check "WANAKU_PERSIST_PATH" "$(dep_jsonpath '{.spec.template.spec.containers[0].env[?(@.name=="WANAKU_PERSIST_PATH")].value}')" "/data/registry"
for PROBE in livenessProbe readinessProbe startupProbe; do
  check "${PROBE} path" "$(dep_jsonpath "{.spec.template.spec.containers[0].${PROBE}.httpGet.path}")" "/healthz"
  check "${PROBE} port" "$(dep_jsonpath "{.spec.template.spec.containers[0].${PROBE}.httpGet.port}")" "management"
done
check "registry volume claim" "$(dep_jsonpath '{.spec.template.spec.volumes[?(@.name=="server-volume")].persistentVolumeClaim.claimName}')" "${WANAKU_ROUTER_NAME}-server-data"

[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: image =`.
- The output includes `PASS: imagePullPolicy =`.
- The output includes `PASS: container name =`.
- The output includes `PASS: WANAKU_MGMT_LISTEN =`.
- The output includes `PASS: WANAKU_PERSIST_BACKEND =`.
- The output includes `PASS: WANAKU_PERSIST_PATH =`.
- The output includes `PASS: livenessProbe path =`.
- The output includes `PASS: livenessProbe port =`.
- The output includes `PASS: readinessProbe path =`.
- The output includes `PASS: readinessProbe port =`.
- The output includes `PASS: startupProbe path =`.
- The output includes `PASS: startupProbe port =`.
- The output includes `PASS: registry volume claim =`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 3.4: Verify the Wanaku Server Service

**Description:** The `server-<router>` ClusterIP Service exposes the four listener ports.

Run this block in the shared Bash session.

```bash run
SVC="server-${WANAKU_ROUTER_NAME}"
SVC_TYPE=$(oc get service "${SVC}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.type}')
[ "${SVC_TYPE}" = "ClusterIP" ] && echo "PASS: ${SVC} is ClusterIP" || { echo "FAIL: ${SVC} type is '${SVC_TYPE}'"; return 1; }

PORTS=$(oc get service "${SVC}" -n "${WANAKU_NAMESPACE}" \
  -o jsonpath='{range .spec.ports[*]}{.name}={.port}{" "}{end}')
echo "ports: ${PORTS}"
for EXPECTED in management=8080 mcp=8081 inference=8083 a2a=8084; do
  echo " ${PORTS} " | grep -q " ${EXPECTED} " && echo "PASS: port ${EXPECTED}" || { echo "FAIL: port ${EXPECTED} missing"; return 1; }
done
```

**Expected result:**

- The output includes `PASS: <SVC> is ClusterIP`.
- The output includes `PASS: port management=8080`.
- The output includes `PASS: port mcp=8081`.
- The output includes `PASS: port inference=8083`.
- The output includes `PASS: port a2a=8084`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 3.6: Verify the PVCs

**Description:** The Server stores `registry.json` on the `<WANAKU_ROUTER_NAME>-server-data` PVC.

Run this block in the shared Bash session.

```bash run
FAIL=0
for PVC in "${WANAKU_ROUTER_NAME}-server-data"; do
  PHASE=$(oc get pvc "${PVC}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.status.phase}' 2>/dev/null)
  check "PVC ${PVC} phase" "${PHASE}" "Bound"
done
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: PVC <WANAKU_ROUTER_NAME>-server-data phase =`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 3.8: Verify the Ingresses

**Description:** With `spec.exposure.listeners`, the operator creates one Ingress for each listener. The
`<router>-management` Ingress sends `/` to the management port 8080. The `<router>-mcp` Ingress sends `/` to the MCP
port 8081.

Run this block in the shared Bash session.

```bash run
FAIL=0
for ENTRY in "management:8080:${WANAKU_ROUTER_NAME}" "mcp:8081:${WANAKU_ROUTER_NAME}-mcp"; do
  LISTENER=$(echo "${ENTRY}" | cut -d: -f1)
  PORT=$(echo "${ENTRY}" | cut -d: -f2)
  HOST_PREFIX=$(echo "${ENTRY}" | cut -d: -f3)
  INGRESS="${WANAKU_ROUTER_NAME}-${LISTENER}"
  ingress_jsonpath() { oc get ingress "${INGRESS}" -n "${WANAKU_NAMESPACE}" -o jsonpath="$1"; }
  HOST=$(ingress_jsonpath '{.spec.rules[0].host}')
  check "Ingress ${INGRESS} host" "${HOST}" "${HOST_PREFIX}-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}"
  check "Ingress ${INGRESS} service" "$(ingress_jsonpath '{.spec.rules[0].http.paths[0].backend.service.name}')" "server-${WANAKU_ROUTER_NAME}"
  check "Ingress ${INGRESS} port" "$(ingress_jsonpath '{.spec.rules[0].http.paths[0].backend.service.port.number}')" "${PORT}"
  check "Ingress ${INGRESS} path" "$(ingress_jsonpath '{.spec.rules[0].http.paths[0].path}')" "/"
done
[ "${FAIL}" -eq 0 ] || return 1

export WANAKU_ROUTER_URL="https://$(oc get ingress "${WANAKU_ROUTER_NAME}-management" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].host}')"
export WANAKU_ROUTER_MCP_URL="https://$(oc get ingress "${WANAKU_ROUTER_NAME}-mcp" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].host}')"
echo "management: ${WANAKU_ROUTER_URL}"
echo "mcp:        ${WANAKU_ROUTER_MCP_URL}"
```

**Expected result:**

- For each Ingress `<WANAKU_ROUTER_NAME>-management` and `<WANAKU_ROUTER_NAME>-mcp`, the output includes
  `PASS: Ingress <name> host =`, `PASS: Ingress <name> service =`, `PASS: Ingress <name> port =` and
  `PASS: Ingress <name> path =`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 3.9: Verify the status endpoints

**Description:** `status.host` contains the management URL. `status.endpoints` contains one URL per exposed listener
and, for the standard Server variant, the admin UI URL.

Run this block in the shared Bash session.

```bash run
FAIL=0
MCP_HOST=$(echo "${WANAKU_ROUTER_MCP_URL}" | sed 's|^https://||')
check "status.host" "$(router_jsonpath '{.status.host}')" "${WANAKU_ROUTER_URL}"
check "status.endpoints.management" "$(router_jsonpath '{.status.endpoints.management}')" "${WANAKU_ROUTER_URL}/"
check "status.endpoints.mcp" "$(router_jsonpath '{.status.endpoints.mcp}')" "${WANAKU_ROUTER_MCP_URL}/default/mcp"
check "status.endpoints.adminUi" "$(router_jsonpath '{.status.endpoints.adminUi}')" "${WANAKU_ROUTER_URL}/admin/"

STREAMABLE=$(router_jsonpath '{.status.streamableEndpoint}')
case "${STREAMABLE}" in
  "https://${MCP_HOST}/"*) echo "PASS: status.streamableEndpoint=${STREAMABLE}" ;;
  *) echo "FAIL: status.streamableEndpoint='${STREAMABLE}'"; FAIL=1 ;;
esac
[ "${FAIL}" -eq 0 ] || return 1
```

> [!NOTE]
> Since wanaku-ai/wanaku-barn#282, `status.endpoints.mcp` and `status.streamableEndpoint` name the endpoint of the
> `default` namespace (`https://<mcp-host>/default/mcp`), and `status.sseEndpoint` is empty. Wanaku Server rejects the
> bare `/mcp` path (Test 4.4).

**Expected result:**

- The output includes `PASS: status.host =`.
- The output includes `PASS: status.endpoints.management =`.
- The output includes `PASS: status.endpoints.mcp =`.
- The output includes `PASS: status.endpoints.adminUi =`.
- The output includes `PASS: status.streamableEndpoint=`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 3.10: Verify owner references

**Description:** All operator-managed resources have an owner reference to the `WanakuRouter`. Kubernetes uses it to
delete them in Phase 9.

Run this block in the shared Bash session.

```bash run
ROUTER_UID=$(router_jsonpath '{.metadata.uid}')
FAIL=0
for RESOURCE in "deployment/${WANAKU_ROUTER_NAME}-server" "service/server-${WANAKU_ROUTER_NAME}" \
    "pvc/${WANAKU_ROUTER_NAME}-server-data" \
    "ingress.networking.k8s.io/${WANAKU_ROUTER_NAME}-management" "ingress.networking.k8s.io/${WANAKU_ROUTER_NAME}-mcp"; do
  OWNER_UID=$(oc get "${RESOURCE}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.metadata.ownerReferences[0].uid}' 2>/dev/null)
  check "${RESOURCE} owner" "${OWNER_UID}" "${ROUTER_UID}"
done

# The operator labels the Deployments that it manages
for DEPLOYMENT in "${WANAKU_ROUTER_NAME}-server"; do
  check "${DEPLOYMENT} managed-by label" \
    "$(oc get deployment "${DEPLOYMENT}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.metadata.labels.app\.kubernetes\.io/managed-by}')" \
    "wanaku-operator"
done
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: deployment/<WANAKU_ROUTER_NAME>-server owner =`.
- The output includes `PASS: service/server-<WANAKU_ROUTER_NAME> owner =`.
- The output includes `PASS: pvc/<WANAKU_ROUTER_NAME>-server-data owner =`.
- The output includes `PASS: ingress.networking.k8s.io/<WANAKU_ROUTER_NAME>-management owner =`.
- The output includes `PASS: ingress.networking.k8s.io/<WANAKU_ROUTER_NAME>-mcp owner =`.
- The output includes `PASS: <WANAKU_ROUTER_NAME>-server managed-by label = wanaku-operator`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.


---

## Phase 4: Wanaku Server Through the Ingresses

Authentication is disabled in this phase. Use `--no-auth` for the CLI.

### Test 4.1: Verify the health endpoints

**Description:** `GET /health` and `GET /healthz` return `200` with the response envelope `{"data":{"status":"ok"},"error":null}`.
`curl` is used because this test checks HTTP-level behavior.

Run this block in the shared Bash session.

```bash run
for PATH_SUFFIX in /health /healthz; do
  BODY=$(curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -w '\n%{http_code}' "${WANAKU_ROUTER_URL}${PATH_SUFFIX}")
  CODE=$(echo "${BODY}" | tail -1)
  STATUS=$(echo "${BODY}" | sed '$d' | jq -r '.data.status' 2>/dev/null)
  if [ "${CODE}" = "200" ] && [ "${STATUS}" = "ok" ]; then
    echo "PASS: ${PATH_SUFFIX} returns 200 and status ok"
  else
    echo "FAIL: ${PATH_SUFFIX} returned HTTP ${CODE}, status '${STATUS}'"
    return 1
  fi
done
```

**Expected result:**

- The output includes `PASS: /health returns 200 and status ok`.
- The output includes `PASS: /healthz returns 200 and status ok`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 4.2: Verify the management API with the CLI

**Description:** The CLI lists the namespaces through the management Ingress. The `default` namespace always exists.

Run this block in the shared Bash session.

```bash run
OUTPUT=$(${WANAKU_CLI} namespaces list --host "${WANAKU_ROUTER_URL}" ${WANAKU_CLI_TLS_OPTS} --no-auth --plain 2>&1)
EXIT_CODE=$?
echo "${OUTPUT}"
if [ "${EXIT_CODE}" -eq 0 ] && echo "${OUTPUT}" | grep -q "^default"; then
  echo "PASS: namespace 'default' listed through ${WANAKU_ROUTER_URL}"
else
  echo "FAIL: namespaces list failed (exit code ${EXIT_CODE})"
  return 1
fi
```

**Expected result:**

- The output includes `PASS: namespace 'default' listed through`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 4.3: Create a namespace, and reject an invalid name

**Description:** Namespace names are DNS labels. The Server rejects a name with uppercase letters or underscores.

Run this block in the shared Bash session.

```bash run
export OP_TEST_NAMESPACE="${OP_TEST_NAMESPACE:-op-test-ns}"

OUTPUT=$(${WANAKU_CLI} namespaces create "${OP_TEST_NAMESPACE}" --host "${WANAKU_ROUTER_URL}" ${WANAKU_CLI_TLS_OPTS} --no-auth 2>&1)
echo "${OUTPUT}"
echo "${OUTPUT}" | grep -q "Namespace created: ${OP_TEST_NAMESPACE}" \
  && echo "PASS: namespace ${OP_TEST_NAMESPACE} created" \
  || { echo "FAIL: namespace ${OP_TEST_NAMESPACE} not created"; return 1; }

# Negative test
OUTPUT=$(${WANAKU_CLI} namespaces create "Bad_NS" --host "${WANAKU_ROUTER_URL}" ${WANAKU_CLI_TLS_OPTS} --no-auth 2>&1)
EXIT_CODE=$?
echo "${OUTPUT}"
if [ "${EXIT_CODE}" -ne 0 ] && echo "${OUTPUT}" | grep -q "lowercase alphanumeric"; then
  echo "PASS: invalid namespace name rejected"
else
  echo "FAIL: invalid namespace name was not rejected (exit code ${EXIT_CODE})"
  return 1
fi
```

**Expected result:**

- The output includes `PASS: namespace <OP_TEST_NAMESPACE> created`.
- The output includes `PASS: invalid namespace name rejected`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 4.4: Verify the MCP endpoint through the MCP Ingress

**Description:** The MCP endpoint is `<mcp-ingress-url>/<namespace>/mcp` (Streamable HTTP). No forward exists, so the tool
list is empty. The bare `/mcp` path is rejected with the JSON-RPC error `-32600`.

Run this block in the shared Bash session.

```bash run
OUTPUT=$(${WANAKU_CLI} mcp tool list --uri "${WANAKU_ROUTER_MCP_URL}/default/mcp" ${WANAKU_CLI_TLS_OPTS} --no-auth --plain 2>&1)
EXIT_CODE=$?
echo "${OUTPUT}"
[ "${EXIT_CODE}" -eq 0 ] && echo "PASS: MCP endpoint ${WANAKU_ROUTER_MCP_URL}/default/mcp answers" \
  || { echo "FAIL: MCP tool list failed (exit code ${EXIT_CODE})"; return 1; }

OUTPUT=$(${WANAKU_CLI} mcp tool list --uri "${WANAKU_ROUTER_MCP_URL}/${OP_TEST_NAMESPACE}/mcp" ${WANAKU_CLI_TLS_OPTS} --no-auth --plain 2>&1)
[ $? -eq 0 ] && echo "PASS: namespace endpoint /${OP_TEST_NAMESPACE}/mcp answers" \
  || { echo "FAIL: namespace endpoint failed: ${OUTPUT}"; return 1; }

# Negative test: bare /mcp
OUTPUT=$(${WANAKU_CLI} mcp tool list --uri "${WANAKU_ROUTER_MCP_URL}/mcp" ${WANAKU_CLI_TLS_OPTS} --no-auth --plain 2>&1)
EXIT_CODE=$?
if [ "${EXIT_CODE}" -ne 0 ] && echo "${OUTPUT}" | grep -q "invalid MCP endpoint path"; then
  echo "PASS: bare /mcp rejected (-32600 invalid MCP endpoint path)"
else
  echo "FAIL: bare /mcp was not rejected (exit code ${EXIT_CODE}): ${OUTPUT}"
  return 1
fi
```

**Expected result:**

- The output includes `PASS: MCP endpoint <WANAKU_ROUTER_MCP_URL>/default/mcp answers`.
- The output includes `PASS: namespace endpoint /<OP_TEST_NAMESPACE>/mcp answers`.
- The output includes `PASS: bare /mcp rejected (-32600 invalid MCP endpoint path)`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 4.5: Verify the admin UI

**Description:** The standard Server variant serves the admin UI at `/admin/`. `curl` is used because this test checks
HTTP-level routing.

Run this block in the shared Bash session.

```bash run
CODE=$(curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -o /dev/null -w '%{http_code}' "${WANAKU_ROUTER_URL}/admin/")
[ "${CODE}" = "200" ] && echo "PASS: admin UI returns 200" || { echo "FAIL: admin UI returned HTTP ${CODE}"; return 1; }
```

**Expected result:**

- The output includes `PASS: admin UI returns 200`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 4.7: Verify the Server registry survives a pod restart

**Description:** The Server writes `registry.json` to `/data/registry` on the `<WANAKU_ROUTER_NAME>-server-data` PVC. A
namespace created in Test 4.3 must still exist after the pod is replaced.

Run these blocks in the shared Bash session. The first block deletes the pod. The second waits for the replacement
pod and checks the namespace.

```bash run
OLD_POD=$(oc get pods -l "app=${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.items[0].metadata.name}')
oc delete pod "${OLD_POD}" -n "${WANAKU_NAMESPACE}" --wait=true --timeout=100s
```

```bash run
oc rollout status "deployment/${WANAKU_ROUTER_NAME}-server" --timeout=100s -n "${WANAKU_NAMESPACE}" \
  || { echo "FAIL: deployment/${WANAKU_ROUTER_NAME}-server did not roll out"; return 1; }
oc wait pod -l "app=${WANAKU_ROUTER_NAME}-server" --for=condition=Ready --timeout=100s -n "${WANAKU_NAMESPACE}"

OUTPUT=$(${WANAKU_CLI} namespaces list --host "${WANAKU_ROUTER_URL}" ${WANAKU_CLI_TLS_OPTS} --no-auth --plain 2>&1)
echo "${OUTPUT}" | grep -q "^${OP_TEST_NAMESPACE}" \
  && echo "PASS: namespace ${OP_TEST_NAMESPACE} persisted across the pod restart" \
  || { echo "FAIL: namespace ${OP_TEST_NAMESPACE} lost after the pod restart"; echo "${OUTPUT}"; return 1; }
```

**Expected result:**

- The output includes `PASS: namespace <OP_TEST_NAMESPACE> persisted across the pod restart`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.


---

## Phase 6: Authentication Through oauth2-proxy

### Test 6.1: Negative test - auth enabled without issuerUrl

**Description:** `spec.auth.issuerUrl` and `spec.auth.secretName` are required when `spec.auth.enabled` is `true`.
Validation fails before the operator changes any resource.

Run this block in the shared Bash session.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p "{\"spec\":{\"auth\":{\"enabled\":true,\"secretName\":\"${WANAKU_AUTH_SECRET_NAME}\"}}}"

wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Reconciled False ValidationError || return 1
router_jsonpath '{.status.conditions[?(@.type=="Reconciled")].message}' | grep -q "spec.auth.issuerUrl is required" \
  && echo "PASS: the message names spec.auth.issuerUrl" || echo "FAIL: unexpected validation message"
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Ready False ValidationError || return 1
```

**Expected result:**

- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Reconciled=False (reason ValidationError)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Ready=False (reason ValidationError)`.
- The output includes `PASS: the message names spec.auth.issuerUrl`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.2: Negative test - the auth Secret does not exist

**Description:** The operator does not deploy the oauth2-proxy Deployment while the Secret is missing.

Run this block in the shared Bash session.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p "{\"spec\":{\"auth\":{\"enabled\":true,\"issuerUrl\":\"${WANAKU_AUTH_ISSUER_URL}\",\"internalIssuerUrl\":\"${WANAKU_AUTH_INTERNAL_ISSUER_URL}\",\"clientId\":\"wanaku-mcp-router\",\"secretName\":\"op-missing-secret\"}}}"

wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" AuthConfigured False SecretNotFound || return 1
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Ready False || return 1

if oc get deployment "${WANAKU_ROUTER_NAME}-oauth2-proxy" -n "${WANAKU_NAMESPACE}" > /dev/null 2>&1; then
  echo "FAIL: oauth2-proxy Deployment exists although the Secret is missing"
  return 1
fi
echo "PASS: no oauth2-proxy Deployment without a valid Secret"
```

**Expected result:**

- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition AuthConfigured=False (reason SecretNotFound)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Ready=False`.
- The output includes `PASS: no oauth2-proxy Deployment without a valid Secret`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.3: Negative test - invalid cookie secret

Run this block in the shared Bash session.

```bash run
oc create secret generic op-bad-cookie-secret \
  --from-literal=client-secret="${WANAKU_CLIENT_SECRET}" \
  --from-literal=cookie-secret="too-short" \
  --dry-run=client -o yaml | oc apply -n "${WANAKU_NAMESPACE}" -f -
oc label secret op-bad-cookie-secret wanaku-test=true --overwrite -n "${WANAKU_NAMESPACE}"

oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p '{"spec":{"auth":{"secretName":"op-bad-cookie-secret"}}}'

wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" AuthConfigured False InvalidCookieSecret || return 1
```

**Expected result:**

- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition AuthConfigured=False (reason InvalidCookieSecret)`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.4: Enable authentication with a valid Secret

**Description:** With the Secret from [common/keycloak-setup.md](common/keycloak-setup.md) step 9, the operator
deploys the two oauth2-proxy containers and points both Ingresses at the proxy Service.

Run this block in the shared Bash session.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p "{\"spec\":{\"auth\":{\"secretName\":\"${WANAKU_AUTH_SECRET_NAME}\"}}}"

wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" AuthConfigured True Configured || return 1
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" AuthProxyAvailable True Available || return 1
oc wait "wanakurouter/${WANAKU_ROUTER_NAME}" --for=condition=Ready --timeout=100s -n "${WANAKU_NAMESPACE}"
```

**Verification - oauth2-proxy resources:**

Run this block in the shared Bash session.

```bash run
FAIL=0
PROXY="${WANAKU_ROUTER_NAME}-oauth2-proxy"
CONTAINERS=$(oc get deployment "${PROXY}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.template.spec.containers[*].name}')
for C in oauth2-proxy-mcp oauth2-proxy-mgmt; do
  echo " ${CONTAINERS} " | grep -q " ${C} " && echo "PASS: container ${C}" || { echo "FAIL: container ${C} missing"; FAIL=1; }
done
check "proxy client id" "$(oc get deployment "${PROXY}" -n "${WANAKU_NAMESPACE}" \
  -o jsonpath='{.spec.template.spec.containers[?(@.name=="oauth2-proxy-mgmt")].env[?(@.name=="OAUTH2_PROXY_CLIENT_ID")].value}')" "wanaku-mcp-router"
check "proxy issuer" "$(oc get deployment "${PROXY}" -n "${WANAKU_NAMESPACE}" \
  -o jsonpath='{.spec.template.spec.containers[?(@.name=="oauth2-proxy-mgmt")].env[?(@.name=="OAUTH2_PROXY_OIDC_ISSUER_URL")].value}')" "${WANAKU_AUTH_ISSUER_URL}"

PORTS=$(oc get service "oauth2-proxy-${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.ports[*].port}')
check "proxy Service ports" "${PORTS}" "4180 4181"

check "management Ingress service" "$(oc get ingress "${WANAKU_ROUTER_NAME}-management" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].http.paths[0].backend.service.name}')" "oauth2-proxy-${WANAKU_ROUTER_NAME}"
check "management Ingress port" "$(oc get ingress "${WANAKU_ROUTER_NAME}-management" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].http.paths[0].backend.service.port.number}')" "4181"
check "MCP Ingress service" "$(oc get ingress "${WANAKU_ROUTER_NAME}-mcp" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].http.paths[0].backend.service.name}')" "oauth2-proxy-${WANAKU_ROUTER_NAME}"
check "MCP Ingress port" "$(oc get ingress "${WANAKU_ROUTER_NAME}-mcp" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].http.paths[0].backend.service.port.number}')" "4180"

# The Server advertises the issuer to MCP clients
SERVER_ENV='{.spec.template.spec.containers[0].env[?(@.name=="%s")].value}'
check "WANAKU_AUTH_ISSUER" "$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" -o jsonpath="$(printf "${SERVER_ENV}" WANAKU_AUTH_ISSUER)")" "${WANAKU_AUTH_ISSUER_URL}"
check "WANAKU_AUTH_UPSTREAM_ISSUER" "$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" -o jsonpath="$(printf "${SERVER_ENV}" WANAKU_AUTH_UPSTREAM_ISSUER)")" "${WANAKU_AUTH_INTERNAL_ISSUER_URL}"
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: proxy client id =`.
- The output includes `PASS: proxy issuer =`.
- The output includes `PASS: proxy Service ports =`.
- The output includes `PASS: management Ingress service =`.
- The output includes `PASS: management Ingress port =`.
- The output includes `PASS: MCP Ingress service =`.
- The output includes `PASS: MCP Ingress port =`.
- The output includes `PASS: WANAKU_AUTH_ISSUER =`.
- The output includes `PASS: WANAKU_AUTH_UPSTREAM_ISSUER =`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition AuthConfigured=True (reason Configured)`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition AuthProxyAvailable=True (reason Available)`.
- The output includes `PASS: container oauth2-proxy-mcp`.
- The output includes `PASS: container oauth2-proxy-mgmt`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.5: Verify unauthenticated requests through the proxies

**Description:** Health endpoints do not need a token. Management API and MCP requests without a token get `401`.
They are not redirected to the login page. `curl` is used because this test checks HTTP status codes.

Run this block in the shared Bash session.

```bash run
FAIL=0
check "/health without token" "$(curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -o /dev/null -w '%{http_code}' "${WANAKU_ROUTER_URL}/health")" "200"
check "/api/v1/namespaces without token" "$(curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -o /dev/null -w '%{http_code}' "${WANAKU_ROUTER_URL}/api/v1/namespaces")" "401"
check "/default/mcp without token" "$(curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -o /dev/null -w '%{http_code}' -X POST \
  -H 'Content-Type: application/json' -H 'Accept: application/json, text/event-stream' \
  -d '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-03-26","capabilities":{},"clientInfo":{"name":"test","version":"1"}}}' \
  "${WANAKU_ROUTER_MCP_URL}/default/mcp")" "401"
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: /health without token =`.
- The output includes `PASS: /api/v1/namespaces without token =`.
- The output includes `PASS: /default/mcp without token =`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.6: Verify the OAuth protected-resource metadata

**Description:** When `WANAKU_AUTH_ISSUER` is set, the Server serves RFC 9728 metadata with a non-empty
`authorization_servers` list. The list contains the issuer (`WANAKU_AUTH_ISSUER`), and the `resource` value uses the
public HTTPS MCP host. Without `WANAKU_AUTH_ISSUER`, the list is empty. The proxy lets `/.well-known/*` pass without a
token.

Run this block in the shared Bash session.

```bash run
MCP_HOST=$(echo "${WANAKU_ROUTER_MCP_URL}" | sed 's|^https://||')
BODY=$(curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} "${WANAKU_ROUTER_MCP_URL}/.well-known/oauth-protected-resource/default/mcp")
echo "${BODY}"
echo "${BODY}" | jq -e '.authorization_servers | length > 0' > /dev/null \
  && echo "PASS: authorization_servers is not empty" \
  || { echo "FAIL: authorization_servers is empty (WANAKU_AUTH_ISSUER not applied?)"; return 1; }
echo "${BODY}" | jq -e --arg iss "${WANAKU_AUTH_ISSUER_URL}" '.authorization_servers[0] == $iss' > /dev/null \
  && echo "PASS: authorization server is the issuer" \
  || echo "FAIL: authorization server is not ${WANAKU_AUTH_ISSUER_URL}"
echo "${BODY}" | jq -e --arg r "https://${MCP_HOST}/default/mcp" '.resource == $r' > /dev/null \
  && echo "PASS: resource is the public HTTPS MCP endpoint" \
  || echo "FAIL: resource is not https://${MCP_HOST}/default/mcp"
```

**Expected result:**

- The output includes `PASS: authorization_servers is not empty`.
- The output includes `PASS: authorization server is the issuer`.
- The output includes `PASS: resource is the public HTTPS MCP endpoint`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.7: Verify the OIDC login and the token through the management proxy

Use `WANAKU_ROUTER_URL` from Test 3.8.

Follow [common/oidc-login-verification.md](common/oidc-login-verification.md).

It logs in as `WANAKU_TEST_USER`, calls the management API with the token, and verifies that a request
without a token fails.

**Expected result:**

- The procedure logs in as `WANAKU_TEST_USER`, calls the management API with the token, and verifies that a request without a token fails.

### Test 6.8: Verify the token through the MCP proxy

The MCP CLI commands require an explicit token. Read the token saved by the preceding login without printing it.

Run this block in the shared Bash session.

```bash run
MCP_PROXY_TOKEN=$(${WANAKU_CLI} auth token --get --unmask --plain 2>/dev/null) \
  || { echo "FAIL: could not read the saved login token"; return 1; }
[ -n "${MCP_PROXY_TOKEN}" ] || { echo "FAIL: saved login token is empty"; return 1; }
OUTPUT=$(${WANAKU_CLI} mcp tool list --uri "${WANAKU_ROUTER_MCP_URL}/default/mcp" \
  --token "${MCP_PROXY_TOKEN}" ${WANAKU_CLI_TLS_OPTS} --plain 2>&1)
[ $? -eq 0 ] && echo "PASS: MCP proxy accepts the token" || { echo "FAIL: MCP proxy rejected the token: ${OUTPUT}"; return 1; }

# Negative test: no token
OUTPUT=$(${WANAKU_CLI} mcp tool list --uri "${WANAKU_ROUTER_MCP_URL}/default/mcp" ${WANAKU_CLI_TLS_OPTS} --no-auth --plain 2>&1)
[ $? -ne 0 ] && echo "PASS: MCP proxy rejects requests without a token" \
  || { echo "FAIL: MCP proxy accepted a request without a token"; return 1; }
```

**Expected result:**

- The output includes `PASS: MCP proxy accepts the token`.
- The output includes `PASS: MCP proxy rejects requests without a token`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 6.9: Verify a Secret change restarts the proxies

**Description:** The operator stores the Secret `resourceVersion` in the `wanaku.ai/auth-secret-version` pod
annotation. A Secret change rolls the proxy pods.

Run this block in the shared Bash session.

```bash run
PROXY="${WANAKU_ROUTER_NAME}-oauth2-proxy"
OLD_VERSION=$(oc get deployment "${PROXY}" -n "${WANAKU_NAMESPACE}" \
  -o jsonpath='{.spec.template.metadata.annotations.wanaku\.ai/auth-secret-version}')

oc create secret generic "${WANAKU_AUTH_SECRET_NAME}" \
  --from-literal=client-secret="${WANAKU_CLIENT_SECRET}" \
  --from-literal=cookie-secret="$(openssl rand -hex 16)" \
  --dry-run=client -o yaml | oc apply -n "${WANAKU_NAMESPACE}" -f -

NEW_VERSION="${OLD_VERSION}"
for i in $(seq 1 30); do
  NEW_VERSION=$(oc get deployment "${PROXY}" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.metadata.annotations.wanaku\.ai/auth-secret-version}')
  [ "${NEW_VERSION}" != "${OLD_VERSION}" ] && break
  sleep 3
done
[ "${NEW_VERSION}" != "${OLD_VERSION}" ] && echo "PASS: auth-secret-version changed (${OLD_VERSION} -> ${NEW_VERSION})" \
  || { echo "FAIL: auth-secret-version did not change"; return 1; }
oc rollout status "deployment/${PROXY}" --timeout=100s -n "${WANAKU_NAMESPACE}"
```

**Expected result:**

- The output includes `PASS: auth-secret-version changed`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.


---

## Phase 7: Update Reconciliation

### Test 7.1: Add an environment variable to the Server

Run this block in the shared Bash session.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p '{"spec":{"server":{"env":[{"name":"RUST_LOG","value":"info"}]}}}'

for i in $(seq 1 30); do
  VALUE=$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.spec.containers[0].env[?(@.name=="RUST_LOG")].value}')
  [ "${VALUE}" = "info" ] && break
  sleep 3
done
[ "${VALUE}" = "info" ] && echo "PASS: RUST_LOG added to the Server Deployment" || { echo "FAIL: RUST_LOG='${VALUE}'"; return 1; }
oc rollout status "deployment/${WANAKU_ROUTER_NAME}-server" --timeout=100s -n "${WANAKU_NAMESPACE}"
```

**Expected result:**

- The output includes `PASS: RUST_LOG added to the Server Deployment`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 7.2: Negative tests - invalid spec values

**Description:** An invalid `spec.server.variant` or an exposed listener without a host sets `Reconciled=False` with the reason
`ValidationError`. The operator does not change the workloads.

Run this block in the shared Bash session.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge -p '{"spec":{"server":{"variant":"invalid"}}}'
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Reconciled False ValidationError || return 1
router_jsonpath '{.status.conditions[?(@.type=="Reconciled")].message}' | grep -q "spec.server.variant must be standard or headless" \
  && echo "PASS: variant validation message" || echo "FAIL: unexpected validation message"
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json -p '[{"op":"remove","path":"/spec/server/variant"}]'
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Ready True || return 1

oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p '{"spec":{"exposure":{"listeners":{"inference":{"enabled":true}}}}}'
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Reconciled False ValidationError || return 1
router_jsonpath '{.status.conditions[?(@.type=="Reconciled")].message}' \
  | grep -q "spec.exposure.listeners.inference.host is required" \
  && echo "PASS: listener host validation message" || echo "FAIL: unexpected validation message"
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json \
  -p '[{"op":"remove","path":"/spec/exposure/listeners/inference"}]'
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Ready True || return 1
```

**Expected result:**

- The output includes `PASS: variant validation message`.
- For the invalid `spec.server.variant`, the output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Reconciled=False (reason ValidationError)`.
- After restoring `spec.server.variant`, the output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Ready=True`.
- For the inference listener without a host, the output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Reconciled=False (reason ValidationError)`.
- The output includes `PASS: listener host validation message`.
- After removing the inference listener, the output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Ready=True`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 7.3: Supply a custom wanaku.yaml

**Description:** `spec.server.configMapRef` names a ConfigMap key that holds a custom `wanaku.yaml`. The operator
copies the file into the `<router>-server-config` ConfigMap, mounts it at `/etc/wanaku/wanaku.yaml` and records a
configuration hash on the Server pod template. Barn is not enabled, so the operator does not add a plugin. This test
requires a Wanaku operator that includes wanaku-ai/wanaku-barn#370.

Run this block in the shared Bash session.

```bash run
FAIL=0
CUSTOM_CM="${WANAKU_ROUTER_NAME}-custom-config"
CUSTOM_YAML='governance:
  default:
    mode: enforce
    no_match: allow
    on_failure: deny
'
oc create configmap "${CUSTOM_CM}" -n "${WANAKU_NAMESPACE}" --from-literal=wanaku.yaml="${CUSTOM_YAML}" \
  --dry-run=client -o yaml | oc apply -n "${WANAKU_NAMESPACE}" -f - > /dev/null || { echo "FAIL: cannot create ${CUSTOM_CM}"; return 1; }
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p "{\"spec\":{\"server\":{\"configMapRef\":{\"name\":\"${CUSTOM_CM}\",\"key\":\"wanaku.yaml\"}}}}" > /dev/null

for i in $(seq 1 20); do
  CONFIG_HASH=$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.metadata.annotations.wanaku\.ai/server-config-hash}')
  [ -n "${CONFIG_HASH}" ] && break
  sleep 3
done
[ -n "${CONFIG_HASH}" ] && echo "PASS: the Server pod template has the configuration hash ${CONFIG_HASH}" \
  || { echo "FAIL: no configuration hash on the Server pod template"; return 1; }
MANAGED_YAML=$(oc get configmap "${WANAKU_ROUTER_NAME}-server-config" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.data.wanaku\.yaml}')
check "managed wanaku.yaml" "${MANAGED_YAML}" "$(printf '%s' "${CUSTOM_YAML}")"
check "managed ConfigMap owner" \
  "$(oc get configmap "${WANAKU_ROUTER_NAME}-server-config" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.metadata.ownerReferences[0].kind}')" \
  "WanakuRouter"
check "mount path" \
  "$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.spec.containers[0].volumeMounts[?(@.name=="server-config")].mountPath}')" \
  "/etc/wanaku/wanaku.yaml"
oc rollout status "deployment/${WANAKU_ROUTER_NAME}-server" --timeout=90s -n "${WANAKU_NAMESPACE}" > /dev/null \
  || { echo "FAIL: the Server rollout did not finish"; return 1; }
oc exec "deployment/${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" -- cat /etc/wanaku/wanaku.yaml 2>/dev/null \
  | grep -q "no_match: allow" && echo "PASS: the Server pod reads the custom wanaku.yaml" \
  || { echo "FAIL: /etc/wanaku/wanaku.yaml in the Server pod does not hold the custom posture"; FAIL=1; }
[ "${FAIL}" -eq 0 ] || return 1
export CONFIG_HASH
```

**Expected result:**

- The output includes `PASS: the Server pod template has the configuration hash <CONFIG_HASH>`.
- The output includes `PASS: managed wanaku.yaml = ` followed by the content of `CUSTOM_YAML`, without a `plugins` key.
- The output includes `PASS: managed ConfigMap owner = WanakuRouter`.
- The output includes `PASS: mount path = /etc/wanaku/wanaku.yaml`.
- The output includes `PASS: the Server pod reads the custom wanaku.yaml`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 7.4: A change to the custom ConfigMap restarts the Server

**Description:** The operator watches the referenced ConfigMap. When its content changes, the operator updates the
managed ConfigMap and the configuration hash, and the Server restarts with the new file.

Run this block in the shared Bash session.

```bash run
CUSTOM_CM="${WANAKU_ROUTER_NAME}-custom-config"
OLD_POD=$(oc get pods -n "${WANAKU_NAMESPACE}" -l "app=${WANAKU_ROUTER_NAME}-server,component=wanaku-server" \
  -o jsonpath='{.items[0].metadata.name}')
oc create configmap "${CUSTOM_CM}" -n "${WANAKU_NAMESPACE}" \
  --from-literal=wanaku.yaml="$(printf 'governance:\n  default:\n    mode: audit\n    no_match: allow\n')" \
  --dry-run=client -o yaml | oc apply -n "${WANAKU_NAMESPACE}" -f - > /dev/null

for i in $(seq 1 20); do
  NEW_HASH=$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.metadata.annotations.wanaku\.ai/server-config-hash}')
  [ -n "${NEW_HASH}" ] && [ "${NEW_HASH}" != "${CONFIG_HASH}" ] && break
  sleep 3
done
[ "${NEW_HASH}" != "${CONFIG_HASH}" ] && echo "PASS: the configuration hash changed to ${NEW_HASH}" \
  || { echo "FAIL: the configuration hash did not change (${NEW_HASH})"; return 1; }
oc get configmap "${WANAKU_ROUTER_NAME}-server-config" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.data.wanaku\.yaml}' \
  | grep -q "mode: audit" && echo "PASS: the managed ConfigMap follows the custom ConfigMap" \
  || echo "FAIL: the managed ConfigMap does not hold the new content"
oc rollout status "deployment/${WANAKU_ROUTER_NAME}-server" --timeout=90s -n "${WANAKU_NAMESPACE}" > /dev/null \
  || { echo "FAIL: the Server rollout did not finish"; return 1; }
NEW_POD=$(oc get pods -n "${WANAKU_NAMESPACE}" -l "app=${WANAKU_ROUTER_NAME}-server,component=wanaku-server" \
  --field-selector=status.phase=Running -o jsonpath='{.items[0].metadata.name}')
[ -n "${NEW_POD}" ] && [ "${NEW_POD}" != "${OLD_POD}" ] && echo "PASS: the Server pod restarted (${OLD_POD} -> ${NEW_POD})" \
  || echo "FAIL: the Server pod did not restart (${OLD_POD} -> ${NEW_POD})"
```

**Expected result:**

- The output includes `PASS: the configuration hash changed to <NEW_HASH>`.
- The output includes `PASS: the managed ConfigMap follows the custom ConfigMap`.
- The output includes `PASS: the Server pod restarted`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 7.6: Negative tests - unusable custom configuration references

**Description:** A reference to a ConfigMap that does not exist, to a key that does not exist, to a file that is not
valid YAML, or to the operator-owned `<router>-server-config` ConfigMap sets `Reconciled=False` with the reason
`InvalidServerConfig`. The message names the problem. The operator does not change the Server while the reference
is not usable.

Run this block in the shared Bash session.

```bash run
FAIL=0
BAD_CM="${WANAKU_ROUTER_NAME}-bad-config"
oc create configmap "${BAD_CM}" -n "${WANAKU_NAMESPACE}" --from-literal=wanaku.yaml='governance: [' \
  --dry-run=client -o yaml | oc apply -n "${WANAKU_NAMESPACE}" -f - > /dev/null
HASH_BEFORE=$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
  -o jsonpath='{.spec.template.metadata.annotations.wanaku\.ai/server-config-hash}')

expect_invalid_config() { # $1 = configMapRef JSON, $2 = expected message fragment
  # Replace the whole reference: a merge patch keeps the key of the previous reference
  oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json \
    -p "[{\"op\":\"add\",\"path\":\"/spec/server/configMapRef\",\"value\":$1}]" > /dev/null
  wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Reconciled False InvalidServerConfig || { FAIL=1; return; }
  # Wait until the message belongs to this reference, not to the previous one
  for i in $(seq 1 10); do
    MESSAGE=$(router_jsonpath '{.status.conditions[?(@.type=="Reconciled")].message}')
    echo "${MESSAGE}" | grep -qF "$2" && { echo "PASS: InvalidServerConfig message contains '$2'"; return; }
    sleep 3
  done
  echo "FAIL: InvalidServerConfig message is '${MESSAGE}', expected '$2'"; FAIL=1
}

expect_invalid_config '{"name":"does-not-exist"}' "ConfigMap does-not-exist does not exist"
expect_invalid_config "{\"name\":\"${WANAKU_ROUTER_NAME}-custom-config\",\"key\":\"missing.yaml\"}" \
  "ConfigMap ${WANAKU_ROUTER_NAME}-custom-config has no key missing.yaml"
expect_invalid_config "{\"name\":\"${BAD_CM}\"}" "is not a valid wanaku.yaml"
expect_invalid_config "{\"name\":\"${WANAKU_ROUTER_NAME}-server-config\"}" "the operator owns that ConfigMap"

check "configuration hash while the reference is not usable" \
  "$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.metadata.annotations.wanaku\.ai/server-config-hash}')" "${HASH_BEFORE}"

oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json \
  -p "[{\"op\":\"add\",\"path\":\"/spec/server/configMapRef\",\"value\":{\"name\":\"${WANAKU_ROUTER_NAME}-custom-config\",\"key\":\"wanaku.yaml\"}}]" > /dev/null
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" Reconciled True || FAIL=1
oc delete configmap "${BAD_CM}" -n "${WANAKU_NAMESPACE}" --ignore-not-found=true > /dev/null
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- For each of the four references, the output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Reconciled=False (reason InvalidServerConfig)`.
- The output includes `PASS: InvalidServerConfig message contains 'ConfigMap does-not-exist does not exist'`.
- The output includes `PASS: InvalidServerConfig message contains 'ConfigMap <WANAKU_ROUTER_NAME>-custom-config has no key missing.yaml'`.
- The output includes `PASS: InvalidServerConfig message contains 'is not a valid wanaku.yaml'`.
- The output includes `PASS: InvalidServerConfig message contains 'the operator owns that ConfigMap'`.
- The output includes `PASS: configuration hash while the reference is not usable = <HASH_BEFORE>`.
- After the valid reference is restored, the output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition Reconciled=True`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 7.7: Remove the custom configuration reference

**Description:** Without `spec.server.configMapRef` and without Barn, the Server needs no `wanaku.yaml`. The operator
deletes the `<router>-server-config` ConfigMap and removes the mount. It does not delete the user ConfigMap.

Run this block in the shared Bash session.

```bash run
FAIL=0
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json \
  -p '[{"op":"remove","path":"/spec/server/configMapRef"}]' > /dev/null
wait_for_deletion configmap "${WANAKU_ROUTER_NAME}-server-config" "${WANAKU_NAMESPACE}" 45 \
  && echo "PASS: the managed ConfigMap is removed" || { echo "FAIL: the managed ConfigMap still exists"; FAIL=1; }
check "server-config volume" \
  "$(oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.spec.volumes[?(@.name=="server-config")].name}')" ""
oc get configmap "${WANAKU_ROUTER_NAME}-custom-config" -n "${WANAKU_NAMESPACE}" > /dev/null 2>&1 \
  && echo "PASS: the user ConfigMap is kept" || { echo "FAIL: the user ConfigMap was deleted"; FAIL=1; }
oc delete configmap "${WANAKU_ROUTER_NAME}-custom-config" -n "${WANAKU_NAMESPACE}" --ignore-not-found=true > /dev/null
oc rollout status "deployment/${WANAKU_ROUTER_NAME}-server" --timeout=60s -n "${WANAKU_NAMESPACE}" > /dev/null || FAIL=1
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: the managed ConfigMap is removed`.
- The output includes `PASS: server-config volume = `.
- The output includes `PASS: the user ConfigMap is kept`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 7.5: Verify the operator logs and restarts

```bash run
OPERATOR_POD=$(oc get pods -l app.kubernetes.io/name=wanaku-operator -n "${WANAKU_NAMESPACE}" -o jsonpath='{.items[0].metadata.name}')
LOGS=$(oc logs "${OPERATOR_POD}" -n "${WANAKU_NAMESPACE}")
echo "${LOGS}" | grep -q "Starting router reconciliation for ${WANAKU_ROUTER_NAME}" \
  && echo "PASS: router reconciliation logged" || echo "FAIL: no router reconciliation in the logs"

RESTARTS=$(oc get pod "${OPERATOR_POD}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.status.containerStatuses[0].restartCount}')
[ "${RESTARTS}" = "0" ] && echo "PASS: operator has zero restarts" || echo "WARN: operator restarted ${RESTARTS} time(s)"
```

**Expected result:**

- The output includes `PASS: router reconciliation logged`.
- The output includes `PASS: operator has zero restarts` or `WARN: operator restarted`.
- The output contains no line starting with `FAIL:`.


---

## Phase 8: Exposure Modes

The router still has authentication enabled from Phase 6, so each Ingress targets the oauth2-proxy Service. These
tests change `spec.exposure` and check the Ingresses, `status.endpoints` and the `ExposureReady` condition. Test 8.6
restores the exposure of Test 3.1, so Phase 9 can run as before. On OpenShift, the Ingress controller creates a Route
for each Ingress. The operator does not create Routes.

### Step 8.0: Define the exposure helpers

Run this block in the shared Bash session.

```bash run
export WANAKU_INFERENCE_HOST="${WANAKU_ROUTER_NAME}-inference-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}"
export WANAKU_A2A_HOST="${WANAKU_ROUTER_NAME}-a2a-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}"
export WANAKU_SHARED_HOST="${WANAKU_ROUTER_NAME}-shared-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}"

ingress_backend() { # $1 = Ingress name, $2 = path. Prints "<service>:<port>".
  oc get ingress "$1" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath="{.spec.rules[0].http.paths[?(@.path==\"$2\")].backend.service.name}:{.spec.rules[0].http.paths[?(@.path==\"$2\")].backend.service.port.number}"
}

server_env() { # $1 = variable name
  oc get deployment "${WANAKU_ROUTER_NAME}-server" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath="{.spec.template.spec.containers[0].env[?(@.name==\"$1\")].value}"
}

proxy_containers() {
  oc get deployment "${WANAKU_ROUTER_NAME}-oauth2-proxy" -n "${WANAKU_NAMESPACE}" \
    -o jsonpath='{.spec.template.spec.containers[*].name}'
}

# Waits until Ready=True was set for the current spec generation, so a Ready condition from before a patch does not count.
wait_router_ready() {
  WRR_END=$(( $(date +%s) + 90 ))
  while [ "$(date +%s)" -lt "${WRR_END}" ]; do
    WRR_STATE=$(oc get wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.metadata.generation}/{.status.conditions[?(@.type=="Ready")].observedGeneration}/{.status.conditions[?(@.type=="Ready")].status}' 2>/dev/null)
    WRR_GEN=${WRR_STATE%%/*}
    if [ -n "${WRR_GEN}" ] && [ "${WRR_STATE}" = "${WRR_GEN}/${WRR_GEN}/True" ]; then
      echo "PASS: router Ready for generation ${WRR_GEN}"
      return 0
    fi
    sleep 3
  done
  echo "FAIL: router not Ready for its current generation (generation/observedGeneration/status = '${WRR_STATE}')"
  return 1
}

# Reads a value and fails when oc fails, so an empty result is a real empty value and not a failed query.
read_value() { # $1 = kind/name, $2 = jsonpath
  oc get "$1" -n "${WANAKU_NAMESPACE}" -o jsonpath="$2" 2>/dev/null || { echo "QUERY-FAILED"; return 1; }
}

# The MCP address that the admin UI shows comes from the management API info route.
admin_ui_mcp_address() {
  MCP_PROXY_TOKEN=$(${WANAKU_CLI} auth token --get --unmask --plain 2>/dev/null) || return 1
  curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -H "Authorization: Bearer ${MCP_PROXY_TOKEN}" \
    "$1/api/v1/management/info" | jq -r '.data.mcpPublicUrl // .mcpPublicUrl'
}

mcp_tool_list_with_token() { # $1 = MCP endpoint URL
  MCP_PROXY_TOKEN=$(${WANAKU_CLI} auth token --get --unmask --plain 2>/dev/null) || return 1
  ${WANAKU_CLI} mcp tool list --uri "$1" --token "${MCP_PROXY_TOKEN}" ${WANAKU_CLI_TLS_OPTS} --plain > /dev/null 2>&1
}
```

**Expected result:**

- The block defines the `ingress_backend`, `server_env`, `proxy_containers`, `wait_router_ready`, `read_value`,
  `admin_ui_mcp_address` and `mcp_tool_list_with_token` functions without errors (inferred).

### Test 8.1: Expose the inference and A2A listeners

**Description:** The inference and A2A listeners are not exposed by default. When they get a host, the operator
creates the `<router>-inference` and `<router>-a2a` Ingresses, adds an oauth2-proxy container for each listener, and
sets `WANAKU_A2A_PUBLIC_URL` on the Server.

Run these blocks in the shared Bash session. The first block changes the spec and waits for the router. The second
checks the resources.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge -p "{\"spec\":{\"exposure\":{\"listeners\":{
  \"inference\":{\"enabled\":true,\"host\":\"${WANAKU_INFERENCE_HOST}\"},
  \"a2a\":{\"enabled\":true,\"host\":\"${WANAKU_A2A_HOST}\"}}}}}"
wait_router_ready || return 1
```

```bash run
FAIL=0
PROXY_SERVICE="oauth2-proxy-${WANAKU_ROUTER_NAME}"
check "inference Ingress backend" "$(ingress_backend "${WANAKU_ROUTER_NAME}-inference" /)" "${PROXY_SERVICE}:4183"
check "A2A Ingress backend" "$(ingress_backend "${WANAKU_ROUTER_NAME}-a2a" /)" "${PROXY_SERVICE}:4184"
check "status.endpoints.inference" "$(router_jsonpath '{.status.endpoints.inference}')" "https://${WANAKU_INFERENCE_HOST}/"
check "status.endpoints.a2a" "$(router_jsonpath '{.status.endpoints.a2a}')" "https://${WANAKU_A2A_HOST}/"
check "WANAKU_A2A_PUBLIC_URL" "$(server_env WANAKU_A2A_PUBLIC_URL)" "https://${WANAKU_A2A_HOST}/"
for C in oauth2-proxy-inference oauth2-proxy-a2a; do
  echo " $(proxy_containers) " | grep -q " ${C} " && echo "PASS: container ${C}" || { echo "FAIL: container ${C} missing"; FAIL=1; }
done
PORTS=" $(oc get service "${PROXY_SERVICE}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.ports[*].port}') "
for P in 4183 4184; do
  echo "${PORTS}" | grep -q " ${P} " && echo "PASS: proxy Service port ${P}" || { echo "FAIL: proxy Service port ${P} missing"; FAIL=1; }
done
# All four listeners are exposed together, each with its own Ingress, and there is no shared-host Ingress
check "Ingresses of the router" "$(oc get ingress -n "${WANAKU_NAMESPACE}" -l "app=${WANAKU_ROUTER_NAME}-server" \
  -o jsonpath='{range .items[*]}{.metadata.name}{" "}{end}')" \
  "${WANAKU_ROUTER_NAME}-a2a ${WANAKU_ROUTER_NAME}-inference ${WANAKU_ROUTER_NAME}-management ${WANAKU_ROUTER_NAME}-mcp "
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" ExposureReady True Exposed || FAIL=1
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: router Ready for generation`.
- The output includes `PASS: Ingresses of the router =` with the four per-listener Ingresses.
- The output includes `PASS: inference Ingress backend = oauth2-proxy-<WANAKU_ROUTER_NAME>:4183`.
- The output includes `PASS: A2A Ingress backend = oauth2-proxy-<WANAKU_ROUTER_NAME>:4184`.
- The output includes `PASS: status.endpoints.inference =` and `PASS: status.endpoints.a2a =`.
- The output includes `PASS: WANAKU_A2A_PUBLIC_URL =`.
- The output includes `PASS: container oauth2-proxy-inference` and `PASS: container oauth2-proxy-a2a`.
- The output includes `PASS: proxy Service port 4183` and `PASS: proxy Service port 4184`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition ExposureReady=True (reason Exposed)`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 8.2: Verify the inference and A2A proxies

**Description:** Inference and A2A requests without a token get `401`. The A2A agent card path is a public discovery
document, so the proxy lets it pass without a token. No agent is registered, so the Server answers it with an error
status `404`.

Run this block in the shared Bash session.

```bash run
FAIL=0
http_code() { curl --connect-timeout 5 --max-time 15 -s ${CURL_TLS_OPTS} -o /dev/null -w '%{http_code}' "$@"; }
check "inference /v1/models without token" "$(http_code "https://${WANAKU_INFERENCE_HOST}/v1/models")" "401"
check "A2A message without token" "$(http_code -X POST -H 'Content-Type: application/json' \
  -d '{"jsonrpc":"2.0","id":1,"method":"GetTask","params":{"id":"none"}}' \
  "https://${WANAKU_A2A_HOST}/default/a2a/op-missing-agent")" "401"
CARD_CODE=$(http_code "https://${WANAKU_A2A_HOST}/default/a2a/op-missing-agent/.well-known/agent-card.json")
check "agent card of an unknown agent without token" "${CARD_CODE}" "404"
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: inference /v1/models without token = 401`.
- The output includes `PASS: A2A message without token = 401`.
- The output includes `PASS: agent card of an unknown agent without token = 404`. A `401` means that the proxy did not
  let the path pass.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 8.3: Disable the inference and A2A listeners

**Description:** `enabled: false` removes a listener from the exposure. The operator deletes its Ingress, removes it
from `status.endpoints` and removes its oauth2-proxy container. Without the A2A listener, the Server has no
`WANAKU_A2A_PUBLIC_URL`.

Run these blocks in the shared Bash session. The first block disables the inference listener, and the second checks
it. The third removes both listeners, and the fourth checks the A2A resources.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge \
  -p '{"spec":{"exposure":{"listeners":{"inference":{"enabled":false}}}}}'
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}-inference" "${WANAKU_NAMESPACE}" 60 || return 1
```

```bash run
FAIL=0
wait_router_ready || return 1
VALUE=$(read_value "wanakurouter/${WANAKU_ROUTER_NAME}" '{.status.endpoints.inference}') || FAIL=1
check "status.endpoints.inference" "${VALUE}" ""
CONTAINERS=$(read_value "deployment/${WANAKU_ROUTER_NAME}-oauth2-proxy" '{.spec.template.spec.containers[*].name}') || FAIL=1
echo " ${CONTAINERS} " | grep -q " oauth2-proxy-inference " \
  && { echo "FAIL: container oauth2-proxy-inference still present"; FAIL=1; } \
  || echo "PASS: container oauth2-proxy-inference removed"
[ "${FAIL}" -eq 0 ] || return 1
```

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json -p '[
  {"op":"remove","path":"/spec/exposure/listeners/inference"},
  {"op":"remove","path":"/spec/exposure/listeners/a2a"}]'
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}-a2a" "${WANAKU_NAMESPACE}" 60 || return 1
```

```bash run
FAIL=0
wait_router_ready || return 1
VALUE=$(read_value "wanakurouter/${WANAKU_ROUTER_NAME}" '{.status.endpoints.a2a}') || FAIL=1
check "status.endpoints.a2a" "${VALUE}" ""
VALUE=$(read_value "deployment/${WANAKU_ROUTER_NAME}-server" '{.spec.template.spec.containers[0].env[?(@.name=="WANAKU_A2A_PUBLIC_URL")].value}') || FAIL=1
check "WANAKU_A2A_PUBLIC_URL" "${VALUE}" ""
CONTAINERS=$(read_value "deployment/${WANAKU_ROUTER_NAME}-oauth2-proxy" '{.spec.template.spec.containers[*].name}') || FAIL=1
echo " ${CONTAINERS} " | grep -q " oauth2-proxy-a2a " \
  && { echo "FAIL: container oauth2-proxy-a2a still present"; FAIL=1; } \
  || echo "PASS: container oauth2-proxy-a2a removed"
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: ingress/<WANAKU_ROUTER_NAME>-inference deleted`.
- The output includes `PASS: ingress/<WANAKU_ROUTER_NAME>-a2a deleted`.
- The output includes `PASS: status.endpoints.inference = ` and `PASS: status.endpoints.a2a = `.
- The output includes `PASS: container oauth2-proxy-inference removed` and `PASS: container oauth2-proxy-a2a removed`.
- The output includes `PASS: WANAKU_A2A_PUBLIC_URL = `.
- After each change, the output includes `PASS: router Ready for generation`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 8.4: Shared host mode

**Description:** Without `spec.exposure.listeners`, the management and MCP listeners share `spec.exposure.host`. The
operator creates one Ingress `<router>`. Its path `/default/mcp` goes to the MCP proxy port 4180, and its path `/` goes
to the management proxy port 4181. Only the MCP endpoint of the `default` namespace is reachable on the shared host.
The operator deletes the per-listener Ingresses.

Run these blocks in the shared Bash session. The first block changes the spec and waits for the router. The second
checks the resources and the MCP access.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json -p "[
  {\"op\":\"remove\",\"path\":\"/spec/exposure/listeners\"},
  {\"op\":\"add\",\"path\":\"/spec/exposure/host\",\"value\":\"${WANAKU_SHARED_HOST}\"}]"
FAIL=0
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}-management" "${WANAKU_NAMESPACE}" 45 || FAIL=1
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}-mcp" "${WANAKU_NAMESPACE}" 45 || FAIL=1
[ "${FAIL}" -eq 0 ] || return 1
```

```bash run
FAIL=0
wait_router_ready || return 1
PROXY_SERVICE="oauth2-proxy-${WANAKU_ROUTER_NAME}"
check "shared Ingress host" "$(oc get ingress "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" -o jsonpath='{.spec.rules[0].host}')" "${WANAKU_SHARED_HOST}"
check "shared Ingress /default/mcp backend" "$(ingress_backend "${WANAKU_ROUTER_NAME}" /default/mcp)" "${PROXY_SERVICE}:4180"
check "shared Ingress / backend" "$(ingress_backend "${WANAKU_ROUTER_NAME}" /)" "${PROXY_SERVICE}:4181"
check "status.endpoints.management" "$(router_jsonpath '{.status.endpoints.management}')" "https://${WANAKU_SHARED_HOST}/"
check "status.endpoints.mcp" "$(router_jsonpath '{.status.endpoints.mcp}')" "https://${WANAKU_SHARED_HOST}/default/mcp"
check "WANAKU_MCP_PUBLIC_URL" "$(server_env WANAKU_MCP_PUBLIC_URL)" "https://${WANAKU_SHARED_HOST}"
mcp_tool_list_with_token "https://${WANAKU_SHARED_HOST}/default/mcp" \
  && echo "PASS: MCP through the shared host" || { echo "FAIL: MCP through the shared host"; FAIL=1; }
# The admin UI shows the MCP base URL. status.endpoints.mcp is that URL with the default namespace path.
check "admin UI MCP address" "$(admin_ui_mcp_address "https://${WANAKU_SHARED_HOST}")/default/mcp" "$(router_jsonpath '{.status.endpoints.mcp}')"
# Limitation: only /default/mcp goes to the MCP listener. Other paths go to the management listener.
check "shared Ingress paths" "$(oc get ingress "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" \
  -o jsonpath='{.spec.rules[0].http.paths[*].path}')" "/default/mcp /"
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: ingress/<WANAKU_ROUTER_NAME>-management deleted` and
  `PASS: ingress/<WANAKU_ROUTER_NAME>-mcp deleted`.
- The output includes `PASS: router Ready for generation`.
- The output includes `PASS: shared Ingress host =`.
- The output includes `PASS: shared Ingress /default/mcp backend = oauth2-proxy-<WANAKU_ROUTER_NAME>:4180`.
- The output includes `PASS: shared Ingress / backend = oauth2-proxy-<WANAKU_ROUTER_NAME>:4181`.
- The output includes `PASS: status.endpoints.management =` and `PASS: status.endpoints.mcp =`.
- The output includes `PASS: WANAKU_MCP_PUBLIC_URL =`.
- The output includes `PASS: MCP through the shared host`.
- The output includes `PASS: admin UI MCP address =`.
- The output includes `PASS: shared Ingress paths = /default/mcp /`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 8.5: Disable the exposure

**Description:** With `spec.exposure.enabled: false`, the operator deletes all Ingresses of the router. `ExposureReady`
is `True` with the reason `NotExposed`, and `status.endpoints` is empty. A router without `spec.exposure` has the same
result: the operator does not create Ingresses unless `spec.exposure` is set.

Run these blocks in the shared Bash session. The first block disables the exposure and waits for the deletion. The
second checks the condition and the status. The third removes `spec.exposure` and checks the same results.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=merge -p '{"spec":{"exposure":{"enabled":false}}}'
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}" "${WANAKU_NAMESPACE}" 60 || return 1
```

```bash run
FAIL=0
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" ExposureReady True NotExposed || FAIL=1
VALUE=$(read_value "wanakurouter/${WANAKU_ROUTER_NAME}" '{.status.endpoints}') || FAIL=1
case "${VALUE}" in "" | "map[]" | "{}") VALUE="" ;; esac
check "status.endpoints" "${VALUE}" ""
VALUE=$(oc get ingress -n "${WANAKU_NAMESPACE}" -l "app=${WANAKU_ROUTER_NAME}-server" -o name 2>/dev/null) || FAIL=1
check "Ingresses of the router" "${VALUE}" ""
[ "${FAIL}" -eq 0 ] || return 1
```

```bash run
FAIL=0
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json \
  -p '[{"op":"remove","path":"/spec/exposure"}]' > /dev/null
wait_router_ready || return 1
check "spec.exposure" "$(read_value "wanakurouter/${WANAKU_ROUTER_NAME}" '{.spec.exposure}')" ""
check "ExposureReady reason without spec.exposure" \
  "$(read_value "wanakurouter/${WANAKU_ROUTER_NAME}" '{.status.conditions[?(@.type=="ExposureReady")].reason}')" "NotExposed"
VALUE=$(read_value "wanakurouter/${WANAKU_ROUTER_NAME}" '{.status.endpoints}') || FAIL=1
case "${VALUE}" in "" | "map[]" | "{}") VALUE="" ;; esac
check "status.endpoints without spec.exposure" "${VALUE}" ""
VALUE=$(oc get ingress -n "${WANAKU_NAMESPACE}" -l "app=${WANAKU_ROUTER_NAME}-server" -o name 2>/dev/null) || FAIL=1
check "Ingresses of the router without spec.exposure" "${VALUE}" ""
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: ingress/<WANAKU_ROUTER_NAME> deleted`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition ExposureReady=True (reason NotExposed)`.
- The output includes `PASS: status.endpoints = `.
- The output includes `PASS: Ingresses of the router = `.
- Without `spec.exposure`, the output includes `PASS: router Ready for generation`, `PASS: spec.exposure = `,
  `PASS: ExposureReady reason without spec.exposure = NotExposed`, `PASS: status.endpoints without spec.exposure = `
  and `PASS: Ingresses of the router without spec.exposure = `.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.

### Test 8.6: Restore the per-listener exposure

**Description:** Restore the exposure of Test 3.1. The operator creates the `<router>-management` and `<router>-mcp`
Ingresses again with the same hosts, so `WANAKU_ROUTER_URL` and `WANAKU_ROUTER_MCP_URL` are valid again.

Run these blocks in the shared Bash session. The first block changes the spec and waits for the router. The second
checks the endpoints and the MCP access.

```bash run
oc patch wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}" --type=json -p "[
  {\"op\":\"add\",\"path\":\"/spec/exposure\",\"value\":{\"listeners\":{
    \"management\":{\"host\":\"${WANAKU_ROUTER_NAME}-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}\"},
    \"mcp\":{\"host\":\"${WANAKU_ROUTER_NAME}-mcp-${WANAKU_NAMESPACE}.${OPENSHIFT_APPS_DOMAIN}\"}}}}]"
wait_router_ready || return 1
```

```bash run
FAIL=0
check "status.endpoints.management" "$(router_jsonpath '{.status.endpoints.management}')" "${WANAKU_ROUTER_URL}/"
check "status.endpoints.mcp" "$(router_jsonpath '{.status.endpoints.mcp}')" "${WANAKU_ROUTER_MCP_URL}/default/mcp"
wait_cr_condition wanakurouter "${WANAKU_ROUTER_NAME}" ExposureReady True Exposed || FAIL=1
mcp_tool_list_with_token "${WANAKU_ROUTER_MCP_URL}/default/mcp" \
  && echo "PASS: MCP through the MCP Ingress" || { echo "FAIL: MCP through the MCP Ingress"; FAIL=1; }
check "admin UI MCP address" "$(admin_ui_mcp_address "${WANAKU_ROUTER_URL}")/default/mcp" "$(router_jsonpath '{.status.endpoints.mcp}')"
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: router Ready for generation`.
- The output includes `PASS: wanakurouter/<WANAKU_ROUTER_NAME> condition ExposureReady=True (reason Exposed)`.
- The output includes `PASS: status.endpoints.management =` and `PASS: status.endpoints.mcp =`.
- The output includes `PASS: MCP through the MCP Ingress`.
- The output includes `PASS: admin UI MCP address =`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.


---

## Phase 9: Deletion and Ownership Cascade

### Test 9.1: Delete the router and verify the managed resources are removed

Run these blocks in the shared Bash session. The first block deletes the router and waits for the workloads, Services
and Ingresses. The second waits for the PVC, which Kubernetes removes after its pod has stopped.

```bash run
oc delete wanakurouter "${WANAKU_ROUTER_NAME}" -n "${WANAKU_NAMESPACE}"

FAIL=0
wait_for_deletion deployment "${WANAKU_ROUTER_NAME}-server" "${WANAKU_NAMESPACE}" 90 || FAIL=1
wait_for_deletion deployment "${WANAKU_ROUTER_NAME}-oauth2-proxy" "${WANAKU_NAMESPACE}" 90 || FAIL=1
wait_for_deletion service "server-${WANAKU_ROUTER_NAME}" "${WANAKU_NAMESPACE}" 60 || FAIL=1
wait_for_deletion service "oauth2-proxy-${WANAKU_ROUTER_NAME}" "${WANAKU_NAMESPACE}" 60 || FAIL=1
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}-management" "${WANAKU_NAMESPACE}" 60 || FAIL=1
wait_for_deletion ingress "${WANAKU_ROUTER_NAME}-mcp" "${WANAKU_NAMESPACE}" 60 || FAIL=1
[ "${FAIL}" -eq 0 ] || return 1
```

```bash run
FAIL=0
wait_for_deletion pvc "${WANAKU_ROUTER_NAME}-server-data" "${WANAKU_NAMESPACE}" 50 || FAIL=1
[ "${FAIL}" -eq 0 ] || return 1
```

**Expected result:**

- The output includes `PASS: deployment/<WANAKU_ROUTER_NAME>-server deleted`.
- The output includes `PASS: deployment/<WANAKU_ROUTER_NAME>-oauth2-proxy deleted`.
- The output includes `PASS: service/server-<WANAKU_ROUTER_NAME> deleted`.
- The output includes `PASS: service/oauth2-proxy-<WANAKU_ROUTER_NAME> deleted`.
- The output includes `PASS: ingress/<WANAKU_ROUTER_NAME>-management deleted`.
- The output includes `PASS: ingress/<WANAKU_ROUTER_NAME>-mcp deleted`.
- The output includes `PASS: pvc/<WANAKU_ROUTER_NAME>-server-data deleted`.
- The output contains no line starting with `FAIL:`.
- The commands exit with code 0.


---

## Phase 10: Cleanup

### Step 10.1: Full teardown and local credential removal

Perform full teardown. Then remove the local credential store:

Follow [common/cleanup.md](common/cleanup.md).

```bash run
rm -rf "${WANAKU_CREDENTIALS}"
echo "PASS: local credentials removed"
if [ -n "${WANAKU_DOWNLOADED_SOURCE_DIR}" ]; then
  rm -rf "${WANAKU_DOWNLOADED_SOURCE_DIR}" || return 1
  unset WANAKU_DOWNLOADED_SOURCE_DIR
fi
echo "PASS: downloaded source assets removed or no download was owned"
```

**Expected result:**

- The output includes `PASS: local credentials removed`.
- The output includes `PASS: downloaded source assets removed or no download was owned`.


---

## Test Summary Matrix

| Phase | Test ID | Test Name                                                              | Priority |
|-------|---------|------------------------------------------------------------------------|----------|
| S     | S.0     | Prepare the operator Helm chart and realm configuration                | Critical |
| S     | S.1     | Prerequisite check script                                              | Critical |
| S     | S.2     | Environment variables                                                  | Critical |
| S     | S.3-S.4 | Deletion and condition helpers                                         | Critical |
| 0     | 0.1     | Log in to OpenShift                                                    | Critical |
| 0     | —       | OpenShift login                                                        | Critical |
| 1     | 1.1-1.2 | Environment setup (namespace, Keycloak, auth Secret)                   | Critical |
| 2     | 2.1     | Install the operator                                                   | Critical |
| 2     | —       | Operator installation, CRDs, RBAC and health                           | Critical |
| 3     | 3.1-3.2 | WanakuRouter Ready and conditions                                      | Critical |
| 3     | 3.3-3.6 | Server Deployment, Service and PVC                                     | Critical |
| 3     | 3.8-3.9 | Ingresses and status endpoints                                         | Critical |
| 3     | 3.10    | Owner references and managed-by labels                                 | High     |
| 4     | 4.1-4.2 | Health endpoints and management API through the Ingress                | Critical |
| 4     | 4.3     | Namespace creation and DNS-label validation                            | High     |
| 4     | 4.4     | MCP endpoint `/<namespace>/mcp`, bare `/mcp` rejected                  | Critical |
| 4     | 4.5     | Admin UI                                                               | High     |
| 4     | 4.7     | Registry persistence across a pod restart                              | High     |
| 6     | 6.1-6.3 | Authentication negative tests (validation, Secret)                     | High     |
| 6     | 6.4-6.6 | oauth2-proxy resources, 401 without token, protected-resource metadata | Critical |
| 6     | 6.7-6.8 | OIDC login, token accepted by the management and MCP proxies           | Critical |
| 6     | 6.9     | Secret change restarts the proxies                                     | Medium   |
| 7     | 7.1-7.2 | Update reconciliation and spec validation                              | Medium   |
| 7     | 7.3-7.4 | Custom wanaku.yaml through `spec.server.configMapRef`, change rollout  | High     |
| 7     | 7.6-7.7 | Unusable configuration references, reference removal                   | Medium   |
| 7     | 7.5     | Operator logs and restarts                                             | Medium   |
| 8     | 8.0-8.3 | Inference and A2A listeners: Ingresses, proxies, 401, removal          | High     |
| 8     | 8.4     | Shared host mode                                                       | High     |
| 8     | 8.5-8.6 | Exposure disabled, per-listener exposure restored                      | High     |
| 9     | 9.1     | Deletion and ownership cascade                                         | Critical |
| 10    | 10.1    | Full teardown and local credential removal                             | Critical |
| 10    | —       | Cleanup                                                                | Critical |
