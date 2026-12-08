package se.lu.nateko.cp.stiltweb.state

import org.scalatest.funsuite.AnyFunSuite
import se.lu.nateko.cp.stiltcluster.{StiltPosition, StiltSlot, StiltTime, WorkMasterStatus}

class WorkmasterStateTest extends AnyFunSuite {

	private val pos = StiltPosition(50.91, 6.41, 120)
	private def slot(i: Int) = StiltSlot(StiltTime(2025, 1 + i / 248, 1 + (i / 8) % 31, (i % 8) * 3), pos)

	private val nCores = 12
	private val fullLoad = (0 until nCores).map(slot)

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
}
