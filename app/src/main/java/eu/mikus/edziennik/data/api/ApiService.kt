/*
 * Copyright (c) Kuba Szczodrzyński 2019-9-28.
 */

package eu.mikus.edziennik.data.api

import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.annotation.VisibleForTesting
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode
import eu.mikus.edziennik.App
import eu.mikus.edziennik.data.api.edziennik.EdziennikTask
import eu.mikus.edziennik.data.api.events.*
import eu.mikus.edziennik.data.api.events.requests.ServiceCloseRequest
import eu.mikus.edziennik.data.api.events.requests.TaskCancelRequest
import eu.mikus.edziennik.data.api.interfaces.EdziennikCallback
import eu.mikus.edziennik.data.api.models.ApiError
import eu.mikus.edziennik.data.api.task.ErrorReportTask
import eu.mikus.edziennik.data.api.task.IApiTask
import eu.mikus.edziennik.data.api.task.SzkolnyTask
import eu.mikus.edziennik.data.db.entity.Profile
import eu.mikus.edziennik.ext.toApiError
import eu.mikus.edziennik.utils.Utils.d
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min
import kotlin.math.roundToInt

class ApiService : Service() {
    companion object {
        const val TAG = "ApiService"
        const val NOTIFICATION_API_CHANNEL_ID = "eu.mikus.edziennik.SYNC"
        fun start(context: Context) {
            context.startService(Intent(context, ApiService::class.java))
        }
        fun startAndRequest(context: Context, request: Any) {
            context.startService(Intent(context, ApiService::class.java))
            EventBus.getDefault().postSticky(request)
        }

        /**
         * Run [request] on this service and block until the sync reports it is over. Returns true if
         * it ended, false on timeout or a refused bind.
         *
         * **Binds rather than starts, and that is the whole point.** `BIND_AUTO_CREATE` creates the
         * service — running `onCreate`, which registers it on EventBus — without `onStartCommand`,
         * the sole caller of `startForeground`. A foreground start is refused from a cached process,
         * which is why the hourly background sync has been dead since targetSdk reached 31. `onBind`
         * returns null, so the connection reports `onNullBinding`; the binding still holds and still
         * keeps the service alive, which is all that is needed.
         *
         * Four details each have a wrong default:
         * - the subscriber is NON-sticky and the stale terminal sticky is cleared first. Both
         *   terminal events are postSticky'd and only MainActivity removes them, which does not
         *   exist during a background sync — a sticky subscriber would be handed the previous run's
         *   event at register() and return instantly, having synced nothing.
         * - only ApiTaskAllFinishedEvent releases it. ApiTaskErrorEvent ends a TASK, not the sync;
         *   releasing on it would unbind mid-sync and skip the trailing SzkolnyTask, the sole caller
         *   of setAllNotEmpty()/setAllNotified(true), silently poisoning the NEXT sync.
         * - on timeout the service is asked to stop, because the abandoned task is still writing and
         *   cancel() reaches Data.saveData(), a multi-DAO flush. Non-sticky: the service is still
         *   bound and therefore still registered, and a sticky that found no subscriber would abort
         *   the next sync instead.
         * - the finally releases the connection on EVERY exit, including a refused bind (Android
         *   requires it), and sweeps both the task and the cancel request off the bus.
         */
        /* Deliberately `internal` and NOT @VisibleForTesting: SyncWorker.doWork is a genuine
         * production caller in another class, so the annotation would be a lie and would raise a
         * VisibleForTests lint warning. `internal` already scopes this to the module, which is what
         * the tests need. */
        internal fun bindAndAwait(
            context: Context,
            request: IApiTask,
            timeoutMs: Long,
            graceMs: Long = CANCEL_GRACE_MS,
        ): Boolean {
            val bus = EventBus.getDefault()
            bus.removeStickyEvent(ApiTaskAllFinishedEvent::class.java)
            val done = CountDownLatch(1)
            val waiter = SyncEndWaiter(done)
            val connection = object : ServiceConnection {
                override fun onServiceConnected(name: ComponentName?, binder: IBinder?) = Unit
                override fun onServiceDisconnected(name: ComponentName?) = Unit
                override fun onNullBinding(name: ComponentName?) = Unit
            }
            bus.register(waiter)
            try {
                val bound = context.bindService(
                    Intent(context, ApiService::class.java), connection, Context.BIND_AUTO_CREATE,
                )
                if (!bound) {
                    d(TAG, "Could not bind the sync service")
                    return false
                }
                bus.postSticky(request)
                if (done.await(timeoutMs, TimeUnit.MILLISECONDS))
                    return true
                d(TAG, "Sync timed out after ${timeoutMs}ms; asking the service to end it")
                bus.post(TaskCancelRequest(-1))
                return done.await(graceMs, TimeUnit.MILLISECONDS)
            } finally {
                runCatching { context.unbindService(connection) }
                runCatching { bus.unregister(waiter) }
                bus.removeStickyEvent(request)
                bus.removeStickyEvent(TaskCancelRequest::class.java)
            }
        }

        /** How long to let the service finish flushing after a timed-out sync is cancelled.
         *  A `var` only so tests need not pay it: nothing in production writes it. */
        @VisibleForTesting
        internal var CANCEL_GRACE_MS = 15_000L

        var lastEventTime = System.currentTimeMillis()
    }

