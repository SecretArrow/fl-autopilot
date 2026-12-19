package com.secretarrow.flap.engine.prompt

/**
 * The PromptForge 2.0 corpus: a six-layer generative grammar (plus a
 * per-domain vocabulary bank) out of which every prompt is assembled.
 * Every layer holds REAL technical content — the forged prompts are sent to
 * miners that run genuine inference, so token counts and the voucher's G_n
 * term depend on the text being substantive, never filler.
 *
 * ## Combinatorics (the "millions of combinations" guarantee)
 *
 * One prompt picks exactly one option from every layer, plus an ordered pair
 * of distinct vocabulary terms woven into the task instruction:
 *
 *  - Layer A — domains: **32** options
 *  - Layer B — task instructions: **14** options
 *  - Layer C — constraints/formats: **16** options
 *  - Layer D — personas/angles: **10** options
 *  - Layer E — topic modifiers: **20** options
 *  - Layer F — skeleton fragments (openers + closers): **24** options
 *  - Vocabulary — an ordered pair of distinct terms from the chosen domain's
 *    bank (8–15 real terms per domain, so at least 8 × 7 = **56** ordered
 *    pairs even for the smallest bank)
 *
 * Structural space =
 * `32 × 14 × 16 × 10 × 20 × 24 × 56 = 1,926,758,400 ≈ 1.9 × 10^9`
 * distinct structural prompts — nineteen times the required 10^8 and three
 * orders of magnitude beyond 10^6. On top of that, every prompt ends with a
 * unique nonce line (`fp-<base36>-<8 chars>`, ~41 bits of entropy) so even
 * two identical structural draws never produce identical text. See
 * [estimatedCombinationSpace] which computes the product from the real layer
 * sizes (never a hardcoded constant).
 */
internal object PromptCorpus {
    /** One Layer A domain with its bank of real technical vocabulary. */
    data class Domain(
        val name: String,
        val vocabulary: List<String>,
    )

