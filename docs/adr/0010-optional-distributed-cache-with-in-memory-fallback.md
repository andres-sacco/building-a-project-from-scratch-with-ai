# 0010 — The cache is distributed, optional and lives in decorators

- **Status:** Accepted — the scope of the hot-path fallback was narrowed by [0012](0012-circuit-breakers-and-failure-classification.md)
- **Date:** 2026-09-25
- **Source prompt:** [10 — Cache implementation](../prompts/10-cache-implementation.md)
- **Input:** [`docs/performance/cache-bottlenecks.md`](../performance/cache-bottlenecks.md) ([09](../prompts/09-cache-bottlenecks.md))
- **Guarded by:** `HexagonalArchitectureTest#cacheStaysInInfrastructure`, `CacheIT`, `RedisCacheStoreTest`, `InMemoryCacheStoreTest`
- **Shown in:** [C4 context and container diagrams](../architecture/c4.md)

> Written retroactively on 2026-09-25. The number reflects the order in which the
> decision was made, not the order in which the document was written.

## Context

There was already a precedent: `CachingAirportCatalog` decorated the catalog with a
`ConcurrentHashMap` with a configurable TTL. It worked, and it had a problem that only
shows up with more than one process: **each instance has its own**. With N instances
there are N cold caches, and every deployment and every *scale-out* triggers a stampede
against the catalog exactly when the system is most fragile.

The constraints at the time were tough and contradicted each other. The cache had to be
shared across instances, but the budget is the **free tier of a
managed Redis, with limited memory** —on the order of 30 MB—. And the cache could not
become a dependency: the application had to keep starting and the
suite running without Redis up, just as it already started without the catalog.

## Decision

**Redis as a distributed cache, turned on through configuration, behind
decorators over the outbound ports. Without Redis, the same code uses a
bounded in-memory store.**

1. **Decorator and not `@Cacheable`.** The decision is explicit in the dependency
   graph (`AdapterConfiguration`, `CacheConfiguration`), it is tested without
   starting Spring, and the port does not change its signature because there is a cache behind it. It is
   the same reason why security, resilience and observability
   do not come in through annotations either.
2. **One `CacheStore` per use, not a shared one.** There are three —city catalog,
   listing total, reservation version—. It is not for isolation (the keys are already
   prefixed) but for observability: with one store per use the metrics
   come out labeled and you can see that the catalog hits 99% while the
   listing total hits 40%. With a single store the two series add up
   and neither can be diagnosed.
3. **The switch is `reservations.cache.redis.enabled`.** When off, each use
   gets a bounded `InMemoryCacheStore`. When on, the same code shares the
   cache across instances without any decorator or use case noticing.
   If someone turns it on where Spring did not autoconfigure Redis, the
   problem is logged and it falls back: startup is not broken because of a cache.
4. **A Redis error degrades to the origin, never to the client.** A `get` that fails
   is a miss; a `put` that fails is a no-op.
5. **The domain and the application do not know it exists.** Its own ArchUnit rule
   (`cacheStaysInInfrastructure`).

**The hot-path fallback was narrowed later.** This ADR decided that there would be an
in-memory store behind the distributed one; [0012](0012-circuit-breakers-and-failure-classification.md)
limited which keys use it: city keys do, reservation version keys do not,
because they are actively invalidated and a per-instance copy does not receive that
invalidation.

### Discarded alternatives

| Alternative | Why it was discarded | What would put it back on the table |
|---|---|---|
| **Spring Cache's `@Cacheable`** | It is less code, but it puts the decision inside an annotation on the cached method: it is not visible in the wiring, it cannot be tested without a Spring context, and the `CacheManager` ends up being a single shared store, which is the opposite of point 2 | Nothing foreseeable |
| **Keeping the per-process local cache** | That is what existed. It does not survive a restart and it multiplies the load on the catalog by the number of instances, right during a deployment | Going back to a single instance |
| **Redis as a mandatory dependency** | It would break the rule that the project starts without external services, and it would turn a component whose only contribution is saving time into a point of failure | Nothing: a cache that can bring down the service is not a cache |
| **HTTP cache in a proxy or CDN in front of the API** | It would save more than any server-side cache, but the responses carry passenger data: storing them in a shared intermediary is exactly what `Cache-Control: private, no-store` forbids | Public endpoints without personal data, which do not exist today |
| **Caffeine as a second-level local cache for everything** | Better than a `ConcurrentHashMap`, and it does not solve the problem that motivated the change: it is still per process. The idea is used, narrowed, only where coherence allows it ([0012](0012-circuit-breakers-and-failure-classification.md)) | A shareable, immutable and hot piece of data showing up where the network hop to Redis is the bottleneck |

## Consequences

### Pros

- **A deployment or a *scale-out* is no longer a stampede against the catalog**:
  the new instance finds the cache already populated.
- **Changing where the cache lives means changing a bean.** The decorator was designed
  for that and it was proven: going from memory to Redis did not touch `RestCityCatalogClient`
  or any use case.
- **You can see whether it helps.** `reservations.cache.{gets,puts,evictions,errors,size}` come out
  labeled per cache, so "the cache works" is a number and not an impression.
- **Redis being down is not noticeable beyond latency**, and that is tested in
  `CacheIT` with a store that fails on purpose (`FailingCacheStore`).

### Cons, and accepted

- **One more infrastructure component**, with its own credential, TLS and failure
  mode — which is precisely what motivated putting a circuit on it
  ([0012](0012-circuit-breakers-and-failure-classification.md)).
- **Two behaviors to maintain.** With Redis and without Redis the system does not
  behave the same: the local cache is not shared and does not receive invalidations from
  other instances. The tests cover both paths, and that is twice the
  surface.
- **Memory is a budget, not a detail.** `max-entries: 50000` and the TTLs
  were not chosen out of habit: they are sized to fit in a free tier
  of ~30 MB, and growing the scope of the cache forces redoing that math.
- **The in-memory fallback can be left on where it does not belong.** Just
  like the catalog stub and the broker stub: the same risk and the same mitigation,
  a warning on every startup.
- **Three stores are three things to configure and three metric series.** It is
  paid in exchange for being able to diagnose each use separately.