    private val app by lazy { applicationContext as App }

    private val syncingProfiles = mutableListOf<Profile>()

    private var szkolnyTaskFinished = false
    /**
     * Copy-on-write, and still load-bearing. It was first needed when the queue was read and
     * written on different threads (EventBus ASYNC, task callbacks) with nothing between them: an
     * ArrayList's removeAt(0) shifts its array while another thread copies it, and the copy can
     * miss a task that never left the queue - measured, see [isQueuedOrRunning]. Every access now
     * happens with [lock] held, which closes that CROSS-thread race by itself (item 125) - and
     * only that one. [lock] is reentrant, so the twin scan in [isQueuedOrRunning] can still be
     * re-entered on its own thread, from a request's equals(), and the queue modified under the
     * iterator it is walking - but no production request's equals() does that, traced at
     * [isQueuedOrRunning], where the trace lives; only a test request reaches the shape. In it a
     * mutableListOf throws ConcurrentModificationException and loses the task being enqueued:
     * `a queue that changes during the duplicate scan does not lose the task being enqueued` still
     * fails against that mutant (measured, item 125). So this is insurance against that shape
     * rather than against a traced production path - and in that shape the only thing in the way.
     */
    private val taskQueue = CopyOnWriteArrayList<IApiTask>()
    private val errorList = mutableListOf<ApiError>()

    private var serviceClosed = false
        set(value) { field = value; notification.serviceClosed = value }
    private var taskCancelled = false
    private var taskIsRunning = false
    private var taskRunning: IApiTask? = null // for debug purposes
    private var taskRunningId = -1
    private var taskStartTime = 0L
    private var taskMaximumId = 0

    private var taskProfileId = -1

    /**
     * The one task whose callbacks this service obeys; see [callbackFor]. Set by [runTask] as it starts
     * a task; withdrawn by [clearTask], by [cancelRunningTask] before it cancels, and by a completion
     * before it posts its Finished. Volatile: it is written on EventBus's ASYNC threads and read on
     * whichever thread a task calls back on - which [lock] now serialises, so the volatile is kept as
     * defence in depth, not because the lock leaves it needed.
     */
    @Volatile private var callbackOwner: IApiTask? = null

    /**
     * The task [runTask] has taken off the queue and is starting, until it becomes [callbackOwner] - or
     * fails to start. Only for [isQueuedOrRunning]: ownership is taken after prepare() on purpose (a
     * throw from starting a task is the service's own failure, item 120), so without this the task
     * would be in neither place the twin check looks while prepare() runs (item 142). That window is
     * the re-entrant one - an enqueue made on the same thread from inside prepare() - and it is the
     * only reason the mark exists: another thread cannot observe it, because [lock] is held across the
     * whole start. Volatile for the read order [isQueuedOrRunning] relies on, kept as defence in depth.
     */
    @Volatile private var taskStarting: IApiTask? = null

    /**
     * Serialises this service's task state (item 125). It is held by the nine entry points -
     * [onApiTask], [onTaskCancelRequest], [onServiceCloseRequest], [onDestroy] and the five methods
     * of the callback [callbackFor] returns. Every other method that touches task state (runTask,
     * clearTask, allCompleted, isQueuedOrRunning, cancelRunningTask, checkIfTaskFrozen, and so on -
     * the list is not exhaustive) is reached only from one of them, so it runs with the lock held
     * and takes none of its own. The remaining lifecycle callbacks - onCreate, onStartCommand,
     * onBind - are platform entry points reached from none of the nine: they take no lock and must
     * not touch task state. They do touch [notification], which is not task state but is shared:
     * serviceClosed's setter writes it under the lock while onCreate and onStartCommand read and
     * mutate it without. That race predates this change and is unchanged by it.
     *
     * Reentrant because a task calls back synchronously on the thread that is running it, so the
     * callbackFor sites re-enter: runTask() -> task.run() -> callback -> onCompleted -> clearTask() ->
     * runTask(). (onApiTask is ThreadMode.ASYNC, so an enqueue posted through EventBus runs on a pool
     * thread and waits for the lock; the nested start pinned by `a task enqueued from inside prepare
     * still starts nested`, in ApiServiceTaskLifecycleTest and not in this file, calls onApiTask
     * directly on one thread, and no production path to it has been traced.)
     *
     * It orders this service's transitions only. It does not make Data.saveData() atomic, does not
     * make the provider layer thread-safe, and a task enqueued from inside prepare() on the same
     * thread still starts nested (item 146). It also has a cost: onDestroy is a main-thread lock
     * site, so it can now block behind cancelRunningTask() -> Data.saveData(), the multi-DAO flush,
     * which four sites reach under the lock: onTaskCancelRequest, onServiceCloseRequest, and
     * onRequiresUserAction and the critical arm of onError in taskCallback. It is not the only long
     * hold: runTask() runs task.run() under the lock, and SzkolnyTask - the tail of every queue -
     * does its notification sweep, setAllNotified(true), notificationDao().addAll, setAllNotEmpty()
     * and PostNotifications (addAll only for a non-empty list) synchronously there, so every sync that
     * reaches the tail - not a service close - holds the lock across that pipeline.
     * Which is longer was measured, on a device (item 125): the flush is 39.2 ms median and
     * 142.8 ms max (n=16), the SzkolnyTask pipeline 10.8 ms median and 32.9 ms max (n=5), so the
     * flush dominates on both - 3.6:1 on the medians, 4.3:1 on the maxima - but that run had the
     * radio off, which is not neutral
     * between the two paths: nothing was fetched, so saveData() wrote back less than it would and
     * SzkolnyTask had no new rows to notify on. The ratio is bounded in neither direction; it is a
     * shape, not a constant. Before the lock onDestroy never waited. Weigh that before adding a
     * tenth lock site, especially one on the main thread.
     */
    private val lock = ReentrantLock()
    private var taskProgress = -1f
    private var taskProgressText: String? = null

