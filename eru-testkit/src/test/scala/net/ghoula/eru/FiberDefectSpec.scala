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
