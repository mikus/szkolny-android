/*
 * Copyright (c) Mikolaj Olszewski 2026-11-23.
 */
package eu.mikus.edziennik.data.api

import android.os.Bundle
import eu.mikus.edziennik.App
import eu.mikus.edziennik.data.api.edziennik.EdziennikTask
import eu.mikus.edziennik.data.api.events.ApiTaskAllFinishedEvent
import eu.mikus.edziennik.data.api.events.ApiTaskErrorEvent
import eu.mikus.edziennik.data.api.events.ApiTaskFinishedEvent
import eu.mikus.edziennik.data.api.events.ApiTaskProgressEvent
import eu.mikus.edziennik.data.api.events.ApiTaskStartedEvent
import eu.mikus.edziennik.data.api.events.UserActionRequiredEvent
import eu.mikus.edziennik.data.api.events.requests.ServiceCloseRequest
import eu.mikus.edziennik.data.api.events.requests.TaskCancelRequest
import eu.mikus.edziennik.data.api.interfaces.EdziennikCallback
import eu.mikus.edziennik.data.api.models.ApiError
import io.mockk.every
import io.mockk.mockkConstructor
import io.mockk.unmockkConstructor
import org.greenrobot.eventbus.EventBus
import org.greenrobot.eventbus.Subscribe
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