    private val notification by lazy { EdziennikNotification(app) }

    /*    ______    _     _                  _ _       _____      _ _ _                _
         |  ____|  | |   (_)                (_) |     / ____|    | | | |              | |
         | |__   __| |_____  ___ _ __  _ __  _| | __ | |     __ _| | | |__   __ _  ___| | __
         |  __| / _` |_  / |/ _ \ '_ \| '_ \| | |/ / | |    / _` | | | '_ \ / _` |/ __| |/ /
         | |___| (_| |/ /| |  __/ | | | | | | |   <  | |___| (_| | | | |_) | (_| | (__|   <
         |______\__,_/___|_|\___|_| |_|_| |_|_|_|\_\  \_____\__,_|_|_|_.__/ \__,_|\___|_|\*/
    private val taskCallback = object : EdziennikCallback {
        override fun onCompleted() {
            lastEventTime = System.currentTimeMillis()
            d(TAG, "Task $taskRunningId (profile $taskProfileId) finished in ${System.currentTimeMillis()-taskStartTime}")
            // Withdrawn before the post, not at clearTask(): once it has reported done, nothing this task
            // says is obeyed (item 143). Item 143 placed this ahead of the post so that an equal request
            // arriving during it was new work, queued and started by the runTask() below. Under [lock]
            // that request cannot arrive during the post: it waits at onApiTask and enters only after the
            // runTask() below has run the queue on. If that drained the queue the closed-service guard
            // drops it, and the drop still posts AllFinished through allCompleted(), so the caller's
            // spinner is not stranded. The ordering stays for the point below: nothing this task
            // says is obeyed once it has reported done.
            // Which is why the post is in a try: a throw from it reaches the task's own catch, whose
            // report through this callback is now dropped, so the finally must run the queue on first
            // (item 120's rule - see callbackFor).
            callbackOwner = null
            try {
                EventBus.getDefault().postSticky(ApiTaskFinishedEvent(taskProfileId))
            } finally {
                clearTask()

                notification.setIdle().post()
                runTask()
            }
        }

        override fun onRequiresUserAction(event: UserActionRequiredEvent) {
            app.userActionManager.sendToUser(event)
            // try/finally for the reason onTaskCancelRequest gives: cancel() reaches Data.saveData().
            // Required here since this task's ownership is withdrawn first - no later callback of
            // its own can resume the queue if the flush throws.
            try {
                cancelRunningTask()
            } finally {
                clearTask()
                runTask()
            }
        }

        override fun onError(apiError: ApiError) {
            lastEventTime = System.currentTimeMillis()
            d(TAG, "Task $taskRunningId threw an error - $apiError")
            apiError.profileId = taskProfileId

            markSeenIfMessageGone(apiError)

            EventBus.getDefault().postSticky(ApiTaskErrorEvent(apiError))
            errorList.add(apiError)
            apiError.throwable?.printStackTrace()

            if (apiError.isCritical) {
                // try/finally: see onRequiresUserAction.
                try {
                    cancelRunningTask()
                } finally {
                    notification.setCriticalError().post()
                    clearTask()
                    runTask()
                }
            }
            else {
                notification.addError().post()
            }
        }

        override fun onProgress(step: Float) {
            lastEventTime = System.currentTimeMillis()
            if (step <= 0)
                return
            if (taskProgress < 0)
                taskProgress = 0f
            taskProgress += step
            taskProgress = min(100f, taskProgress)
            d(TAG, "Task $taskRunningId progress: ${taskProgress.roundToInt()}%")
            EventBus.getDefault().post(ApiTaskProgressEvent(taskProfileId, taskProgress, taskProgressText))
            notification.setProgress(taskProgress).post()
        }

        override fun onStartProgress(stringRes: Int) {
            lastEventTime = System.currentTimeMillis()
            taskProgressText = getString(stringRes)
            d(TAG, "Task $taskRunningId progress: $taskProgressText")
            EventBus.getDefault().post(ApiTaskProgressEvent(taskProfileId, taskProgress, taskProgressText))
            notification.setProgressText(taskProgressText).post()
        }
    }

