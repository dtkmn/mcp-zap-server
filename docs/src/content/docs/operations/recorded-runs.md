---
title: "Read a recorded run from any MCP replica"
description: "Publish an existing status and saved report for a client to retrieve through the cluster MCP endpoint."
editUrl: false
---

Use this feature with a server build that includes `zap_recorded_run_status`. A trusted operator publishes the status they observed and, optionally, the report they saved. The publisher returns a **run ID**. Give that ID to the client who owns the run. They can reconnect through the cluster endpoint and use the same ID on any MCP replica.

The status is a snapshot. Its `observedAt` tells the client how fresh it is. The operator supplies the source instance, source session and native ID. Check those at the source before publishing, especially when two ZAP instances show the same scan number. Include only a report whose contents you can attribute to that run.

## Configure the replicas

Use the same client identities, workspace mappings and enforced API-key or JWT authorization across replicas. Give status readers `zap:scan:read` and report readers `zap:report:read`. The caller must match both the published owner and workspace. Include `mcp:tools:list` for discovery.

Provision a dedicated shared volume. The trusted publisher needs write access, and every MCP pod needs read access to the same files. Use a POSIX filesystem that supports locking across publisher processes, atomic rename, and file and directory sync. The publisher creates owner-only files. Run it with the same numeric UID as the readers. Keep the volume separate from report workspaces, ZAP home and MCP data, and restrict direct filesystem access to trusted operators.

For Helm, specify the existing claim in your values file.

```yaml
mcp:
  recordedRuns:
    existingClaim: recorded-runs
```

For other deployments, mount the volume read-only on each MCP replica and set `ZAP_OBSERVATIONS_DIRECTORY` to its absolute mount path. The tools are disabled by default. Keep affinity for the lifetime of each Streamable HTTP session. If your client moves to another replica, initialize a new MCP session and reuse the run ID. See [multi-replica deployment requirements](../local-ha-compose/).

## Publish a saved observation

From the matching source checkout, run the publisher with Python 3 on the host or container that has write access. Use the time you observed the status. The following example uses a report already saved for the specified source session.

```sh
python3 scripts/publish_external_observation.py \
  --directory /mnt/recorded-runs \
  --owner report-reader --workspace payments \
  --instance-id zap-east --session-id east-session-a --native-id 7 \
  --status FINISHED --observed-at 2026-05-01T09:30:00Z \
  --report /exports/payments-report.json
```

Save the printed UUID with the operator's record and give it to the client. It is required for lookup after a reconnect. Omit `--report` to publish status alone. To record a later observation, repeat the command with `--run-id <UUID>`, the same owner, workspace and source identifiers, and the new status and observation time. Omitting the run ID creates a new record. Once attached, the report is immutable. A repeated update with the same timestamp and data is safe.

## Read through MCP

1. Call `zap_recorded_run_status` with `{"runId":"<UUID>"}`. Read `instanceId`, `sessionId`, `nativeId`, `status` and `observedAt`. The `hasReport` flag records whether the publisher attached a report.
2. Call `zap_recorded_run_report_chunk` with `{"runId":"<UUID>","limit":16384}`. Decode `contentBase64` as bytes. Pass `nextOffset` as the next request's `offset` until `endOfFile` is true. Keep the same run ID across requests, including after a reconnect.

Reports can contain up to 8 MiB. Each call checks the complete attachment against the saved size and SHA-256 before returning a page. Use the largest page size your client can accept to reduce repeated reads. The default is 4,096 bytes and the maximum is 16,384 bytes.

| Result | What to check |
| --- | --- |
| `NOT_FOUND` | Check the run UUID, authenticated client and workspace with the publisher. |
| `STORAGE_UNAVAILABLE` | Check the directory mount and reader permissions on the responding replica. |
| `NO_REPORT` | The operator has recorded a status without attaching a report. |
| `REPORT_UNAVAILABLE` | An attachment was recorded. Ask the operator to check the saved file and its permissions or restore it from a trusted copy. The recorded status remains readable. |
| `INVALID_RANGE` | Use a positive limit within the maximum and a byte offset between zero and the recorded size, inclusive. |
