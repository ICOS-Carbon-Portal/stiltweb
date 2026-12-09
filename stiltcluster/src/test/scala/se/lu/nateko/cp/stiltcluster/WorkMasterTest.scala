package se.lu.nateko.cp.stiltcluster

import akka.actor.ActorSystem
import akka.actor.Props
import akka.testkit.TestKit
import akka.testkit.TestProbe
import com.typesafe.config.ConfigFactory
import org.scalatest.BeforeAndAfterAll
import org.scalatest.funsuite.AnyFunSuiteLike

import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.DurationInt

class WorkMasterTest extends TestKit(ActorSystem("WorkMasterTest", ConfigFactory.parseString("akka.actor.provider = local")))
	with AnyFunSuiteLike with BeforeAndAfterAll:

	override def afterAll(): Unit = TestKit.shutdownActorSystem(system)

	private val nCores = 12
	private val rounds = 100
	private val pos = StiltPosition(50.91, 6.41, 120)
	private def slot(i: Int) = StiltSlot(StiltTime(2000 + i / 2920, 1 + (i / 248) % 12, 1 + (i / 8) % 31, (i % 8) * 3), pos)

	/** Lets all running slots finish at the same instant */
	private class Gate:
		@volatile private var promise = Promise[Unit]()
		def future: Future[Unit] = promise.future
		def openAll(): Unit = synchronized:
			val p = promise
			promise = Promise[Unit]()
			p.success(())

	private class GatedWorkMaster(receptionistAddr: String, gate: Gate) extends WorkMaster(nCores, receptionistAddr):
		override protected def runSlot(slot: StiltSlot): Future[StiltOutcome] =
			import scala.concurrent.ExecutionContext.Implicits.global
			gate.future.map(_ => StiltFailure(slot, Seq("test outcome"), None))

	test("a full worker whose slots finish at the same time accepts a full load again")(runRounds(checkLastStatus = false))
	test("the status after slots finish at the same time lists no work")(runRounds(checkLastStatus = true))

	private def runRounds(checkLastStatus: Boolean): Unit = {
		val receptionist = TestProbe()
		val gate = new Gate
		val wm = system.actorOf(Props(new GatedWorkMaster(receptionist.ref.path.toString, gate)))
		receptionist.expectMsgType[WorkMasterStatus](10.seconds)

		for round <- 0 until rounds do
			val load = (0 until nCores).map(i => slot(round * nCores + i))
			receptionist.send(wm, CalculateSlots(round.toLong, load))

			val accepted = receptionist.fishForSpecificMessage(5.seconds){
				case s @ WorkMasterStatus(_, _, Some(id)) if id == round => s
			}
			assert(accepted.work.toSet == load.toSet, s"round $round: worker refused part of a full load (accepted ${accepted.work.size} of $nCores)")

			gate.openAll()

			// each finished slot is reported as an outcome followed by a status; wait for the status after the last outcome
			var done = 0
			var finalStatus: Option[WorkMasterStatus] = None
			receptionist.fishForMessage(5.seconds, s"round $round: waiting for $nCores outcomes and a status"){
				case _: StiltFailure =>
					done += 1
					false
				case s @ WorkMasterStatus(_, _, None) if done == nCores =>
					finalStatus = Some(s)
					true
				case _ => false
			}
			if checkLastStatus then
				val left = finalStatus.map(_.work.size).getOrElse(-1)
				assert(left == 0, s"round $round: all slots done, but the status after the last one lists $left of them")
		end for
		system.stop(wm)
	}