    /**
     * [taskCallback], scoped to [task]: a call from a task this service is no longer running is
     * logged and dropped.
     *
     * [taskCallback] acts on the CURRENT task - it stamps an error with [taskProfileId], cancels
     * [taskRunning], and calls clearTask() and runTask(). But a task keeps its callback after the
     * service stops running it: [checkIfTaskFrozen] drops a silent task without cancelling it, and a
     * cancelled Librus task's in-flight response still completes, because LibrusData.nextEndpoint
     * calls onSuccess() once `data.cancelled` is set. Obeyed, that late call posted a Finished or an
     * error for another task's profile (or -1), cancelled the task that replaced it, and ran runTask()
     * a second time - starting a second task alongside the running one, or posting a second
     * AllFinished. Dropping a completion loses no data: Librus.completed() saves before it calls
     * back. Dropping a frozen task's critical error does leave its partial data unsaved - as it was
     * before, when that error cancelled the task that replaced it instead.
     *
     * Dropping is safe only for a LATE call, whose queue something else has already resumed or ended:
     * the task that replaced it, the cancel's finally, or the end of the sync. It is not safe in
     * general. A task's own code may catch a throw from its callback and report it back through it -
     * Librus does, around every response handler - and when that throw was the service's own failure
     * (the next task's prepare(), before runTask() kept it to itself) the report came back after the
     * completion had withdrawn ownership, was dropped, and stalled the queue (item 120). So the service
     * must not throw back into a task before the queue has moved on. Four statements still can, and
     * only the two notification posts among them have been weighed: onCompleted's setIdle().post(),
     * between clearTask() and runTask(); onError's critical arm's setCriticalError().post(), inside
     * the finally but ahead of clearTask() - which a throw from starting a task now reaches, since the
     * catch reports it through this same onError; markSeenIfMessageGone()'s DAO write, before
     * ownership is withdrawn; and onRequiresUserAction's sendToUser(), outside its try. The last two
     * are unanalysed: whether each stalls depends on what the re-entry does, and ownership is still
     * held there, so the report is obeyed. onCompleted's Finished post is not among them although it
     * follows the withdrawal (item 143): its finally runs the queue on before a throw from it can reach
     * the task (`a throw from the Finished post does not stall the queue`). Do not widen this check to
     * runTask()'s catch predicate instead: a late call can land in that same state - ownership
     * withdrawn, nothing running yet, the next task being prepared - and obeying it there posts a second
     * Finished and starts another task alongside that one (`a task's second completion while the next
     * task is prepared is ignored`).
     *
     * The check and the act are one: each method below holds [lock] across both, so a call that passes
     * the check cannot have ownership withdrawn by another thread before it acts, and a real completion
     * racing a cancel is decided by which takes the lock first (item 125). Before the lock this was not
     * atomic. It does not stop a callback re-entering on its own thread: [lock] is reentrant for the
     * synchronous runTask() -> task.run() -> callback chain described on it.
     */
    private fun callbackFor(task: IApiTask) = object : EdziennikCallback {
        private fun obeyed(what: String): Boolean {
            if (callbackOwner === task)
                return true
            d(TAG, "Ignoring $what from task ${task.taskId}, which this service no longer runs")
            return false
        }
        override fun onCompleted() {
            lock.withLock {
                if (obeyed("a completion")) taskCallback.onCompleted()
            }
        }
        override fun onRequiresUserAction(event: UserActionRequiredEvent) {
            lock.withLock {
                if (obeyed("a user action ($event)")) taskCallback.onRequiresUserAction(event)
            }
        }
        override fun onError(apiError: ApiError) {
            lock.withLock {
                if (obeyed("an error ($apiError)")) taskCallback.onError(apiError)
            }
        }
        override fun onProgress(step: Float) {
            lock.withLock {
                if (obeyed("progress")) taskCallback.onProgress(step)
            }
        }
        override fun onStartProgress(stringRes: Int) {
            lock.withLock {
                if (obeyed("progress")) taskCallback.onStartProgress(stringRes)
            }
        }
    }

    /**
     * Cancels the running task, having first stopped obeying it. In that order: cancel() can take a
     * while (Data.saveData() is a multi-DAO flush), and a response landing meanwhile must already be
     * the late call of a task this service no longer runs - see [callbackFor].
     */
    private fun cancelRunningTask() {
        callbackOwner = null
        taskRunning?.cancel()
    }

