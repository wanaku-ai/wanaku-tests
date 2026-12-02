# Run the plans on OpenShift Local

The OpenShift plans can run on [OpenShift Local](https://crc.dev/) (CRC), a single-node OpenShift cluster on your
own machine. Other people cannot change this cluster, so the results of a run depend only on your plans. The plans do
not change: the `openshift-local` environment of
[`plans/saci.example.yaml`](../../plans/saci.example.yaml) gives them the CRC API URL, the CRC apps domain and a
service account token. The `openshift` environment for a remote cluster stays available.

## Prerequisites

- A Linux host on bare metal. CRC does not support nested virtualization, so it does not run in a virtual machine,
  for example a cloud instance or a GitHub runner.
- The Saci backend and the worker containers on the same host as CRC. The workers use the host network
  (`network: host`), so they use the DNS configuration that `crc setup` makes on the host.
- Libvirt and NetworkManager on the host (CRC requirements).
- A Red Hat pull secret for the OpenShift preset. Get it from the CRC page of the Red Hat Hybrid Cloud Console.
- Free resources for CRC and the plans. The OpenShift preset needs a minimum of 4 physical CPU cores, 10.5 GB of
  memory and 35 GB of storage. OpenShift uses most of this minimum. The plans add the operator, Wanaku Server,
  oauth2-proxy, Barn, CIC, WSR, Keycloak and the MCP fixture. Use 8 CPU cores, 20 GB of memory and 80 GB of disk.

## Create the cluster

Set the size of the CRC instance before the first start. The values apply when CRC creates the instance:

```bash
crc setup
crc config set cpus 8
crc config set memory 20480
crc config set disk-size 80
crc start --pull-secret-file /path/to/pull-secret.txt
```

If the instance exists, run `crc delete` before `crc start` to apply new values.

## Create the service account

The plans do not use the `kubeadmin` account. Log in as `kubeadmin` one time, and create the service account of the
plans. The script is the same one that the remote cluster uses (see
[`plans/setup/service-account-setup.md`](../../plans/setup/service-account-setup.md)).

From the repository root:

```bash
eval "$(crc oc-env)"
crc console --credentials
```

Run the `oc login` command for `kubeadmin` that `crc console --credentials` prints. Then create the service account
and save its token:

```bash
./plans/setup/create-service-account.sh
export OPENSHIFT_LOCAL_SA_TOKEN=$(oc create token wanaku-test-runner -n wanaku-test-infra --duration=8760h)
```

Export `OPENSHIFT_LOCAL_SA_TOKEN` before you start the Saci backend. The `openshift-local` environment reads it, and
the `openshift` environment continues to read `OPENSHIFT_SA_TOKEN`.

## Check the worker network

A worker must resolve and reach the CRC API (`api.crc.testing`) and the hosts of the apps domain
(`*.apps-crc.testing`). Run this check in a worker container on the host:

```bash
podman run --rm --network host quay.io/wanaku/wanaku-saci-worker:latest \
  sh -c 'curl -sk -o /dev/null -w "api=%{http_code}\n" https://api.crc.testing:6443/version;
         curl -sk -o /dev/null -w "apps=%{http_code}\n" https://console-openshift-console.apps-crc.testing/'
```

The two lines must show an HTTP code that is not `000`. The code `000` tells you that the worker cannot resolve or
reach the host. In this case, examine the DNS configuration that `crc setup` made on the host.

## Run a plan

Add the `openshift-local` environment of [`plans/saci.example.yaml`](../../plans/saci.example.yaml) to your Saci
configuration, and give the environment name to `saci run`:

```bash
saci run plans/operator-basic-functionality.md --environment openshift-local --follow
```

Run one plan at a time. A single-node CRC cluster does not have the memory for the workloads of several plans at the
same time.

## Reset the cluster

The CRDs of the operator are cluster-scoped, and they stay on the cluster after a run. The operator install step
adopts them (see [Common procedures](common-steps.md)). To start again from an empty cluster, delete the instance and
create it again:

```bash
crc delete -f
crc start --pull-secret-file /path/to/pull-secret.txt
```

After a new instance, create the service account and its token again.

## Next steps

- [Run a test plan](run-a-test-plan.md)
- [Test plan catalog](catalog.md)
- [Credentials](credentials.md)