    /** Layer A — 32 deep technical domains. */
    val domains: List<Domain> =
        listOf(
            Domain(
                "distributed systems",
                listOf(
                    "quorum size",
                    "leader election",
                    "network partitions",
                    "vector clocks",
                    "idempotency keys",
                    "backpressure propagation",
                    "exactly-once delivery",
                    "two-phase commit",
                    "gossip fanout",
                    "lease expiry",
                    "write-ahead logs",
                    "read repair",
                ),
            ),
            Domain(
                "zero-knowledge proofs",
                listOf(
                    "polynomial commitments",
                    "Fiat-Shamir transcripts",
                    "trusted setups",
                    "lookup arguments",
                    "witness generation",
                    "proving time",
                    "verification cost",
                    "recursive composition",
                    "sumcheck protocols",
                    "R1CS constraint systems",
                    "range proofs",
                    "folding schemes",
                ),
            ),
            Domain(
                "Substrate runtime internals",
                listOf(
                    "FRAME pallets",
                    "runtime upgrades",
                    "storage roots",
                    "extrinsic dispatch",
                    "weight metering",
                    "Babe slot production",
                    "GRANDPA finality gadgets",
                    "state trie pruning",
                    "on-chain governance",
                    "migration hooks",
                    "benchmark-derived weights",
                    "poison blocks",
                ),
            ),
            Domain(
                "sr25519 versus ed25519 signature schemes",
                listOf(
                    "Schnorr signatures",
                    "Ristretto255 group encoding",
                    "batch verification",
                    "key derivation functions",
                    "nonce generation",
                    "Merlin transcripts",
                    "mini secret keys",
                    "signature malleability",
                    "hardened derivation paths",
                    "cross-group attacks",
                ),
            ),
            Domain(
                "maximal extractable value",
                listOf(
                    "sandwich attacks",
                    "arbitrage bundles",
                    "priority gas auctions",
                    "commit-reveal schemes",
                    "order flow auctions",
                    "private mempools",
                    "time-bandit reorgs",
                    "frontrunning",
                    "searcher bots",
                    "block builders",
                    "proposer-builder separation",
                    "slippage tolerance",
                ),
            ),
            Domain(
                "DAG consensus",
                listOf(
                    "blockDAG structures",
                    "GHOST fork choice",
                    "topological ordering",
                    "anticone sets",
                    "orphan rates",
                    "delayed finality",
                    "parallel block production",
                    "Nakamoto consensus",
                    "block ordering rules",
                    "confirmation depth",
                ),
            ),
            Domain(
                "conflict-free replicated data types",
                listOf(
                    "last-writer registers",
                    "observed-remove sets",
                    "tombstones",
                    "operation-based replication",
                    "state-based replication",
                    "merge semantics",
                    "causal stability",
                    "eventual consistency",
                    "replicated growable arrays",
                    "sequence CRDTs",
                ),
            ),
            Domain(
                "formal verification",
                listOf(
                    "TLA+ specifications",
                    "model checking",
                    "inductive invariants",
                    "refinement mappings",
                    "SMT solvers",
                    "bounded model checking",
                    "liveness properties",
                    "safety properties",
                    "state-space explosion",
                    "property-based testing",
                    "proof assistants",
                ),
            ),
            Domain(
                "eBPF in the Linux kernel",
                listOf(
                    "the verifier",
                    "JIT compilation",
                    "map types",
                    "tail calls",
                    "BPF-to-BPF calls",
                    "helper functions",
                    "ring buffers",
                    "kprobes",
                    "XDP programs",
                    "cgroup hooks",
                    "instruction budgets",
                    "program pins",
                ),
            ),
            Domain(
                "WebAssembly as a runtime target",
                listOf(
                    "linear memory",
                    "gas metering",
                    "WASI host functions",
                    "component models",
                    "canonical ABIs",
                    "traps",
                    "bulk memory operations",
                    "SIMD instructions",
                    "module validation",
                    "host imports",
                    "stack machines",
                ),
            ),
            Domain(
                "capability-based security",
                listOf(
                    "object capabilities",
                    "attenuation",
                    "delegation chains",
                    "reference monitors",
                    "confused deputies",
                    "capability amplification",
                    "sealer-unsealer pairs",
                    "macaroons with caveats",
                    "bearer tokens",
                    "petname systems",
                ),
            ),
            Domain(
                "plasma chains",
                listOf(
                    "exit games",
                    "challenge periods",
                    "fraud proofs",
                    "operator commitments",
                    "mass exits",
                    "MoreVP exits",
                    "watchtowers",
                    "UTXO commitments",
                    "data availability",
                    "inclusion proofs",
                    "bonded exits",
                ),
            ),
            Domain(
                "state channels",
                listOf(
                    "on-chain adjudicators",
                    "dispute windows",
                    "counterfactual instantiation",
                    "multisig holdings",
                    "channel factories",
                    "virtual channels",
                    "netting",
                    "nonce monotonicity",
                    "timelocks",
                    "punishment transactions",
                    "revocation keys",
                ),
            ),
            Domain(
                "tokenomics design",
                listOf(
                    "emission schedules",
                    "staking rewards",
                    "bonding curves",
                    "vesting escrow",
                    "inflation rates",
                    "sell pressure",
                    "treasury policy",
                    "token velocity",
                    "unlock cliffs",
                    "governance weight",
                    "fee burns",
                    "reflexive loops",
                ),
            ),
            Domain(
                "peer-to-peer networking",
                listOf(
                    "gossipsub topics",
                    "peer scoring",
                    "kademlia routing tables",
                    "peer discovery",
                    "connection pruning",
                    "stream multiplexing",
                    "identify protocols",
                    "keepalive pings",
                    "peerstores",
                    "dial backoff",
                    "advertised addresses",
                ),
            ),
            Domain(
                "QUIC transport",
                listOf(
                    "0-RTT session resumption",
                    "connection migration",
                    "stream multiplexing",
                    "flow-control credits",
                    "loss detection",
                    "pacing",
                    "TLS 1.3 handshakes",
                    "connection IDs",
                    "head-of-line blocking",
                    "UDP segmentation offload",
                ),
            ),
            Domain(
                "erasure coding",
                listOf(
                    "Reed-Solomon coding",
                    "coding rates",
                    "data shards",
                    "parity shards",
                    "reconstruction thresholds",
                    "polynomial commitments",
                    "blob dispersal",
                    "random sampling",
                    "custody rules",
                    "stretch factors",
                ),
            ),
            Domain(
                "vector databases",
                listOf(
                    "HNSW graphs",
                    "inverted file indexes",
                    "cosine distance",
                    "recall at k",
                    "approximate nearest-neighbor search",
                    "product quantization",
                    "sharding strategies",
                    "hybrid search",
                    "reranking pipelines",
                    "embedding dimensionality",
                    "filterable indexes",
                ),
            ),
            Domain(
                "INT8 and FP8 quantization",
                listOf(
                    "per-channel scales",
                    "zero points",
                    "outlier channels",
                    "calibration sets",
                    "post-training quantization",
                    "activation-aware weighting",
                    "smooth quantization",
                    "mixed precision",
                    "dequantization kernels",
                    "clipping ranges",
                    "weight-only versus full quantization",
                ),
            ),
            Domain(
                "LoRA fine-tuning",
                listOf(
                    "low-rank adapters",
                    "rank hyperparameters",
                    "target modules",
                    "merged weights",
                    "adapter dropout",
                    "4-bit base weights",
                    "gradient checkpointing",
                    "catastrophic forgetting",
                    "adapter composition",
                    "warmup schedules",
                    "task vectors",
                ),
            ),
            Domain(
                "mixture-of-experts models",
                listOf(
                    "router networks",
                    "top-k gating",
                    "expert capacity",
                    "load-balancing losses",
                    "expert parallelism",
                    "token dropping",
                    "sparse activation",
                    "shared experts",
                    "routing collapse",
                    "auxiliary losses",
                ),
            ),
            Domain(
                "attention variants such as GQA and MLA",
                listOf(
                    "grouped query attention",
                    "multi-head latent attention",
                    "KV-cache compression",
                    "linear attention",
                    "chunked attention",
                    "sliding windows",
                    "flash-attention tiling",
                    "rotary embeddings",
                    "shared key heads",
                    "decode-time memory",
                ),
            ),
            Domain(
                "scheduler theory",
                listOf(
                    "fair scheduling",
                    "virtual runtime",
                    "work stealing",
                    "priority inversion",
                    "deadline scheduling",
                    "starvation ageing",
                    "feedback queues",
                    "preemption granularity",
                    "tail latency",
                    "admission control",
                ),
            ),
            Domain(
                "queuing theory",
                listOf(
                    "Little's law",
                    "Poisson arrivals",
                    "service-time distributions",
                    "utilization ratios",
                    "queue depth",
                    "backpressure",
                    "burst absorption",
                    "open networks",
                    "load factors",
                    "waiting-time percentiles",
                ),
            ),
            Domain(
                "Byzantine fault tolerance",
                listOf(
                    "3f-plus-1 replica sets",
                    "view changes",
                    "three-phase commits",
                    "quorum certificates",
                    "safety versus liveness",
                    "equivocation",
                    "checkpointing",
                    "malicious leaders",
                    "byzantine generals",
                    "threshold signatures",
                ),
            ),
            Domain(
                "Paxos and Raft",
                listOf(
                    "leader election",
                    "log replication",
                    "term numbers",
                    "commit indexes",
                    "split votes",
                    "cluster membership changes",
                    "joint consensus",
                    "log compaction",
                    "read indexes",
                    "lease reads",
                    "pre-vote rounds",
                ),
            ),
            Domain(
                "distributed hash tables",
                listOf(
                    "consistent hashing",
                    "virtual nodes",
                    "rendezvous hashing",
                    "finger tables",
                    "bucket refreshes",
                    "iterative lookups",
                    "eclipse attacks",
                    "Sybil resistance",
                    "replication factors",
                    "keyspace partitions",
                ),
            ),
            Domain(
                "NAT traversal",
                listOf(
                    "hole punching",
                    "STUN bindings",
                    "TURN relays",
                    "ICE candidates",
                    "symmetric NATs",
                    "keepalive intervals",
                    "relayed fallbacks",
                    "UPnP mappings",
                    "port prediction",
                    "dual-stack sockets",
                ),
            ),
            Domain(
                "congestion control with BBR and CUBIC",
                listOf(
                    "bandwidth-delay products",
                    "RTT estimation",
                    "cubic window growth",
                    "bottleneck bandwidth probing",
                    "loss-based control",
                    "delay-based control",
                    "pacing rates",
                    "explicit congestion notification",
                    "bufferbloat",
                    "competing flows",
                    "slow start",
                ),
            ),
            Domain(
                "memory pooling",
                listOf(
                    "slab allocation",
                    "arena allocators",
                    "page caches",
                    "TLB locality",
                    "NUMA affinity",
                    "object reuse",
                    "fragmentation",
                    "size classes",
                    "thread-local caches",
                    "allocation hot paths",
                ),
            ),
            Domain(
                "zero-copy IO",
                listOf(
                    "sendfile calls",
                    "memory mapping",
                    "scatter-gather DMA",
                    "io_uring rings",
                    "kernel bypass",
                    "reference-counted buffers",
                    "page pinning",
                    "splice calls",
                    "buffer pools",
                    "direct memory",
                ),
            ),
            Domain(
                "distributed AI inference networks",
                listOf(
                    "speculative decoding",
                    "KV-cache paging",
                    "continuous batching",
                    "tensor parallelism",
                    "prefill versus decode",
                    "token streaming",
                    "escrow settlement",
                    "router failover",
                    "GPU utilization",
                    "model sharding",
                    "credit accounting",
                ),
            ),
        )