    /**
     * Clears the unread badge of a message the server no longer has.
     *
     * A body fetch that fails with [ERROR_LIBRUS_MESSAGES_NOT_FOUND] can never succeed - the message
     * was deleted server-side - so its body stays null forever and the body-gated seen-write in
     * MessageReadViewModel/MessageManager never fires, leaving an unread badge the user cannot clear.
     *
     * Only that one code qualifies. Transient failures (timeouts, request failures, expired sessions)
     * must leave the message unread so a later retry can still deliver the body.
     *
     * This runs upstream of the [ApiTaskErrorEvent] post on purpose: the failing task itself still
     * knows which message was requested, so the fix needs no error subscription in the (deliberately
     * EventBus-free) Compose message screen, and no UI has to be alive for it to take effect.
     */
    private fun markSeenIfMessageGone(apiError: ApiError) {
        if (apiError.errorCode != ERROR_LIBRUS_MESSAGES_NOT_FOUND)
            return
        val request = (taskRunning as? EdziennikTask)?.request as? EdziennikTask.MessageGetRequest ?: return
        val message = request.message
        if (message.seen)
            return
        d(TAG, "Message ${message.id} is gone from the server - marking it as read")
        app.db.metadataDao().setSeen(message.profileId, message, true)
    }

    /*    _______        _                               _   _
         |__   __|      | |                             | | (_)
            | | __ _ ___| | __   _____  _____  ___ _   _| |_ _  ___  _ __
            | |/ _` / __| |/ /  / _ \ \/ / _ \/ __| | | | __| |/ _ \| '_ \
            | | (_| \__ \   <  |  __/>  <  __/ (__| |_| | |_| | (_) | | | |
            |_|\__,_|___/_|\_\  \___/_/\_\___|\___|\__,_|\__|_|\___/|_| |*/
    private fun runTask() {
        checkIfTaskFrozen()
        if (taskIsRunning)
            return
        if (taskCancelled || serviceClosed || (taskQueue.isEmpty() && szkolnyTaskFinished)) {
            allCompleted()
            return
        }

        lastEventTime = System.currentTimeMillis()

        // A task moves queue -> taskStarting -> callbackOwner, and isQueuedOrRunning() reads them in that
        // order, so it never finds the task in none of them - which matters to an enqueue made on this
        // thread from inside prepare() (item 142). The mark is taken from removeAt(0)'s own return value
        // in the same expression, so there is no point between leaving the queue and being marked that
        // another caller could observe; on the success path it is cleared only AFTER the task is
        // the owner (the catch clears it for a task that never became one). The task started is the
        // one removeAt(0) returns, not the head read before it: before [lock], a runTask() on
        // another thread could take that head in between (item 125), and starting it here too would
        // have run it twice and lost the task this call removed. That interleaving is gone - the
        // isNotEmpty() and the removal are one critical section - but the value started is still
        // the one removed. Both clears below touch the mark only while it is still this task's; see
        // the catch for why that is defensive.
        val task = if (taskQueue.isNotEmpty()) {
            taskQueue.removeAt(0).also { taskStarting = it }
        } else {
            szkolnyTaskFinished = true
            SzkolnyTask(app, syncingProfiles).also { taskStarting = it }
        }

        task.taskId = ++taskMaximumId
        // The try covers STARTING the task, not just run(): prepare() reads Room. runTask() is called
        // from inside a task's callbacks, and Librus calls back from inside its own try/catch, so a
        // throw leaving here would land in the previous task's catch and come back through a callback
        // this service no longer obeys - dropped, with this task already off the queue (item 120).
        try {
            task.prepare(app)
            taskIsRunning = true
            taskRunningId = task.taskId
            taskRunning = task
            callbackOwner = task
            if (taskStarting === task)
                taskStarting = null
            taskProfileId = task.profileId
            taskProgress = -1f
            taskProgressText = task.taskName

            d(TAG, "Executing task $taskRunningId - ${task::class.java.name}")

            // update the notification
            notification.setCurrentTask(taskRunningId, taskProgressText).post()

            // post an event
            EventBus.getDefault().post(ApiTaskStartedEvent(taskProfileId, task.profile))

            task.profile?.let { syncingProfiles.add(it) }

            taskStartTime = System.currentTimeMillis()
            val callback = callbackFor(task)
            when (task) {
                is EdziennikTask -> task.run(app, callback)
                is ErrorReportTask -> task.run(app, callback, notification, errorList)
                is SzkolnyTask -> task.run(callback)
            }
        } catch (e: Exception) {
            // Not simply callback.onError. Once this task is the owner, a throw is its own failure,
            // whether from run() or from starting it. Before that - prepare() threw - or after a
            // synchronous completion's clearTask(), nothing runs: it is the service's own failure, and
            // reporting it (critical: the critical arm, not the error event, runs the queue on) is what
            // resumes the queue. Dropped while another task runs, which must not be failed for it, and
            // once the sync has ended: a throwing cancel() in onError's critical arm reaches here AFTER
            // its finally already ran the queue to its end.
            //
            // A task that failed to start will not run, so it is no twin any more. Cleared only while
            // the mark is still this task's. The condition is not always true: if prepare() threw
            // without nesting a start, the try never reached its clear and it is; if anything after
            // the try's clear threw - run(), the notification post - the mark is already null and
            // it is false. A start nested inside prepare() (item 146, open) sets the mark but nulls
            // it again before it returns - on its own success path or in its own catch - so the
            // outer frame sees this task's mark or null, never the nested task's. In every
            // reachable state an unguarded clear would therefore do the same, and both guards, this
            // one and the try's, are kept defensively against a start that nests without clearing,
            // not because a wipe is reachable today. [lock] removed another thread's runTask() as a
            // cause. If deleting both guards ever turns a test red, that reasoning is wrong and a
            // reachable state exists in which the mark is another task's.
            if (taskStarting === task)
                taskStarting = null
            if (callbackOwner === task || !(taskIsRunning || serviceClosed))
                taskCallback.onError(e.toApiError(TAG))
            else
                d(TAG, "Ignoring a throw from task ${task.taskId}, which this service no longer runs: $e")
        }
    }

