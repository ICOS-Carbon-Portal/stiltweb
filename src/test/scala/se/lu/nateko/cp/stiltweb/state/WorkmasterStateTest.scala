package se.lu.nateko.cp.stiltweb.state

import org.scalatest.funsuite.AnyFunSuite
import se.lu.nateko.cp.stiltcluster.{StiltPosition, StiltSlot, StiltTime, WorkMasterStatus}

import java.time.{Clock, Duration, Instant, ZoneId, ZoneOffset}

class WorkmasterStateTest extends AnyFunSuite {

	private val pos = StiltPosition(50.91, 6.41, 120)
	private def slot(i: Int) = StiltSlot(StiltTime(2025, 1 + i / 248, 1 + (i / 8) % 31, (i % 8) * 3), pos)

	private val nCores = 12
	private val fullLoad = (0 until nCores).map(slot)

	private class TestClock extends Clock:
		var now = Instant.parse("2026-12-07T07:51:09Z")
		def instant(): Instant = now
		def getZone(): ZoneId = ZoneOffset.UTC
		override def withZone(zone: ZoneId): Clock = this
		def advance(d: Duration): Unit = now = now.plus(d)

	/** Makes a full worker refuse n one-slot requests, which the receptionist counts as lost */
	private def refuseSlots(ws: WorkmasterState, n: Int): Unit =
		for i <- 1 to n do
			val id = ws.requestWork(Seq(slot(nCores + i)))
			ws.updateAndGetLostWork(WorkMasterStatus(nCores, fullLoad, Some(id)))

	private def flaggedWorker(clock: TestClock): WorkmasterState =
		val ws = new WorkmasterState(WorkMasterStatus(nCores, fullLoad), clock)
		refuseSlots(ws, 101)
		assert(ws.isBadWorker)
		assert(ws.badnessChanged())
		ws

	test("a healthy worker reports no badness change"){
		val ws = new WorkmasterState(WorkMasterStatus(nCores, Nil))
		assert(!ws.isBadWorker)
		assert(!ws.badnessChanged())
	}

	test("badness change is reported once, when a full worker refuses enough slots"){
		val ws = new WorkmasterState(WorkMasterStatus(nCores, fullLoad))

		// a full worker refuses each extra slot, and the receptionist counts it as lost
		for i <- 1 to 100 do
			val id = ws.requestWork(Seq(slot(nCores + i)))
			ws.updateAndGetLostWork(WorkMasterStatus(nCores, fullLoad, Some(id)))
			assert(!ws.badnessChanged(), s"no change expected after $i refused slots")

		// the 101st request itself crosses the threshold (100 of 101 lost), before the worker replies
		val id = ws.requestWork(Seq(slot(nCores + 101)))
		assert(ws.isBadWorker)
		assert(ws.requestedWorkCount === 101)
		assert(ws.lostWorkCount === 100)
		assert(ws.badnessChanged())

		ws.updateAndGetLostWork(WorkMasterStatus(nCores, fullLoad, Some(id)))
		assert(ws.lostWorkCount === 101)
		assert(!ws.badnessChanged(), "the same change must not be reported twice")
	}

	test("a bad worker stays bad until the pause is over"){
		val clock = new TestClock
		val ws = flaggedWorker(clock)
		clock.advance(WorkmasterState.BadWorkerPause.minusSeconds(1))
		assert(ws.isBadWorker)
		assert(!ws.badnessChanged())
	}

	test("a bad worker recovers after the pause, with reset counters"){
		val clock = new TestClock
		val ws = flaggedWorker(clock)
		clock.advance(WorkmasterState.BadWorkerPause)
		assert(!ws.isBadWorker)
		assert(ws.badnessChanged())

		ws.requestWork(Seq(slot(500)))
		assert(ws.requestedWorkCount === 1)
		assert(ws.lostWorkCount === 0)
		assert(!ws.isBadWorker)
	}

	test("a recovered worker that keeps losing work is flagged again"){
		val clock = new TestClock
		val ws = flaggedWorker(clock)
		clock.advance(WorkmasterState.BadWorkerPause)
		assert(ws.badnessChanged())

		refuseSlots(ws, 100)
		assert(!ws.isBadWorker, "a fresh window needs over 100 requested slots")
		refuseSlots(ws, 1)
		assert(ws.isBadWorker)
		assert(ws.badnessChanged())
	}

	test("a burst of statuses before the worker answers a request does not count its work as lost"){
		val clock = new TestClock
		val running = (0 until nCores).map(slot)
		val ws = new WorkmasterState(WorkMasterStatus(nCores, running), clock)

		// 8 slots finish at once; for each, the worker sends the outcome and then a status
		def finish(n: Int): Seq[StiltSlot] =
			ws.onSlotDone(slot(n - 1))
			ws.updateAndGetLostWork(WorkMasterStatus(nCores, running.drop(n)))

		finish(1)
		val newSlot = slot(100)
		val id = ws.requestWork(Seq(newSlot))

		// the other 7 were already on their way, so their statuses do not include the new slot yet
		for n <- 2 to 8 do assert(finish(n).isEmpty, s"status $n")

		val lost = ws.updateAndGetLostWork(WorkMasterStatus(nCores, running.drop(8) :+ newSlot, Some(id)))
		assert(lost.isEmpty)
		assert(ws.lostWorkCount === 0)
	}

	test("a request that is never answered expires after the timeout, and its work is lost"){
		val clock = new TestClock
		val ws = new WorkmasterState(WorkMasterStatus(nCores, Nil), clock)
		val newSlot = slot(100)
		ws.requestWork(Seq(newSlot))

		clock.advance(WorkmasterState.RequestTimeout)
		assert(ws.updateAndGetLostWork(WorkMasterStatus(nCores, Nil)).isEmpty, "not expired yet at exactly the timeout")

		clock.advance(java.time.Duration.ofSeconds(1))
		assert(ws.updateAndGetLostWork(WorkMasterStatus(nCores, Nil)) === Seq(newSlot))
		assert(ws.lostWorkCount === 1)
		assert(ws.freeCores === nCores)
	}
}
