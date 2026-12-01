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
}
