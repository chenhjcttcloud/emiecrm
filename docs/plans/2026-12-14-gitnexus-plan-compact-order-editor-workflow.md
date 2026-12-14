# GitNexus Engineering Plan

> Task: 消除订单编辑器整份 state 传输，提供局部并发控制、持久幂等与显式冲突恢复。
> Evidence verified at commit `a0a7a14918d18f5e6c7ef45e5a6da564a1161ccc`; GitNexus fresh at 2026-12-14T06:50:38.114Z, runner schema4/current, incomplete_reasons=[]; existing PDG substrate reused, no duplicate refresh.
> Explicit knobs: `depth:deep form:full freshness:strict impact_depth:3 pdg_data_depth:2 pdg_control_depth:2` (headless).
> Evidence provenance schema 2; global dirty digest `0a9c85780067d9afcd0764f307b60891e3cee927ee11eaeb5ec7826d10fd82cd`; 22 sorted cited paths; only `docs/plans/2026-12-14-gitnexus-plan-compact-order-editor-workflow.md` excluded.
> **PLAN ONLY.** Root adoption precedes any business-source/test/configuration change. Seed diagnoses are external evidence; current source below is pinned to this commit.

## 1. Objective

[inferred] Replace the main `modal==='order'` workflow, including the advance/prepayment page, with a compact latest editor context and a single-order command for new/edit/draft/notes/formal submission. Remove historical orders from editor downloads, order writes and uncertain-result recovery. Retain current validation, permissions, global-state legacy APIs, number reservation, financial ledger, outbox and ERP/Feishu semantics.

[verified] Seeded synthetic reproduction used 1,989 customers, 3,315 products and 3,826 historical orders: the 14,378,725-byte POST occupied 28.794s of a 34.157s stale-submit recovery at 4Mbps/80ms/CPU2. These are **local synthetic observations**, not actual user-network or production endpoint durations (`/private/tmp/emiecrm-order-action-perf-20261214/analysis.md`).

## 2. Current Behaviour

- [verified] `src/main.jsx:232` waits for fresh full state then shipments before `activateDialog`; `captureBusinessForm` clones the complete state (`src/businessFormSnapshot.js:3`).
- [verified] `BusinessApp.saveAndSubmitOrder` (`src/main.jsx:306`) freezes `data:structuredClone(next)` plus global revision; its catch loads `api('state')` but leaves the old form snapshot intact. Repeated submit can repeat409 and the whole transfer.
- [verified] `BusinessService.java:580–888` locks the full document, compares global revision at585, validates/protects all collections, updates financial balances and writes state/receipts/audits. `same` is numeric-aware; `auditRecords:890–913` is strict-node equality.
- [verified] `FeishuSalesApprovalService.java:165–217` has matching submission reuse before expensive preparation, then lock/save/queue; `dispatchQueued:219` follows its transaction. `newSubmission:359–420` registers credit intent, immutable approval data and audit.
- [verified] `OrderNumberService.java:49–112` reserves by actor/request under the state lock and scans existing identities, but does not increment state revision. Preserve this contract; allocation optimization is deferred.

## 3. Relevant Architecture

[verified] The shared save core is the accounting/security boundary; it includes tax visibility, historical protection, number ownership, product ownership, protected customer source fields, canceled/deleted/approval/receipt/ERP locks, actual receipt allocation and credit availability. Compact transport must reuse this core, not reproduce a subset. `TaxOrderAccess.java:35–75` already defines visible merge/hidden-row reinsertion.

[inferred] New editor service owns **transport and local preconditions**. Server composes the target change from the latest locked document; internal full-document validation/persistence remains. This eliminates the dominant network cost without promising a relational rewrite or zero server parsing.

```mermaid
flowchart LR
 C[Compact context + base tokens] --> D[One-order draft/submit]
 D --> R[Actor + visibility + durable reuse]
 R --> P[External read-only preparation]
 P --> T[State lock → ledger lock → workflow locks]
 T --> V[Local tokens → existing save guards]
 V --> Q[State + queues + audit + request result]
 Q --> K[Actual transaction commit]
 K --> E[Existing dispatch]
 K --> S[Compact response]
```

## 4. GitNexus Findings

- [graph] `context(--uid BusinessService.save#5)` resolves580–888; `impact(upstream,depth3,includeTests)` reports **CRITICAL**, lower-bound, d1=`applyApprovedReceipt` and `save#4`. Both existing call contracts must remain; lower-bound is not complete reachability proof.
- [graph] `context/createAndSubmit` resolves165–217; upstream impact is **CRITICAL/exact**, 53 direct dependents: the legacy controller and52 tests across `FeishuSalesApprovalDatabaseTest`, `FeishuSalesApprovalServiceTest`, `PrepaymentPaymentDetailsDatabaseTest`. All three suites are mandatory regression coverage.
- [graph] `context/BusinessApp` resolves131–623; impact LOW/exact, direct caller `App`. Context/audit/number symbols were resolved without ambiguity.
- [graph] Deep resources `context`, `clusters`, `processes` were read through MCP. Relevant modules are Service/Controller/Security/Tests; resource listings are bounded top pages, not a claim to enumerate every module/process.
- [verified] Indexed commit and current runner artifact/build/dependency identities match. No analyzer source/build was modified. Raw bounded receipts and named questions are in the external planning ledger directory.

## 5. Statement-Level PDG Findings

[graph] `impact(mode:pdg,target:save#5,line:585,direction:upstream)` reports two statements dependent on the revision guard over CDG+REACHING_DEF; the interprocedural bridge is explicitly lower-bound due to unresolved indirection. Preserve the legacy throw and never replace old whole-state revision to force success.

[graph] MCP controls/flows with qualified UID anchors returned zero edges for save/createAndSubmit, although the statement substrate exists. `explain` returned zero findings while explicitly excluding closure/callback, field/property and implicit flows. **Zero is not absence of constraints or a taint safety result.** No edges were reconstructed or invented. Source-verified callback transaction order and independent-connection tests carry those guarantees.

[inferred] Dominant hot path is whole-state transfer plus repeated parsing/copying; one locked raw current state should feed the existing save core. Preparation remains outside global-row lock; final local conditions are rechecked inside. Do not add a new outer transaction around legacy `createAndSubmit` and accidentally execute `dispatchQueued` before ledger commit.

## 6. Proposed Changes

### HTTP contract (approved direction)

[inferred] Add authenticated private/no-store routes; retain every legacy route/shape:

| Route | Contract |
| --- | --- |
| `GET /api/orders/editor-context?orderId=<optional>` | `editorContext:true, displayOnly:true, revision, order:null|oneProjectedTarget, orderEtag, customers, products, owners, referenceEtags, approval?, shipment?, taxTransfer?`; **no historical orders or full shipments/approval collections** |
| `POST /api/orders/{id}/editor-draft` | One-order command below; local draft/save/notes behavior only as the old UI allowed |
| `POST /api/orders/{id}/editor-submit` | Same command with approval details; existing formal approval path and protected queue core |
| `GET /api/orders/{id}/editor-requests/{requestId}` | Same actor/order-bound original result lookup; `found:true` plus compact current view, or `found:false` without authorizing a new attempt |

```json
{"requestId":"stable-request-id","order":{"id":"reserved-or-existing-id"},"baseOrderEtag":null,"references":{"customer":{"id":"selected-id","etag":"opaque"},"products":[{"id":"selected-id","etag":"opaque"}]},"approval":{}}
```

[inferred] Success/confirmed replay: `{compact:true,requestId,order,approval?,revision,orderEtag}`, with no `state` or reference collections. Ledger stores the original compact applied result; replay/lookup returns an authorized **current** compact target view so an old response cannot restore an obsolete order status. An original request's success remains distinct from latest displayed content.

### Context, tokens and local conflict semantics

[inferred] Customer projection is `id,name,entity,owner,contact,phone`. Product projection is `id,name,code,jstSku,source,jstEnvironment,enabled,historicalOnly,model,category,unit,price`. Keep already-selected disabled/historical products visible; original save rules still decide whether changed items are allowed. Owners are deduplicated server-side from actor-visible orders/customer metadata. Token maps are separate from business objects: `referenceEtags.customers[id]` / `.products[id]`; warehouse overlays cannot replace them.

[inferred] Versioned opaque semantic hashes bind the target order plus meaningful approval/ERP/transfer locks and only the selected customer/product fields actually checked. Exclude derived customer balance, stock, poll messages/events/times, catalog sync time, cost/image and order `updated`; preserve excluded server-owned fields from latest rather than overwriting with stale client values. Include created date, status/paid/target content and relevant binding/attempt/lock predicates. Canonical object keys and JSON numeric magnitude use exact decimal semantics; arrays retain order and duplicates. Do not coerce arbitrary strings, IDs or SKU `001` to numbers; normalize monetary strings only where the existing schema accepts that numeric representation.

[inferred] A selected related value/target/meaningful lock change409s; unrelated orders/customers, selected balance/stock/sync metadata do not. Missing/deleted/disabled references are never silently dropped or resurrected. Context and result always apply actor/hidden-tax visibility; unknown target IDs cannot leak through ledger lookup.

### Trusted save and queue seam

[inferred] `BusinessService` gains a package-private locked-state seam (proposed `saveEditorLocked`) usable only by the editor's transaction after its own raw `state FOR UPDATE`. Legacy wrappers retain their own reads/global guard. Editor first verifies local conditions and builds a server-owned visible document by changing **only the target's allowed fields** from latest, then uses latest revision solely for this proven merge. This is not promotion/replay of an old client document. Reuse every existing core check including `retainHiddenOrders`; compact transport cannot set paid/source/legacy/ERP/approval data or create fake settlement/history identities.

[inferred] New order uses existing reserved short N identity and permitted initial status. For existing orders preserve protected latest values, but keep the old explicit unlocked “保存草稿” transition (requested草稿 passed through original protections); notes/attachments keep existing status. Never accept arbitrary client promotion to已批准. Formal-vs-local submission still follows current approval configuration. Main modal sales/pickup/prepayment/authorized-tax behavior remains; specialized settlement creation, customer/product/payment/revision APIs retain original contracts.

[inferred] Extract shared Feishu preparation and a lock-owned queue core; preparation may read warehouse/template outside the transaction. Final order is state lock → request ledger lock → approval/ERP semantic rows in stable order → local token checks → save/queue/audit/ledger. Matching durable reuse is checked before current etag/reference conflicts, with current actor, visibility, order/op and command identity enforced. Dispatch only after the actual outermost commit (explicit post-transaction or registered afterCommit), with existing scheduler fallback/UUID/ERP UNKNOWN semantics unchanged.

### Durable request ledger and validation

[inferred] Add only `order_editor_requests`: binary actor name and ASCII-binary request ID, PK(actor_name,request_id) **without operation**, bound orderId/operation/payload_hash/result LONGTEXT(JSON), created timestamp and useful order lookup index. Validate request IDs as16–128 `[A-Za-z0-9_-]`; use collision-safe canonical command hash over operation/orderId/order/approval, not precondition tokens. Different order/op/command under one ID409s; a matching applied request can replay despite stale etags. Commit result with the state/outboxes; no persistence/retention job or historical backfill is added.

[inferred] Compact envelope and writable order fields are strict allowlists. Reject unknown whole-document `data/state/orders/customers/products` fields, including nested document containers in order input. Context and any UI adapter carry `editorContext:true,displayOnly:true`. `BusinessService.validState` and client fullstore reject **presence** of either marker, even false, before accepting arrays; accidental partial-view POST/state must400 with zero writes. Existing normal full-state input remains accepted.

### Frontend recovery and legacy coexistence

[inferred] Keep base context, editable draft, reference tokens and immutable active attempt separate. All main modal order actions use the compact route and do not invoke `useFeishuApprovals.request`'s no-state full-refresh fallback. Ordinary paged order open/success/409/unknown paths must not GET/POST the whole state or fetch full shipments just to open a blank form. Target workflow state comes from current context, not stale page summaries. Preserve account/permission/unmount generation guards and new page-size preference behavior.

[inferred] On known409 keep draft/attachments/reserved identity; offer explicit latest context load. Three-way merge base/local/latest: unchanged-local adopts latest, unchanged-latest keeps local, equal changes agree, overlapping unequal changes require a choice. Treat `items`, `attachments` and other arrays without stable row IDs atomically; never merge by productId and lose duplicate lines/order. Protected server fields always use latest, not a user “mine” choice. Related reference changes need explicit review/reselection before new tokens/new command; no silent resubmit or revision update.

[inferred] Network loss/uncertain5xx keeps original requestId/orderId/body immutable in the same mounted editor; query the original ledger or retry only that body/ID. `found:false` can mean the original is still in flight and cannot generate another ID/number. Cross-reload sensitive draft persistence is explicitly deferred: no new sessionStorage/localStorage draft store.

[inferred] Compact success never enters `setDatabase` or injects its revision into a full-state snapshot. Mark fullstore stale with an invalidation epoch so an older in-flight full read cannot mark it fresh; next legacy form must `ensureFresh` and fail closed on refresh failure. Preserve the first ten `useDatabase` tuple positions. Advance's legacy full list may refresh in the background **after close**, not delay success. Existing customer/product/payment/settlement/revision flows keep their complete-data requirements.

### Balance audit correction