/**
 * Pins which task's callbacks [ApiService] obeys, that an enqueue into a closed service is still
 * answered with a terminal event (items 108, 112, 116), and that a task which fails to start is
 * handled by runTask() itself, not by whichever task's code happened to call it (items 120, 126, 127).
 *
 * Every waiting caller - `bindAndAwait`, the two `setCancelable(false)` wait dialogs, `SyncStatus` -
 * reads these events as statements about the task the service is running. So a task the service has
 * stopped running (dropped as frozen, cancelled, closed) must not be able to post one, and a request
 * the service will never run must still be told the sync is over.
 *
 * Driven by DIRECT calls, never `EventBus.post`, for the reason [ApiServiceTerminalEventTest] gives:
 * the `@Subscribe` methods are `ThreadMode.ASYNC` and a swallowed exception would read as "nothing
 * was posted". A late callback is simulated by calling the callback a task captured in `run()`, on
 * the test thread - deterministic, where production would deliver it on an OkHttp thread.
 *
 * Boots the real [App], like the other `ApiService` tests: `ApiService.app` is
 * `applicationContext as App`. Several tests drain into the real `SzkolnyTask`, inert on the empty
 * test database. Nothing here writes a row: every task overrides `prepare` and `run` - except the
 * real `EdziennikTask.syncProfile` a profile-list fan-out creates, whose `prepare()` finds no profile
 * (those tests assert the row is absent) and whose `run()` then throws on the unset login store before
 * it touches anything, which runTask() reports as a critical error - and [Events]
 * subscribes to [UserActionRequiredEvent] so `UserActionManager.sendToUser` takes its EventBus branch
 * instead of parking the action in the shared config table.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ApiServiceTaskLifecycleTest {

    /**
     * Captures the callback it is handed, so the test can fire it later. `request` defaults to a fresh
     * `Any()`, which is equal only to itself, so the dedupe in `onApiTask` never folds two of these
     * together unless a test hands both the same or an equal request, for the same profile, while the
     * first is still queued, being started or running.
     */
    private class ProbeTask(
        profileId: Int,
        request: Any = Any(),
        private val completeOnRun: Boolean = false,
        private val throwOnRun: Boolean = false,
        private val errorOnRun: ApiError? = null,
    ) : EdziennikTask(profileId, request) {
        var callback: EdziennikCallback? = null
        var runCount = 0
        var cancelCount = 0
        var onCancel: (() -> Unit)? = null
        override fun prepare(app: App) { taskName = "probe $profileId" }
        override fun cancel() { cancelCount++; onCancel?.invoke() }
        override fun run(app: App, taskCallback: EdziennikCallback) {
            runCount++
            callback = taskCallback
            if (completeOnRun) taskCallback.onCompleted()
            errorOnRun?.let { taskCallback.onError(it) }
            if (throwOnRun) throw IllegalStateException("simulated failure after completing")
        }
    }

    /** Runs [onPrepare] inside runTask()'s `prepare()` call, which comes before the task is made the
     *  running one. Not `ProbeTask`'s subclass: that class is private and final. */
    private class PrepareHookTask(profileId: Int, request: Any = Any(), private val onPrepare: () -> Unit) :
        EdziennikTask(profileId, request) {
        var callback: EdziennikCallback? = null
        var runCount = 0
        override fun prepare(app: App) { taskName = "prepare hook $profileId"; onPrepare() }
        override fun cancel() {}
        override fun run(app: App, taskCallback: EdziennikCallback) { runCount++; callback = taskCallback }
    }

    /**
     * Holds runTask() inside `prepare()` until the test releases it: counts [entered] down on arrival,
     * then waits on [release] (10 s cap, so a broken test cannot hang the suite). That is the window
     * between runTask() deciding to start a task and making it the running one, held open so a SECOND
     * thread can be sent in. Subclasses `EdziennikTask` directly: `ProbeTask` is private and final.
     */
    private class LatchedPrepareTask(
        profileId: Int,
        request: Any = Any(),
        private val entered: CountDownLatch,
        private val release: CountDownLatch,
    ) : EdziennikTask(profileId, request) {
        override fun prepare(app: App) {
            taskName = "latched prepare $profileId"
            entered.countDown()
            release.await(10, TimeUnit.SECONDS)
        }
        override fun cancel() {}
        // Records nothing: every test that uses this class asserts on the OTHER thread's task, never
        // on this one's callback or run count.
        override fun run(app: App, taskCallback: EdziennikCallback) {}
    }

    /**
     * Completes when the test says so, the way a Librus request does: `LibrusApi.apiGet` runs an
     * endpoint's continuation inside `try { onSuccess(json) } catch (e: Exception) { data.error(...) }`,
     * and for the last endpoint that continuation is `Librus.completed()`. So this task's completion,
     * and everything the service does in reaction to it, runs inside the TASK's try. [onCaught] is that
     * catch's reaction; [caught] counts how often a throw reached it.
     */
    private class CatchingTask(profileId: Int, private val onCaught: (EdziennikCallback) -> Unit) :
        EdziennikTask(profileId, Any()) {
        var callback: EdziennikCallback? = null
        var caught = 0
        override fun prepare(app: App) { taskName = "catching $profileId" }
        override fun cancel() {}
        override fun run(app: App, taskCallback: EdziennikCallback) { callback = taskCallback }
        fun complete() {
            val callback = callback!!
            try {
                callback.onCompleted()
            } catch (e: Exception) {
                caught++
                onCaught(callback)
            }
        }
    }

    /** Equal by value, as most of `EdziennikTask`'s request classes are. */
    private data class WeekRequest(val week: Int)

    /** Runs [onEquals] the first time it is compared - the single-threaded stand-in for another thread
     *  changing the queue while `onApiTask` scans it for a twin. Otherwise equal only to itself. */
    private class QueueChangingRequest(private val onEquals: () -> Unit) {
        private var fired = false
        override fun equals(other: Any?): Boolean {
            if (!fired) { fired = true; onEquals() }
            return other === this
        }
        override fun hashCode() = 0
    }

    /** POSTING mode, so deliveries land synchronously on the test thread. Public: EventBus invokes
     *  subscribers reflectively, and a private class fails with IllegalAccessException. */
    class Events {
        val finished = mutableListOf<Int>()
        var allFinished = 0
        val errors = mutableListOf<Int?>()
        val progress = mutableListOf<Int>()
        val userActions = mutableListOf<UserActionRequiredEvent>()
        val started = mutableListOf<Int>()
        @Subscribe fun onFinished(event: ApiTaskFinishedEvent) { finished += event.profileId }
        @Subscribe fun onAllFinished(event: ApiTaskAllFinishedEvent) { allFinished++ }
        @Subscribe fun onError(event: ApiTaskErrorEvent) { errors += event.error.profileId }
        @Subscribe fun onProgress(event: ApiTaskProgressEvent) { progress += event.profileId }
        @Subscribe fun onUserAction(event: UserActionRequiredEvent) { userActions += event }
        @Subscribe fun onStarted(event: ApiTaskStartedEvent) { started += event.profileId }
    }

    /** Runs [action] inside the service's post of the first [ApiTaskFinishedEvent] - POSTING mode, so
     *  on the posting thread, before the post returns. Public for the reason [Events] gives. */
    class OnFirstFinished(private val action: () -> Unit) {
        private var fired = false
        @Subscribe fun onFinished(event: ApiTaskFinishedEvent) {
            if (!fired) { fired = true; action() }
        }
    }

    /** Makes the service's post of [ApiTaskFinishedEvent] THROW: private on purpose, so EventBus cannot
     *  invoke it and throws IllegalStateException out of post() - the one way a test can make that post
     *  fail, since EventBus swallows what a subscriber itself throws. */
    private class ThrowingOnFinished {
        @Subscribe fun onFinished(event: ApiTaskFinishedEvent) {}
    }

    /** Unregisters [target] when the next task starts, so a [ThrowingOnFinished] fails one post only. */
    class UnregisterOnStarted(private val target: Any) {
        @Subscribe fun onStarted(event: ApiTaskStartedEvent) {
            if (EventBus.getDefault().isRegistered(target)) EventBus.getDefault().unregister(target)
        }
    }

    private lateinit var controller: ServiceController<ApiService>
    private val service get() = controller.get()
    private val events = Events()

    @Before fun setUp() {
        EventBus.getDefault().removeAllStickyEvents()
        // A companion var shared across the JVM fork; see ApiServiceTerminalEventTest.
        ApiService.lastEventTime = System.currentTimeMillis()
        controller = Robolectric.buildService(ApiService::class.java).create()
    }

    @After fun tearDown() {
        runCatching { EventBus.getDefault().unregister(events) }
        // Robolectric's stopSelf() does not dispatch onDestroy.
        controller.destroy()
        EventBus.getDefault().removeAllStickyEvents()
    }

    /** A [ProbeTask] carrying the request `syncProfile` builds with its defaults: a full sync. */
    private fun sync(profileId: Int, completeOnRun: Boolean = true) =
        ProbeTask(profileId, EdziennikTask.SyncProfileRequest(), completeOnRun = completeOnRun)

    /** The fan-out tests run the real `EdziennikTask.syncProfile`, which syncs for real if [profileId]
     *  exists - and every Robolectric suite in this JVM shares one `App.db`. */
    private fun assertNoProfile(profileId: Int) =
        assertNull("fixture: profile $profileId must not exist in the shared App.db", App.db.profileDao().getByIdNow(profileId))

    /** Registered non-sticky AFTER the setup a test does not want counted. */
    private fun listen() = EventBus.getDefault().register(events)

    /** A DAEMON thread: a service that left its lock held must fail a bounded assertion, not keep the
     *  test JVM alive afterwards on a thread that can never finish. */
    private fun daemon(body: () -> Unit) = Thread { body() }.apply { isDaemon = true }

    /** The service's task queue. Reflection because nothing exposes it: `taskQueue` is private and the
     *  only test that needs to read it asserts it ends EMPTY, which no event can say. */
    private fun queuedTasks(): List<*> =
        ApiService::class.java.getDeclaredField("taskQueue").let {
            it.isAccessible = true
            it.get(service) as List<*>
        }

    /** The service's lock. Reflection for the reason [queuedTasks] gives: it is private - and the two
     *  overlap gates in this file must ask the LOCK who is queued on it, because a thread state would
     *  also be satisfied by a thread waiting for something else entirely. */
    private fun serviceLock(): ReentrantLock =
        ApiService::class.java.getDeclaredField("lock").let {
            it.isAccessible = true
            it.get(service) as ReentrantLock
        }

    /** Starts [old], then lets it go silent past the 30 s freeze limit and enqueues [replacement],
     *  whose `runTask()` drops [old] and starts [replacement]. */
    private fun freezeAndReplace(old: ProbeTask, replacement: ProbeTask) {
        service.onApiTask(old)
        ApiService.lastEventTime = System.currentTimeMillis() - 31_000
        service.onApiTask(replacement)
        assertEquals("fixture: the replacement must be running", 1, replacement.runCount)
    }

    /* ---------- item 108: an enqueue the service will not run still ends the caller's sync ---------- */

    /**
     * Pins that the closed-service guard in onApiTask sits ABOVE the dedupe. The request must be a real
     * duplicate for that: its twin is still queued, which only a ServiceCloseRequest leaves behind - it
     * cancels the running task and closes without clearing the queue. (Item 144: this test's first
     * version let its twin complete and close the service, so the queue was empty and nothing owned it
     * when the equal request came; that request was no duplicate, and swapping the two checks left it
     * green.)
     */
    @Test fun `a request deduplicated into a finished service still ends the caller's sync`() {
        service.onApiTask(ProbeTask(PROFILE_A))
        val queued = ProbeTask(PROFILE_A, WeekRequest(1))
        service.onApiTask(queued)
        service.onServiceCloseRequest(ServiceCloseRequest())
        listen()

        val again = ProbeTask(PROFILE_A, WeekRequest(1), completeOnRun = true)
        service.onApiTask(again)

        assertEquals("fixture: the twin never ran, so it is still queued", 0, queued.runCount)
        assertEquals("the equal request is still not run", 0, again.runCount)
        assertEquals("but its caller must be told the sync is over", 1, events.allFinished)
    }

    /** The sibling route, already correct before item 108: a request that is NOT a duplicate. */
    @Test fun `a new request into a finished service ends the caller's sync`() {
        service.onApiTask(ProbeTask(PROFILE_A, WeekRequest(1), completeOnRun = true))
        listen()

        service.onApiTask(ProbeTask(PROFILE_A, WeekRequest(2), completeOnRun = true))

        assertEquals(1, events.allFinished)
    }

    /** A close leaves the cancelled task marked running, so runTask() returned before its closed arm. */
    @Test fun `a task enqueued into a service closed mid-task still ends the caller's sync`() {
        service.onApiTask(ProbeTask(PROFILE_A))
        service.onServiceCloseRequest(ServiceCloseRequest())
        listen()

        val late = ProbeTask(PROFILE_A)
        service.onApiTask(late)

        assertEquals("a closed service runs nothing", 0, late.runCount)
        assertEquals("but its caller must be told the sync is over", 1, events.allFinished)
    }

    /** What the dedupe was written for (`eae71899`): one task object delivered twice by EventBus. */
    @Test fun `the same task delivered twice is run once`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val twice = ProbeTask(PROFILE_B, completeOnRun = true)
        service.onApiTask(twice)
        service.onApiTask(twice)

        holder.callback!!.onCompleted()

        assertEquals(1, twice.runCount)
    }

    /** The claim behind keeping request equality: a double-tapped Send of one message is sent once. */
    @Test fun `an equal message send queued behind a running one is not sent again`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val first = ProbeTask(PROFILE_B, EdziennikTask.MessageSendRequest(emptySet(), "subject", "text"), completeOnRun = true)
        val again = ProbeTask(PROFILE_B, EdziennikTask.MessageSendRequest(emptySet(), "subject", "text"), completeOnRun = true)
        service.onApiTask(first)
        service.onApiTask(again)

        holder.callback!!.onCompleted()

        assertEquals(1, first.runCount)
        assertEquals(0, again.runCount)
    }

    /** `b7fc6fcc` widened the dedupe to request equality; that is kept, not narrowed back. */
    @Test fun `an equal request queued behind a running one is not run again`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val first = ProbeTask(PROFILE_B, WeekRequest(5), completeOnRun = true)
        val equal = ProbeTask(PROFILE_B, WeekRequest(5), completeOnRun = true)
        service.onApiTask(first)
        service.onApiTask(equal)

        holder.callback!!.onCompleted()

        assertEquals(1, first.runCount)
        assertEquals(0, equal.runCount)
    }

    /* ---------- items 121, 122: a duplicate is dropped only while its twin is queued or running ---------- */

    /** Item 121: the profile is on the task, not the request, so equal requests for two profiles are
     *  two pieces of work. */
    @Test fun `a sync of another profile with equal arguments is not dropped`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val forA = sync(PROFILE_A)
        val forB = sync(PROFILE_B)
        service.onApiTask(forA)
        service.onApiTask(forB)

        holder.callback!!.onCompleted()

        assertEquals(1, forA.runCount)
        assertEquals("profile B's refresh must run, not be folded into profile A's", 1, forB.runCount)
    }

    /** Item 122: once its twin has finished, an equal request is new work. [keeper] holds the service
     *  open, so the request does not reach the closed-service arm instead. */
    @Test fun `an equal request enqueued after its twin finished is run`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val first = sync(PROFILE_B)
        val keeper = ProbeTask(PROFILE_A)
        service.onApiTask(first)
        service.onApiTask(keeper)
        holder.callback!!.onCompleted()
        assertEquals("fixture: the twin must have run and finished", 1, first.runCount)
        assertEquals("fixture: the keeper must be running", 1, keeper.runCount)

        val again = sync(PROFILE_B)
        service.onApiTask(again)
        keeper.callback!!.onCompleted()

        assertEquals(1, again.runCount)
    }

    /**
     * No terminal event at the drop: the twin is still to run in this open service, and its own
     * Finished and the drain's AllFinished are the caller's answer. An AllFinished here would clear the
     * spinner SyncTrigger set with markRefreshing() before the equal sync had even started.
     */
    @Test fun `a dropped duplicate is answered by its twin's sync, not before it`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val first = sync(PROFILE_B)
        service.onApiTask(first)
        listen()

        val dup = sync(PROFILE_B)
        service.onApiTask(dup)
        assertEquals("no terminal event while the twin is still queued", 0, events.allFinished)

        holder.callback!!.onCompleted()

        assertEquals(0, dup.runCount)
        assertEquals(1, first.runCount)
        assertEquals("the twin's finish names the caller's profile", true, PROFILE_B in events.finished)
        assertEquals("and the drain ends the caller's sync", 1, events.allFinished)
    }

    /**
     * A task being cancelled is no twin: its ownership is withdrawn before cancel(), so nothing it
     * delivers is obeyed. The queue was cleared before that, so this request runs ahead of the
     * wrap-up. Pins "running" as callbackOwner: `taskRunning` is still this task here.
     */
    @Test fun `a request enqueued while the running task is being cancelled is run`() {
        val running = sync(PROFILE_A, completeOnRun = false)
        service.onApiTask(running)
        val again = sync(PROFILE_A)
        running.onCancel = { service.onApiTask(again) }

        service.onTaskCancelRequest(TaskCancelRequest(-1))

        assertEquals(1, running.cancelCount)
        assertEquals(1, again.runCount)
    }

    @Test fun `an equal request delivered while its twin runs is not run again`() {
        val running = sync(PROFILE_A, completeOnRun = false)
        service.onApiTask(running)
        val equal = sync(PROFILE_A)
        service.onApiTask(equal)

        running.callback!!.onCompleted()

        assertEquals(0, equal.runCount)
    }

    /**
     * The fan-out's tasks count as twins. The expanded task is the real `EdziennikTask.syncProfile`:
     * on the empty test database its prepare() finds no profile and its run() throws on the unset
     * login store, which runTask() reports - so it starts, fails, and the queue moves on.
     */
    @Test fun `a direct sync queued behind an expanded sync of the same profile is not run again`() {
        assertNoProfile(PROFILE_B)
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        listen()
        service.onApiTask(EdziennikTask.syncProfileList(setOf(PROFILE_B)))
        val direct = sync(PROFILE_B)
        service.onApiTask(direct)

        holder.callback!!.onCompleted()

        assertEquals(0, direct.runCount)
        assertEquals("fixture: the expanded sync must have started", 1, events.started.count { it == PROFILE_B })
    }

    @Test fun `an expanded sync queued behind a direct sync of the same profile is not run again`() {
        assertNoProfile(PROFILE_B)
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        listen()
        val direct = sync(PROFILE_B)
        service.onApiTask(direct)
        service.onApiTask(EdziennikTask.syncProfileList(setOf(PROFILE_B)))

        holder.callback!!.onCompleted()

        assertEquals(1, direct.runCount)
        assertEquals("only the direct sync may start for profile B", 1, events.started.count { it == PROFILE_B })
    }

    /** The double delivery the dedupe was written for, on a request that is never itself queued. */
    @Test fun `a profile list delivered twice syncs each profile once`() {
        assertNoProfile(PROFILE_B)
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        listen()
        val list = EdziennikTask.syncProfileList(setOf(PROFILE_B))
        service.onApiTask(list)
        service.onApiTask(list)

        holder.callback!!.onCompleted()

        assertEquals(1, events.started.count { it == PROFILE_B })
    }

    /**
     * The scan for a twin must not throw when the queue changes under it. runTask() removes from the
     * queue on whichever thread a task calls back on, and an iterator over the queue then throws
     * ConcurrentModificationException - before the add, so the task being enqueued was lost, with no
     * terminal event. The list the scan replaced was read with contains(), which cannot throw. Driven
     * on one thread: the queued request's equals() enqueues another task in the middle of the scan.
     */
    @Test fun `a queue that changes during the duplicate scan does not lose the task being enqueued`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val sideways = ProbeTask(PROFILE_A, completeOnRun = true)
        service.onApiTask(ProbeTask(PROFILE_B, QueueChangingRequest { service.onApiTask(sideways) }, completeOnRun = true))
        val enqueued = ProbeTask(PROFILE_B, completeOnRun = true)
        service.onApiTask(enqueued)

        holder.callback!!.onCompleted()

        assertEquals("fixture: the queue must have changed during the scan", 1, sideways.runCount)
        assertEquals(1, enqueued.runCount)
    }

    /* ---------- items 142, 143: a task is a twin from leaving the queue until it reports finished ---------- */

    /**
     * Item 142. runTask() takes the task off the queue, then prepare()s it, and only then makes it the
     * owner - on purpose (item 120). An equal sync arriving in between used to find its twin in
     * neither place: it was started, NESTED inside the first task's prepare() (taskIsRunning was still
     * false), and the outer frame then took ownership back, orphaning it. Driven on one thread: the
     * enqueue happens inside prepare(), where another thread's would land.
     */
    @Test fun `an equal sync enqueued while its twin is starting is not run`() {
        val twin = sync(PROFILE_A, completeOnRun = false)
        val starting = PrepareHookTask(PROFILE_A, EdziennikTask.SyncProfileRequest()) { service.onApiTask(twin) }
        listen()

        service.onApiTask(starting)

        assertEquals("fixture: the task being started must have run", 1, starting.runCount)
        assertEquals("an equal sync must not be started while its twin is starting", 0, twin.runCount)

        starting.callback!!.onCompleted()

        assertEquals("nor after it", 0, twin.runCount)
        assertEquals("the twin's sync and the drain answer the dropped caller", 1, events.allFinished)
    }

    /**
     * Item 143. A task that has posted its Finished is done; an equal request arriving during that post
     * is new work. It used to be dropped against the finished task, which still owned the service until
     * clearTask(), and since a drop does not call runTask(), nothing ever ran it - its caller was
     * answered only by the drain's AllFinished.
     */
    @Test fun `an equal sync enqueued while its twin reports finished is run`() {
        val first = sync(PROFILE_A, completeOnRun = false)
        service.onApiTask(first)
        val again = sync(PROFILE_A)
        val enqueuer = OnFirstFinished { service.onApiTask(again) }
        EventBus.getDefault().register(enqueuer)
        try {
            first.callback!!.onCompleted()
        } finally {
            EventBus.getDefault().unregister(enqueuer)
        }

        assertEquals(1, again.runCount)
    }

    /**
     * The KDoc's claim for a twin that never starts: a request dropped against a task whose prepare()
     * throws is answered by the service's own critical error - stamped -1, since no task owned the
     * service yet - and the drain.
     */
    @Test fun `an equal sync dropped against a twin that fails to start is answered by the failure`() {
        val twin = sync(PROFILE_A, completeOnRun = false)
        listen()

        service.onApiTask(PrepareHookTask(PROFILE_A, EdziennikTask.SyncProfileRequest()) {
            service.onApiTask(twin)
            throw IllegalStateException("simulated Room failure")
        })

        assertEquals("dropped while its twin was starting", 0, twin.runCount)
        assertEquals("answered by the service's own failure", listOf<Int?>(-1), events.errors)
        assertEquals("and by the drain", 1, events.allFinished)
    }

    /** Item 143's other half: once a task has given up ownership to post its Finished, nothing it says
     *  is obeyed - here a critical error, which obeyed would cancel it and drive the queue a second time. */
    @Test fun `a task's own error during its Finished post is ignored`() {
        val first = ProbeTask(PROFILE_A)
        service.onApiTask(first)
        listen()
        val late = OnFirstFinished { first.callback!!.onError(ApiError("Librus", EXCEPTION_LIBRUS_API_REQUEST)) }
        EventBus.getDefault().register(late)
        try {
            first.callback!!.onCompleted()
        } finally {
            EventBus.getDefault().unregister(late)
        }

        assertEquals("no error is reported for a task that has finished", emptyList<Int?>(), events.errors)
        assertEquals("nor is it cancelled", 0, first.cancelCount)
        assertEquals("one Finished for it, then the queue tail", listOf(PROFILE_A, -1), events.finished)
        assertEquals(1, events.allFinished)
    }

    /**
     * Item 120's rule - the service must not throw back into a task before the queue has moved on -
     * applied to the Finished post, which runs after the completion withdraws ownership (item 143). A
     * Librus task catches a throw from its completion and reports it through its callback; with
     * ownership already withdrawn that report is dropped, so the post's failure must not be what stands
     * between the completion and runTask(). (Owned during the post, as before item 143, the report was
     * obeyed and ran the queue on.)
     */
    @Test fun `a throw from the Finished post does not stall the queue`() {
        val task = CatchingTask(PROFILE_A, LIBRUS_OPERATION_CATCH)
        val follower = ProbeTask(PROFILE_B, completeOnRun = true)
        service.onApiTask(task)
        service.onApiTask(follower)
        listen()
        val thrower = ThrowingOnFinished()
        val remover = UnregisterOnStarted(thrower)
        EventBus.getDefault().register(thrower)
        EventBus.getDefault().register(remover)
        try {
            task.complete()
        } finally {
            if (EventBus.getDefault().isRegistered(thrower)) EventBus.getDefault().unregister(thrower)
            EventBus.getDefault().unregister(remover)
        }

        assertEquals("fixture: the post's throw must reach the task's catch", 1, task.caught)
        assertEquals("the task queued behind it must still run", 1, follower.runCount)
        assertEquals("and the sync must end", 1, events.allFinished)
    }

    /* ---------- item 112: a task the service dropped as frozen no longer drives it ---------- */

    @Test fun `a frozen task's late completion does not finish the task that replaced it`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onCompleted()

        assertEquals("no task finished: the replacement is still running", emptyList<Int>(), events.finished)
        assertEquals("and the sync is not over", 0, events.allFinished)
    }

    @Test fun `a frozen task's late error is neither stamped on nor cancels the task that replaced it`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE))

        assertEquals("no error may be reported against the replacement", emptyList<Int?>(), events.errors)
        assertEquals("the replacement must not be cancelled", 0, replacement.cancelCount)
        assertEquals("and the sync is not over", 0, events.allFinished)
    }

    @Test fun `a frozen task's late progress is not reported as the replacement's`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onProgress(10f)
        old.callback!!.onStartProgress(eu.mikus.edziennik.R.string.edziennik_progress_endpoint_student_info)

        assertEquals(emptyList<Int>(), events.progress)
    }

    @Test fun `a frozen task's late user-action request does not cancel the task that replaced it`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        old.callback!!.onRequiresUserAction(
            UserActionRequiredEvent(PROFILE_A, UserActionRequiredEvent.Type.RECAPTCHA, Bundle(), 0),
        )

        assertEquals("the replacement must not be cancelled", 0, replacement.cancelCount)
        assertEquals("and the sync is not over", 0, events.allFinished)
        assertEquals("nor is the abandoned task's action put to the user", 0, events.userActions.size)
    }

    /** Positive control for the four above: the task that IS running still drives the service. */
    @Test fun `the replacement's own callbacks are still obeyed`() {
        val old = ProbeTask(PROFILE_A)
        val replacement = ProbeTask(PROFILE_B)
        freezeAndReplace(old, replacement)
        listen()

        replacement.callback!!.onProgress(10f)
        replacement.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE).setCritical(false))
        replacement.callback!!.onCompleted()

        assertEquals(listOf(PROFILE_B), events.progress)
        assertEquals(listOf<Int?>(PROFILE_B), events.errors)
        assertEquals("its own Finished, then the queue tail's", listOf(PROFILE_B, -1), events.finished)
        assertEquals(1, events.allFinished)
    }

    /* ---------- item 116: a task the service is cancelling reports no completion ---------- */

    /** The narrow race: the in-flight response lands during cancel()'s save, before clearTask(). */
    @Test fun `a task that completes while it is being cancelled reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        service.onTaskCancelRequest(TaskCancelRequest(1))

        assertEquals("only the queue tail finishes, not the cancelled task", listOf(-1), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a cancelled task that completes after the cancel reports nothing`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        service.onTaskCancelRequest(TaskCancelRequest(1))
        listen()

        task.callback!!.onCompleted()

        assertEquals(emptyList<Int>(), events.finished)
        assertEquals(0, events.allFinished)
    }

    /** The fourth cancel site: a response landing during the cancel a ServiceCloseRequest starts. */
    @Test fun `a task that completes while the service is closing reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        service.onServiceCloseRequest(ServiceCloseRequest())

        assertEquals("fixture: the close cancels the task", 1, task.cancelCount)
        assertEquals("the closing task reports no completion", emptyList<Int>(), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a task that completes after the service closed reports nothing`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        service.onServiceCloseRequest(ServiceCloseRequest())
        listen()

        task.callback!!.onCompleted()

        assertEquals(emptyList<Int>(), events.finished)
        assertEquals(0, events.allFinished)
    }

    /* ---------- the same rule on the routes the tests above do not reach ---------- */

    /**
     * A second completion from a task that already completed - Librus once ran two downloaders per
     * attachment, and the loser's late completed() did exactly this - landing while runTask() prepares
     * the next task, after clearTask() and before the next task becomes the owner.
     */
    @Test fun `a task's second completion while the next task is prepared is ignored`() {
        val first = ProbeTask(PROFILE_A)
        val next = PrepareHookTask(PROFILE_B) { first.callback!!.onCompleted() }
        service.onApiTask(first)
        service.onApiTask(next)
        listen()

        first.callback!!.onCompleted()

        assertEquals("fixture: the next task must be running", 1, next.runCount)
        assertEquals("one completion, reported once", listOf(PROFILE_A), events.finished)
        assertEquals("and the next task is still running", 0, events.allFinished)
    }

    /** A task that throws after it already completed: the `catch` in runTask() reports for the task
     *  that threw, which by then is no longer the one running. */
    @Test fun `a task that throws after completing does not fail the task that follows it`() {
        val holder = ProbeTask(PROFILE_A)
        val thrower = ProbeTask(PROFILE_A, completeOnRun = true, throwOnRun = true)
        val follower = ProbeTask(PROFILE_B)
        service.onApiTask(holder)
        service.onApiTask(thrower)
        service.onApiTask(follower)
        listen()

        holder.callback!!.onCompleted()

        assertEquals("fixture: the follower must be running", 1, follower.runCount)
        assertEquals("no error may be reported against the follower", emptyList<Int?>(), events.errors)
        assertEquals("the follower must not be cancelled", 0, follower.cancelCount)
    }

    @Test fun `a task that completes while it is cancelled for a user action reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        task.callback!!.onRequiresUserAction(
            UserActionRequiredEvent(PROFILE_A, UserActionRequiredEvent.Type.RECAPTCHA, Bundle(), 0),
        )

        assertEquals("fixture: the user action cancels the task", 1, task.cancelCount)
        assertEquals("only the queue tail finishes", listOf(-1), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a task that completes while it is cancelled for a critical error reports no completion`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { task.callback!!.onCompleted() }
        listen()

        task.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE))

        assertEquals("fixture: the critical error cancels the task", 1, task.cancelCount)
        assertEquals("only the queue tail finishes", listOf(-1), events.finished)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    /**
     * A synchronous task completes INSIDE its own run(), so its completion - clearTask(), then a
     * nested runTask() - runs inside runTask()'s try for that task. The nested runTask() now catches
     * the next task's prepare() throw itself; until item 120's fix it reached the outer catch instead,
     * after ownership was withdrawn, with nothing running. Either way it must still end the sync, as
     * it did before item 112's fix. The asynchronous route is the `asynchronous` tests further down.
     */
    @Test fun `a throw from the next task's prepare after a synchronous completion still ends the sync`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        service.onApiTask(ProbeTask(PROFILE_A, completeOnRun = true))
        service.onApiTask(PrepareHookTask(PROFILE_B) { throw IllegalStateException("simulated Room failure") })
        listen()

        holder.callback!!.onCompleted()

        assertEquals("the failure is reported, as the service's own (no task is running)", listOf<Int?>(-1), events.errors)
        assertEquals("and the queue resumes to its end", 1, events.allFinished)
    }

    /**
     * cancel() reaches Data.saveData(), a multi-DAO flush that can throw. The cancel-request and
     * close-request handlers run clearTask() + runTask() in a finally for that reason; these two
     * arms must too, because the task's ownership is already withdrawn, so no later callback of its
     * own can resume the queue. Driven directly; production would deliver the throw to the task.
     */
    @Test fun `a throwing cancel after a critical error still ends the sync`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { throw IllegalStateException("simulated saveData() failure") }
        listen()

        runCatching { task.callback!!.onError(ApiError("T", ERROR_REQUEST_FAILURE)) }

        assertEquals("fixture: the cancel was attempted", 1, task.cancelCount)
        assertEquals("the flush threw, but the sync must still end", 1, events.allFinished)
    }

    /** The catch's oldest job, unpinned until now: a running task's own throw is its own error. */
    @Test fun `a task whose run throws is reported and ends the sync`() {
        val task = ProbeTask(PROFILE_A, throwOnRun = true)
        listen()

        service.onApiTask(task)

        assertEquals(listOf<Int?>(PROFILE_A), events.errors)
        assertEquals(1, events.allFinished)
    }

    /**
     * The two rules above meet when the critical error is reported synchronously, inside run(): the
     * finally ends the sync, then the flush's throw carries on out of run() into runTask()'s catch,
     * with no task running. Reporting it there again posted a second error and a second terminal
     * event into a sync that had already ended.
     */
    @Test fun `a throwing cancel after a synchronous critical error ends the sync once`() {
        val task = ProbeTask(PROFILE_A, errorOnRun = ApiError("T", ERROR_REQUEST_FAILURE))
        task.onCancel = { throw IllegalStateException("simulated saveData() failure") }
        listen()

        service.onApiTask(task)

        assertEquals("fixture: the cancel was attempted", 1, task.cancelCount)
        assertEquals("the task's own error, reported once", listOf<Int?>(PROFILE_A), events.errors)
        assertEquals("one ending, one terminal event", 1, events.allFinished)
    }

    @Test fun `a throwing cancel after a user action still ends the sync`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        task.onCancel = { throw IllegalStateException("simulated saveData() failure") }
        listen()

        runCatching {
            task.callback!!.onRequiresUserAction(
                UserActionRequiredEvent(PROFILE_A, UserActionRequiredEvent.Type.RECAPTCHA, Bundle(), 0),
            )
        }

        assertEquals("fixture: the cancel was attempted", 1, task.cancelCount)
        assertEquals("the flush threw, but the sync must still end", 1, events.allFinished)
    }

    /* ---------- items 120, 126, 127: a task that fails to start ---------- */

    /**
     * Librus completes asynchronously, inside its own try (see [CatchingTask]). A throw from starting
     * the next task - its prepare() reads Room - used to leave runTask() and unwind into that try. Its
     * catch reported it back through the completed task's callback, whose ownership the completion had
     * already withdrawn, so it was dropped; the next task was already off the queue and nothing
     * resumed it. In a sync the catch reports a NON-critical error and then completes again - the
     * second completion is what drained the queue before item 112's fix.
     */
    @Test fun `a throw from the next task's prepare after an asynchronous completion still ends the sync`() {
        val task = CatchingTask(PROFILE_A, LIBRUS_SYNC_CATCH)
        val follower = ProbeTask(PROFILE_C, completeOnRun = true)
        service.onApiTask(task)
        service.onApiTask(PrepareHookTask(PROFILE_B) { throw IllegalStateException("simulated Room failure") })
        service.onApiTask(follower)
        listen()

        task.complete()

        assertEquals("the task queued behind the one that failed to start must still run", 1, follower.runCount)
        assertEquals("and the sync must end", 1, events.allFinished)
    }

    /** The same from a single-operation task (a message, an attachment): its catch reports the error
     *  as CRITICAL and does not complete again. That error was what drained the queue before. */
    @Test fun `a throw from the next task's prepare after an asynchronous single operation still ends the sync`() {
        val task = CatchingTask(PROFILE_A, LIBRUS_OPERATION_CATCH)
        val follower = ProbeTask(PROFILE_C, completeOnRun = true)
        service.onApiTask(task)
        service.onApiTask(PrepareHookTask(PROFILE_B) { throw IllegalStateException("simulated Room failure") })
        service.onApiTask(follower)
        listen()

        task.complete()

        assertEquals("the task queued behind the one that failed to start must still run", 1, follower.runCount)
        assertEquals("and the sync must end", 1, events.allFinished)
    }

    /**
     * Why the fix is in runTask() and not a wider check in callbackFor(): the failure belongs to the
     * task that could not start, not to the one that completed. Handed to a Librus sync, it was
     * reported as that sync's own parser failure, and its completion - saveData() included - ran a
     * second time, posting a second Finished.
     */
    @Test fun `a failure to start the next task is not handed to the task that completed`() {
        val task = CatchingTask(PROFILE_A, LIBRUS_SYNC_CATCH)
        service.onApiTask(task)
        service.onApiTask(PrepareHookTask(PROFILE_B) { throw IllegalStateException("simulated Room failure") })
        listen()

        task.complete()

        assertEquals("the throw must not reach the completed task's own catch", 0, task.caught)
        assertEquals("which finishes once, then the queue tail", listOf(PROFILE_A, -1), events.finished)
    }

    /** Item 127. `runCatching` stands in for EventBus, which swallows a subscriber's throw: the throw
     *  used to leave onApiTask with the task off the queue, and nothing posted a terminal event. */
    @Test fun `a throw from prepare when nothing is running is reported and the sync ends`() {
        listen()

        runCatching {
            service.onApiTask(PrepareHookTask(PROFILE_A) { throw IllegalStateException("simulated Room failure") })
        }

        assertEquals("reported, as the service's own failure (no task is running)", listOf<Int?>(-1), events.errors)
        assertEquals("and the queue goes on to its end", 1, events.allFinished)
    }

    /**
     * Item 126. After the next task becomes the owner and before its run(), runTask() posts a
     * notification and an event. A throw there left runTask() with the next task the owner and
     * marked running but never run, so the completed task's catch reported it to a callback that no
     * longer owned anything, and the sync never ended. Nothing a test can reach throws there in
     * production, so the notification is made to throw with mockk - which is why the service is
     * rebuilt here: its notification is constructed in onCreate().
     */
    @Test fun `a throw while the next task is being started fails that task, not the sync`() {
        controller.destroy()
        EventBus.getDefault().removeAllStickyEvents()
        mockkConstructor(EdziennikNotification::class)
        try {
            every { anyConstructed<EdziennikNotification>().setCurrentTask(2, any()) } throws
                IllegalStateException("simulated notification failure")
            controller = Robolectric.buildService(ApiService::class.java).create()
            val task = CatchingTask(PROFILE_A, LIBRUS_SYNC_CATCH)
            val next = ProbeTask(PROFILE_B)
            val follower = ProbeTask(PROFILE_C, completeOnRun = true)
            service.onApiTask(task)
            service.onApiTask(next)
            service.onApiTask(follower)
            listen()

            task.complete()

            assertEquals("fixture: the task being started never ran", 0, next.runCount)
            assertEquals("the task queued behind it must still run", 1, follower.runCount)
            assertEquals("and the sync must end", 1, events.allFinished)
            assertEquals("the failure is the next task's own", listOf<Int?>(PROFILE_B), events.errors)
            assertEquals(
                "and a task that never ran is not reported finished",
                listOf(PROFILE_A, PROFILE_C, -1),
                events.finished,
            )
        } finally {
            unmockkConstructor(EdziennikNotification::class)
        }
    }

    /* ---------- item 125: two threads ---------- */

    /**
     * Item 125. `ApiService` has no synchronisation: two threads can both read `taskIsRunning == false`
     * and both start a task. Thread 1 is held inside A's `prepare()`; thread 2 then enqueues B, which
     * has nothing to wait on and runs to completion while A is still being started.
     */
    @Test fun `a second thread must not start a task while the first is starting one`() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1); val t2Done = CountDownLatch(1)
        val a = LatchedPrepareTask(PROFILE_A, Any(), entered, release)
        val b = ProbeTask(PROFILE_B, Any(), completeOnRun = false)
        val t1 = Thread { service.onApiTask(a) }
        val t2 = Thread { service.onApiTask(b); t2Done.countDown() }
        try {
            t1.start()
            assertTrue("fixture: thread 1 must reach A's prepare()", entered.await(10, TimeUnit.SECONDS))
            t2.start()
            val finishedWhileHeld = t2Done.await(3, TimeUnit.SECONDS)
            val bRunsWhileHeld = b.runCount
            release.countDown(); t1.join(10_000); t2.join(10_000)
            assertEquals(
                "a task must not be started while another thread is starting one" +
                    " (thread 2 ran to completion while thread 1 held the start: $finishedWhileHeld)",
                0, bRunsWhileHeld,
            )
            assertTrue("thread 2 must return from onApiTask", t2Done.await(10, TimeUnit.SECONDS))
        } finally {
            // Idempotent. On the fixture-failure path it frees thread 1 from prepare() before the next test.
            release.countDown()
        }
    }

    /* ---------- item 125: the properties the lock must not break ---------- */

    /**
     * Before [ApiService]'s lock, two concurrent equal enqueues could both pass the twin check and
     * both be queued; serialised, they cannot - `ApiService.isQueuedOrRunning`'s KDoc now records
     * that the check and the add it guards are one critical section. Neither task completes, so whichever thread
     * takes the lock first leaves the service OPEN and its task the owner - the loser is dropped by the
     * dedupe, not by onApiTask's closed-service arm, which is what the terminal-event count pins.
     *
     * A pin, not a reproduction: unserialised, both threads have to reach the check before either adds
     * to the queue, which the barrier makes likelier but not certain.
     *
     * The queue assertion is the one that bites, and the run counts alone do not: delete the dedupe
     * and the loser is still never RUN - it is appended to the queue and runTask() returns at
     * `taskIsRunning`, because the winner is still running and nothing here drains it. The run counts
     * stay 1 and the terminal count stays 0; only the twin sitting in the queue shows the loss.
     */
    @Test fun `two threads enqueuing an equal sync queue it once`() {
        val barrier = CyclicBarrier(2)
        val done = CountDownLatch(2)
        val one = sync(PROFILE_A, completeOnRun = false)
        val two = sync(PROFILE_A, completeOnRun = false)
        listen()
        val threads = listOf(one, two).map { task ->
            daemon { barrier.await(10, TimeUnit.SECONDS); service.onApiTask(task); done.countDown() }
        }

        threads.forEach { it.start() }
        try {
            assertTrue("fixture: both threads must return from onApiTask", done.await(10, TimeUnit.SECONDS))
        } finally {
            threads.forEach { it.join(10_000) }
        }

        assertEquals("two concurrent equal syncs must be run once", 1, one.runCount + two.runCount)
        assertEquals("the service was still open, so the drop is the dedupe's", 0, events.allFinished)
        assertEquals("and no twin is left queued behind the one that runs", emptyList<Any?>(), queuedTasks())
    }

    /**
     * Thread 1 is parked inside the service's post of the first [ApiTaskFinishedEvent] - mid-chain,
     * holding the lock, with three tasks still queued and the completed task's ownership already
     * withdrawn (item 143). Thread 2 then broadcasts a cancel.
     *
     * The chain's last task deliberately does NOT complete. That leaves a running task and an open sync
     * for the cancel to end, so exactly one terminal event is the right answer however the lock is
     * granted; were the chain to end the sync itself, the cancel would return through runTask()'s
     * closed arm, which posts a terminal event of its own and would make the count 2 for a correct
     * service.
     *
     * Unserialised, the cancel runs while thread 1 is parked: it clears the queue - so none of the
     * three ever runs - and drains to allCompleted(), and thread 1's resumed runTask() then posts a
     * second terminal event.
     *
     * THE OVERLAP IS ASKED OF THE LOCK, NOT OF THE THREAD (item 156). `hasQueuedThread(t2)` is true
     * only while thread 2 is blocked acquiring THIS lock. The gate it replaced read
     * `t2.state == Thread.State.WAITING`, which is true for a thread waiting on ANYTHING; that was
     * sound only because of how this fixture happens to be built - thread 2 does exactly one thing
     * after the latch, and that method's first statement takes the lock - so it argued from the body
     * below rather than from the assertion. The two gates agree on every lock-removal mutant measured
     * - false together where the service takes no lock at all, so that the second disjunct carries the
     * overlap, and true together where thread 2 ends up blocked on a lock still held elsewhere - so the
     * change moves no mutant's kill path; what it buys is that a TRUE first disjunct now means what it
     * says, whatever the body below is later changed to. Measured, not argued: a fixture-drift mutant
     * that parks thread 2 on an unrelated latch, so that nothing is queued on the lock for the whole
     * of the window this gate samples, passed this test with the thread-state gate and reddens it here.
     *
     * The poll below is safe for a DIFFERENT reason than the onDestroy test's. There the observer
     * (thread 1) HELD the lock, so the window could not close under it. Here the observer is main and
     * holds nothing: the window is held open by a THIRD thread - thread 1, parked in the hold with the
     * lock held until the release in main's finally, which runs after the poll. That window is bounded
     * at 10 s by thread 1's own `release.await`, and main spends its `t2AtCancel.await` from the same
     * clock before the 5 s of polling and the 1 s wait - so the margin is comfortable rather than
     * proven, and a host slow enough to spend seconds between the two latches would redden the gate
     * rather than pass it. The poll cannot simply be deleted: `t2AtCancel` counts down BEFORE
     * `onTaskCancelRequest`, so there is a real interval in which thread 2 is past the latch and not
     * yet queued. Measured - replacing the loop with a single read reddens this gate with thread 2
     * still RUNNABLE.
     */
    @Test fun `a cancel from another thread does not interleave with a synchronous chain`() {
        val holder = ProbeTask(PROFILE_A)
        service.onApiTask(holder)
        val one = ProbeTask(PROFILE_B, completeOnRun = true)
        val two = ProbeTask(PROFILE_C, completeOnRun = true)
        val three = ProbeTask(PROFILE_A, completeOnRun = false)
        service.onApiTask(one)
        service.onApiTask(two)
        service.onApiTask(three)
        listen()

        // Read on main, and BEFORE the register below. The gate needs the lock itself, not a way to
        // find it, and ServiceController.get() is not documented thread-safe - but the ORDER is the
        // load-bearing part: serviceLock() can throw (a lock whose runtime type is not ReentrantLock
        // makes its cast fail, which is exactly what item 125's L5 mutant produces), and a throw after
        // the register would leak `hold`, because the unregister lives in the finally of a try this
        // has not entered yet. Measured: with serviceLock() forced to throw from below the register,
        // `a profile list delivered twice syncs each profile once` went from 0.01 s to 10.05 s - the
        // leaked subscriber's own release.await, charged to an unrelated test. The onDestroy test
        // reads the lock before its register for the same reason.
        val lock = serviceLock()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val t1Done = CountDownLatch(1); val t2Done = CountDownLatch(1)
        val hold = OnFirstFinished { entered.countDown(); release.await(10, TimeUnit.SECONDS) }
        EventBus.getDefault().register(hold)
        // Constructed here, not in the thread, so that the interval the poll below must absorb - past
        // the latch, not yet queued on the lock - stays short. Its older reason, that a class load in
        // the thread body is one more reason for a thread to sit in a non-RUNNABLE state, died with
        // the thread-state gate (item 156); the hoist is kept for the reason that is left.
        val cancelRequest = TaskCancelRequest(-1)
        val t2AtCancel = CountDownLatch(1)
        val t1 = daemon { holder.callback!!.onCompleted(); t1Done.countDown() }
        val t2 = daemon { t2AtCancel.countDown(); service.onTaskCancelRequest(cancelRequest); t2Done.countDown() }
        var cancelRanWhileHeld = false
        var t2QueuedOnLock = false
        var t2State: Thread.State? = null
        try {
            t1.start()
            assertTrue("fixture: thread 1 must be parked mid-chain", entered.await(10, TimeUnit.SECONDS))
            t2.start()
            assertTrue("fixture: thread 2 must reach the cancel", t2AtCancel.await(10, TimeUnit.SECONDS))
            // Sticky: the recorded value is the one that satisfied the loop, not a second read of a
            // window that may have moved since. Bounded on purpose - a host too loaded to get there
            // leaves this false and the overlap fixture below says so instead of the test passing
            // vacuously. The KDoc says why 5 s of polling is safe from main and why it is needed.
            val deadline = System.currentTimeMillis() + 5_000
            while (!t2QueuedOnLock && System.currentTimeMillis() < deadline) {
                t2QueuedOnLock = lock.hasQueuedThread(t2)
                if (!t2QueuedOnLock) Thread.sleep(5)
            }
            t2State = t2.state
            cancelRanWhileHeld = t2Done.await(1, TimeUnit.SECONDS)
        } finally {
            // Idempotent, and on the fixture-failure path it frees thread 1 before the next test.
            release.countDown()
            t1.join(10_000)
            t2.join(10_000)
            EventBus.getDefault().unregister(hold)
        }
        assertTrue("fixture: thread 1 must finish its chain", t1Done.await(10, TimeUnit.SECONDS))
        assertTrue("fixture: thread 2 must finish its cancel", t2Done.await(10, TimeUnit.SECONDS))

        val held = "(the cancel ran while the chain held the service: $cancelRanWhileHeld," +
            " thread 2 queued on the service's lock: $t2QueuedOnLock, its state then: $t2State)"
        // The overlap this test is built on, asserted rather than merely reported: thread 2 was inside
        // onTaskCancelRequest while thread 1 held the chain - queued on the lock if the service takes
        // one, through to the end if it does not. Both false means thread 2 never got there and
        // everything below would be vacuous. The disjunction is load-bearing: a service that takes no
        // lock queues nobody, so the second disjunct is the only one a lock-removal mutant can satisfy,
        // and dropping it would make those mutants die HERE - a fixture failure reads "bad host" - in
        // place of the behaviour assertions below. t2State is reported and never asserted; it is the
        // diagnostic the old gate used as its proposition.
        assertTrue("fixture: the cancel must overlap the chain $held", t2QueuedOnLock || cancelRanWhileHeld)

        assertEquals("one ending, one terminal event $held", 1, events.allFinished)
        assertFalse("the cancel must not run while the chain holds the service $held", cancelRanWhileHeld)
        assertEquals(
            "the chain must run whole: a cancel must not clear the queue inside it $held",
            listOf(1, 1, 1), listOf(one.runCount, two.runCount, three.runCount),
        )
        assertEquals("fixture: the cancel ends the sync by cancelling the last task", 1, three.cancelCount)
        assertEquals("and the queue ends empty", emptyList<Any?>(), queuedTasks())
    }

    /**
     * onDestroy's guard reads `serviceClosed` to decide whether anything has told the caller the sync is
     * over. Thread 1 is parked inside the post of a task's [ApiTaskFinishedEvent] with the queue empty
     * and the SzkolnyTask tail and allCompleted() still ahead of it, so the flag is still false although
     * the sync is about to end - the one window in which that guard can be wrong.
     *
     * Serialised, main's onDestroy cannot read the flag there: it waits, thread 1 ends the sync, and the
     * guard sees a settled true. Unserialised it reads false, posts a terminal event, and thread 1's
     * allCompleted() posts a second.
     *
     * Parked in the Finished post rather than in a [LatchedPrepareTask]'s prepare(): a hold in prepare()
     * leaves a task that will run and keep the service open, so thread 1 never reaches allCompleted()
     * and neither version posts twice.
     *
     * THE OVERLAP IS ASSERTED, NOT TIMED (item 154). Thread 1 leaves the hold only once it has SEEN main
     * queued on the service's lock, so the release is CAUSED by the overlap instead of racing it. The
     * gate asserts exactly `lock.hasQueuedThread(main)`: that main is blocked acquiring THIS lock, not
     * merely that main is not running, so no other reason for main to be unavailable can satisfy it. It
     * does NOT say where inside onDestroy main had got to - only that the acquisition had not yet
     * succeeded while thread 1 held the lock, which is the thing that matters, because thread 1 writes
     * `serviceClosed` before it releases. Main does exactly one thing after the latch, so within this
     * fixture "queued on the lock" means "inside onDestroy, above the read". The 5 s poll is bounded on
     * purpose: a service whose onDestroy never takes the lock expires it, leaves the flag false and
     * reddens the gate, instead of hanging the suite.
     *
     * The version before item 154 had no gate at all. A fixed 300 ms releaser produced the overlap and
     * `destroyMs` was measured but never asserted, so a main descheduled past that sleep made onDestroy
     * take an UNCONTENDED lock and the test passed with the lock removed from onDestroy too - a vacuous
     * pass, which is worse than a flake because nothing signals it, and likeliest on exactly the loaded
     * hosts where the pin matters. The item 125 record's disclosure #9 argued this the wrong way round:
     * "the sleep only widens the overlap - too short loses the race and makes the CONTROL green; it
     * cannot fail a service that holds the lock". Both halves of that are true and the conclusion drawn
     * from them is not, because the direction that matters is the other one - the fixed run cannot go
     * red, but the MUTANT run can go green. Measured rather than argued: with main delayed 1 s, that
     * version passed both with and without the lock on onDestroy.
     */
    @Test fun `onDestroy does not post a second terminal event for a sync that is ending`() {
        val task = ProbeTask(PROFILE_A)
        service.onApiTask(task)
        listen()

        val entered = CountDownLatch(1); val t1Done = CountDownLatch(1)
        // Both read on main, before the thread that uses them exists: the hold needs the lock itself,
        // not a way to find it, and ServiceController.get() is not documented thread-safe.
        val lock = serviceLock()
        val main = Thread.currentThread()
        var mainQueuedOnLock = false
        var mainState: Thread.State? = null
        // Thread 1 holds that lock here, inside the post of the task's Finished event, and leaves only
        // once main is queued on it - or once the poll expires, which is what makes the gate falsifiable
        // rather than a hang.
        val hold = OnFirstFinished {
            entered.countDown()
            val deadline = System.currentTimeMillis() + 5_000
            while (!mainQueuedOnLock && System.currentTimeMillis() < deadline) {
                mainQueuedOnLock = lock.hasQueuedThread(main)
                if (!mainQueuedOnLock) Thread.sleep(5)
            }
            mainState = main.state
        }
        EventBus.getDefault().register(hold)
        val t1 = daemon { task.callback!!.onCompleted(); t1Done.countDown() }
        var destroyMs = 0L
        try {
            t1.start()
            assertTrue("fixture: thread 1 must be parked in the ending sync", entered.await(10, TimeUnit.SECONDS))
            val start = System.currentTimeMillis()
            controller.destroy()
            destroyMs = System.currentTimeMillis() - start
        } finally {
            t1.join(10_000)
            EventBus.getDefault().unregister(hold)
        }
        assertTrue("fixture: thread 1 must end its sync", t1Done.await(10, TimeUnit.SECONDS))

        // mainQueuedOnLock and mainState are written by thread 1 and read here after its join(), which
        // is the happens-before edge; destroyMs is main's own.
        val held = "(onDestroy waited ${destroyMs}ms, main queued on the service's lock: $mainQueuedOnLock," +
            " main's state when thread 1 let go: $mainState)"
        // The overlap this test is built on, asserted rather than merely reported. False means onDestroy
        // never blocked while the ending sync held the service, and everything below it is vacuous.
        assertTrue("fixture: onDestroy must reach the lock while the ending sync still holds it $held", mainQueuedOnLock)
        assertEquals("one terminal event for a sync that ended on another thread $held", 1, events.allFinished)
    }

    /**
     * Item 146: a task enqueued from inside another task's prepare() is started NESTED, because
     * taskIsRunning is still false there, and the outer frame then takes ownership back and orphans it.
     * The lock is reentrant, so it neither deadlocks on that re-entry nor changes it - item 146 is a
     * different item and is still open, and this pins that the lock did not quietly close it. The
     * requests are unequal, so the dedupe of item 142 is not what answers here.
     */
    @Test fun `a task enqueued from inside prepare still starts nested`() {
        val nested = ProbeTask(PROFILE_B)
        var ranInsidePrepare = -1
        val outer = PrepareHookTask(PROFILE_A) {
            service.onApiTask(nested)
            ranInsidePrepare = nested.runCount
        }
        listen()

        service.onApiTask(outer)

        assertEquals("the enqueued task still starts inside prepare(), as item 146 describes", 1, ranInsidePrepare)
        assertEquals("fixture: the outer task still runs, taking ownership back", 1, outer.runCount)

        nested.callback!!.onCompleted()

        assertEquals("and the nested task is still orphaned: nothing it says is obeyed", emptyList<Int>(), events.finished)
    }

    /**
     * `withLock` releases in a `finally`; a hand-rolled lock()/unlock() pair in its place would hang
     * every later caller when something throws out of the body. Nothing pinned that.
     *
     * A throw from prepare() on its own does NOT reach the boundary: runTask()'s own
     * `catch (e: Exception)` handles it, and its handler - onError's critical arm, then clearTask() and
     * runTask() in a finally - returns normally, so nothing crosses `withLock` and a leaked lock would
     * be invisible. So the test makes the REPORTING throw too: `setCriticalError()` is made to fail,
     * which escapes the critical arm's finally, escapes runTask(), and escapes onApiTask - the
     * `isFailure` fixture is what proves it got out. Nothing a test can reach throws there in
     * production, so the notification is made to throw with mockk, which is why the service is rebuilt
     * here: its notification is constructed in onCreate(). Same technique as `a throw while the next
     * task is being started fails that task, not the sync`.
     *
     * That throw also skips the clearTask()/runTask() that would have ended the sync, so the service is
     * left OPEN with nothing running - and the second enqueue is run for real rather than answered by
     * the closed-service arm.
     *
     * Bounded, and the thread is a daemon: a lock left held must fail an assertion, not hang the suite.
     *
     * Named for the throw that reaches the boundary, which is the notification's and not the
     * prepare() that provokes it - the prepare throw is only how the test gets into the critical arm.
     */
    @Test fun `a throw escaping the locked region does not leave the lock held`() {
        controller.destroy()
        EventBus.getDefault().removeAllStickyEvents()
        mockkConstructor(EdziennikNotification::class)
        try {
            every { anyConstructed<EdziennikNotification>().setCriticalError() } throws
                IllegalStateException("simulated notification failure")
            controller = Robolectric.buildService(ApiService::class.java).create()
            listen()

            val escaped = runCatching {
                service.onApiTask(PrepareHookTask(PROFILE_A) { throw IllegalStateException("simulated Room failure") })
            }

            assertTrue("fixture: the report's own throw must escape onApiTask's withLock", escaped.isFailure)
            assertEquals("fixture: the prepare throw is reported as the service's own", listOf<Int?>(-1), events.errors)

            val again = ProbeTask(PROFILE_B)
            val done = CountDownLatch(1)
            daemon { service.onApiTask(again); done.countDown() }.start()

            assertTrue("a throw escaping the locked region must not leave the lock held", done.await(10, TimeUnit.SECONDS))
            assertEquals("and the enqueue that took the lock next must have run", 1, again.runCount)
        } finally {
            unmockkConstructor(EdziennikNotification::class)
        }
    }

    private companion object {
        const val PROFILE_A = 101
        const val PROFILE_B = 102
        const val PROFILE_C = 103

        /** `Librus.wrapCallback`'s `EXCEPTION_*` arm in a sync (`afterLogin == null`): a NON-critical
         *  error, then `data()`, which walks the already-empty endpoint map to `completed()` again. */
        val LIBRUS_SYNC_CATCH: (EdziennikCallback) -> Unit = {
            it.onError(ApiError("Librus", EXCEPTION_LIBRUS_API_REQUEST).setCritical(false))
            it.onCompleted()
        }

        /** The same arm in a single operation (`afterLogin != null`): the error stays critical and
         *  nothing completes again. So does `DownloadAttachment`'s `ERROR_FILE_DOWNLOAD`. */
        val LIBRUS_OPERATION_CATCH: (EdziennikCallback) -> Unit = {
            it.onError(ApiError("Librus", EXCEPTION_LIBRUS_API_REQUEST))
        }
    }
}
