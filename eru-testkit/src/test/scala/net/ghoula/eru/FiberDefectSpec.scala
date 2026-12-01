package net.ghoula.eru

import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean

import net.ghoula.eru.prelude.*
import net.ghoula.eru.test.EruTestSuite

/** Fiber and concurrent delivery of defects.
  *
  * A typed `Throwable` stays `Exit.Failure` at a fiber boundary; a defect becomes `Exit.Die`.
  * Concurrent combinators deliver a defect without letting `attempt` catch it, and finalizers still
  * run. A fatal defect is rethrown on the child thread after the scope unwinds.
  */
final class FiberDefectSpec extends EruTestSuite {

  private val boom = new RuntimeException("boom")

  private val slow: Eru[Nothing, Int] = Eru.interruptibleBlocking {
    Thread.sleep(300)
    2
  }

  private final class TestFatal(message: String) extends VirtualMachineError(message)

  private def assertDefect[A](program: Eru[?, A]): Unit = {
    val thrown = intercept[RuntimeException](program.attempt.unsafeRunSync())
    assert(thrown eq boom, "expected the original throwable")
  }

  test("fork.await surfaces a typed Throwable as Failure and a defect as Die") {
    val typedExit = Eru.effect[Int](throw boom).fork.flatMap(_.await).unsafeRunSync()
    assertEquals(typedExit, Exit.Failure(boom))

    val defectExit = Eru.defect[Int](boom).fork.flatMap(_.await).unsafeRunSync()
    assertEquals(defectExit, Exit.Die(boom))
  }

  test("runExit returns Failure for a typed Throwable and throws a defect") {
    val typedExit = Eru.effect[Int](throw boom).runExit()
    assertEquals(typedExit, Exit.Failure(boom))

    val thrown = intercept[RuntimeException](Eru.defect[Int](boom).runExit())
    assert(thrown eq boom, "expected the original throwable")
  }

  test("race delivers a defect uncatchably and runs outer ensure") {
    val flag = new AtomicBoolean(false)
    val program = Eru.defect[Int](boom).race(slow).ensure(Eru.effectTotal(flag.set(true)))

    assertDefect(program)
    assert(flag.get(), "outer ensure must run")
  }

  test("timeout delivers a defect uncatchably and runs outer ensure") {
    val flag = new AtomicBoolean(false)
    val program = Eru.defect[Int](boom).timeout(Duration.ofSeconds(1)).ensure(Eru.effectTotal(flag.set(true)))

    assertDefect(program)
    assert(flag.get(), "outer ensure must run")
  }

  test("zipPar delivers a defect uncatchably and runs outer ensure") {
    val flag = new AtomicBoolean(false)
    val program = Eru.defect[Int](boom).zipPar(slow).ensure(Eru.effectTotal(flag.set(true)))

    assertDefect(program)
    assert(flag.get(), "outer ensure must run")
  }

  test("parSequence delivers a defect uncatchably and runs outer ensure") {
    val flag = new AtomicBoolean(false)
    val program =
      EruRuntime.shared
        .parSequence(List(Eru.defect[Int](boom), slow))
        .ensure(Eru.effectTotal(flag.set(true)))

    assertDefect(program)
    assert(flag.get(), "outer ensure must run")
  }

  test("fork success plus finalizer defect yields Die") {
    val finalizer = new IllegalStateException("finalizer")
    val exit = Eru.succeed(1).ensure(Eru.defect[Unit](finalizer)).fork.flatMap(_.await).unsafeRunSync()

    assertEquals(exit, Exit.Die(finalizer))
  }

  test("fork body defect plus finalizer defect: the finalizer wins and the body is suppressed") {
    val body = new RuntimeException("body")
    val finalizer = new IllegalStateException("finalizer")
    val exit = Eru
      .defect[Int](body)
      .ensure(Eru.defect[Unit](finalizer))
      .fork
      .flatMap(_.await)
      .unsafeRunSync()

    exit match {
      case Exit.Die(t) =>
        assert(t eq finalizer, "the finalizer defect must win")
        assert(t.getSuppressed.toList.contains(body), "the body defect must be suppressed")
      case other => fail(s"expected Die, got $other")
    }
  }

  test("fork two finalizer defects: the first wins and the second is suppressed") {
    val inner = new IllegalStateException("inner")
    val outer = new IllegalArgumentException("outer")
    val exit = Eru
      .succeed(1)
      .ensure(Eru.defect[Unit](inner))
      .ensure(Eru.defect[Unit](outer))
      .fork
      .flatMap(_.await)
      .unsafeRunSync()

    exit match {
      case Exit.Die(t) =>
        assert(t eq outer, "the outer finalizer runs first and wins")
        assert(t.getSuppressed.toList.contains(inner), "the later finalizer defect must be suppressed")
      case other => fail(s"expected Die, got $other")
    }
  }

