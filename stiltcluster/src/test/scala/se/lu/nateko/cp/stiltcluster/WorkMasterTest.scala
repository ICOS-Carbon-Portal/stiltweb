package se.lu.nateko.cp.stiltcluster

import akka.actor.ActorSystem
import akka.actor.Props
import akka.testkit.TestKit
import akka.testkit.TestProbe
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuiteLike

import java.nio.file.Paths
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.DurationInt

class WorkMasterTest extends TestKit(ActorSystem("WorkMasterTest", ConfigFactory.parseString("akka.actor.provider = local")))
	with AnyFunSuiteLike with BeforeAndAfterAll:

	override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

	private val nCores = 12
	private val pos = StiltPosition(50.91, 6.41, 120)
	private def slot(i: Int) = StiltSlot(StiltTime(2000 + i / 2920, 1 + (i / 248) % 12, 1 + (i / 8) % 31, (i % 8) * 3), pos)

	/** A WorkMaster whose slots all finish at once, when `finishAll` is called */
	private class InstantWorkMaster(receptionistAddr: String) extends WorkMaster(nCores, receptionistAddr):
		@volatile private var gate = Promise[Unit]()
		def finishAll(): Unit = synchronized:
			val g = gate
			gate = Promise[Unit]()
			g.success(())
		override protected def runSlot(slot: StiltSlot): Future[StiltOutcome] =
			import scala.concurrent.ExecutionContext.Implicits.global
			gate.future.map(_ => StiltFailure(slot, Seq("test outcome"), None))

	test("a full worker whose slots finish at the same time accepts a full load again")(runRounds(checkLastStatus = false))
	test("the last status after slots finish at the same time lists no work")(runRounds(checkLastStatus = true))

	private def runRounds(checkLastStatus: Boolean): Unit = {
		val receptionist = TestProbe()
		var wmActor: InstantWorkMaster = null
		val wm = system.actorOf(Props{wmActor = new InstantWorkMaster(receptionist.ref.path.toString); wmActor})
		receptionist.expectMsgType[WorkMasterStatus](10.seconds)

		val rounds = 100
		for round <- 0 until rounds do
			val load = (0 until nCores).map(i => slot(round * nCores + i))
			receptionist.send(wm, CalculateSlots(round.toLong, load))

			val accepted = receptionist.fishForSpecificMessage(5.seconds){
				case s @ WorkMasterStatus(_, _, Some(id)) if id == round => s
			}
			assert(accepted.work.toSet == load.toSet, s"round $round: worker refused part of a full load (accepted ${accepted.work.size} of $nCores)")

			wmActor.finishAll()
			var done = 0
			var lastWork = Seq.empty[StiltSlot]
			receptionist.receiveWhile(5.seconds, 300.millis){
				case _: StiltFailure => done += 1
				case WorkMasterStatus(_, work, None) => lastWork = work
			}
			assert(done == nCores, s"round $round: only $done of $nCores slots reported done")
			if checkLastStatus then
				assert(lastWork.isEmpty, s"round $round: all slots done, but the last status still lists ${lastWork.size} of them")
	}