    /** Layer B — 14 task instructions; `{d}`/`{d2}` are domains, `{v1}`/`{v2}` vocabulary terms. */
    val taskInstructions: List<String> =
        listOf(
            "Write a precise technical explanation of {d} that treats {v1} and {v2} as the load-bearing ideas",
            "Compare {d} against {d2} and decide which one to bet on in production, with {v1} and {v2} as the deciding axes",
            "Design a production system around {d}, being concrete about interfaces, failure handling and how {v1} is enforced",
            "Debug a scenario where a {d} deployment silently degrades: the symptom is unstable {v1} and the logs only mention {v2}",
            "Optimize a workload built on {d} that is bottlenecked on {v1} while the budget for {v2} is frozen",
            "Write a one-page engineering spec for adopting {d} that covers {v1}, rollout staging and rollback triggers",
            "Analyze the trade-offs of {d} along correctness, cost and operational complexity, using {v1} and {v2} as evidence",
            "Teach {d} in numbered steps from first contact to working intuition, checking understanding with {v1} at each step",
            "Review a design doc that proposes {d} for a critical path and challenge its claims about {v1} and {v2}",
            "Propose improvements to an existing {d} implementation that struggles with {v1}, ranked by expected impact",
            "Estimate the time, space and human cost of running {d} at scale, grounding every number in {v1}",
            "Enumerate the pitfalls of {d} that only appear in production, pairing each with a detector built on {v2}",
            "Write a postmortem-style walkthrough of a realistic incident rooted in {d} where {v1} was the first signal",
            "Derive the behavior of {d} from first principles, showing where {v1} and {v2} fall out of the derivation",
        )