  test("race success plus finalizer defect delivers the defect") {
    val finalizer = new IllegalStateException("finalizer")
    val program = Eru.succeed(1).ensure(Eru.defect[Unit](finalizer)).race(slow)

    val thrown = intercept[IllegalStateException](program.attempt.unsafeRunSync())

    assert(thrown eq finalizer, "the finalizer defect must win")
  }

  test("fork interruption plus finalizer defect: the defect wins with the interrupt suppressed") {
    val finalizer = new IllegalStateException("finalizer")
    val fiber = Eru
      .interruptibleBlocking(Thread.sleep(10_000))
      .ensure(Eru.defect[Unit](finalizer))
      .fork
      .unsafeRunSync()

    fiber.interrupt(InterruptCause.Cancelled()).unsafeRunSync()
    val exit = fiber.await.unsafeRunSync()

    exit match {
      case Exit.Die(t) =>
        assert(t eq finalizer, "the finalizer defect must win")
        assert(
          t.getSuppressed.exists {
            case _: InterruptedException => true
            case _ => false
          },
          "the interrupt must be suppressed"
        )
      case other => fail(s"expected Die, got $other")
    }
  }

  test("zipPar gives a defect precedence over a non-pure failure") {
    val thrown = intercept[RuntimeException](
      Eru.defect[Int](boom).zipPar(Eru.effect(1).flatMap(_ => Eru.fail("typed"))).attempt.unsafeRunSync()
    )

    assert(thrown eq boom, "the defect must win")
  }

  test("zipPar short-circuits a pure first failure") {
    var ran = false
    val pureFailure = new IllegalStateException("short-circuit")
    val result = Eru.fail[Throwable](pureFailure).zipPar(Eru.effect { ran = true; 1 }).attempt.unsafeRunSync()

    result match {
      case Result.Failure(t) if t eq pureFailure => ()
      case other => fail(s"expected Failure(pureFailure), got $other")
    }
    assert(!ran, "the other side must not run")
  }

  test("zipPar short-circuits a pure second failure") {
    var ran = false
    val pureFailure = new IllegalStateException("short-circuit")
    val result = Eru.effect { ran = true; 1 }.zipPar(Eru.fail[Throwable](pureFailure)).attempt.unsafeRunSync()

    result match {
      case Result.Failure(t) if t eq pureFailure => ()
      case other => fail(s"expected Failure(pureFailure), got $other")
    }
    assert(!ran, "the other side must not run")
  }

