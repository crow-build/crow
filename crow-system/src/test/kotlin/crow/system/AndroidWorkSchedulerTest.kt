package crow.system

import android.app.Application
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.PersistableBundle
import crow.signals.flush
import crow.ui.node.CrowApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AndroidWorkSchedulerTest {

    @Test
    @Config(application = CrowApplication::class)
    fun libraryManifestDeclaresCrowJobServiceNotExportedWithBindPermissionAndBootPermission() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val component = ComponentName(app, CrowJobService::class.java)
        val serviceInfo = pm.getServiceInfo(component, 0)

        assertFalse(serviceInfo.exported, "CrowJobService must not be exported")
        assertEquals(
            "android.permission.BIND_JOB_SERVICE",
            serviceInfo.permission,
            "CrowJobService must require BIND_JOB_SERVICE",
        )

        val pkgInfo = pm.getPackageInfo(app.packageName, PackageManager.GET_PERMISSIONS)
        val permissions = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue(
            android.Manifest.permission.RECEIVE_BOOT_COMPLETED in permissions,
            "crow-system manifest must declare RECEIVE_BOOT_COMPLETED for setPersisted(true)",
        )
    }

    @Test
    @Config(application = CrowApplication::class)
    fun processHostWorkUsesAndroidWorkSchedulerAndBuildsAccurateJobInfos() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val scheduler = assertIs<AndroidWorkScheduler>(process.work)
        assertSame(scheduler, process.work)

        scheduler.register("once-handler") { WorkResult.Success }
        scheduler.register("periodic-handler") { WorkResult.Success }
        scheduler.register("expedited-handler") { WorkResult.Success }

        val jobScheduler = app.getSystemService(JobScheduler::class.java)

        // 1. Delayed Once job: persisted, minLatency set, exponential 30s backoff, constraints set.
        scheduler.enqueue(
            Work(
                name = "sync-once",
                handler = "once-handler",
                payload = "p1",
                schedule = WorkSchedule.Once(delay = 10.minutes),
                constraints =
                    Constraints(
                        network = Network.Unmetered,
                        charging = true,
                        batteryNotLow = true,
                    ),
            )
        )
        val onceId = assertNotNull(scheduler.idStore.get("sync-once")).jobId
        assertEquals(0x4352_0000, onceId)
        assertEquals(WorkStatus.Scheduled, scheduler.status("sync-once").peek())

        val onceJob = assertNotNull(jobScheduler.getPendingJob(onceId))
        assertTrue(onceJob.isPersisted)
        assertFalse(onceJob.isPeriodic)
        assertFalse(onceJob.isExpedited)
        assertEquals(10.minutes.inWholeMilliseconds, onceJob.minLatencyMillis)
        assertEquals(30_000L, onceJob.initialBackoffMillis)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, onceJob.backoffPolicy)
        @Suppress(
            "DEPRECATION"
        ) // Verifying the JobInfo networkType set via setRequiredNetworkType.
        assertEquals(JobInfo.NETWORK_TYPE_UNMETERED, onceJob.networkType)
        assertTrue(onceJob.isRequireCharging)
        assertTrue(onceJob.isRequireBatteryNotLow)
        assertEquals("sync-once", onceJob.extras.getString(AndroidWorkScheduler.EXTRA_NAME))
        assertEquals("once-handler", onceJob.extras.getString(AndroidWorkScheduler.EXTRA_HANDLER))
        assertEquals("p1", onceJob.extras.getString(AndroidWorkScheduler.EXTRA_PAYLOAD))
        assertFalse(onceJob.extras.getBoolean(AndroidWorkScheduler.EXTRA_PERIODIC))

        // 2. Periodic job: persisted, periodic interval set, NO minLatency, NO custom backoff.
        scheduler.enqueue(
            Work(
                name = "sync-periodic",
                handler = "periodic-handler",
                payload = "p2",
                schedule = WorkSchedule.Periodic(every = 6.hours),
                constraints = Constraints(network = Network.Connected),
            )
        )
        val periodicId = assertNotNull(scheduler.idStore.get("sync-periodic")).jobId
        assertEquals(0x4352_0001, periodicId)

        val periodicJob = assertNotNull(jobScheduler.getPendingJob(periodicId))
        assertTrue(periodicJob.isPersisted)
        assertTrue(periodicJob.isPeriodic)
        assertFalse(periodicJob.isExpedited)
        assertEquals(6.hours.inWholeMilliseconds, periodicJob.intervalMillis)
        assertEquals(0L, periodicJob.minLatencyMillis)
        @Suppress(
            "DEPRECATION"
        ) // Verifying the JobInfo networkType set via setRequiredNetworkType.
        assertEquals(JobInfo.NETWORK_TYPE_ANY, periodicJob.networkType)
        assertFalse(periodicJob.isRequireCharging)
        assertFalse(periodicJob.isRequireBatteryNotLow)
        assertTrue(periodicJob.extras.getBoolean(AndroidWorkScheduler.EXTRA_PERIODIC))

        // 3. Expedited job on API 31+: expedited flag set, no minLatency, persisted, network
        // allowed.
        scheduler.enqueue(
            Work(
                name = "urgent",
                handler = "expedited-handler",
                schedule = WorkSchedule.Once(expedited = true),
                constraints = Constraints(network = Network.Connected),
            )
        )
        val expeditedId = assertNotNull(scheduler.idStore.get("urgent")).jobId
        assertEquals(0x4352_0002, expeditedId)

        val expeditedJob = assertNotNull(jobScheduler.getPendingJob(expeditedId))
        assertTrue(expeditedJob.isExpedited)
        assertTrue(expeditedJob.isPersisted)
        assertEquals(0L, expeditedJob.minLatencyMillis)
        assertEquals(30_000L, expeditedJob.initialBackoffMillis)
        assertEquals(JobInfo.BACKOFF_POLICY_EXPONENTIAL, expeditedJob.backoffPolicy)
        assertEquals(3, jobScheduler.allPendingJobs.size)
    }

    @Test
    @Config(sdk = [30], application = CrowApplication::class)
    fun expeditedWorkSchedulesCleanlyWithoutCrashingOnApi30() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val scheduler = assertIs<AndroidWorkScheduler>(app.processHost.work)
        scheduler.register("urgent") { WorkResult.Success }

        scheduler.enqueue(
            Work(
                name = "urgent-api30",
                handler = "urgent",
                schedule = WorkSchedule.Once(expedited = true),
            )
        )
        val id = assertNotNull(scheduler.idStore.get("urgent-api30")).jobId
        val job = assertNotNull(app.getSystemService(JobScheduler::class.java).getPendingJob(id))
        assertEquals(0L, job.minLatencyMillis)
        assertTrue(job.isPersisted)
        assertEquals(WorkStatus.Scheduled, scheduler.status("urgent-api30").peek())
    }

    @Test
    @Config(application = CrowApplication::class)
    fun jobServiceExecutesOncePeriodicRetryStopReplaceCancelAndOrphans() {
        val warnings = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ ->
            if (level == "W") warnings += msg
        }
        try {
            val app = RuntimeEnvironment.getApplication() as CrowApplication
            val process = app.processHost
            val scheduler = assertIs<AndroidWorkScheduler>(process.work)
            val jobScheduler = app.getSystemService(JobScheduler::class.java)

            val finishedCalls = ArrayList<Pair<Int, Boolean>>()
            val service =
                Robolectric.buildService(CrowJobService::class.java).create().get().apply {
                    jobFinishedHook = { params, wantsReschedule ->
                        finishedCalls += params.jobId to wantsReschedule
                    }
                }

            // --- Once -> Success ---
            val seen = ArrayList<String>()
            val gate1 = CompletableDeferred<WorkResult>()
            scheduler.register("once") { payload ->
                seen += payload
                gate1.await()
            }
            scheduler.enqueue(Work(name = "job-once", handler = "once", payload = "hello"))
            val onceJob =
                assertNotNull(jobScheduler.getPendingJob(scheduler.idStore.get("job-once")!!.jobId))

            assertTrue(service.onStartJob(jobParams(onceJob.id, onceJob.extras)))
            assertEquals(WorkStatus.Running, scheduler.status("job-once").peek())
            flush()
            assertEquals(listOf("hello"), seen)

            gate1.complete(WorkResult.Success)
            flush()
            assertEquals(WorkStatus.Idle, scheduler.status("job-once").peek())
            assertEquals(listOf(onceJob.id to false), finishedCalls)

            // --- Once -> Retry ---
            finishedCalls.clear()
            scheduler.register("retry-once") { WorkResult.Retry }
            scheduler.enqueue(Work(name = "job-retry", handler = "retry-once"))
            val retryJob =
                assertNotNull(
                    jobScheduler.getPendingJob(scheduler.idStore.get("job-retry")!!.jobId)
                )
            assertTrue(service.onStartJob(jobParams(retryJob.id, retryJob.extras)))
            flush()
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-retry").peek())
            assertEquals(listOf(retryJob.id to true), finishedCalls)

            // --- Periodic -> Success stays Scheduled, Retry requests reschedule ---
            finishedCalls.clear()
            var periodicResult = WorkResult.Success
            scheduler.register("periodic") { periodicResult }
            scheduler.enqueue(
                Work(
                    name = "job-periodic",
                    handler = "periodic",
                    schedule = WorkSchedule.Periodic(15.minutes),
                )
            )
            val periodicJob =
                assertNotNull(
                    jobScheduler.getPendingJob(scheduler.idStore.get("job-periodic")!!.jobId)
                )
            assertTrue(service.onStartJob(jobParams(periodicJob.id, periodicJob.extras)))
            flush()
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-periodic").peek())
            assertEquals(listOf(periodicJob.id to false), finishedCalls)

            finishedCalls.clear()
            periodicResult = WorkResult.Retry
            assertTrue(service.onStartJob(jobParams(periodicJob.id, periodicJob.extras)))
            flush()
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-periodic").peek())
            assertEquals(listOf(periodicJob.id to true), finishedCalls)

            // --- onStopJob cancels coroutine, sets Scheduled, asks for reschedule (returns true)
            // ---
            finishedCalls.clear()
            var stoppedCancelled = false
            scheduler.register("stoppable") {
                try {
                    CompletableDeferred<WorkResult>().await()
                } catch (ce: CancellationException) {
                    stoppedCancelled = true
                    throw ce
                }
            }
            scheduler.enqueue(Work(name = "job-stop", handler = "stoppable"))
            val stopJob =
                assertNotNull(jobScheduler.getPendingJob(scheduler.idStore.get("job-stop")!!.jobId))
            val stopParams = jobParams(stopJob.id, stopJob.extras)
            assertTrue(service.onStartJob(stopParams))
            flush()
            assertEquals(WorkStatus.Running, scheduler.status("job-stop").peek())

            assertTrue(
                service.onStopJob(stopParams),
                "onStopJob must request reschedule for active job",
            )
            flush()
            assertTrue(stoppedCancelled, "onStopJob must cancel running coroutine")
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-stop").peek())
            assertTrue(finishedCalls.isEmpty(), "jobFinished must not be called after onStopJob")

            // --- Replace semantics: old run still finishing cannot overwrite replacement status
            // ---
            finishedCalls.clear()
            val gen1Gate = CompletableDeferred<WorkResult>()
            val gen2Seen = ArrayList<String>()
            scheduler.register("replaceable") { payload ->
                if (payload == "gen1") gen1Gate.await()
                else {
                    gen2Seen += payload
                    WorkResult.Success
                }
            }
            scheduler.enqueue(Work(name = "job-rep", handler = "replaceable", payload = "gen1"))
            val gen1Job =
                assertNotNull(jobScheduler.getPendingJob(scheduler.idStore.get("job-rep")!!.jobId))
            assertTrue(service.onStartJob(jobParams(gen1Job.id, gen1Job.extras)))
            flush()
            assertEquals(WorkStatus.Running, scheduler.status("job-rep").peek())

            // Replace with gen2 (reuses jobId, advances generation).
            scheduler.enqueue(Work(name = "job-rep", handler = "replaceable", payload = "gen2"))
            val gen2Entry = assertNotNull(scheduler.idStore.get("job-rep"))
            assertEquals(gen1Job.id, gen2Entry.jobId)
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-rep").peek())

            // Old gen1 finishes with Success -> MUST NOT overwrite gen2's Scheduled status or call
            // jobFinished.
            gen1Gate.complete(WorkResult.Success)
            flush()
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-rep").peek())
            assertTrue(finishedCalls.isEmpty())

            // Late onStopJob for gen1 returns false and leaves gen2 untouched.
            assertFalse(service.onStopJob(jobParams(gen1Job.id, gen1Job.extras)))
            assertEquals(WorkStatus.Scheduled, scheduler.status("job-rep").peek())

            // Now run gen2 -> completes cleanly.
            val gen2Job = assertNotNull(jobScheduler.getPendingJob(gen2Entry.jobId))
            assertTrue(service.onStartJob(jobParams(gen2Job.id, gen2Job.extras)))
            flush()
            assertEquals(listOf("gen2"), gen2Seen)
            assertEquals(WorkStatus.Idle, scheduler.status("job-rep").peek())
            assertEquals(listOf(gen2Job.id to false), finishedCalls)

            // --- Cancel active & pending job ---
            var cancelObserved = false
            scheduler.register("cancellable") {
                try {
                    CompletableDeferred<WorkResult>().await()
                } catch (ce: CancellationException) {
                    cancelObserved = true
                    throw ce
                }
            }
            scheduler.enqueue(Work(name = "job-cancel", handler = "cancellable"))
            val cancelJob =
                assertNotNull(
                    jobScheduler.getPendingJob(scheduler.idStore.get("job-cancel")!!.jobId)
                )
            assertTrue(service.onStartJob(jobParams(cancelJob.id, cancelJob.extras)))
            flush()
            assertEquals(WorkStatus.Running, scheduler.status("job-cancel").peek())

            scheduler.cancel("job-cancel")
            flush()
            assertTrue(cancelObserved)
            assertEquals(WorkStatus.Idle, scheduler.status("job-cancel").peek())
            assertNull(jobScheduler.getPendingJob(cancelJob.id))

            // --- Orphaned job: logs warning, cancels job in JobScheduler, sets Idle, returns false
            // ---
            val orphanEntry = scheduler.idStore.allocateOrAdvance("job-orphan")
            val orphanInfo =
                AndroidWorkScheduler.buildJobInfo(
                    context = app,
                    jobId = orphanEntry.jobId,
                    work = Work(name = "job-orphan", handler = "removed-in-v2"),
                    generation = orphanEntry.generation,
                )
            assertEquals(JobScheduler.RESULT_SUCCESS, jobScheduler.schedule(orphanInfo))
            assertNotNull(jobScheduler.getPendingJob(orphanEntry.jobId))

            assertFalse(service.onStartJob(jobParams(orphanInfo.id, orphanInfo.extras)))
            assertNull(
                jobScheduler.getPendingJob(orphanEntry.jobId),
                "Orphaned job must be cancelled",
            )
            assertEquals(WorkStatus.Idle, scheduler.status("job-orphan").peek())
            assertTrue(
                warnings.any { "removed-in-v2" in it },
                "Orphan must log a warning: $warnings",
            )
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    @Config(application = CrowApplication::class)
    fun statusIsSeededFromJobSchedulerGetPendingJobOnProcessStartIncludingAfterForceStop() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val process = app.processHost
        val jobScheduler = app.getSystemService(JobScheduler::class.java)

        val idFile = File(app.noBackupFilesDir, "crow-system/test-seed-ids.bin")
        val firstStore = WorkIdStore(idFile)
        val firstScheduler = AndroidWorkScheduler(process, app, jobScheduler, firstStore)
        firstScheduler.register("sync") { WorkResult.Success }

        firstScheduler.enqueue(Work(name = "alive", handler = "sync"))
        firstScheduler.enqueue(Work(name = "force-stopped", handler = "sync"))

        val aliveId = firstStore.get("alive")!!.jobId
        val stoppedId = firstStore.get("force-stopped")!!.jobId

        // Simulate `am force-stop` removing "force-stopped" from JobScheduler while "alive"
        // remains.
        jobScheduler.cancel(stoppedId)
        assertNotNull(jobScheduler.getPendingJob(aliveId))
        assertNull(jobScheduler.getPendingJob(stoppedId))

        // Fresh process start with a newly loaded WorkIdStore reading the same noBackupFilesDir
        // file:
        val secondStore = WorkIdStore(idFile)
        val secondScheduler = AndroidWorkScheduler(process, app, jobScheduler, secondStore)

        assertEquals(WorkStatus.Scheduled, secondScheduler.status("alive").peek())
        assertEquals(WorkStatus.Idle, secondScheduler.status("force-stopped").peek())

        // Next allocated ID continues monotonically past persisted IDs, and existing name reuses
        // its ID.
        secondScheduler.register("sync") { WorkResult.Success }
        secondScheduler.enqueue(Work(name = "fresh", handler = "sync"))
        assertEquals(0x4352_0002, secondStore.get("fresh")!!.jobId)
        secondScheduler.enqueue(Work(name = "alive", handler = "sync"))
        assertEquals(aliveId, secondStore.get("alive")!!.jobId)

        // Corrupt id file recovers gracefully without crashing and still recovers pending jobs from
        // JobScheduler.
        idFile.writeBytes(byteArrayOf(0x01, 0x02, 0x03))
        val thirdStore = WorkIdStore(idFile)
        val thirdScheduler = AndroidWorkScheduler(process, app, jobScheduler, thirdStore)
        assertEquals(WorkStatus.Scheduled, thirdScheduler.status("alive").peek())
        assertEquals(aliveId, thirdStore.get("alive")?.jobId)
    }

    @Test
    @Config(application = Application::class)
    fun crowJobServiceWithoutCrowApplicationLogsErrorCancelsJobAndReturnsFalse() {
        val errors = ArrayList<String>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, msg, _ ->
            if (level == "E") errors += msg
        }
        try {
            val app = RuntimeEnvironment.getApplication()
            val jobScheduler = app.getSystemService(JobScheduler::class.java)
            val info =
                AndroidWorkScheduler.buildJobInfo(
                    context = app,
                    jobId = WorkIdStore.BASE_JOB_ID,
                    work = Work(name = "no-crow-app", handler = "sync"),
                    generation = 1L,
                )
            assertEquals(JobScheduler.RESULT_SUCCESS, jobScheduler.schedule(info))

            val service = Robolectric.buildService(CrowJobService::class.java).create().get()
            assertFalse(service.onStartJob(jobParams(info.id, info.extras)))
            assertNull(
                jobScheduler.getPendingJob(info.id),
                "Job must be cancelled when CrowApplication is missing",
            )
            assertTrue(
                errors.any { "CrowApplication" in it },
                "Must log clear CrowApplication error: $errors",
            )
        } finally {
            SystemLog.sink = prevSink
        }
    }

    @Test
    @Config(application = CrowApplication::class)
    fun debugBuildRejectsUnregisteredHandlerOnAndroidWorkScheduler() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        // Make application debuggable in Robolectric to verify call-site check.
        app.applicationInfo.flags =
            app.applicationInfo.flags or android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE
        val scheduler = assertIs<AndroidWorkScheduler>(app.processHost.work)
        assertFailsWith<IllegalStateException> {
            scheduler.enqueue(Work(name = "bad", handler = "not-registered"))
        }
    }

    @Test
    @Config(application = CrowApplication::class)
    fun workIdStoreLivesInNoBackupFilesDirAndHandlerExceptionIsolatesAndFinishesJob() {
        val errors = ArrayList<Throwable?>()
        val prevSink = SystemLog.sink
        SystemLog.sink = { level, _, _, err ->
            if (level == "E") errors += err
        }
        try {
            val app = RuntimeEnvironment.getApplication() as CrowApplication
            val scheduler = assertIs<AndroidWorkScheduler>(app.processHost.work)
            val jobScheduler = app.getSystemService(JobScheduler::class.java)

            // Persisted id counter file lives strictly under noBackupFilesDir.
            assertTrue(
                scheduler.idStore.file.canonicalPath.startsWith(app.noBackupFilesDir.canonicalPath),
                "WorkIdStore must live under noBackupFilesDir: ${scheduler.idStore.file}",
            )

            val finishedCalls = ArrayList<Pair<Int, Boolean>>()
            val service =
                Robolectric.buildService(CrowJobService::class.java).create().get().apply {
                    jobFinishedHook = { params, wantsReschedule ->
                        finishedCalls += params.jobId to wantsReschedule
                    }
                }

            scheduler.register("crasher") { throw IllegalStateException("android-boom") }
            var siblingRan = false
            scheduler.register("ok") {
                siblingRan = true
                WorkResult.Success
            }

            scheduler.enqueue(Work(name = "job-crash", handler = "crasher"))
            scheduler.enqueue(Work(name = "job-ok", handler = "ok"))
            val crashJob =
                assertNotNull(
                    jobScheduler.getPendingJob(scheduler.idStore.get("job-crash")!!.jobId)
                )
            val okJob =
                assertNotNull(jobScheduler.getPendingJob(scheduler.idStore.get("job-ok")!!.jobId))

            assertTrue(service.onStartJob(jobParams(crashJob.id, crashJob.extras)))
            flush()
            assertEquals(WorkStatus.Idle, scheduler.status("job-crash").peek())
            assertEquals(listOf(crashJob.id to false), finishedCalls)
            assertEquals(1, errors.size)
            assertEquals("android-boom", errors.single()?.message)

            // Sibling job still executes cleanly on the supervised process scope.
            assertTrue(service.onStartJob(jobParams(okJob.id, okJob.extras)))
            flush()
            assertTrue(siblingRan)
            assertEquals(WorkStatus.Idle, scheduler.status("job-ok").peek())
            assertEquals(listOf(crashJob.id to false, okJob.id to false), finishedCalls)
        } finally {
            SystemLog.sink = prevSink
        }
    }

    /**
     * A replaced run shares its job id with the replacement. A stale run whose handler is gone must
     * be dropped as stale, not treated as an orphan: cancelling "its" job id would cancel the
     * replacement.
     */
    @Test
    @Config(application = CrowApplication::class)
    fun staleRunWithAMissingHandlerNeverCancelsItsReplacement() {
        val app = RuntimeEnvironment.getApplication() as CrowApplication
        val scheduler = assertIs<AndroidWorkScheduler>(app.processHost.work)
        val jobScheduler = app.getSystemService(JobScheduler::class.java)
        val service =
            Robolectric.buildService(CrowJobService::class.java).create().get().apply {
                jobFinishedHook = { _, _ -> }
            }
        scheduler.register("stale-current") { WorkResult.Success }

        scheduler.enqueue(Work(name = "job-stale", handler = "stale-current", payload = "gen1"))
        val gen1 =
            assertNotNull(jobScheduler.getPendingJob(scheduler.idStore.get("job-stale")!!.jobId))
        scheduler.enqueue(Work(name = "job-stale", handler = "stale-current", payload = "gen2"))

        // The stale gen1 run arrives, naming a handler that no longer exists.
        val staleExtras =
            PersistableBundle(gen1.extras).apply {
                putString(AndroidWorkScheduler.EXTRA_HANDLER, "removed-in-a-later-build")
            }
        assertFalse(service.onStartJob(jobParams(gen1.id, staleExtras)))
        assertNotNull(
            jobScheduler.getPendingJob(gen1.id),
            "the replacement must still be scheduled",
        )
        assertEquals(WorkStatus.Scheduled, scheduler.status("job-stale").peek())
    }

    private fun jobParams(jobId: Int, extras: PersistableBundle): JobParameters {
        val ctor =
            JobParameters::class.java.declaredConstructors.firstOrNull { it.parameterCount >= 2 }
                ?: error("Unable to locate JobParameters constructor for Robolectric test")
        ctor.isAccessible = true
        val args =
            ctor.parameterTypes
                .map { type ->
                    when (type) {
                        PersistableBundle::class.java -> extras
                        Boolean::class.javaPrimitiveType -> false
                        Int::class.javaPrimitiveType -> 0
                        Long::class.javaPrimitiveType -> 0L
                        else -> null
                    }
                }
                .toTypedArray()
        val params = ctor.newInstance(*args) as JobParameters
        val jobIdField = JobParameters::class.java.getDeclaredField("jobId")
        jobIdField.isAccessible = true
        jobIdField.setInt(params, jobId)
        assertEquals(jobId, params.jobId)
        return params
    }
}