[inferred] At balance recomputation, retain the prior numeric JsonNode when its exact numeric value equals the computed balance; otherwise store the real new computed value. This narrow fix stops future false balance-only CUSTOMER_CHANGE events without suppressing other customer/order differences, changing ledger math or deleting/revising any historical audit. Test real balance changes and other-field changes remain audited.

## 7. Implementation Sequence

1. [inferred] Root adopts this contract and provenance. Backend owns controller/service/schema/Java tests; frontend owns main/editor model/fullstore/UI tests; reviewer owns no business changes. Start with failing compact protocol/security/afterCommit tests in isolated fixtures.
2. [inferred] Backend adds semantic projections/token validation, strict compact envelopes and display-only marker protection; add only the new ledger table and repeat-migration test. Keep legacy APIs passing.
3. [inferred] Backend introduces trusted one-lock save seam and shared Feishu prepare/queue core. Add atomic draft/submit/lookup and matching replay-before-CAS; prove transaction rollback and afterCommit visibility before exposing clients.
4. [inferred] Backend fixes only numerically equivalent future balance noise. Run focused legacy receipt/prepayment/tax/ERP/approval tests before integration; do not mix historical audit cleanup.
5. [inferred] Frontend switches all main order modals to compact context/commands, independent token map and target workflow flags; adds explicit three-way conflict review and in-memory unknown state. Preserve existing reservation attempts and special API flows.
6. [inferred] Frontend integrates fullstore stale epoch/ensureFresh and allowed after-close advance refresh; assert zero whole-state traffic on paged editor success/409/unknown, including background approval callback behavior.
7. [inferred] Integrate both lanes, run real MySQL concurrency/rollback and synthetic browser performance comparison on identical fixtures. Update docs/API contracts once to final behavior. Root merges verified changes and performs required local compose update/status/static validation. No production action follows from this plan.

## 8. Test Strategy

[inferred] New Java tests must cover: exactly one full locking state read per successful editor command (number reservation is a separate existing API); current projected context/no history; selected/unselected/volatile reference changes; two simultaneous identical/different requests; stale tokens after committed replay; immutable ledger application and current-view replay; missing/hidden actor recovery; audit/queue/ledger failure all rollback; independent connection proves all rows committed before native create; rejected executor still leaves a durable schedulable queue.

[inferred] Existing `BusinessServiceTest` and all three direct Feishu/prepayment test suites must retain old monetary precision, true receipt/credit changes, tax/legacy visibility, approved/ERP/canceled/revision locks, draft/notes transitions, voucher evidence, original UUID and independent credit intent semantics. Legacy stale full-state revision must still409. Schema tests use a dedicated disposable MySQL schema/container, never production or a shared application database.

[inferred] Browser fixtures use the seeded1989/3315/3826+ dataset and exactly the prior4Mbps/80ms/CPU2 profile. Assert compact request/response shapes and byte budgets without historical orders, no forbidden state routes on paged editor open/success/409/unknown, safe three-way choices/arrays, draft retention and original-ID retry, both normal and StrictMode/unmount/account transitions, warehouse overlays, all main order types and unrelated legacy forms. Measure before/after click readiness/upload/download/long tasks; do not present synthetic timings as production measurements. A material network improvement is required; no threshold is met merely by hiding the modal or error earlier.

[verified] Available commands/toolchain are listed in §11: npm build/check, Node model tests, documented Playwright environment commands, Maven/Java21 from Dockerfile.java. New opt-in DB tests must actually execute in their dedicated fixture and report skip counts separately. After all implementation checks, AGENTS.md requires root local `docker compose up -d --build crm`, status and homepage static validation with DB/volumes retained.

## 9. Risk and Impact Analysis

- [graph] **CRITICAL save core** has direct callers `applyApprovedReceipt` and save wrapper; preserve their parameter/lock/verified-receipt behavior. Core extraction must not remove or reorder financial/legacy/security checks. Receipt tests and the legacy HTTP suite are required.
- [graph] **CRITICAL createAndSubmit** has53 direct dependents (legacy controller+52 tests in three located suites). Share preparation/queue code, leave legacy response shape/global CAS/number/UUID/evidence paths compatible. Lower-level state/approval/ERP locks and scheduler behavior remain original.
- [graph] BusinessApp's direct parent App is unchanged; retain account/permission remount behavior, tuple positions, navigation/pagination and non-order modals.
- [inferred] Largest correctness risks are precondition scope that is too weak, losing server-owned excluded fields, early dispatch, ledger request conflation/case folding, fullstore freshness laundering, and automatic overlapping-array merges. Each has an explicit test above.
- [inferred] Internal state still serializes writes and validates a large document; network elimination is the first deliverable, not a claim to remove all server cost. Keep external preparation outside the lock and avoid duplicate full-state read in the shared command transaction.
- [inferred] Migration is one additive empty ledger, idempotent create only; no destructive schema, original data backfill, production DDL or configuration action is authorized here. No new dependency is necessary.

## 10. Files Expected to Change

[inferred] New filenames below are proposed implementation targets, not claims that those symbols already exist. Existing named seams were source-verified; implementation may split a pure helper without widening responsibility.

| File | Responsibility |
| --- | --- |
| `backend/src/main/java/com/emie/crm/controller/OrderEditorController.java` | New authenticated compact routes; strict envelopes; private/no-store; no full-state return |
| `backend/src/main/java/com/emie/crm/service/OrderEditorService.java` | One-order projection/CAS/merge, durable idempotency ledger and current compact recovery; selected refs only |
| `backend/src/main/java/com/emie/crm/service/BusinessService.java` | Reuse every existing invariant against the provided locked current state; reject context markers; suppress only future numerically equal balance noise |
| `backend/src/main/java/com/emie/crm/service/FeishuSalesApprovalService.java` | Share existing queue core without dispatching before editor ledger transaction commits; keep legacy response/UUID behavior |
| `backend/src/main/java/com/emie/crm/service/JushuitanService.java` | Reuse current public projection for one target, avoiding list() for editor context |
| `backend/src/main/resources/schema.sql` | Additive durable actor/request ledger, no backfill, no existing schema rewrites |
| `src/main.jsx` | All modal order/advance actions use compact editor; preserve other legacy actions and scoped pagination |
| `src/orderEditorModel.js` | Pure safe merge semantics; no whole-state payload; arrays atomic; no server-field choice |
| `src/businessDataStore.js` | Do not accept editor/viewData or inject compact revision; old inflight read cannot confirm freshness after invalidation |
| `src/useDatabase.js` | Expose backward-compatible stale/freshness controls; retain existing tuple positions |
| `tests/workspace-data-ui.mjs` | No state GET/POST on paged order success/409/unknown critical paths; fresh context, paging and all legacy modules |
| `tests/order-edit-ui.mjs` | Keep stock overlay, locks, reference tokens, notes/attachments, unknown identity and conflict review valid |
| `tests/business-data-store.test.mjs` | Stale epoch/old inflight completion/next legacy ensureFresh and marker rejection |
| `tests/order-editor-model.test.mjs` | Per-field three-way rules, ordered arrays, selected refs and immutable retry |
| `backend/src/test/java/com/emie/crm/service/OrderEditorDatabaseTest.java` | Single locking read, local CAS, atomic ledger/outboxes, concurrency, afterCommit and rollback |
| `backend/src/test/java/com/emie/crm/service/OrderEditorServiceTest.java` | Canonical numeric precision, token scopes, marker/whole-document rejection and visibility |
| `backend/src/test/java/com/emie/crm/controller/OrderEditorControllerTest.java` | Auth, route binding, status/size/shape and private/no-store contract |
| `backend/src/test/java/com/emie/crm/service/BusinessServiceTest.java` | Equal balance node remains unchanged, genuine balances audited; legacy full-state 409 and all monetary/tax/receipt guards |

