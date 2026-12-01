package net.ghoula.eru

import java.time.Duration
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.{AtomicBoolean, AtomicReference}

import net.ghoula.eru.prelude.*
import net.ghoula.eru.test.EruTestSuite

/** Race and timeout delivery of a participant's `Throwable`.
  *
  * A participant that fails with a `Throwable` must fail the race through the returned effect's
  * typed error channel, so `attempt`, `mapError`, `recover`, and `ensure` observe it. A typed
  * `Throwable` stays `Exit.Failure` at a fiber boundary; only a defect becomes `Exit.Die`. These
  * tests use real timing and the JVM backend; the first test guards against a fallback backend
  * producing a false green.
  */
final class RaceTimeoutThrowableSpec extends EruTestSuite {

  private val boom = new RuntimeException("boom")

  private val slow: Eru[Nothing, Int] = Eru.interruptibleBlocking {
    Thread.sleep(300)
    2
  }

  private val fast: Eru[Nothing, Int] = Eru.interruptibleBlocking {
    Thread.sleep(100)
    1
  }

  private val thrown: Eru[Throwable, Int] = Eru.effect[Int](throw boom)

  private val nonPureThrowableFailure: Eru[Throwable, Int] =
    Eru.effect(1).flatMap(_ => Eru.fail[Throwable](boom))

  test("the JVM backend is selected") {
    assert(
      PlatformBackend.discoveredProviderForTests.backend.capabilities.virtualThreads,
      "RaceTimeoutThrowableSpec requires the JVM virtual-thread backend; a fallback backend would not reproduce the bug"
    )
  }

  test("R1: a direct Throwable failure reaches attempt") {
    val result = Eru.effect[Int](throw boom).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R2: a raced Throwable fails the race through attempt") {
    val result = thrown.race(slow).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R3: a Throwable fails timeout through attempt") {
    val result = thrown.timeout(Duration.ofSeconds(1)).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R4: a non-pure Throwable failure fails the race through attempt") {
    val result = nonPureThrowableFailure.race(slow).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R5: a non-pure Throwable failure fails timeout through attempt") {
    val result = nonPureThrowableFailure.timeout(Duration.ofSeconds(1)).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R6: a pure Throwable failure fails the race through attempt") {
    val result = Eru.fail[Throwable](boom).race(slow).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R7: a pure Throwable failure fails timeout through attempt") {
    val result = Eru.fail[Throwable](boom).timeout(Duration.ofSeconds(1)).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R8: timeout still fails with TimeoutException") {
    val result = slow.timeout(Duration.ofMillis(100)).attempt.unsafeRunSync()

    result match {
      case Result.Failure(_: TimeoutException) => ()
      case other => fail(s"expected Result.Failure(TimeoutException), got $other")
    }
  }

  test("R9: ensure observes the raced Throwable failure") {
    val flag = new AtomicBoolean(false)
    val result = thrown.race(slow).ensure(Eru.effectTotal(flag.set(true))).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
    assert(flag.get(), "ensure finalizer must run when the race fails with the participant's Throwable")
  }

  test("R10: mapError transforms the raced Throwable failure") {
    val result = thrown.race(slow).mapError(_ => "handled").attempt.unsafeRunSync()

    assertEquals(result, Result.Failure("handled"))
  }

  test("R11: raceAll delivers the raced Throwable failure") {
    val result = EruRuntime.shared.raceAll(List(thrown, fast)).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R12: timeoutTo propagates the Throwable instead of the fallback") {
    val result = thrown.timeoutTo(Duration.ofSeconds(1), -1).attempt.unsafeRunSync()

    assertEquals(result, Result.Failure(boom))
  }

  test("R13: unsafeRunSync still throws the raced Throwable at the top boundary") {
    val ex = intercept[RuntimeException](thrown.race(slow).unsafeRunSync())

    assert(ex eq boom, s"unsafeRunSync must rethrow the participant's Throwable, got $ex")
  }

  test("R14: a typed Throwable crossing a fiber boundary stays Exit.Failure") {
    val exit = thrown.fork.flatMap(_.await).unsafeRunSync()

    assertEquals(exit, Exit.Failure(boom))
  }

  test("R15: a raced defect is not caught by attempt and outer ensure runs") {
    val flag = new AtomicBoolean(false)
    val thrownDefect = Eru.defect[Int](boom)

    val thrownByBoundary = intercept[RuntimeException](
      thrownDefect.race(slow).ensure(Eru.effectTotal(flag.set(true))).attempt.unsafeRunSync()
    )

    assert(thrownByBoundary eq boom, s"attempt must not catch the race defect, got $thrownByBoundary")
    assert(flag.get(), "outer ensure must run when the race terminates with a defect")
  }

  /** A participant thread must never leave the caller waiting on the latch. */

  private final class TestFatal(message: String) extends VirtualMachineError(message)

  private def runOnWorker[A](body: => A): (Boolean, Either[Throwable, A]) = {
    val outcome = new AtomicReference[Either[Throwable, A]](
      Left(new IllegalStateException("worker did not complete"))
    )
    val worker = Thread.startVirtualThread(() =>
      outcome.set(
        try Right(body)
        catch { case t: Throwable => Left(t) }
      )
    )
    try {
      worker.join(5000L)
      (worker.isAlive == false, outcome.get())
    } finally {
      if (worker.isAlive) worker.interrupt()
    }
  }

  test("a fatal in one participant surfaces on the caller instead of yielding the other result") {
    val fatal = new TestFatal("fatal-a")
    val (finished, outcome) = runOnWorker(Eru.effect[Int](throw fatal).race(slow).attempt.unsafeRunSync())

    assert(finished, "race did not terminate within 5s: the fatal killed a participant without releasing the latch")
    outcome match {
      case Left(_: VirtualMachineError) => ()
      case Left(other) => fail(s"expected the fatal VirtualMachineError on the caller, got $other")
      case Right(value) => fail(s"expected the fatal to surface, got the other participant's result: $value")
    }
  }

  test("two fatal participants terminate the race instead of hanging") {
    val fatalA = new TestFatal("fatal-a")
    val fatalB = new TestFatal("fatal-b")
    val raced = Eru.effect[Int](throw fatalA).race(Eru.effect[Int](throw fatalB))
    val (finished, outcome) = runOnWorker(raced.attempt.unsafeRunSync())

    assert(finished, "race of two fatal participants did not terminate within 5s: no path released the latch")
    outcome match {
      case Left(_: VirtualMachineError) => ()
      case Left(other) => fail(s"expected one fatal VirtualMachineError on the caller, got $other")
      case Right(value) => fail(s"expected a fatal to surface, got a result: $value")
    }
  }

  test("a fatal surfaces through timeout instead of TimeoutException") {
    val fatal = new TestFatal("fatal-a")
    val (finished, outcome) =
      runOnWorker(Eru.effect[Int](throw fatal).timeout(Duration.ofMillis(200)).attempt.unsafeRunSync())

    assert(finished, "timeout did not terminate within 5s: the fatal killed a participant without releasing the latch")
    outcome match {
      case Left(_: VirtualMachineError) => ()
      case Left(t: TimeoutException) => fail(s"the timeout won over the fatal: $t")
      case Left(other) => fail(s"expected the fatal VirtualMachineError on the caller, got $other")
      case Right(value) => fail(s"expected the fatal to surface, got a result: $value")
    }
  }
}
