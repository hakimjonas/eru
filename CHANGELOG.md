# Changelog

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

### Added

- **`Eru.defect`** — a first-class defect path. A defect is a `Throwable` that bypasses `attempt`,
  `mapError`, and `recover`, runs `ensure`/`bracket` finalizers, and is rethrown at the run
  boundary; at an `Exit` boundary it is `Exit.Die`.

### Changed (breaking)

- **Failure versus defect** — a typed `Throwable` now stays in the error channel at every
  boundary. `Result.toExit` no longer converts a `Throwable` failure to `Exit.Die`; only a defect
  does. `race`, `zipPar`, `zipParAll`, `parSequence`, `parSequenceAll`, `parTraverse`, `foreachParN`,
  and `raceAll` deliver a defect as a defect. `fork` completes the child with `Exit.Die` and
  rethrows a fatal defect on the child thread after the scope unwinds.

### Changed

- **License** — moved from GPL-3.0-or-later to LGPL-3.0-or-later across the LICENSE file,
  build metadata, and documentation. LGPL keeps the copyleft protection of the source while
  permitting applications to link and use the libraries without license obligations on
  application code.

### Fixed

- **Race/timeout Throwable delivery** — a race participant's typed `Throwable` now fails the race
  through the error channel, so `attempt`, `mapError`, `recover`, and `ensure` observe it.
- **Promise defect completion** — `Promise.complete` with a defect completes the promise, wakes the
  waiters, and defects the caller; `await` defects and `poll` retains `Exit.Die`.
- **Fire-and-forget defects** — `At`/`After` rethrow a fatal on the timer thread and report a
  non-fatal defect to the JVM uncaught-exception handler.
- **`forkBatch` fatal defects** — a winning fatal is rethrown on the child thread, matching `fork`.
- **Fatal race participants** — a fatal error in a race participant now releases the race latch
  and is rethrown on the caller instead of hanging or letting the other participant or the timeout
  win. A fatal that arrives after the other participant has already won is not surfaced.

## [1.0.0-alpha] - 2026-08

Initial public release.

Eru is an effect system for Scala 3 built on Java Virtual Threads. Requires
Scala 3.8.4+ and Java 25+.

### Added

- `Eru[E, A]` effect type: GADT enum with union-typed error channels, stack-safe
  `flatMap`, construction-time fusion, and a fast-path interpreter
- Structured concurrency on Java Virtual Threads: `fork`, `forkDaemon`,
  `forkTracked`, `forkWithObserver`, scope-aware interruption and cleanup
- Concurrency primitives built from Eru's own abstractions: `Ref`, `Promise`,
  `Queue`, `Semaphore`, `Deferred`, `Hub`, `RefMap`, `KeyedSemaphore`,
  `CountDownLatch`, `CyclicBarrier`
- `Suspending[E, A]` effect type: operations that may block indefinitely cannot
  be run synchronously without `timeout` or `fork`, making the safe path the
  obvious path
- Time algebra: `Monotonic`, `Wall`, and `Logical` time capabilities,
  `MonotonicInstant`, `LogicalTestClock` for deterministic tests, and a
  non-blocking hashed timer wheel
- `EruObserver` event system: program, fiber, structured-concurrency, and
  tracing events; `unsafeRunSyncWith`, `forkWithObserver`
- `EruTrace`: spans, trace IDs, and context propagation across `fork` / `race` /
  `handleSuspend`
- Backend SPI: `ConcurrencyBackend` + `BackendProvider` with ServiceLoader
  discovery; the Virtual Thread backend is the default, with a sequential
  fallback backend for deterministic execution
- `RuntimeMetrics`: lock-free counters for effects, fibers, suspensions, and
  typed errors
- Retry and circuit-breaker support in `patterns.ErrorHandling`
- Deterministic test kit: `TestClock`, `LogicalTestClock`, `EruTest`,
  `IsolatedTestRunner` (`net.ghoula.eru.test`)
