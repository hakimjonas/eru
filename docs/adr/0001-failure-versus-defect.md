# ADR 0001: Failure versus defect

## Status

Accepted.

## Context

`Eru.effect` catches `NonFatal` exceptions and returns them as failures. The interpreter encodes
fiber results as `Exit`, where `Exit.Failure` carries a typed error and `Exit.Die` carries a
`Throwable`. The two representations met at execution boundaries: `executeWithFinalizers` converted
any `Exit.Failure(t: Throwable)` into `Exit.Die(t)`, and `Result.toExit` did the same for a
`Result.Failure(t: Throwable)`.

The conversion made a `Throwable` a typed failure inside a run and an untyped defect at a boundary.
`attempt` caught `Eru.effect(throw t)` in a direct run; inside `race` or `timeout`, the same effect
was re-raised with `Eru.effectTotal(throw t)`. The re-raise left the interpreter, bypassed
`attempt`, `mapError`, `recover`, and outer `ensure` finalizers, and surfaced as a thrown exception.
In eru-http a failed TLS handshake skipped connection cleanup.

The type already distinguished the cases. `Eru[E, A]` has a typed error channel `E`, which may
itself be `Throwable`. A defect has no error type.

## Decision

Keep two levels and make them explicit.

- A **failure** is a value in the typed error channel `E`, including when `E = Throwable`. It is
  observed by `attempt`, `mapError`, `recover`, and `recoverWith`, and is represented by
  `Result.Failure` and `Exit.Failure`.
- A **defect** is a `Throwable` outside the error channel. It is introduced by `Eru.defect(t)` or by
  a throwable that escapes an interpreter step. It is not represented in `Result`; at an `Exit`
  boundary it is `Exit.Die(t)`.

The interpreter gets a `Defect` node and an `ApplyDefect` state. The state walks the continuation
stack like `ApplyFailure` and skips the `flatMap` functions, so finalizers registered by `Ensure`
still run. `Attempt`, `MapError`, and `RecoverWith` propagate the defect without handling it.
`runFast` returns `Exit` and turns a throw from its supported steps into `Exit.Die` without falling
back to the slow path.

`executeWithFinalizers` returns the interpreter's `Exit` unchanged. `Result.toExit` maps
`Failure(error)` to `Exit.Failure(error)` for every error, including `Throwable`. The run boundary
drains finalizers, prefers the first finalizer defect, and rethrows the defect. `runExit` returns
`Exit.Failure` for typed errors and throws a defect.

`fork` completes the fiber with `Exit.Die` for a defect and rethrows a fatal defect on the child
thread after the structured scope unwinds.

## Consequences

- `Eru.effect(throw t).attempt` is `Result.Failure(t)`; `Eru.defect(t).attempt` throws.
- `ensure` and `bracket` run on defects. At a synchronous run boundary, a defect in a finalizer is
  surfaced and wins over the body's result.
- A typed `Throwable` crossing a fiber boundary is `Exit.Failure`; only a defect is `Exit.Die`.
- `race`, `timeout`, `zipPar`, `parSequence`, and `raceAll` deliver a defect as a defect.
- Defects are not composed. If the body and a finalizer both defect, the finalizer defect is
  surfaced and the body defect is not. If two fibers defect, the combinator surfaces one. A
  composed `Cause` would need its own ADR.
- A fatal defect is rethrown on the child thread by `fork`. A fatal that arrives after another
  participant has already won a race is not surfaced.

## Alternatives

- Keep the boundary conversion and special-case `race`. That leaves `runExit`, `zipPar`, and
  `parSequence` with the same delivery bug.
- Treat every `Throwable` as a defect. That makes `Eru.effect`'s documented `NonFatal` failure
  unobservable by `attempt`, contradicting the contract.
- Add a `Cause` tree now. This change constructs no two independent defects that both need
  reporting; one throwable plus the first-defect rule is sufficient and smaller.