    /**
     * Check if a task is inactive for more than 30 seconds.
     *
     * This usually means it is broken and won't become active again.
     * This drops the service's pointers to the task; it does NOT call IApiTask.cancel(), so the
     * task itself keeps running until its own HTTP timeout. Its callbacks are ignored from here on:
     * see [callbackFor].
     */
    private fun checkIfTaskFrozen() {
        if (System.currentTimeMillis() - lastEventTime > 30*1000) {
            val time = System.currentTimeMillis() - lastEventTime
            d(TAG, "!!! Task $taskRunningId froze for $time ms. $taskRunning")
            clearTask()
        }
    }

    /**
     * Remove any task descriptors or pointers from the service.
     */
    private fun clearTask() {
        taskIsRunning = false
        taskRunningId = -1
        taskRunning = null
        callbackOwner = null
        taskProfileId = -1
        taskProgress = -1f
        taskProgressText = null
        taskCancelled = false
    }

    private fun allCompleted() {
        serviceClosed = true
        EventBus.getDefault().postSticky(ApiTaskAllFinishedEvent())
        stopSelf()
    }

    /**
     * Whether [task] would repeat work this service already has: a task for the same profile with an
     * equal request that is still queued, is being started, or is the one this service runs. A
     * duplicate is dropped only then (items 121, 122, 142).
     *
     * Derived from the service's own state rather than kept in a list of its own. A task this service
     * has committed to is in one of three places from the moment it leaves the queue until it reports
     * finished: [taskQueue], then [taskStarting] while runTask() prepares it, then [callbackOwner]. It
     * leaves all three by every route - finished, failed, dropped as frozen, cleared by a cancel,
     * thrown out of prepare() - so none of them leaves an entry behind to drop a later, equal request;
     * the last paragraph names the one start that can hide a task. The list
     * this replaces never forgot one, and was keyed on the request alone, though syncProfile() puts the
     * profile on the task: one profile's refresh was dropped as a duplicate of another's.
     *
     * The three are read in the order a task moves through them, and runTask() writes each next place
     * before it clears the previous one. So a read that misses the task in one place comes after the
     * write that put it in the next, and finds it there. That needs the writes to be visible across
     * threads, which [lock] now gives every caller; the queue being copy-on-write and the other two
     * volatile is defence in depth. Without [taskStarting] the task was in neither place while prepare()
     * ran, and an equal enqueue then was started nested inside that prepare() and orphaned when the
     * outer frame took ownership back (item 142).
     *
     * "Runs" means [callbackOwner], not [taskRunning]: a task being cancelled has already lost
     * ownership and nothing it delivers is obeyed, so it is no twin for anyone - yet taskRunning still
     * names it until clearTask(). Likewise a task that has completed: it gives up ownership before it
     * posts its Finished (item 143). A request cannot arrive during that post now - it waits on [lock]
     * until the completion has run the queue on - but a completed task is still no twin for it.
     *
     * The drop posts no terminal event, unlike the closed-service arm in [onApiTask]: the twin had not
     * finished when the request came, so whatever ends it answers the caller, followed by the drain's
     * AllFinished - its Finished; its Error or user action, which it reports while still the owner; if
     * its prepare() throws, the service's own critical error; and if it is dropped as frozen or
     * cancelled, nothing of its own, so the drain alone. An AllFinished at the drop would end
     * the caller's wait - and the spinner SyncTrigger turns on before it enqueues - before the equal
     * sync had run.
     *
     * The queue is scanned through its iterator, which walks one whole version of it and cannot throw:
     * the queue is a CopyOnWriteArrayList. As an ArrayList, an iterator threw
     * ConcurrentModificationException when runTask() removed from it on a callback thread - before the
     * add here, losing the task with no terminal event - and even a copy of its array could miss a
     * queued twin, because removeAt(0) shifts the array in place while it is copied (measured on JDK 17;
     * the figures are in the message of the commit that made the queue copy-on-write). [lock] now
     * excludes that CROSS-thread interleaving - and only that one. It cannot exclude a same-thread
     * modification of the queue, because it is reentrant: a request's equals(), called from the
     * scan below, could re-enter onApiTask and add to the queue under this very iterator. No
     * production request's equals() does, traced: every type in EdziennikTask's request list is
     * either a plain class, so identity equality, or a data class, and no field type a data one
     * holds has an equals() that can run this app's own code - MessageFull, AnnouncementFull,
     * EventFull, LoginStore and Teacher are all plain classes, so identity; FeatureType is an enum;
     * and the rest are String, boxed Int/Long, Gson's JsonObject and, in three of the eight,
     * Set wrappers of those. Those last do override equals(), but compare values only - JsonObject
     * its members map, a Set its elements, which are the identity-compared types just named - so
     * none of them calls out. AttachmentGetRequest.owner is typed Any, but every call site passes a
     * MessageFull or an EventFull (AttachmentsView.init, from MessageReadScreen and
     * EventDetailsDialog). Only a test request has that equals() - `a queue that changes during the
     * duplicate scan does not lose the task being enqueued`, which still fails with a
     * ConcurrentModificationException if this is made a mutableListOf (measured, item 125). So the
     * copy-on-write list is insurance against that shape rather than against a traced production
     * path - but in that shape it is the only thing in the way, not a second layer.
     *
     * The check and the add that follows it are one critical section, held by the entry point that
     * called this: two concurrent equal enqueues can no longer both pass it and both be queued, and a
     * removeAt(0) can no longer throw because another thread emptied the queue between the check and the
     * removal. Both were disclosed here as not atomic (items 125, 145); [lock] retires them. What is
     * left is that [taskStarting] holds one task, so it covers one start at a time: an unequal task
     * started nested inside a prepare() hides the first until it becomes the owner (item 146, not closed
     * by the lock, which that thread already holds).
     */
    private fun isQueuedOrRunning(task: EdziennikTask): Boolean {
        fun isTwin(other: IApiTask?) =
            other is EdziennikTask && other.profileId == task.profileId && other.request == task.request
        return taskQueue.any { isTwin(it) } || isTwin(taskStarting) || isTwin(callbackOwner)
    }