## 11. Reusable Implementation Context

```json
{
  "implementation_context": {
    "task_summary": "Compact main order editor with local semantic CAS, durable idempotent commands, explicit safe three-way recovery, legacy compatibility and narrow future balance-audit fix",
    "acceptance_criteria": [
      "All main modal order forms including advance use compact context and order-only commands",
      "No full-state network operations on paged editor success/409/unknown critical path",
      "Local meaningful conflicts only; selected refs/current workflow locks preserved",
      "Durable actor/request ledger commits atomically before dispatch",
      "No change to legacy full-state revision contract or ERP/Feishu ordering",
      "Draft recovery stays in memory across the mounted editor only; no sensitive reload persistence"
    ],
    "evidence_provenance": {
      "schema_version": 2,
      "head_commit": "a0a7a14918d18f5e6c7ef45e5a6da564a1161ccc",
      "generated_plan_path": "docs/plans/2026-12-14-gitnexus-plan-compact-order-editor-workflow.md",
      "global_dirty_digest": {
        "algorithm": "sha256",
        "canonicalization": "gitnexus-evidence-provenance-v2 NUL-framed UTF-8 records",
        "value": "0a9c85780067d9afcd0764f307b60891e3cee927ee11eaeb5ec7826d10fd82cd"
      },
      "cited_path_manifest": [
        {
          "path": "AGENTS.md",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:568958430da63398abdf8e155cbc0d95dfa24434f052389b584096a05e295833",
          "index_digest": "sha256:568958430da63398abdf8e155cbc0d95dfa24434f052389b584096a05e295833",
          "worktree_digest": "sha256:568958430da63398abdf8e155cbc0d95dfa24434f052389b584096a05e295833",
          "untracked_digest": "absent"
        },
        {
          "path": "Dockerfile.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:f4e9d1e6cc0fd1d6c84c99e14ae0e763172eb3b2398b98a2f12b9e9a577202c5",
          "index_digest": "sha256:f4e9d1e6cc0fd1d6c84c99e14ae0e763172eb3b2398b98a2f12b9e9a577202c5",
          "worktree_digest": "sha256:f4e9d1e6cc0fd1d6c84c99e14ae0e763172eb3b2398b98a2f12b9e9a577202c5",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/main/java/com/emie/crm/service/BusinessService.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:7d9dea38b6bf6ab5844e43c4338c718f7ef095c451bf374af4e617479a1ca6e7",
          "index_digest": "sha256:7d9dea38b6bf6ab5844e43c4338c718f7ef095c451bf374af4e617479a1ca6e7",
          "worktree_digest": "sha256:7d9dea38b6bf6ab5844e43c4338c718f7ef095c451bf374af4e617479a1ca6e7",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/main/java/com/emie/crm/service/FeishuSalesApprovalService.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:613d2445a803966f7c28b3c736dffc7c3a61dea065a2e03b86ec986170b0770c",
          "index_digest": "sha256:613d2445a803966f7c28b3c736dffc7c3a61dea065a2e03b86ec986170b0770c",
          "worktree_digest": "sha256:613d2445a803966f7c28b3c736dffc7c3a61dea065a2e03b86ec986170b0770c",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/main/java/com/emie/crm/service/JushuitanService.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:598ea69f94f34f3191591fba7cbadf57f8ed57d45ddc6007bc6dba38cc109654",
          "index_digest": "sha256:598ea69f94f34f3191591fba7cbadf57f8ed57d45ddc6007bc6dba38cc109654",
          "worktree_digest": "sha256:598ea69f94f34f3191591fba7cbadf57f8ed57d45ddc6007bc6dba38cc109654",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/main/java/com/emie/crm/service/OrderNumberService.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:d0b68d8ce7b9983be181c56ac1dba8a2152776d37736ecc72e85bf95d799a3da",
          "index_digest": "sha256:d0b68d8ce7b9983be181c56ac1dba8a2152776d37736ecc72e85bf95d799a3da",
          "worktree_digest": "sha256:d0b68d8ce7b9983be181c56ac1dba8a2152776d37736ecc72e85bf95d799a3da",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/main/java/com/emie/crm/service/TaxOrderAccess.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:4ef68c7fbc76b8592566594416aa604b0766374543d1f608f26441f345440f31",
          "index_digest": "sha256:4ef68c7fbc76b8592566594416aa604b0766374543d1f608f26441f345440f31",
          "worktree_digest": "sha256:4ef68c7fbc76b8592566594416aa604b0766374543d1f608f26441f345440f31",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/main/resources/schema.sql",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:3ad1e1dc118a53e44b86e0c30d18eb6fbc3be73052f4ad49abe63ecd1a0b6632",
          "index_digest": "sha256:3ad1e1dc118a53e44b86e0c30d18eb6fbc3be73052f4ad49abe63ecd1a0b6632",
          "worktree_digest": "sha256:3ad1e1dc118a53e44b86e0c30d18eb6fbc3be73052f4ad49abe63ecd1a0b6632",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/test/java/com/emie/crm/service/BusinessServiceTest.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:3abbd26631e0dfda3532b3043281a94a306324c4fb256204caa3254de460fbd3",
          "index_digest": "sha256:3abbd26631e0dfda3532b3043281a94a306324c4fb256204caa3254de460fbd3",
          "worktree_digest": "sha256:3abbd26631e0dfda3532b3043281a94a306324c4fb256204caa3254de460fbd3",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/test/java/com/emie/crm/service/FeishuSalesApprovalDatabaseTest.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:db01a9a3a7fdd52f5850f9ef2ba3631bc78135c7a79bff54f89eedff2f858a88",
          "index_digest": "sha256:db01a9a3a7fdd52f5850f9ef2ba3631bc78135c7a79bff54f89eedff2f858a88",
          "worktree_digest": "sha256:db01a9a3a7fdd52f5850f9ef2ba3631bc78135c7a79bff54f89eedff2f858a88",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/test/java/com/emie/crm/service/FeishuSalesApprovalServiceTest.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:81a500d1d30d22dfe3dd580703c60b77ad68056b908747bd759530112fb6aab9",
          "index_digest": "sha256:81a500d1d30d22dfe3dd580703c60b77ad68056b908747bd759530112fb6aab9",
          "worktree_digest": "sha256:81a500d1d30d22dfe3dd580703c60b77ad68056b908747bd759530112fb6aab9",
          "untracked_digest": "absent"
        },
        {
          "path": "backend/src/test/java/com/emie/crm/service/PrepaymentPaymentDetailsDatabaseTest.java",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:2c666fa179449462328ed086c07fbf0f009c25b2621a33663e3810e35b66155a",
          "index_digest": "sha256:2c666fa179449462328ed086c07fbf0f009c25b2621a33663e3810e35b66155a",
          "worktree_digest": "sha256:2c666fa179449462328ed086c07fbf0f009c25b2621a33663e3810e35b66155a",
          "untracked_digest": "absent"
        },
        {
          "path": "compose.java-test.yaml",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:cd8ba241087dda784c3742876ba46fa406a4b7bef9c409a373182a9de2ba8ebf",
          "index_digest": "sha256:cd8ba241087dda784c3742876ba46fa406a4b7bef9c409a373182a9de2ba8ebf",
          "worktree_digest": "sha256:cd8ba241087dda784c3742876ba46fa406a4b7bef9c409a373182a9de2ba8ebf",
          "untracked_digest": "absent"
        },
        {
          "path": "package.json",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:d4247d8b92e8eaa372038d147e7ebe5a591cddfd29ed1c4d28c0e01ca32b8de8",
          "index_digest": "sha256:d4247d8b92e8eaa372038d147e7ebe5a591cddfd29ed1c4d28c0e01ca32b8de8",
          "worktree_digest": "sha256:d4247d8b92e8eaa372038d147e7ebe5a591cddfd29ed1c4d28c0e01ca32b8de8",
          "untracked_digest": "absent"
        },
        {
          "path": "src/FeishuOrderApproval.jsx",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:daae8d517a6ca908768532039791d43f933f673b7ce131aab5f463896a808245",
          "index_digest": "sha256:daae8d517a6ca908768532039791d43f933f673b7ce131aab5f463896a808245",
          "worktree_digest": "sha256:daae8d517a6ca908768532039791d43f933f673b7ce131aab5f463896a808245",
          "untracked_digest": "absent"
        },
        {
          "path": "src/businessDataStore.js",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:07bb06397a638f67d4f4b3bcfe4920ed8b72601275587726158b1ed4a5ab0808",
          "index_digest": "sha256:07bb06397a638f67d4f4b3bcfe4920ed8b72601275587726158b1ed4a5ab0808",
          "worktree_digest": "sha256:07bb06397a638f67d4f4b3bcfe4920ed8b72601275587726158b1ed4a5ab0808",
          "untracked_digest": "absent"
        },
        {
          "path": "src/businessFormSnapshot.js",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:b152ad22beda2a67efae08244034b846f8b7f1d42bd13e3e20fad7ad9ceec726",
          "index_digest": "sha256:b152ad22beda2a67efae08244034b846f8b7f1d42bd13e3e20fad7ad9ceec726",
          "worktree_digest": "sha256:b152ad22beda2a67efae08244034b846f8b7f1d42bd13e3e20fad7ad9ceec726",
          "untracked_digest": "absent"
        },
        {
          "path": "src/main.jsx",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:7bb68592e62ab17871f1943621a5d2a186506e2f50bf24099d89fa290246f6ab",
          "index_digest": "sha256:7bb68592e62ab17871f1943621a5d2a186506e2f50bf24099d89fa290246f6ab",
          "worktree_digest": "sha256:7bb68592e62ab17871f1943621a5d2a186506e2f50bf24099d89fa290246f6ab",
          "untracked_digest": "absent"
        },
        {
          "path": "src/useDatabase.js",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:73d70b6ca360f9ce430acbe4a34a01c64a9f5e3f8d47675572b846ddaf6f9920",
          "index_digest": "sha256:73d70b6ca360f9ce430acbe4a34a01c64a9f5e3f8d47675572b846ddaf6f9920",
          "worktree_digest": "sha256:73d70b6ca360f9ce430acbe4a34a01c64a9f5e3f8d47675572b846ddaf6f9920",
          "untracked_digest": "absent"
        },
        {
          "path": "tests/business-data-store.test.mjs",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:34c9581bbe6e9a358944114f017ccde000d09f29110b8ac374e98e4573a01805",
          "index_digest": "sha256:34c9581bbe6e9a358944114f017ccde000d09f29110b8ac374e98e4573a01805",
          "worktree_digest": "sha256:34c9581bbe6e9a358944114f017ccde000d09f29110b8ac374e98e4573a01805",
          "untracked_digest": "absent"
        },
        {
          "path": "tests/order-edit-ui.mjs",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:b06fdf2ed5ae4f07d7aca82e08d66c08fed60142f3d39cf6c02767964086c8b6",
          "index_digest": "sha256:b06fdf2ed5ae4f07d7aca82e08d66c08fed60142f3d39cf6c02767964086c8b6",
          "worktree_digest": "sha256:b06fdf2ed5ae4f07d7aca82e08d66c08fed60142f3d39cf6c02767964086c8b6",
          "untracked_digest": "absent"
        },
        {
          "path": "tests/workspace-data-ui.mjs",
          "object_kind": {
            "head": "regular",
            "index": "regular",
            "worktree": "regular",
            "untracked": "absent"
          },
          "state": "clean",
          "rename_from": null,
          "rename_to": null,
          "head_digest": "sha256:597fe2e74f3428dd9ec856889ff8c45093573b4e6da3680a98743be00ad5be73",
          "index_digest": "sha256:597fe2e74f3428dd9ec856889ff8c45093573b4e6da3680a98743be00ad5be73",
          "worktree_digest": "sha256:597fe2e74f3428dd9ec856889ff8c45093573b4e6da3680a98743be00ad5be73",
          "untracked_digest": "absent"
        }
      ]
    },
    "primary_symbols": [
      {
        "symbol": "BusinessService.save#5",
        "file": "backend/src/main/java/com/emie/crm/service/BusinessService.java",
        "lines": "580-888",
        "role": "All locked business invariants and state/receipt/audit persistence"
      },
      {
        "symbol": "FeishuSalesApprovalService.createAndSubmit",
        "file": "backend/src/main/java/com/emie/crm/service/FeishuSalesApprovalService.java",
        "lines": "165-232",
        "role": "Reuse-before-CAS, preparation, queue transaction and post-commit dispatch"
      },
      {
        "symbol": "BusinessApp",
        "file": "src/main.jsx",
        "lines": "131-623",
        "role": "Current full-state editor, frozen attempt and recovery; compact transport replacement"
      },
      {
        "symbol": "BusinessService.auditRecords",
        "file": "backend/src/main/java/com/emie/crm/service/BusinessService.java",
        "lines": "890-913",
        "role": "Future balance representation noise fix only"
      },
      {
        "symbol": "OrderNumberService.reserve",
        "file": "backend/src/main/java/com/emie/crm/service/OrderNumberService.java",
        "lines": "49-112",
        "role": "Keep reservation owner/request/day/idempotence semantics"
      }
    ],
    "related_symbols": [
      {
        "symbol": "BusinessService.applyApprovedReceipt",
        "relationship": "direct caller of save#5",
        "relevance": "Must retain verified receipt/ledger invariants and original own-lock behavior"
      },
      {
        "symbol": "BusinessService.save#4",
        "relationship": "direct caller of save#5",
        "relevance": "Legacy global revision check and API wrapper compatibility"
      },
      {
        "symbol": "FeishuSalesApprovalController.createAndSubmit",
        "relationship": "direct caller",
        "relevance": "Keep legacy full-state HTTP response/permissions"
      },
      {
        "symbol": "App",
        "relationship": "direct caller of BusinessApp",
        "relevance": "Account/permission remount and fullstore lifetime"
      },
      {
        "symbol": "TaxOrderAccess.visibleState/retainHiddenOrders",
        "relationship": "save and editor visibility boundary",
        "relevance": "Build server-side visible merge, preserve hidden authoritative rows and forbid forged tax fields"
      },
      {
        "symbol": "FeishuSalesApprovalService.newSubmission/dispatchQueued",
        "relationship": "transactional/side-effect core",
        "relevance": "ERP credit intent, native UUID/evidence and scheduler fallback remain existing semantics"
      },
      {
        "symbol": "JushuitanService.publicRecord",
        "relationship": "public projection helper",
        "relevance": "Read one target workflow view without loading the entire shipments list"
      },
      {
        "symbol": "useFeishuApprovals.request",
        "relationship": "legacy UI consumer",
        "relevance": "It refreshes full state when response has no state, so new compact path must not invoke this recovery branch"
      },
      {
        "symbol": "createBusinessDataStore/useDatabase",
        "relationship": "legacy snapshot coexistence",
        "relevance": "Marker rejection, stale epoch and next-form ensureFresh without compact revision injection"
      }
    ],
    "execution_path": [
      "GET editor-context returns authorized compact refs/current target, tokens map and single-target workflow metadata",
      "Freeze editable base + current draft + context reference tokens per editor lifecycle",
      "Reserve original number through existing allocator once, then freeze one compact command and request ID",
      "Preflight actor/visibility and matching ledger or prior approval reuse before new token conflicts",
      "Prepare external warehouse/template outside state-lock transaction if needed",
      "Final transaction: state FOR UPDATE → request-ledger FOR UPDATE → workflow rows in fixed order → local token checks → merge only permitted target fields into latest visible state → original BusinessService invariants → original approval/ERP/audit queue writes → compact ledger result",
      "After actual outermost commit dispatch existing queue; respond compact current target only",
      "409 keeps draft and requires explicit new context/three-way review; unknown checks original ledger and retries only frozen same body/ID",
      "Close first; refresh order list and mark fullstore stale; legacy advance may background-refresh complete data"
    ],
    "pdg_constraints": [
      {
        "description": "CLI impact(mode=pdg,line585) found two guard-dependent statements; unresolved indirection makes interprocedural bridge a lower bound",
        "affected_statements": [
          "backend/src/main/java/com/emie/crm/service/BusinessService.java:585",
          "backend/src/main/java/com/emie/crm/service/BusinessService.java:586"
        ],
        "implementation_consequence": "Legacy exact global guard stays; compact local checks run against the same locked state before passing its current revision to shared core"
      },
      {
        "description": "MCP controls/flows qualified-UID probes returned zero; explain returned zero with closure/property/implicit limitations; this is not safety proof",
        "affected_statements": [],
        "implementation_consequence": "Use source-verified transaction/dispatch ordering and independent-connection afterCommit tests as the authoritative guarantee"
      }
    ],
    "architectural_patterns": [
      {
        "pattern": "Full BusinessService invariants centralize state/receipt/legacy/ERP protection",
        "example_location": "backend/src/main/java/com/emie/crm/service/BusinessService.java:580",
        "usage_guidance": "Extract only a trusted locked-state seam, never reimplement financial validation in compact transport"
      },
      {
        "pattern": "Prepare outside transaction, durable queue inside, dispatch after commit",
        "example_location": "backend/src/main/java/com/emie/crm/service/FeishuSalesApprovalService.java:165",
        "usage_guidance": "Share queue core and register afterCommit at the true outer transaction; never outer-wrap old createAndSubmit"
      },
      {
        "pattern": "Frozen form ownership and generation guards",
        "example_location": "src/businessFormSnapshot.js:1",
        "usage_guidance": "Replace full base with compact base; preserve explicit conflict and unknown ownership"
      }
    ],
    "files_to_modify": [
      {
        "file": "backend/src/main/java/com/emie/crm/controller/OrderEditorController.java",
        "symbols": [
          "NEW: editorContext/editorDraft/editorSubmit/editorRequest"
        ],
        "intended_change": "New authenticated compact routes; strict envelopes; private/no-store; no full-state return"
      },
      {
        "file": "backend/src/main/java/com/emie/crm/service/OrderEditorService.java",
        "symbols": [
          "NEW: context, semanticTokens, command, requestLookup, canonicalHash"
        ],
        "intended_change": "One-order projection/CAS/merge, durable idempotency ledger and current compact recovery; selected refs only"
      },
      {
        "file": "backend/src/main/java/com/emie/crm/service/BusinessService.java",
        "symbols": [
          "save#5",
          "validState",
          "auditRecords",
          "NEW: saveEditorLocked"
        ],
        "intended_change": "Reuse every existing invariant against the provided locked current state; reject context markers; suppress only future numerically equal balance noise"
      },
      {
        "file": "backend/src/main/java/com/emie/crm/service/FeishuSalesApprovalService.java",
        "symbols": [
          "createAndSubmit",
          "newSubmission",
          "dispatchQueued",
          "NEW: shared prepare/queueLocked/single-public-record seams"
        ],
        "intended_change": "Share existing queue core without dispatching before editor ledger transaction commits; keep legacy response/UUID behavior"
      },
      {
        "file": "backend/src/main/java/com/emie/crm/service/JushuitanService.java",
        "symbols": [
          "publicRecord",
          "NEW: single-record public projection lookup"
        ],
        "intended_change": "Reuse current public projection for one target, avoiding list() for editor context"
      },
      {
        "file": "backend/src/main/resources/schema.sql",
        "symbols": [
          "NEW: order_editor_requests table"
        ],
        "intended_change": "Additive durable actor/request ledger, no backfill, no existing schema rewrites"
      },
      {
        "file": "src/main.jsx",
        "symbols": [
          "BusinessApp",
          "open",
          "saveAndSubmitOrder",
          "submit",
          "refreshVisibleData"
        ],
        "intended_change": "All modal order/advance actions use compact editor; preserve other legacy actions and scoped pagination"
      },
      {
        "file": "src/orderEditorModel.js",
        "symbols": [
          "NEW: compact context validation, command builder, three-way merge and immutable attempt model"
        ],
        "intended_change": "Pure safe merge semantics; no whole-state payload; arrays atomic; no server-field choice"
      },
      {
        "file": "src/businessDataStore.js",
        "symbols": [
          "createBusinessDataStore",
          "requireFullData",
          "NEW: markStale/ensureFresh epoch"
        ],
        "intended_change": "Do not accept editor/viewData or inject compact revision; old inflight read cannot confirm freshness after invalidation"
      },
      {
        "file": "src/useDatabase.js",
        "symbols": [
          "useDatabase"
        ],
        "intended_change": "Expose backward-compatible stale/freshness controls; retain existing tuple positions"
      },
      {
        "file": "tests/workspace-data-ui.mjs",
        "symbols": [
          "synthetic API fixture and editor scenarios"
        ],
        "intended_change": "No state GET/POST on paged order success/409/unknown critical paths; fresh context, paging and all legacy modules"
      },
      {
        "file": "tests/order-edit-ui.mjs",
        "symbols": [
          "draft/read-only/pending/approved/erp/credit-task/tax scenarios"
        ],
        "intended_change": "Keep stock overlay, locks, reference tokens, notes/attachments, unknown identity and conflict review valid"
      },
      {
        "file": "tests/business-data-store.test.mjs",
        "symbols": [
          "createBusinessDataStore tests"
        ],
        "intended_change": "Stale epoch/old inflight completion/next legacy ensureFresh and marker rejection"
      },
      {
        "file": "tests/order-editor-model.test.mjs",
        "symbols": [
          "NEW: semantic diff/three-way/unknown tests"
        ],
        "intended_change": "Per-field three-way rules, ordered arrays, selected refs and immutable retry"
      },
      {
        "file": "backend/src/test/java/com/emie/crm/service/OrderEditorDatabaseTest.java",
        "symbols": [
          "NEW: isolated real-MySQL compact command tests"
        ],
        "intended_change": "Single locking read, local CAS, atomic ledger/outboxes, concurrency, afterCommit and rollback"
      },
      {
        "file": "backend/src/test/java/com/emie/crm/service/OrderEditorServiceTest.java",
        "symbols": [
          "NEW: token/projection/validation tests"
        ],
        "intended_change": "Canonical numeric precision, token scopes, marker/whole-document rejection and visibility"
      },
      {
        "file": "backend/src/test/java/com/emie/crm/controller/OrderEditorControllerTest.java",
        "symbols": [
          "NEW: compact HTTP contract tests"
        ],
        "intended_change": "Auth, route binding, status/size/shape and private/no-store contract"
      },
      {
        "file": "backend/src/test/java/com/emie/crm/service/BusinessServiceTest.java",
        "symbols": [
          "existing business invariant/audit tests"
        ],
        "intended_change": "Equal balance node remains unchanged, genuine balances audited; legacy full-state 409 and all monetary/tax/receipt guards"
      }
    ],
    "tests": [
      {
        "file": "backend/src/test/java/com/emie/crm/service/OrderEditorDatabaseTest.java",
        "scenarios": [
          "unrelated order/customer/selected stock/syncedAt/balance change → old local tokens → success while every unrelated node is preserved",
          "target order or selected name/contact/phone/SKU/enabled/unit/price change → command →409 and zero state/ledger/queue/ERP/audit additions",
          "same actor/request same semantic command concurrently or with expired etags after commit → exactly one revision/number consumption/approval UUID/ERP intent; different order/op/body →409",
          "independent connection observes state+ledger+Feishu queue+ERP intent committed before external create; insert/audit/queue failure rolls everything back and sends nothing",
          "successful draft/submit command: exactly one full state FOR UPDATE read; no large state serialization; actors/hidden tax/legacy/receipt/approved/ERP locks and six-decimal money preserved",
          "existing pending/failed editable order explicitly save draft follows prior transition rules; approved/ERP-bound notes save preserves latest protected status/paid/source/created",
          "fresh/existing schema repeat migration retains all tables/data and creates only intended ledger"
        ]
      },
      {
        "file": "backend/src/test/java/com/emie/crm/service/OrderEditorServiceTest.java",
        "scenarios": [
          "context has one projected target/no orders history, independent etag maps, target public workflow flags and retained disabled historical selected products",
          "JSON numeric 1 vs1.0 are equivalent; valid schema money representations canonicalize without treating ID/SKU 001 as1; malformed money retains rejection",
          "selected product stock/poll time/cost/image and customer balance do not invalidate tokens; relevant reference/lock changes do",
          "compact envelopes and target order reject unknown whole-document fields; marker presence, even false, rejected by legacy save; zero writes",
          "different account/request/hidden tax target cannot recover another ledger result; found:false never authorizes a new attempt"
        ]
      },
      {
        "file": "backend/src/test/java/com/emie/crm/service/BusinessServiceTest.java",
        "scenarios": [
          "all numerically equal balances preserve old nodes and create no fake CUSTOMER_CHANGE; real balance or other customer-field change still audited",
          "legacy full-state stale revision remains409; receipt allocation/credit/attachments/legacy/tax/number guards unchanged"
        ]
      },
      {
        "file": "backend/src/test/java/com/emie/crm/service/FeishuSalesApprovalDatabaseTest.java",
        "scenarios": [
          "retain existing orderAndQueueCommitBeforeAnyExternalCreate, concurrentIdenticalSubmissionsSaveAndDispatchExactlyOnce, formalSubmissionRollsBackBothIndependentTasksWhenItsAuditFails and lostCreateResponseRemainsLockedAndRecoversByOriginalUuid",
          "retain tax, prepayment evidence/unknown UUID, independent credit intent and configured-template behavior through shared helper extraction"
        ]
      },
      {
        "file": "tests/order-editor-model.test.mjs",
        "scenarios": [
          "base/local/latest distinct leaf edits → merge; both change same leaf differently → user choice required; arrays items/attachments atomic with duplicate product rows/order preserved",
          "reference changes explicitly reviewed; deleted/disabled refs require valid reselection, no hidden token promotion",
          "network loss/5xx/timeout → frozen body/ID/order number in same mounted editor; lookup false keeps unknown and only original retry; no reload storage"
        ]
      },
      {
        "file": "tests/workspace-data-ui.mjs",
        "scenarios": [
          "1989 customers/3315 products/3826+ history fixture → context only, no full state/history/shipments collection on new/edit",
          "paged order draft/submit success, known409, unknown and lookup/retry → no GET state or POST state; one small target body and compact response",
          "explicit latest reload/three-way review keeps note/quantity/attachments/reserved ID; no automatic resubmit/revision upgrade",
          "advance success closes before allowed background full refresh; markStale and next legacy form ensureFresh; stale pre-command inflight full read cannot mark fresh",
          "account/permission/unmount/late response/StrictMode lifecycle and persisted 20/50/100 pagination remain correct"
        ]
      },
      {
        "file": "tests/order-edit-ui.mjs",
        "scenarios": [
          "warehouse overlay cannot replace reference etag map; new/edit/notes/draft/submit config branches maintain locks",
          "sales/pickup/prepayment and allowed tax main modal forms keep old features; specialized settlement creation/receipt/revision APIs remain legacy"
        ]
      },
      {
        "file": "tests/business-data-store.test.mjs",
        "scenarios": [
          "marker false/true cannot become complete data; markStale uses invalidation epoch, cannot be cleared by old inflight response; compact revision never enters db.revision; next legacy ensureFresh fails closed"
        ]
      }
    ],
    "verification_commands": [
      "npm run build",
      "node --test tests/*-model.test.mjs tests/business-data-store.test.mjs tests/business-state-sync.test.mjs tests/auth-api.test.mjs",
      "mvn -B -f backend/pom.xml test (Java21/Maven toolchain from Dockerfile.java; new opt-in DB tests require a dedicated disposable fixture)",
      "PLAYWRIGHT_MODULE=<installed module> UI_BROWSER_EXECUTABLE=<installed browser> node tests/workspace-data-ui.mjs",
      "PLAYWRIGHT_MODULE=<installed module> UI_BROWSER_EXECUTABLE=<installed browser> node tests/order-edit-ui.mjs",
      "npm run check (existing Java-test service only; coordinate isolated schema before executing)",
      "After implementation passes in the user root: docker compose up -d --build crm, then verify http://127.0.0.1:8088/api/status and homepage asset hashes; preserve DB/volumes"
    ],
    "risks": [
      "CRITICAL shared save/submit fanout: preserve both direct save callers and legacy controller plus52 direct tests across3 files",
      "Untrusted base/tokens/markers must never authorize whole-document replay or hidden-field overwrite",
      "Dispatch before ledger commit permits external effects without durable idempotence",
      "Excluding metadata from etag requires preserving latest server-only values during merge",
      "Same-ID replay must check actor/order/op/hash/current visibility before returning accepted result",
      "Fullstore old inflight completion can falsely restore freshness unless invalidation is versioned",
      "Related reference change and unkeyed ordered arrays require explicit human review, not automatic merge",
      "Network performance success does not imply internal full-document validation is free"
    ],
    "assumptions": [
      "Use only a dedicated disposable MySQL fixture with fake credentials/no existing volume for DDL/concurrency tests; verify DATABASE() and explicit fixture opt-in before tests",
      "Existing Java21/Maven and installed Playwright/browser paths are available to implementation agents; use checked repo toolchain and fixture wrappers",
      "Plan targets exact a0a7a14 and current runner metadata; re-snapshot if business source changes before work starts"
    ],
    "open_questions": [
      "No remaining user/API/scope decision blocks implementation; exact helper/component names are owned implementation details, constrained by this contract"
    ],
    "avoid": [
      "Do not repeat full repository discovery",
      "Do not write business source/tests before root adopts this plan",
      "Do not add full state/history orders to compact context/body/result/recovery",
      "Do not merely replace an old client revision or merge old whole-state data",
      "Do not change ERP/Feishu intent/UUID/UNKNOWN/receipt semantics or dispatch before actual commit",
      "Do not persist sensitive drafts in sessionStorage/localStorage or add cross-reload recovery in this iteration",
      "Do not suppress real audit differences or rewrite historical audits",
      "Do not change unrelated pagination/customer/product/payment/settlement/revision APIs or production configuration"
    ]
  }
}
```

