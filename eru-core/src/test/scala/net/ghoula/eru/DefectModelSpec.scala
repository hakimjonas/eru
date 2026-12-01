package net.ghoula.eru

/** The two-level failure model: typed failures versus defects.
  *
  * A typed failure, including a `Throwable`, stays in the error channel and is observed by
  * `attempt`, `mapError`, and `recover`. A defect bypasses those combinators, runs finalizers, and
  * is rethrown at the run boundary.
  */
final class DefectModelSpec extends munit.FunSuite {

  private val boom = new RuntimeException("boom")

  test("Eru.defect is not captured by attempt") {
    val thrown = intercept[RuntimeException](Eru.defect[Int](boom).attempt.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
  }

  test("Eru.effect(throw) is a typed Failure under attempt") {
    val result = Eru.effect[Int](throw boom).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("effectTotal(throw) is a defect under attempt") {
    val thrown = intercept[RuntimeException](Eru.effectTotal[Int](throw boom).attempt.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
  }

  test("ensure runs its finalizer on a defect") {
    var finalized = false

    val thrown = intercept[RuntimeException] {
      Eru.defect[Int](boom).ensure(Eru.effectTotal { finalized = true }).unsafeRunSync()
    }

    assert(thrown eq boom, "expected the original throwable")
    assert(finalized, "ensure must run its finalizer")
  }

  test("bracket runs its release on a defect") {
    var released = false

    val thrown = intercept[RuntimeException] {
      Eru
        .succeed("resource")
        .bracket(_ => Eru.effectTotal { released = true })(_ => Eru.defect[Int](boom))
        .unsafeRunSync()
    }

    assert(thrown eq boom, "expected the original throwable")
    assert(released, "bracket must run its release")
  }

  test("a finalizer defect surfaces and wins over a typed failure") {
    val finalizerDefect = new IllegalStateException("finalizer")

    val thrown = intercept[IllegalStateException] {
      Eru.fail("typed").ensure(Eru.defect[Unit](finalizerDefect)).unsafeRunSync()
    }

    assert(thrown eq finalizerDefect, "the finalizer defect must win")
  }

  test("mapError and recover do not touch a defect") {
    var mapped = false
    var recovered = false

    val program = Eru
      .defect[Int](boom)
      .mapError { error =>
        mapped = true
        error
      }
      .recover { case _ =>
        recovered = true
        0
      }

    val thrown = intercept[RuntimeException](program.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
    assert(!mapped, "mapError must not run")
    assert(!recovered, "recover must not run")
  }

  test("Result.toExit keeps a Throwable failure as Exit.Failure") {
    val exit = Result.toExit(Result.Failure(boom))

    assertEquals(exit, Exit.Failure(boom))
  }

  test("unsafeRunSync rethrows a typed Throwable failure as-is") {
    val thrown = intercept[RuntimeException](Eru.effect[Int](throw boom).unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
  }

  test("a body defect is suppressed on the winning finalizer defect") {
    val body = new RuntimeException("body")
    val finalizer = new IllegalStateException("finalizer")

    val thrown = intercept[IllegalStateException] {
      Eru.defect[Int](body).ensure(Eru.defect[Unit](finalizer)).unsafeRunSync()
    }

    assert(thrown eq finalizer, "the finalizer defect must win")
    assert(thrown.getSuppressed.toList.contains(body), "the body defect must be suppressed")
  }

  test("a fatal body wins over a non-fatal finalizer defect") {
    val fatal = new TestFatal("fatal-body")
    val finalizer = new IllegalStateException("finalizer")

    val thrown: Option[TestFatal] =
      try {
        Eru.defect[Int](fatal).ensure(Eru.defect[Unit](finalizer)).unsafeRunSync()
        None
      } catch {
        case t: TestFatal => Some(t)
      }

    assert(thrown.contains(fatal), "the fatal must escape")
    assert(fatal.getSuppressed.toList.contains(finalizer), "the finalizer defect must be suppressed")
  }

  test("two fatal defects: the finalizer wins and the body is suppressed") {
    val body = new TestFatal("fatal-body")
    val finalizer = new TestFatal("fatal-finalizer")

    val thrown: Option[TestFatal] =
      try {
        Eru.defect[Int](body).ensure(Eru.defect[Unit](finalizer)).unsafeRunSync()
        None
      } catch {
        case t: TestFatal => Some(t)
      }

    assert(thrown.contains(finalizer), "the finalizer defect must win")
    assert(finalizer.getSuppressed.toList.contains(body), "the body fatal must be suppressed")
  }

  test("a typed Throwable failure is suppressed on a finalizer defect") {
    val body = new RuntimeException("typed-body")
    val finalizer = new IllegalStateException("finalizer")

    val thrown = intercept[IllegalStateException] {
      Eru.fail[Throwable](body).ensure(Eru.defect[Unit](finalizer)).unsafeRunSync()
    }

    assert(thrown eq finalizer, "the finalizer defect must win")
    assert(thrown.getSuppressed.toList.contains(body), "the typed Throwable must be suppressed")
  }

  test("sync interruption plus fatal finalizer: the fatal wins") {
    val finalizer = new TestFatal("fatal-finalizer")
    val program = Eru
      .interruptibleBlocking(throw new InterruptedException("stop"))
      .ensure(Eru.defect[Unit](finalizer))

    val caught: Option[TestFatal] =
      try {
        program.unsafeRunSync()
        None
      } catch {
        case t: TestFatal => Some(t)
      }

    assert(caught.contains(finalizer), "the fatal must escape the interruption")
    assert(
      finalizer.getSuppressed.exists {
        case _: InterruptedException => true
        case _ => false
      },
      "the interruption must be suppressed"
    )
  }

  test("two finalizer defects: the first in FILO order wins and the second is suppressed") {
    val inner = new IllegalStateException("inner")
    val outer = new IllegalArgumentException("outer")

    val thrown = intercept[IllegalArgumentException] {
      Eru
        .succeed(1)
        .ensure(Eru.defect[Unit](inner))
        .ensure(Eru.defect[Unit](outer))
        .unsafeRunSync()
    }

    assert(thrown eq outer, "the outer finalizer runs first and wins")
    assert(thrown.getSuppressed.toList.contains(inner), "the later finalizer defect must be suppressed")
  }

  test("flatMap does not run its function for a defect") {
    var ran = false

    val program = Eru.defect[Int](boom).flatMap { value =>
      ran = true
      Eru.succeed(value)
    }
    val thrown = intercept[RuntimeException](program.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
    assert(!ran, "flatMap must not run")
  }

  test("orElse does not recover a defect") {
    val thrown = intercept[RuntimeException](Eru.defect[Int](boom).orElse(Eru.succeed(1)).unsafeRunSync())

    assert(thrown eq boom, "orElse must not run")
  }

  test("tapError does not observe a defect") {
    var tapped = false

    val program = Eru.defect[Int](boom).tapError { _ =>
      tapped = true
      Eru.unit
    }
    val thrown = intercept[RuntimeException](program.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
    assert(!tapped, "tapError must not run")
  }

  test("fromExit(Die) creates a defect") {
    val thrown = intercept[RuntimeException](Eru.fromExit(Exit.Die(boom)).attempt.unsafeRunSync())

    assert(thrown eq boom, "fromExit must not convert Die into a typed failure")
  }

  test("a throwing map function on the fast path is a defect") {
    val thrown = intercept[RuntimeException](Eru.succeed(1).map(_ => throw boom).attempt.unsafeRunSync())

    assert(thrown eq boom, "a fast-path map throw must be a defect")
  }

  test("a fatal from effectTotal is a defect") {
    val fatal = new TestFatal("fatal")
    val thrown: Option[TestFatal] =
      try {
        Eru.effectTotal[Int](throw fatal).attempt.unsafeRunSync()
        None
      } catch {
        case t: TestFatal => Some(t)
      }

    assert(thrown.contains(fatal), "a fatal must not be caught by attempt")
  }

  test("typed mapError and recover still observe a Throwable failure") {
    val mapped = Eru.effect[Int](throw boom).mapError(_ => "x").attempt.unsafeRunSync()
    assertEquals(mapped, Result.Failure("x"))

    val recovered = Eru.effect[Int](throw boom).recover { case _ => 42 }.unsafeRunSync()
    assertEquals(recovered, 42)
  }

  test("a nested interruption from a map function stays an interruption") {
    val inner = Eru.interruptibleBlocking(throw new InterruptedException("inner"))
    val program = Eru.effect(1).map(_ => inner.unsafeRunSync())

    val caught: Option[InterruptedException] =
      try {
        program.unsafeRunSync()
        None
      } catch {
        case t: InterruptedException => Some(t)
      }

    assert(caught.isDefined, "the nested interruption must not become a defect")
  }

  test("sync interruption plus finalizer defect: interruption wins with the defect suppressed") {
    val finalizer = new IllegalStateException("finalizer")
    val program = Eru
      .interruptibleBlocking(throw new InterruptedException("stop"))
      .ensure(Eru.defect[Unit](finalizer))

    val caught: Option[InterruptedException] =
      try {
        program.unsafeRunSync()
        None
      } catch {
        case t: InterruptedException => Some(t)
      }

    assert(
      caught.exists(_.getSuppressed.toList.contains(finalizer)),
      "the finalizer defect must be suppressed on the interruption"
    )
  }

  test("a 100,000-step defect chain is stack safe") {
    var program: Eru[Throwable, Int] = Eru.defect[Int](boom)
    var index = 0
    while (index < 100_000) {
      val next = program
      program = Eru.effect(1).flatMap(_ => next)
      index += 1
    }

    val thrown = intercept[RuntimeException](program.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
  }

  test("a deep Compose/ComposeK defect walk is stack safe") {
    var program: Eru[Throwable, Int] = Eru.defect[Int](boom)
    var index = 0
    while (index < 20_000) {
      val next = program
      program = Eru.effect(1).flatMap(value => Eru.effect(value + 1).flatMap(_ => next))
      index += 1
    }

    val thrown = intercept[RuntimeException](program.unsafeRunSync())

    assert(thrown eq boom, "expected the original throwable")
  }

  private final class TestFatal(message: String) extends VirtualMachineError(message)
}