    /** Queues a full sync of [profileId] unless an equal one is queued, starting or running; see [isQueuedOrRunning]. */
    private fun enqueueProfileSync(profileId: Int) {
        val task = EdziennikTask.syncProfile(profileId)
        if (!isQueuedOrRunning(task))
            taskQueue += task
    }

    /*    ______               _   ____
         |  ____|             | | |  _ \
         | |____   _____ _ __ | |_| |_) |_   _ ___
         |  __\ \ / / _ \ '_ \| __|  _ <| | | / __|
         | |___\ V /  __/ | | | |_| |_) | |_| \__ \
         |______\_/ \___|_| |_|\__|____/ \__,_|__*/
    @Subscribe(sticky = true, threadMode = ThreadMode.ASYNC)
    fun onApiTask(task: IApiTask) {
        lock.withLock {
            EventBus.getDefault().removeStickyEvent(task)
            d(TAG, task.toString())

            // A closed service runs nothing more, but whoever enqueued this waits for a terminal event and
            // nothing else will send it. Above the dedupe on purpose: a ServiceCloseRequest leaves the
            // queue as it was, so a duplicate of a task still queued there would return at the dedupe
            // before reaching runTask()'s closed arm; and since the close cancels the running task without
            // clearing it, runTask() itself returns at taskIsRunning, before that arm. The task is dropped
            // unrun, as it was on both routes before.
            if (serviceClosed) {
                allCompleted()
                return
            }

            if (task is EdziennikTask) {
                when (task.request) {
                    // Each profile's task passes the same check as a direct one: it is the same work as a
                    // direct syncProfile() of that profile, whichever of the two was enqueued first. That
                    // also absorbs a list delivered twice - the list itself is never queued.
                    is EdziennikTask.SyncRequest -> app.db.profileDao().idsForSyncNow.forEach {
                        enqueueProfileSync(it)
                    }
                    is EdziennikTask.SyncProfileListRequest -> task.request.profileList.forEach {
                        enqueueProfileSync(it)
                    }
                    else -> {
                        // EventBus can deliver one task twice, and a double tap enqueues an equal one.
                        if (isQueuedOrRunning(task))
                            return
                        taskQueue += task
                    }
                }
            }
            else {
                taskQueue += task
            }
            d(TAG, "EventBus received an IApiTask: $task")
            d(TAG, "Current queue:")
            taskQueue.forEach {
                d(TAG, "  - $it")
            }
            runTask()
        }
    }