## 12. Assumptions and Open Questions

- [assumed] Implementers have the verified Java21/Maven toolchain and installed Playwright/browser module paths. Check these prerequisite paths before execution; no package/network upgrade is part of this plan.
- [assumed] Real MySQL/concurrency tests use a dedicated disposable fixture with explicit database-name guard, fake-only credentials and no existing volumes. Parent owns fixture coordination; never substitute the application DB.
- [graph] Qualified-UID controls/flows returned no edges and taint cannot model closures/fields/implicit flows; the source boundary and independent-connection tests remain mandatory. Existing graph has incomplete_reasons=[] but save impact is a lower bound, not a complete proof.
- [inferred] No user/API/scope decision remains blocking. Exact helper/component names and optional conflict error details can be chosen by the owning lane while retaining the published envelope and explicit-review semantics.
- [inferred] Explicitly deferred: cross-reload draft persistence, global/per-record schema replacement of state, unrelated catalog/inventory/number-allocation refactors, audit backfill/deletion, new permissions, pagination redesign, production deployment/cleanup and any new ERP/Feishu trigger.

## 13. Definition of Done

- [inferred] New/edit/draft/notes/formal submit for all main order modals and advance use only compact editor data; no historical orders in wire payloads. Ordinary paged editor success/409/unknown never GET/POST full state.
- [inferred] Unrelated/volatile changes no longer reject this order; meaningful target/selected-reference/lock changes409 without any ledger/outbox/business mutation. Explicit latest load/three-way review preserves drafts and never blindly upgrades old whole-state revision.
- [inferred] One actor/request applies at most once, original identity survives uncertain responses, `found:false` cannot spawn duplicates, current authorized replay cannot roll UI backward; state/ledger/approval/ERP/audit commit together before native dispatch.
- [inferred] Legacy full-state409, protected financial/legacy/tax/receipt/ERP behavior, actual draft/notes transitions and all old response shapes remain green. Fullstore marker/epoch/ensureFresh invariants and unchanged pagination are proven.
- [inferred] Equivalent balance representations cause no new false audit; real monetary/other-field changes still audit, historical records untouched.
- [inferred] Isolated real-DB and synthetic browser tests actually run; same-network before/after sizes and timings demonstrate removal of the28.8s whole-upload mechanism. Root completes local compose/status/static acceptance with DB/volumes retained. Production remains a separate authorization.