    /** Layer C — 16 output constraints and formats. */
    val constraints: List<String> =
        listOf(
            "Answer in exactly five numbered points.",
            "Present the core comparison as a table.",
            "Include one concrete numeric example with the arithmetic shown.",
            "Write for a senior engineer who has zero patience for fluff.",
            "Explain it for a competent beginner without dumbing it down.",
            "Stay under 300 words but make every sentence carry weight.",
            "Cover the failure modes, not just the happy path.",
            "Include a worked example with the math explicit.",
            "Give the derivation step by step with no skipped algebra.",
            "Include pseudocode for the critical path.",
            "Use real-world analogies, then map each analogy back to the mechanism.",
            "Cite specific systems that actually do this and say where they do it.",
            "Build the answer from first principles, defining every primitive you use.",
            "End with a checklist an operator could run tomorrow.",
            "Compare three concrete approaches and pick exactly one.",
            "State your assumptions up front and mark each conclusion with a confidence level.",
        )

    /** Layer D — 10 reviewer personas. */
    val personas: List<String> =
        listOf(
            "Answer as a pragmatic staff engineer who has shipped this twice and has the scars.",
            "Answer as a rigorous academic reviewer who demands a claim, evidence and a bound.",
            "Answer as an SRE who will be on call for this at 3am.",
            "Answer as a security auditor hunting for the weakest assumption.",
            "Answer as a performance engineer who profiles before believing anything.",
            "Answer as a protocol economist tracing who pays and who defects.",
            "Answer as a systems researcher who cares about the model, not the product.",
            "Answer as a sharp new hire asking the questions the veterans forgot.",
            "Answer as a tech lead planning a two-quarter migration with zero downtime allowance.",
            "Answer as a chaos engineer who wants to know exactly how this breaks.",
        )

    /** Layer E — 20 topic modifiers that re-frame the whole task. */
    val modifiers: List<String> =
        listOf(
            "in the context of optimistic rollups",
            "for a mobile client on a flaky network",
            "under adversarial conditions with rational attackers",
            "at planetary scale with millions of endpoints",
            "with strict p99 latency budgets under 50 milliseconds",
            "under partial failure where a third of the nodes vanish",
            "with untrusted hardware in the execution path",
            "for offline-first apps that sync later",
            "at one million transactions per second sustained",
            "with minimal memory, on the order of tens of megabytes",
            "during a post-quantum migration",
            "with regulatory constraints and mandatory audit trails",
            "in a heterogeneous fleet from old phones to H100 GPUs",
            "under heavy churn where endpoints join and leave hourly",
            "with ephemeral nodes that live for minutes",
            "with bounded bandwidth of tens of kilobits per second",
            "in a permissioned setting with known identities",
            "across chains with different finality guarantees",
            "with formal SLAs that cost money when missed",
            "with hard cost ceilings per request",
        )