    @Subscribe(sticky = true, threadMode = ThreadMode.ASYNC)
    fun onTaskCancelRequest(request: TaskCancelRequest) {
        lock.withLock {
            EventBus.getDefault().removeStickyEvent(request)
            d(TAG, request.toString())

            // A tap on Anuluj is an instruction, not a question: it ends the whole sync, which is what
            // runTask()'s taskCancelled arm has always intended - that arm simply never fired, because
            // clearTask() resets the flag before any callback path reaches it.
            //
            // Aborting means fetching no further profiles, NOT skipping the wrap-up. Clearing the queue
            // and letting runTask() fall through to its tail runs SzkolnyTask, the only caller of
            // setAllNotEmpty() - and ~14 endpoints stamp Metadata's seen/notified from profile.empty, so
            // skipping it would leave that flag set and make the NEXT sync write every row as
            // already-seen: no notifications, no unread badges. runTask() always reaches allCompleted()
            // from here, because the queue is now empty, so the terminal event is still guaranteed.
            //
            // try/finally because cancel() reaches Data.saveData(), a multi-DAO flush: it must finish
            // before the sync is declared over, yet a throw in it must not cost the terminal event -
            // this ASYNC subscriber would swallow the throw and onDestroy's guard would then suppress
            // the retry. clearTask() stays after cancel(), because it nulls taskRunning.
            taskQueue.clear()
            try {
                cancelRunningTask()
            } finally {
                clearTask()
                runTask()
            }
        }
    }
    @Subscribe(sticky = true, threadMode = ThreadMode.ASYNC)
    fun onServiceCloseRequest(request: ServiceCloseRequest) {
        lock.withLock {
            EventBus.getDefault().removeStickyEvent(request)
            d(TAG, request.toString())

            serviceClosed = true
            taskCancelled = true
            // try/finally, so both properties hold. cancel() reaches Data.saveData(), a multi-DAO flush,
            // and it must finish before allCompleted() calls stopSelf() and drops the foreground-service
            // importance - otherwise the sync's own data can still be in flight when the process becomes
            // evictable. But a throw in that flush must not skip the terminal post: it would be swallowed
            // here (throwSubscriberException defaults to false) and onDestroy's guard would suppress the
            // second chance too, because serviceClosed is already true.
            try {
                cancelRunningTask()
            } finally {
                allCompleted()
            }
        }
    }

    /*     _____                 _                                     _     _
          / ____|               (_)                                   (_)   | |
         | (___   ___ _ ____   ___  ___ ___    _____   _____ _ __ _ __ _  __| | ___  ___
          \___ \ / _ \ '__\ \ / / |/ __/ _ \  / _ \ \ / / _ \ '__| '__| |/ _` |/ _ \/ __|
          ____) |  __/ |   \ V /| | (_|  __/ | (_) \ V /  __/ |  | |  | | (_| |  __/\__ \
         |_____/ \___|_|    \_/ |_|\___\___|  \___/ \_/ \___|_|  |_|  |_|\__,_|\___||__*/
    override fun onCreate() {
        d(TAG, "Service created")
        EventBus.getDefault().register(this)
        notification.setIdle().setCloseAction()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        d(TAG, "Foreground service onStartCommand")
        notification.serviceStarted = true
        startForeground(app.notificationChannelsManager.sync.id, notification.notification)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        lock.withLock {
            d(TAG, "Service destroyed")
            // The guard reads serviceClosed BEFORE this method sets it. allCompleted() assigns the flag
            // before it posts, so a false flag here means no terminal event was ever sent - the platform
            // took the service (FGS reclaim, the Android 15 dataSync budget) and no
            // consumer will ever be told. Two placements are wrong and both compile:
            //   - below the assignment: the condition is always false and this does nothing;
            //   - inside allCompleted(): onApiTask's closed-service guard posts through it for a task
            //     enqueued into a closing service, and that post is the only thing clearing the spinner
            //     SyncTrigger turned on eagerly via markRefreshing(). Guarding there trades a silent
            //     no-op for a permanently stuck spinner.
            if (!serviceClosed)
                EventBus.getDefault().postSticky(ApiTaskAllFinishedEvent())
            serviceClosed = true
            EventBus.getDefault().unregister(this)
        }
    }

    override fun onBind(intent: Intent?): IBinder? {
        return null
    }
}

/** Releases [done] when the sync reports it is over. Registered non-sticky by
 *  [ApiService.bindAndAwait], and deliberately NOT subscribed to ApiTaskErrorEvent. */
class SyncEndWaiter(private val done: CountDownLatch) {
    @Subscribe
    fun onAllFinished(event: ApiTaskAllFinishedEvent) = done.countDown()
}
