package se.lu.nateko.cp.stiltweb.state

import se.lu.nateko.cp.stiltcluster.WorkMasterStatus

import scala.collection.mutable.Map
import se.lu.nateko.cp.stiltcluster.StiltSlot
import java.time.Clock
import java.time.Instant

class WorkmasterState(initStatus: WorkMasterStatus, clock: Clock = Clock.systemUTC()) {

	import WorkmasterState._

	private var reportedFreeCores: Int = 0
	private var reportedTotalCores: Int = 0
	private var reportedActiveWork = Seq.empty[StiltSlot]
	private val requests: Map[RequestId, Request] = Map.empty
	private var totalRequestedWork: Long = 0
	private var totalLostWork: Long = 0
	private var badSince: Option[Instant] = None
	private var lastSeenAsBad: Boolean = false

	updateAndGetLostWork(initStatus)

	def freeCores = Math.max(reportedFreeCores - requests.values.map(_.work.size).sum, 0)
	def totalCores = reportedTotalCores

	def requestWork(work: Seq[StiltSlot]): RequestId = {
		forgetExpiredBadness()
		val id = getRequestId
		requests.update(id, new Request(work, clock.instant()))
		totalRequestedWork += work.size
		flagIfTooMuchWorkLost()
		id
	}

	def updateAndGetLostWork(wms: WorkMasterStatus): Seq[StiltSlot] = {
		forgetExpiredBadness()
		reportedFreeCores = wms.freeCores
		reportedTotalCores = wms.nCpusTotal
		val previouslyReportedWork = reportedActiveWork
		reportedActiveWork = wms.work

		val expiryCutoff = clock.instant().minus(RequestTimeout)
		val purgedRequests: Seq[RequestId] = wms.respondingToRequest.toSeq ++ requests.collect{
			case (id, req) if req.sentAt.isBefore(expiryCutoff) => id
		}

		val purgedWork: Seq[StiltSlot] = purgedRequests.map(requests.get).flatten.flatMap(_.work)

		requests.filterInPlace{
			case (id, _) => ! purgedRequests.contains(id)
		}

		val lost = (purgedWork ++ previouslyReportedWork).distinct.diff(wms.work)
		totalLostWork += lost.size
		flagIfTooMuchWorkLost()
		lost
	}

	def onSlotDone(slot: StiltSlot): Unit = {
		reportedActiveWork = reportedActiveWork.filterNot(_ === slot)
	}

	def unfinishedWork: Seq[StiltSlot] = (reportedActiveWork ++ requests.values.flatMap(_.work)).distinct

	/**
	 * A worker that has lost too much of the work sent to it is "bad" and gets no work for BadWorkerPause.
	 * After that, it starts with clean counters, and is flagged again if it keeps losing work.
	 */
	def isBadWorker: Boolean = badSince.exists(isWithinPause)

	private def isWithinPause(since: Instant): Boolean = clock.instant().isBefore(since.plus(BadWorkerPause))

	private def flagIfTooMuchWorkLost(): Unit =
		if badSince.isEmpty && totalRequestedWork > 100 && totalLostWork > 0.7 * totalRequestedWork then
			badSince = Some(clock.instant())

	private def forgetExpiredBadness(): Unit =
		if badSince.exists(!isWithinPause(_)) then
			badSince = None
			totalRequestedWork = 0
			totalLostWork = 0

	def requestedWorkCount: Long = totalRequestedWork
	def lostWorkCount: Long = totalLostWork

	/**
	 * @return true if isBadWorker has changed since the previous call
	 */
	def badnessChanged(): Boolean = {
		val isBad = isBadWorker
		val changed = isBad != lastSeenAsBad
		lastSeenAsBad = isBad
		changed
	}
}

object WorkmasterState{
	/** A request the worker has not answered within this time is given up, and its work counted as lost */
	val RequestTimeout = java.time.Duration.ofSeconds(30)
	val BadWorkerPause = java.time.Duration.ofMinutes(10)
	type RequestId = Long

	private[this] var reqId: RequestId = 0

	def getRequestId: RequestId = {
		reqId += 1
		reqId
	}

	private class Request(val work: Seq[StiltSlot], val sentAt: Instant)
}