    /** Layer F — 24 skeleton fragments (12 openers + 12 closers); one is drawn per prompt. */
    val skeletonFragments: List<String> =
        listOf(
            "Start by defining the problem precisely.",
            "First list your assumptions.",
            "Open with the one-sentence answer.",
            "Begin with the smallest correct example.",
            "Lead with the mechanism, not the history.",
            "State the claim, then defend it.",
            "Frame the cost model first.",
            "Draw the system boundary before anything else.",
            "Start from the constraint that binds hardest.",
            "Open with the failure you are trying to prevent.",
            "Set the baseline before proposing anything new.",
            "Begin with the invariant that must hold.",
            "End with the single most important takeaway.",
            "Separate what is proven from what is conjecture.",
            "Close with what you would measure to know it worked.",
            "Finish by naming the boundary of validity.",
            "End with the two most common mistakes and their fixes.",
            "End with a falsifiable prediction.",
            "Close with the decision rule you would use.",
            "End with the residual risks you accept.",
            "End with what changes when the binding constraint doubles.",
            "Close with the monitoring that would catch the failure early.",
            "End with the simplest thing that could possibly work.",
            "End with how the invariant is tested in CI.",
        )

    /** Depth clauses appended (at most three) when a prompt is shorter than its target length. */
    val expanders: List<String> =
        listOf(
            "Where the literature disagrees, say so instead of averaging the answers.",
            "Prefer a number with a stated error bar over a vague qualifier.",
            "Name the versions and dates of anything you rely on.",
            "If a term is overloaded in the field, disambiguate it in one line.",
            "Give the rough order of magnitude before the precise figure.",
            "Flag any place where a popular but wrong belief changes the design.",
            "Distinguish what the spec guarantees from what implementations happen to do.",
            "Call out the second-order effects people usually miss.",
            "State clearly what is load-bearing and what is incidental.",
            "If the answer depends on scale, give both the small case and the large case.",
        )

    /** Closing deliverable lines for farm work orders (Layer F cousins, used in farm mode). */
    val deliverables: List<String> =
        listOf(
            "Deliverable: a decision memo with a named recommendation.",
            "Deliverable: a numbered action plan an engineer can start today.",
            "Deliverable: a short spec section with interfaces and failure handling.",
            "Deliverable: a table of options scored against the stated constraints.",
            "Deliverable: a review with blocking issues separated from nits.",
            "Deliverable: a worked example with the arithmetic visible.",
            "Deliverable: a checklist with measurable exit criteria.",
            "Deliverable: a risk register with likelihood, impact and mitigation.",
            "Deliverable: a step-by-step derivation with no skipped steps.",
            "Deliverable: a one-paragraph executive summary plus the technical detail.",
        )

    /** Turn focus directives for farm sessions (turns are zero-based). */
    val turnFocus: List<String> =
        listOf(
            "Turn 1 focus: restate the brief in your own words, verify the assumptions and flag anything underspecified.",
            "Turn 2 focus: go deeper on the work orders you flagged as risky in turn 1 and revise the numbers.",
            "Turn 3 focus: stress-test the weakest claim so far and propose the counter-design.",
            "Turn 4 focus: produce the consolidated final answer with corrections from all previous turns.",
        )

    /**
     * The structural combination space, computed from the real layer sizes:
     * `|A| × |B| × |C| × |D| × |E| × |F| × P(minVocab, 2)` where the final
     * factor is the number of ordered pairs of distinct vocabulary terms in
     * the smallest per-domain bank. Currently ≈ 1.9 × 10^9 (> 10^8 required).
     */
    fun estimatedCombinationSpace(): Long {
        val layerProduct =
            domains.size.toLong() *
                taskInstructions.size *
                constraints.size *
                personas.size *
                modifiers.size *
                skeletonFragments.size
        val minVocab = domains.minOf { it.vocabulary.size }
        return layerProduct * minVocab.toLong() * (minVocab - 1).toLong()
    }
}
