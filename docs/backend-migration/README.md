# Java backend migration planning

Status: **proposed integration plan; no implementation or deployment performed**.
Reviewed on 2026-11-18 against these local source revisions:

| Repository | Revision |
| --- | --- |
| `enois-backend` | `0dfa61e6efe46256da3eeed2a6e4486de6d7f8d7` |
| `enois-distributed` | `2134bdac724ff9a4f4897a83331a0864c30845e8` |

Prepare the existing Java backend to run as trusted application replicas admitted
by `enois-cp` and reached through `enois-gateway`. Keep the backend in Java and
preserve its frontend API and domain rules. This work follows M3 validation and
precedes M4 community execution, as required by the [milestone plan](../planning/plan.md#integration-stage--java-backend-after-m3-before-m4).
It does not change M3's implementation, acceptance status, or deployment strategy.

The recommended starting point is the existing `enois-worker` agent beside an
operator-managed Java process. The agent owns platform registration, heartbeats,
assignment renewal, and outbound gateway connections. The Java application owns
its REST behavior and calls scoped Data Access APIs. Application persistence,
transactions, durable jobs, and migrations move behind the trusted data boundary
before a Java process qualifies as an integrated replica. Connecting the current
monolith directly to the gateway would leave both authority and transport gaps.

## Reading order

| Document | Purpose |
| --- | --- |
| [01 — Existing implementation](01-existing-implementation.md) | Evidence from Portuguese documentation and current Java/platform code; distinguish the different meanings of replica |
| [02 — Target structure and ownership](02-target-structure.md) | Java/agent composition, responsibilities, legacy role mapping, admission, configuration, and lifecycle |
| [03 — Integration contracts and gaps](03-integration-contracts.md) | Persistence extraction, workload credentials, HTTP compatibility, shared state, jobs, and media |
| [04 — Delivery plan](04-delivery-plan.md) | Dependency-ordered work packages, affected sources, review decisions, and completion gates |
| [05 — Validation and transition](05-validation-and-transition.md) | Future verification matrix, legacy-state transition, rollout prerequisites, and rollback constraints |

## Fixed constraints and review decisions

The existing platform architecture fixes API-only persistence, CP-independent
request routing, trusted full replicas, and separation of CP/worker/data roles.
These are carried forward from [backend execution](../system/backend_execution.md)
and the [trusted data plane](../system/data_plane.md), rather than newly proposed
exceptions or role definitions.

The process packaging for Java data services, internal API transport/schema,
production ingress/streaming design, first delegated task, and legacy participant
transition still need maintainer decisions. The delivery plan makes those
choices explicit without presenting them as implemented APIs or new executables.

## Evidence and limits

This is a source review of the distributed-network documentation, its runtime and
representative backend integration paths. It is not a complete endpoint-by-endpoint
or transaction-by-transaction audit. The canonical execution design's inspection-pending wording predates this source
review; its integration acceptance remains pending. The measured inventory and
its limits are in [01](01-existing-implementation.md); completing those inventories is the first
implementation work package. Existing test names are reuse candidates, not claims
that those tests were run during this documentation task.

Only this new folder is part of the delivery. Backend source, schemas, runtime
configuration, canonical milestone checkboxes, and infrastructure are unchanged.
Links into `../../../enois-backend/` assume both repositories are checked out as
siblings under the workspace, as they were for this review. The original
Portuguese documents remain the historical source; this planning set is English.