  test("fork fatal body plus non-fatal finalizer: the fatal wins and is rethrown on the child thread") {
    val fatal = new TestFatal("fatal-body")
    val finalizer = new IllegalStateException("finalizer")
    val seen = new AtomicBoolean(false)
    val previous = Thread.getDefaultUncaughtExceptionHandler

    Thread.setDefaultUncaughtExceptionHandler((_, throwable) => if (throwable eq fatal) seen.set(true))
    try {
      val exit = Eru
        .defect[Int](fatal)
        .ensure(Eru.defect[Unit](finalizer))
        .fork
        .flatMap(_.await)
        .unsafeRunSync()

      exit match {
        case Exit.Die(t) =>
          assert(t eq fatal, "the fatal must win")
          assert(t.getSuppressed.toList.contains(finalizer), "the finalizer defect must be suppressed")
        case other => fail(s"expected Die, got $other")
      }

      val deadline = System.nanoTime() + 5_000_000_000L
      while (!seen.get() && System.nanoTime() < deadline) {
        Thread.sleep(10)
      }
      assert(seen.get(), "the fatal was not rethrown on the child thread")
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }

  test("fork fatal finalizer plus fatal body: the finalizer wins") {
    val body = new TestFatal("fatal-body")
    val finalizer = new TestFatal("fatal-finalizer")
    val previous = Thread.getDefaultUncaughtExceptionHandler

    Thread.setDefaultUncaughtExceptionHandler((_, _) => ())
    try {
      val exit = Eru
        .defect[Int](body)
        .ensure(Eru.defect[Unit](finalizer))
        .fork
        .flatMap(_.await)
        .unsafeRunSync()

      exit match {
        case Exit.Die(t) =>
          assert(t eq finalizer, "the finalizer defect must win")
          assert(t.getSuppressed.toList.contains(body), "the body fatal must be suppressed")
        case other => fail(s"expected Die, got $other")
      }
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }

  test("timeoutTo does not fall back for a defect") {
    val thrown = intercept[RuntimeException](
      Eru.defect[Int](boom).timeoutTo(Duration.ofSeconds(1), -1).attempt.unsafeRunSync()
    )

    assert(thrown eq boom, "timeoutTo must not observe a defect")
  }

  test("Promise defect completion completes, wakes a waiter, and defects caller and waiter") {
    val promise = Eru.promise[Throwable, Int].unsafeRunSync()
    val waiter = promise.await.eru.fork.unsafeRunSync()

    val thrown = intercept[RuntimeException](promise.complete(Eru.defect[Int](boom)).unsafeRunSync())

    assert(thrown eq boom, "the complete caller must see the defect")
    assert(promise.isDone.eru.unsafeRunSync(), "a defect must complete the promise")
    promise.poll.eru.unsafeRunSync() match {
      case Some(Exit.Die(t)) => assert(t eq boom, "poll must retain the defect")
      case other => fail(s"expected Some(Die), got $other")
    }
    waiter.await.unsafeRunSync() match {
      case Exit.Die(t) => assert(t eq boom, "the waiter must see the defect")
      case other => fail(s"expected the waiter to defect, got $other")
    }
  }

  test("a second await on a defect-completed Promise defects") {
    val promise = Eru.promise[Throwable, Int].unsafeRunSync()
    val thrown = intercept[RuntimeException](promise.complete(Eru.defect[Int](boom)).unsafeRunSync())
    assert(thrown eq boom, "the complete caller must see the defect")

    val second = intercept[RuntimeException](promise.await.eru.unsafeRunSync())
    assert(second eq boom, "a second await must see the defect")
  }

  test("defect completion of an already-completed Promise defects the caller and keeps the state") {
    val promise = Eru.promise[Throwable, Int].unsafeRunSync()
    promise.succeed(1).eru.unsafeRunSync()

    assertEquals(promise.complete(Eru.succeed(2)).eru.unsafeRunSync(), false)

    val thrown = intercept[RuntimeException](promise.complete(Eru.defect[Int](boom)).unsafeRunSync())
    assert(thrown eq boom, "the caller must see the defect even when already completed")
    promise.poll.eru.unsafeRunSync() match {
      case Some(Exit.Success(1)) => ()
      case other => fail(s"expected the first completion to be retained, got $other")
    }
  }

  test("forkBatch completes with Die and rethrows a fatal on the child thread") {
    val fatal = new TestFatal("fatal-batch")
    val seen = new AtomicBoolean(false)
    val previous = Thread.getDefaultUncaughtExceptionHandler

    Thread.setDefaultUncaughtExceptionHandler((_, throwable) => if (throwable eq fatal) seen.set(true))
    try {
      val fiber = RuntimeBackend.forkBatch(List(Eru.defect[Int](fatal))).unsafeRunSync().head
      assertEquals(fiber.await.unsafeRunSync(), Exit.Die(fatal))

      val deadline = System.nanoTime() + 5_000_000_000L
      while (!seen.get() && System.nanoTime() < deadline) {
        Thread.sleep(10)
      }
      assert(seen.get(), "the fatal was not rethrown on the forkBatch child thread")
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }

  test("forkBatch merges a fatal finalizer defect and rethrows it") {
    val fatal = new TestFatal("fatal-batch-finalizer")
    val seen = new AtomicBoolean(false)
    val previous = Thread.getDefaultUncaughtExceptionHandler

    Thread.setDefaultUncaughtExceptionHandler((_, throwable) => if (throwable eq fatal) seen.set(true))
    try {
      val fiber = RuntimeBackend
        .forkBatch(List(Eru.succeed(1).ensure(Eru.defect[Unit](fatal))))
        .unsafeRunSync()
        .head
      assertEquals(fiber.await.unsafeRunSync(), Exit.Die(fatal))

      val deadline = System.nanoTime() + 5_000_000_000L
      while (!seen.get() && System.nanoTime() < deadline) {
        Thread.sleep(10)
      }
      assert(seen.get(), "the fatal finalizer defect was not rethrown on the forkBatch child thread")
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }

  test("a fatal child completes the fiber with Die and is rethrown on the child thread") {
    val fatal = new TestFatal("fatal-child")
    val seen = new AtomicBoolean(false)
    val previous = Thread.getDefaultUncaughtExceptionHandler

    Thread.setDefaultUncaughtExceptionHandler((_, throwable) => if (throwable eq fatal) seen.set(true))
    try {
      val fiber = Eru.defect[Int](fatal).fork.unsafeRunSync()
      val exit = fiber.await.unsafeRunSync()
      assertEquals(exit, Exit.Die(fatal))

      val deadline = System.nanoTime() + 5_000_000_000L
      while (!seen.get() && System.nanoTime() < deadline) {
        Thread.sleep(10)
      }
      assert(seen.get(), "the fatal was not rethrown on the child thread")
    } finally {
      Thread.setDefaultUncaughtExceptionHandler(previous)
    }
  }
}
